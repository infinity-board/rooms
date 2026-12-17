package dev.spindle.rooms

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL

/** One speaker (or bonded set, e.g. a stereo pair) as Sonos shows it in the app. */
data class Player(val uuid: String, val name: String, val ip: String)

/** A group of speakers playing together. The coordinator is the one you send commands to. */
data class Room(val id: String, val coordinator: Player, val members: List<Player>) {
    val name: String get() = (listOf(coordinator) + (members - coordinator)).joinToString(" + ") { it.name }
}

data class RoomState(
    val playing: Boolean = false,
    val paused: Boolean = false,
    val title: String = "",
    val subtitle: String = "",
    val volume: Int = 0,
    /** Each speaker's own volume, filled in only when the room is a group. */
    val speakerVolumes: Map<String, Int> = emptyMap(),
    /** For a soundbar room: the soundbar's uuid and its surround and sub levels (-15…+15), if it has them. */
    val homeTheater: String? = null,
    val surround: Int? = null,
    val sub: Int? = null,
    /** Where the current track is, from the speaker (0 for radio). */
    val positionMs: Long = 0,
    val durationMs: Long = 0,
) {
    val word get() = when { playing -> "Playing"; paused -> "Paused"; title.isNotEmpty() -> "Stopped"; else -> "" }
}

data class Favorite(val title: String, val uri: String, val meta: String, val kind: String)

/** One-tap setup: play a favorite on these speakers, each at its own start volume. */
data class Preset(val name: String, val favorite: Favorite, val volumes: Map<String, Int>) {
    /** Speaker uuids, the first one leads the group. */
    val speakers: List<String> get() = volumes.keys.toList()

    fun toJson(): org.json.JSONObject = org.json.JSONObject().apply {
        put("name", name)
        put("fav", org.json.JSONObject().put("title", favorite.title).put("uri", favorite.uri).put("meta", favorite.meta).put("kind", favorite.kind))
        put("vol", org.json.JSONArray().apply { volumes.forEach { (k, v) -> put(org.json.JSONObject().put("id", k).put("v", v)) } })
    }

    companion object {
        fun fromJson(o: org.json.JSONObject): Preset {
            val f = o.getJSONObject("fav")
            val a = o.getJSONArray("vol")
            val vols = LinkedHashMap<String, Int>()
            for (i in 0 until a.length()) a.getJSONObject(i).let { vols[it.getString("id")] = it.getInt("v") }
            return Preset(o.getString("name"), Favorite(f.getString("title"), f.getString("uri"), f.getString("meta"), f.optString("kind")), vols)
        }
        fun listToJson(l: List<Preset>) = org.json.JSONArray().apply { l.forEach { put(it.toJson()) } }.toString()
        fun listFromJson(s: String?): List<Preset> = try {
            val a = org.json.JSONArray(s ?: "[]"); (0 until a.length()).map { fromJson(a.getJSONObject(it)) }
        } catch (e: Exception) { emptyList() }
    }
}

/**
 * Talks to Sonos speakers directly on the home Wi-Fi (the speakers' local UPnP interface on port 1400).
 * No account and no cloud. This interface isn't officially supported by Sonos, so a firmware update could change it.
 */
object Sonos {
    private const val AVT = "urn:schemas-upnp-org:service:AVTransport:1"
    private const val RC = "urn:schemas-upnp-org:service:RenderingControl:1"
    private const val GRC = "urn:schemas-upnp-org:service:GroupRenderingControl:1"
    private const val CD = "urn:schemas-upnp-org:service:ContentDirectory:1"
    private const val ZGT = "urn:schemas-upnp-org:service:ZoneGroupTopology:1"

    private val paths = mapOf(
        AVT to "/MediaRenderer/AVTransport/Control",
        GRC to "/MediaRenderer/GroupRenderingControl/Control",
        RC to "/MediaRenderer/RenderingControl/Control",
        CD to "/MediaServer/ContentDirectory/Control",
        ZGT to "/ZoneGroupTopology/Control",
    )

    // ---- SOAP ----

    suspend fun soap(ip: String, service: String, action: String, vararg args: Pair<String, Any>): String = withContext(Dispatchers.IO) {
        val body = buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
            append("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>")
            append("<u:$action xmlns:u=\"$service\">")
            for ((k, v) in args) append("<$k>").append(escape(v.toString())).append("</$k>")
            append("</u:$action></s:Body></s:Envelope>")
        }.toByteArray()
        val c = URL("http://$ip:1400${paths.getValue(service)}").openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 2500; c.readTimeout = 5000
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            c.setRequestProperty("SOAPACTION", "\"$service#$action\"")
            c.outputStream.use { it.write(body) }
            if (c.responseCode != 200) {
                val err = c.errorStream?.bufferedReader()?.readText().orEmpty()
                throw SonosError("$action failed (${c.responseCode}) ${tag(err, "errorCode")}")
            }
            c.inputStream.bufferedReader().readText()
        } finally { c.disconnect() }
    }

    class SonosError(msg: String) : Exception(msg)

    // ---- Finding speakers ----

    /** Asks the network who is a Sonos speaker (SSDP). Returns speaker IPs. */
    suspend fun ssdp(waitMs: Int = 2500): List<String> = withContext(Dispatchers.IO) {
        val msg = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 1\r\n" +
            "ST: urn:schemas-upnp-org:device:ZonePlayer:1\r\n\r\n").toByteArray()
        val found = LinkedHashSet<String>()
        try {
            DatagramSocket().use { s ->
                s.soTimeout = 400
                val to = InetAddress.getByName("239.255.255.250")
                repeat(2) { s.send(DatagramPacket(msg, msg.size, to, 1900)) }
                val end = System.currentTimeMillis() + waitMs
                val buf = ByteArray(2048)
                while (System.currentTimeMillis() < end) {
                    val p = DatagramPacket(buf, buf.size)
                    try { s.receive(p) } catch (e: SocketTimeoutException) { continue }
                    val text = String(p.data, 0, p.length)
                    if (text.contains("Sonos", ignoreCase = true)) found += p.address.hostAddress ?: continue
                }
            }
        } catch (e: Exception) { /* fall through to the subnet scan */ }
        found.toList()
    }

    /** Fallback when multicast is blocked: tries every address on the local /24 for a Sonos on port 1400. */
    suspend fun scan(prefix: String): String? = coroutineScope {
        (1..254).map { n ->
            async(Dispatchers.IO) {
                val ip = "$prefix.$n"
                try {
                    val c = URL("http://$ip:1400/xml/device_description.xml").openConnection() as HttpURLConnection
                    c.connectTimeout = 600; c.readTimeout = 1200
                    val ok = c.responseCode == 200 && c.inputStream.bufferedReader().readText().contains("Sonos")
                    c.disconnect()
                    if (ok) ip else null
                } catch (e: Exception) { null }
            }
        }.awaitAll().firstOrNull { it != null }
    }

    // ---- Reading ----

    suspend fun rooms(ip: String): List<Room> = parseTopology(tag(soap(ip, ZGT, "GetZoneGroupState"), "ZoneGroupState"))

    suspend fun state(room: Room, everyone: List<Player>): RoomState = coroutineScope {
        val ip = room.coordinator.ip
        val t = async { soap(ip, AVT, "GetTransportInfo", "InstanceID" to 0) }
        val p = async { soap(ip, AVT, "GetPositionInfo", "InstanceID" to 0) }
        val m = async { soap(ip, AVT, "GetMediaInfo", "InstanceID" to 0) }
        val v = async { runCatching { soap(ip, GRC, "GetGroupVolume", "InstanceID" to 0) }.getOrNull() }
        val each = if (room.members.size > 1) room.members.map { p -> async { p.uuid to runCatching { getVolume(p) }.getOrNull() } } else emptyList()
        val ht = room.members.firstOrNull { isHomeTheater(it) }
        val sur = ht?.let { h -> async { getEQ(h, "SurroundLevel") } }
        val sub = ht?.let { h -> async { getEQ(h, "SubGain") } }
        val pos = p.await()
        describe(tag(t.await(), "CurrentTransportState"), pos, m.await(), everyone)
            .copy(positionMs = hms(tag(pos, "RelTime")), durationMs = hms(tag(pos, "TrackDuration")),
                volume = v.await()?.let { tag(it, "CurrentVolume").toIntOrNull() } ?: 0,
                speakerVolumes = each.awaitAll().mapNotNull { (k, x) -> x?.let { k to it } }.toMap(),
                homeTheater = ht?.uuid, surround = sur?.await(), sub = sub?.await())
    }

    suspend fun favorites(ip: String): List<Favorite> {
        val r = soap(ip, CD, "Browse", "ObjectID" to "FV:2", "BrowseFlag" to "BrowseDirectChildren",
            "Filter" to "dc:title,res,dc:creator,upnp:albumArtURI,r:resMD", "StartingIndex" to 0, "RequestedCount" to 200, "SortCriteria" to "")
        return parseFavorites(tag(r, "Result"))
    }

    /** Soundbar settings such as SurroundLevel or SubGain; null when the speaker doesn't have them (no surrounds or sub). */
    suspend fun getEQ(p: Player, type: String): Int? = runCatching {
        tag(soap(p.ip, RC, "GetEQ", "InstanceID" to 0, "EQType" to type), "CurrentValue").toIntOrNull()
    }.getOrNull()

    suspend fun setEQ(p: Player, type: String, value: Int) =
        soap(p.ip, RC, "SetEQ", "InstanceID" to 0, "EQType" to type, "DesiredValue" to value)

    // ---- Doing ----

    suspend fun play(ip: String) = soap(ip, AVT, "Play", "InstanceID" to 0, "Speed" to 1)
    suspend fun pause(ip: String) = soap(ip, AVT, "Pause", "InstanceID" to 0)
    suspend fun next(ip: String) = soap(ip, AVT, "Next", "InstanceID" to 0)
    suspend fun previous(ip: String) = soap(ip, AVT, "Previous", "InstanceID" to 0)

    /** Changes the whole group's volume, keeping the speakers' balance. Returns the new volume. */
    suspend fun nudgeVolume(ip: String, delta: Int): Int {
        soap(ip, GRC, "SnapshotGroupVolume", "InstanceID" to 0)
        return tag(soap(ip, GRC, "SetRelativeGroupVolume", "InstanceID" to 0, "Adjustment" to delta), "NewVolume").toIntOrNull() ?: 0
    }

    suspend fun playFavorite(room: Room, f: Favorite) {
        val ip = room.coordinator.ip
        if (f.uri.startsWith("x-rincon-cpcontainer:") || f.uri.startsWith("x-rincon-playlist:") || f.kind.contains("container")) {
            soap(ip, AVT, "RemoveAllTracksFromQueue", "InstanceID" to 0)
            soap(ip, AVT, "AddURIToQueue", "InstanceID" to 0, "EnqueuedURI" to f.uri, "EnqueuedURIMetaData" to f.meta,
                "DesiredFirstTrackNumberEnqueued" to 0, "EnqueueAsNext" to 0)
            soap(ip, AVT, "SetAVTransportURI", "InstanceID" to 0, "CurrentURI" to "x-rincon-queue:${room.coordinator.uuid}#0", "CurrentURIMetaData" to "")
        } else {
            soap(ip, AVT, "SetAVTransportURI", "InstanceID" to 0, "CurrentURI" to f.uri, "CurrentURIMetaData" to f.meta)
        }
        play(ip)
    }

    /**
     * Puts tracks (stream URL + DIDL metadata each) in the room's queue and plays from [start].
     * The speaker fetches each URL itself, so it must be able to reach the server.
     */
    suspend fun playTracks(room: Room, tracks: List<Pair<String, String>>, start: Int) {
        val ip = room.coordinator.ip
        soap(ip, AVT, "RemoveAllTracksFromQueue", "InstanceID" to 0)
        for (chunk in tracks.chunked(16)) {
            soap(ip, AVT, "AddMultipleURIsToQueue", "InstanceID" to 0, "UpdateID" to 0, "NumberOfURIs" to chunk.size,
                "EnqueuedURIs" to chunk.joinToString(" ") { it.first }, "EnqueuedURIsMetaData" to chunk.joinToString(" ") { it.second },
                "ContainerURI" to "", "ContainerMetaData" to "", "DesiredFirstTrackNumberEnqueued" to 0, "EnqueueAsNext" to 0)
        }
        soap(ip, AVT, "SetAVTransportURI", "InstanceID" to 0, "CurrentURI" to "x-rincon-queue:${room.coordinator.uuid}#0", "CurrentURIMetaData" to "")
        if (start > 0) soap(ip, AVT, "Seek", "InstanceID" to 0, "Unit" to "TRACK_NR", "Target" to start + 1)
        play(ip)
    }

    /** Jumps to a point in the current track. */
    suspend fun seekTo(ip: String, positionMs: Long) {
        val sec = positionMs / 1000
        soap(ip, AVT, "Seek", "InstanceID" to 0, "Unit" to "REL_TIME", "Target" to "%d:%02d:%02d".format(sec / 3600, sec / 60 % 60, sec % 60))
    }

    /** Plays a speaker's line-in (e.g. the record player) in this room. */
    suspend fun playLineIn(room: Room, source: Player) {
        val ip = room.coordinator.ip
        soap(ip, AVT, "SetAVTransportURI", "InstanceID" to 0, "CurrentURI" to "x-rincon-stream:${source.uuid}", "CurrentURIMetaData" to "")
        play(ip)
    }

    suspend fun join(player: Player, room: Room) =
        soap(player.ip, AVT, "SetAVTransportURI", "InstanceID" to 0, "CurrentURI" to "x-rincon:${room.coordinator.uuid}", "CurrentURIMetaData" to "")

    suspend fun groupVolume(ip: String): Int =
        tag(soap(ip, GRC, "GetGroupVolume", "InstanceID" to 0), "CurrentVolume").toIntOrNull() ?: 0

    suspend fun getVolume(player: Player): Int =
        tag(soap(player.ip, RC, "GetVolume", "InstanceID" to 0, "Channel" to "Master"), "CurrentVolume").toIntOrNull() ?: 0

    /** Changes one speaker's volume. Returns the new volume. */
    suspend fun nudgeSpeaker(player: Player, delta: Int): Int =
        tag(soap(player.ip, RC, "SetRelativeVolume", "InstanceID" to 0, "Channel" to "Master", "Adjustment" to delta), "NewVolume").toIntOrNull() ?: 0

    suspend fun setVolume(player: Player, v: Int) =
        soap(player.ip, RC, "SetVolume", "InstanceID" to 0, "Channel" to "Master", "DesiredVolume" to v.coerceIn(0, 100))

    /**
     * Regroups the speakers as the preset says, sets each one's volume, then plays its favorite.
     * Speakers that were grouped with the leader but aren't in the preset are split off.
     */
    suspend fun runPreset(p: Preset, rooms: List<Room>, play: Boolean = true): Room {
        val everyone = rooms.flatMap { it.members }.associateBy { it.uuid }
        // TV sound must be played by the soundbar itself, so it leads the group.
        val tv = p.favorite.uri.takeIf { it.startsWith("x-sonos-htastream:") }?.removePrefix("x-sonos-htastream:")?.substringBefore(":")
        val order = if (tv != null) listOf(tv) + (p.speakers - tv) else p.speakers
        val room = arrange(order, rooms)
        val chosen = room.members
        for (m in chosen) runCatching { setVolume(m, p.volumes[m.uuid] ?: 20) }
        if (play) playFavorite(room, p.favorite)
        return room
    }

    /** Groups exactly these speakers (by uuid, the first leads) and returns the resulting room. */
    suspend fun arrange(order: List<String>, rooms: List<Room>): Room {
        val everyone = rooms.flatMap { it.members }.associateBy { it.uuid }
        val chosen = order.mapNotNull { everyone[it] }
        val lead = chosen.firstOrNull() ?: throw SonosError("its speakers aren't on the network")
        val leadRoom = rooms.first { r -> r.members.any { it.uuid == lead.uuid } }
        if (leadRoom.coordinator.uuid != lead.uuid) leave(lead)
        for (m in leadRoom.members) if (m.uuid != lead.uuid && m !in chosen) leave(m)
        for (m in chosen.drop(1)) if (leadRoom.coordinator.uuid != lead.uuid || m !in leadRoom.members) join(m, Room(lead.uuid, lead, listOf(lead)))
        return Room(lead.uuid, lead, chosen)
    }

    /** A Plex album or artist for a preset; the tracks are looked up when the preset runs. */
    fun plexSource(kind: String, key: String, title: String) = Favorite(title, "plex-$kind:$key", "", "plex")
    val plexBrowse = Favorite("Plex library…", "plex-browse:", "", "plexbrowse")

    // ---- Apple Music (service id 204) ----

    /** The household's Apple Music account as Sonos knows it: its serial number (sn) and the cdudn token for metadata. */
    data class AppleAccount(val sn: String, val token: String)

    private val snRe = Regex("sid=204[^\"<]*?sn=(\\d+)|sn=(\\d+)[^\"<]*?sid=204")
    private val tokenRe = Regex("SA_RINCON52231_X_#Svc52231-[^<\"]*?-Token")

    private fun accountIn(text: String): AppleAccount? {
        val t = unescape(unescape(text))
        val m = snRe.find(t) ?: return null
        val sn = m.groupValues[1].ifEmpty { m.groupValues[2] }
        return AppleAccount(sn, tokenRe.find(t)?.value ?: "SA_RINCON52231_X_#Svc52231-0-Token")
    }

    /** Finds the Apple Music account from a Sonos favorite, or from anything a room is playing or has queued. */
    suspend fun appleAccount(rooms: List<Room>): AppleAccount? {
        val ip = rooms.firstOrNull()?.coordinator?.ip ?: return null
        runCatching { favorites(ip) }.getOrNull()?.forEach { f -> accountIn(f.uri + " " + f.meta)?.let { return it } }
        for (r in rooms) {
            val cip = r.coordinator.ip
            runCatching { soap(cip, AVT, "GetPositionInfo", "InstanceID" to 0) }.getOrNull()?.let { x -> accountIn(x)?.let { return it } }
            runCatching { soap(cip, AVT, "GetMediaInfo", "InstanceID" to 0) }.getOrNull()?.let { x -> accountIn(x)?.let { return it } }
            runCatching { soap(cip, CD, "Browse", "ObjectID" to "Q:0", "BrowseFlag" to "BrowseDirectChildren", "Filter" to "*", "StartingIndex" to 0, "RequestedCount" to 30, "SortCriteria" to "") }
                .getOrNull()?.let { x -> accountIn(x)?.let { return it } }
        }
        return null
    }

    private fun appleDidl(id: String, parent: String, cls: String, title: String, token: String) =
        "<DIDL-Lite xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" " +
            "xmlns:r=\"urn:schemas-rinconnetworks-com:metadata-1-0/\" xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\">" +
            "<item id=\"$id\" parentID=\"$parent\" restricted=\"true\"><dc:title>${escape(title)}</dc:title><upnp:class>$cls</upnp:class>" +
            "<desc id=\"cdudn\" nameSpace=\"urn:schemas-rinconnetworks-com:metadata-1-0/\">$token</desc></item></DIDL-Lite>"

    /**
     * Plays an Apple Music catalog song in [room], with the rest of its album after it, starting at [positionMs].
     * Falls back to the song on its own if the album can't be queued.
     */
    private fun appleSongUri(id: Long, acct: AppleAccount) = "x-sonos-http:song%3a$id.mp4?sid=204&flags=8224&sn=${acct.sn}"
    private fun appleSongDidl(id: Long, albumId: Long, title: String, acct: AppleAccount) =
        appleDidl("10032020song%3a$id", "1004206calbum%3a$albumId", "object.item.audioItem.musicTrack", title, acct.token)

    /**
     * Plays one Apple Music catalog song in [room] straight away, starting at [positionMs].
     * (Queueing the whole album first made Sonos fetch it from Apple before playing: seconds of silence.)
     */
    suspend fun playApple(room: Room, acct: AppleAccount, songId: Long, albumId: Long, title: String, positionMs: Long, step: (String) -> Unit = {}) {
        val ip = room.coordinator.ip
        soap(ip, AVT, "RemoveAllTracksFromQueue", "InstanceID" to 0)
        soap(ip, AVT, "AddURIToQueue", "InstanceID" to 0, "EnqueuedURI" to appleSongUri(songId, acct),
            "EnqueuedURIMetaData" to appleSongDidl(songId, albumId, title, acct), "DesiredFirstTrackNumberEnqueued" to 0, "EnqueueAsNext" to 0)
        step("queued")
        soap(ip, AVT, "SetAVTransportURI", "InstanceID" to 0, "CurrentURI" to "x-rincon-queue:${room.coordinator.uuid}#0", "CurrentURIMetaData" to "")
        if (positionMs > 3000) {
            // Jump before playing where Sonos allows it, so it starts at the right spot; else jump just after.
            val sec = positionMs / 1000
            val target = "%d:%02d:%02d".format(sec / 3600, sec / 60 % 60, sec % 60)
            val early = runCatching { soap(ip, AVT, "Seek", "InstanceID" to 0, "Unit" to "REL_TIME", "Target" to target) }.isSuccess
            play(ip); step("play sent")
            if (!early) runCatching { soap(ip, AVT, "Seek", "InstanceID" to 0, "Unit" to "REL_TIME", "Target" to target) }
        } else { play(ip); step("play sent") }
    }

    /** Adds Apple Music songs to the end of the room's queue (the rest of an album). */
    suspend fun queueAppleSongs(room: Room, acct: AppleAccount, albumId: Long, songs: List<Pair<Long, String>>) {
        val ip = room.coordinator.ip
        for (chunk in songs.chunked(16)) {
            soap(ip, AVT, "AddMultipleURIsToQueue", "InstanceID" to 0, "UpdateID" to 0, "NumberOfURIs" to chunk.size,
                "EnqueuedURIs" to chunk.joinToString(" ") { appleSongUri(it.first, acct) },
                "EnqueuedURIsMetaData" to chunk.joinToString(" ") { appleSongDidl(it.first, albumId, it.second, acct) },
                "ContainerURI" to "", "ContainerMetaData" to "", "DesiredFirstTrackNumberEnqueued" to 0, "EnqueueAsNext" to 0)
        }
    }

    /** Things a preset can play that aren't Sonos favorites: a soundbar's TV input or a speaker's line-in. */
    fun tvSource(p: Player) = Favorite("TV sound · ${p.name}", "x-sonos-htastream:${p.uuid}:spdif", "", "tv")
    fun lineInSource(p: Player) = Favorite("Record player · ${p.name}", "x-rincon-stream:${p.uuid}", "", "linein")

    private val homeTheater = HashMap<String, Boolean>()
    /** Soundbars (Ray, Beam, Arc…) list an HTControl service in their device description. */
    suspend fun isHomeTheater(p: Player): Boolean = homeTheater[p.uuid] ?: withContext(Dispatchers.IO) {
        runCatching {
            val c = URL("http://${p.ip}:1400/xml/device_description.xml").openConnection() as HttpURLConnection
            c.connectTimeout = 2500; c.readTimeout = 4000
            try { c.inputStream.bufferedReader().readText().contains("HTControl") } finally { c.disconnect() }
        }.getOrNull()
    }?.also { homeTheater[p.uuid] = it } ?: false

    suspend fun leave(player: Player) = soap(player.ip, AVT, "BecomeCoordinatorOfStandaloneGroup", "InstanceID" to 0)

    // ---- Parsing (plain text, so it can be unit tested without a speaker) ----

    fun parseTopology(xml: String): List<Room> {
        val rooms = ArrayList<Room>()
        val group = Regex("<ZoneGroup\\b([^>]*)>(.*?)</ZoneGroup>", RegexOption.DOT_MATCHES_ALL)
        val member = Regex("<ZoneGroupMember\\b([^>]*?)/?>")
        for (g in group.findAll(xml)) {
            val gAttrs = attrs(g.groupValues[1])
            val players = member.findAll(g.groupValues[2]).map { attrs(it.groupValues[1]) }
                .filter { it["Invisible"] != "1" }
                .mapNotNull { a ->
                    val ip = Regex("http://([^:/]+)").find(a["Location"] ?: "")?.groupValues?.get(1) ?: return@mapNotNull null
                    Player(a["UUID"] ?: return@mapNotNull null, a["ZoneName"] ?: "Speaker", ip)
                }.toList()
            val coord = players.firstOrNull { it.uuid == gAttrs["Coordinator"] } ?: continue
            rooms += Room(gAttrs["ID"] ?: coord.uuid, coord, players)
        }
        return rooms.sortedBy { it.name.lowercase() }
    }

    fun describe(transport: String, position: String, media: String, everyone: List<Player>): RoomState {
        val trackUri = tag(position, "TrackURI")
        val currentUri = tag(media, "CurrentURI")
        val track = tag(position, "TrackMetaData")
        val station = didl(tag(media, "CurrentURIMetaData"), "dc:title")
        val base = RoomState(playing = transport == "PLAYING" || transport == "TRANSITIONING", paused = transport == "PAUSED_PLAYBACK")
        return when {
            trackUri.startsWith("x-rincon-stream:") || currentUri.startsWith("x-rincon-stream:") -> {
                val src = (trackUri.ifEmpty { currentUri }).substringAfter(":").substringBefore("?")
                base.copy(title = "Line-in", subtitle = everyone.firstOrNull { it.uuid == src }?.name ?: "")
            }
            trackUri.startsWith("x-sonos-htastream:") -> base.copy(title = "TV")
            Regex("^(x-sonosapi-stream|x-sonosapi-radio|x-rincon-mp3radio|aac|x-sonosapi-hls|hls-radio)").containsMatchIn(currentUri) -> {
                val now = didl(track, "r:streamContent").ifEmpty { didl(track, "dc:title") }
                if (now.isNotEmpty() && now != station && !now.startsWith("x-sonosapi")) base.copy(title = now, subtitle = station)
                else base.copy(title = station.ifEmpty { now })
            }
            else -> {
                val title = didl(track, "dc:title")
                val artist = didl(track, "dc:creator")
                val album = didl(track, "upnp:album")
                base.copy(title = title, subtitle = listOf(artist, album).filter { it.isNotEmpty() }.joinToString(" · "))
            }
        }.let { it.copy(title = tidy(it.title), subtitle = tidy(it.subtitle)) }
    }

    private val idLike = Regex("\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b")

    /** Some services (e.g. NTS live) put an internal id in the title; drop it and leftover separators. */
    fun tidy(s: String): String =
        s.replace(idLike, "").trim().trim('-', '|', ':', '·', '—', ' ').trim()


    /** [didlText] is the Browse result after one unescape (as [tag] returns it). */
    fun parseFavorites(didlText: String): List<Favorite> {
        return Regex("<item\\b[^>]*>(.*?)</item>", RegexOption.DOT_MATCHES_ALL).findAll(didlText).mapNotNull { m ->
            val item = m.groupValues[1]
            val uri = unescape(Regex("<res\\b[^>]*>(.*?)</res>", RegexOption.DOT_MATCHES_ALL).find(item)?.groupValues?.get(1) ?: "")
            val meta = unescape(raw(item, "r:resMD"))
            val title = didl(item, "dc:title")
            val kind = didl(meta, "upnp:class")
            if (uri.isEmpty() || title.isEmpty()) null else Favorite(title, uri, meta, kind)
        }.toList().sortedBy { it.title.lowercase() }
    }

    // ---- Small XML helpers ----

    /** Inner text of the first <name>...</name>, still escaped. */
    private fun raw(xml: String, name: String): String =
        Regex("<${Regex.escape(name)}(?:\\s[^>]*)?>(.*?)</${Regex.escape(name)}>", RegexOption.DOT_MATCHES_ALL).find(xml)?.groupValues?.get(1) ?: ""

    /** Inner text of the first <name>...</name> in a SOAP reply, unescaped once (SOAP values are XML-escaped). */
    fun tag(xml: String, name: String): String = unescape(raw(xml, name))

    /** A field from DIDL-Lite metadata, unescaped. */
    private fun didl(xml: String, name: String) = unescape(raw(xml, name)).trim()

    private fun attrs(s: String): Map<String, String> =
        Regex("([\\w:]+)=\"([^\"]*)\"").findAll(s).associate { it.groupValues[1] to unescape(it.groupValues[2]) }

    /** "0:03:21" → milliseconds; anything else → 0. */
    fun hms(x: String): Long = x.split(":").mapNotNull { it.toLongOrNull() }.takeIf { it.size == 3 }?.let { (h, m, s) -> (h * 3600 + m * 60 + s) * 1000 } ?: 0

    fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")

    fun unescape(s: String): String {
        if (!s.contains('&')) return s
        return Regex("&(#x[0-9a-fA-F]+|#[0-9]+|amp|lt|gt|quot|apos);").replace(s) { m ->
            when (val e = m.groupValues[1]) {
                "amp" -> "&"; "lt" -> "<"; "gt" -> ">"; "quot" -> "\""; "apos" -> "'"
                else -> if (e.startsWith("#x")) String(Character.toChars(e.drop(2).toInt(16))) else String(Character.toChars(e.drop(1).toInt()))
            }
        }
    }
}
