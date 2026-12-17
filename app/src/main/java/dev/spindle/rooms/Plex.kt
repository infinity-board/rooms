package dev.spindle.rooms

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

/** One row in a list: an artist, album, track, playlist or library. */
data class PlexItem(
    val ratingKey: String,
    val type: String,          // artist | album | track | playlist
    val title: String,
    val subtitle: String = "", // artist for albums/tracks
    val album: String = "",
    val thumb: String? = null,
    val partKey: String? = null,
    val durationMs: Long = 0,
    val index: Int = 0,
    val container: String = "",
    val parentKey: String = "",
)

data class PlexServer(val name: String, val token: String, val uris: List<String>, val owned: Boolean)

/**
 * Minimal Plex client: PIN sign-in through plex.tv, server discovery, and the
 * handful of music library calls the player needs. Everything is plain JSON.
 */
class Plex(context: Context) {
    private val prefs = context.getSharedPreferences("plex", Context.MODE_PRIVATE)

    val clientId: String = prefs.getString("clientId", null) ?: UUID.randomUUID().toString().also {
        prefs.edit().putString("clientId", it).apply()
    }

    var userToken: String?
        get() = prefs.getString("userToken", null)
        set(v) = prefs.edit().putString("userToken", v).apply()

    var serverName: String?
        get() = prefs.getString("serverName", null)
        set(v) = prefs.edit().putString("serverName", v).apply()

    var serverUri: String?
        get() = prefs.getString("serverUri", null)
        set(v) = prefs.edit().putString("serverUri", v).apply()

    var serverToken: String?
        get() = prefs.getString("serverToken", null)
        set(v) = prefs.edit().putString("serverToken", v).apply()

    val isReady get() = serverUri != null && serverToken != null

    /** Music library keys the user has switched off (Settings > Libraries). Empty = all on. */
    var hiddenSections: Set<String>
        get() = prefs.getStringSet("hiddenSections", emptySet()) ?: emptySet()
        set(v) = prefs.edit().putStringSet("hiddenSections", v).apply()

    fun signOut() = prefs.edit().clear().putString("clientId", clientId).apply()

    // ---- HTTP ---------------------------------------------------------------

    private fun open(url: String, method: String = "GET", token: String? = null, timeout: Int = 15000): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = timeout
        c.readTimeout = timeout
        c.setRequestProperty("Accept", "application/json")
        c.setRequestProperty("X-Plex-Client-Identifier", clientId)
        c.setRequestProperty("X-Plex-Product", "Rooms")
        c.setRequestProperty("X-Plex-Version", "0.1")
        c.setRequestProperty("X-Plex-Platform", "Android")
        c.setRequestProperty("X-Plex-Device", Build.MODEL ?: "Android")
        c.setRequestProperty("X-Plex-Device-Name", "Rooms on ${Build.MODEL}")
        if (token != null) c.setRequestProperty("X-Plex-Token", token)
        return c
    }

    private suspend fun getText(url: String, method: String = "GET", token: String? = null, timeout: Int = 15000): String =
        withContext(Dispatchers.IO) {
            val c = open(url, method, token, timeout)
            try {
                val code = c.responseCode
                if (code !in 200..299) throw PlexError("Plex said $code")
                c.inputStream.bufferedReader().use { it.readText() }
            } finally { c.disconnect() }
        }

    // ---- Sign-in ------------------------------------------------------------

    data class Pin(val id: Long, val code: String)

    suspend fun createPin(): Pin {
        val j = JSONObject(getText("https://plex.tv/api/v2/pins?strong=false", "POST"))
        return Pin(j.getLong("id"), j.getString("code"))
    }

    /** Returns the user token once the PIN has been linked at plex.tv/link, else null. */
    suspend fun checkPin(pin: Pin): String? {
        val j = JSONObject(getText("https://plex.tv/api/v2/pins/${pin.id}"))
        val t = j.optString("authToken", "")
        return if (t.isBlank() || t == "null") null else t
    }

    suspend fun servers(): List<PlexServer> {
        val arr = JSONArray(getText("https://plex.tv/api/v2/resources?includeHttps=1&includeRelay=1", token = userToken))
        val out = mutableListOf<PlexServer>()
        for (i in 0 until arr.length()) {
            val r = arr.getJSONObject(i)
            if (!r.optString("provides").contains("server")) continue
            val conns = r.optJSONArray("connections") ?: JSONArray()
            val list = (0 until conns.length()).map { conns.getJSONObject(it) }
            // Prefer direct local, then direct remote, then Plex relay.
            val sorted = list.sortedBy { c ->
                when {
                    c.optBoolean("relay") -> 2
                    c.optBoolean("local") -> 0
                    else -> 1
                }
            }.map { it.getString("uri") }
            out += PlexServer(r.optString("name"), r.optString("accessToken"), sorted, r.optBoolean("owned"))
            android.util.Log.i("Rooms", "server visible: '${r.optString("name")}' owned=${r.optBoolean("owned")}")
        }
        return out
    }

    /** Tries every connection of a server at once and keeps the first that answers. */
    suspend fun connect(server: PlexServer): Boolean = coroutineScope {
        val results = server.uris.map { uri ->
            async {
                try { getText("$uri/identity", token = server.token, timeout = 5000); uri } catch (e: Exception) { null }
            }
        }.awaitAll()
        val ok = results.firstOrNull { it != null } ?: return@coroutineScope false
        if (serverName != server.name) hiddenSections = emptySet()
        serverName = server.name; serverUri = ok; serverToken = server.token
        try {
            val secs = allMusicSections()
            android.util.Log.i("Rooms", "connected to '${server.name}' (owned=${server.owned}); music libraries: " +
                secs.joinToString { "${it.second} [${it.first}]" })
        } catch (_: Exception) { }
        true
    }

    // ---- Library ------------------------------------------------------------

    private suspend fun media(path: String): JSONObject {
        val sep = if (path.contains('?')) '&' else '?'
        val j = JSONObject(getText("$serverUri$path${sep}X-Plex-Container-Start=0&X-Plex-Container-Size=20000", token = serverToken))
        return j.getJSONObject("MediaContainer")
    }

    private fun items(mc: JSONObject, key: String = "Metadata"): List<PlexItem> {
        val arr = mc.optJSONArray(key) ?: return emptyList()
        return (0 until arr.length()).map { parse(arr.getJSONObject(it)) }
    }

    private fun parse(m: JSONObject): PlexItem {
        val type = m.optString("type")
        val part = m.optJSONArray("Media")?.optJSONObject(0)?.optJSONArray("Part")?.optJSONObject(0)
        return PlexItem(
            ratingKey = m.optString("ratingKey"),
            type = type,
            title = m.optString("title"),
            subtitle = when (type) {
                "album" -> m.optString("parentTitle")
                "track" -> m.optString("originalTitle").ifBlank { m.optString("grandparentTitle") }
                "playlist" -> "${m.optInt("leafCount")} songs"
                else -> ""
            },
            album = if (type == "track") m.optString("parentTitle") else "",
            thumb = m.optString("thumb").ifBlank { m.optString("parentThumb") }.ifBlank { m.optString("composite") }.ifBlank { null },
            partKey = part?.optString("key"),
            durationMs = m.optLong("duration"),
            index = m.optInt("index"),
            container = m.optJSONArray("Media")?.optJSONObject(0)?.optString("container") ?: "",
            parentKey = m.optString("parentRatingKey"),
        )
    }

    /** Music libraries that are switched on. */
    suspend fun musicSections(): List<Pair<String, String>> {
        val hidden = hiddenSections
        return allMusicSections().filter { it.first !in hidden }
    }

    /** All music libraries on the server (Plex calls them "artist" sections), on or off. */
    suspend fun allMusicSections(): List<Pair<String, String>> {
        val arr = media("/library/sections").optJSONArray("Directory") ?: JSONArray()
        return (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { it.optString("type") == "artist" }
            .map { it.getString("key") to it.getString("title") }
    }

    private suspend fun allOfType(type: Int): List<PlexItem> =
        musicSections().flatMap { (key, _) -> items(media("/library/sections/$key/all?type=$type&sort=titleSort")) }

    suspend fun artists() = allOfType(8)
    suspend fun albums() = allOfType(9).sortedBy { it.title.lowercase().removePrefix("the ") }
    suspend fun songs() = allOfType(10)
    suspend fun children(ratingKey: String) = items(media("/library/metadata/$ratingKey/children"))
    suspend fun artistTracks(ratingKey: String) = items(media("/library/metadata/$ratingKey/allLeaves"))
    /** Plex's own search across the music libraries: artists, albums and tracks. */
    suspend fun search(query: String): List<PlexItem> {
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        val keys = musicSections().map { it.first }.toSet()
        val hubs = media("/hubs/search?query=$q&limit=15").optJSONArray("Hub") ?: JSONArray()
        val out = ArrayList<PlexItem>()
        for (type in listOf("artist", "album", "track")) {
            for (i in 0 until hubs.length()) {
                val h = hubs.getJSONObject(i)
                if (h.optString("type") != type) continue
                val arr = h.optJSONArray("Metadata") ?: continue
                for (j in 0 until arr.length()) {
                    val m = arr.getJSONObject(j)
                    val sec = m.optString("librarySectionID")
                    if (sec.isNotEmpty() && sec !in keys) continue
                    out += parse(m)
                }
            }
        }
        return out
    }

    suspend fun playlists() = items(media("/playlists?playlistType=audio"))
    suspend fun playlistItems(ratingKey: String) = items(media("/playlists/$ratingKey/items"))

    fun streamUrl(item: PlexItem): String? = item.partKey?.let { "$serverUri$it?X-Plex-Token=$serverToken" }

    fun artUrl(thumb: String?, size: Int): String? {
        thumb ?: return null
        val u = URLEncoder.encode(thumb, "UTF-8")
        return "$serverUri/photo/:/transcode?width=$size&height=$size&minSize=1&upscale=1&url=$u&X-Plex-Token=$serverToken"
    }

    /** Sonos-ready DIDL metadata so the speaker shows the title, artist and album. */
    fun didl(t: PlexItem, url: String): String {
        val e = Sonos::escape
        val mime = when (t.container) { "flac" -> "audio/flac"; "mp3" -> "audio/mpeg"; "m4a", "mp4", "aac" -> "audio/mp4"; "ogg" -> "application/ogg"; "wav" -> "audio/wav"; else -> "audio/mpeg" }
        val art = artUrl(t.thumb, 600)?.let { "<upnp:albumArtURI>${e(it)}</upnp:albumArtURI>" } ?: ""
        return "<DIDL-Lite xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\" " +
            "xmlns:r=\"urn:schemas-rinconnetworks-com:metadata-1-0/\" xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\">" +
            "<item id=\"-1\" parentID=\"-1\" restricted=\"true\"><dc:title>${e(t.title)}</dc:title><dc:creator>${e(t.subtitle)}</dc:creator>" +
            "<upnp:album>${e(t.album)}</upnp:album>$art<upnp:class>object.item.audioItem.musicTrack</upnp:class>" +
            "<res protocolInfo=\"http-get:*:$mime:*\">${e(url)}</res></item></DIDL-Lite>"
    }
}

class PlexError(msg: String) : Exception(msg)
