package dev.spindle.rooms

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.service.notification.NotificationListenerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/**
 * Android only lets an app see other apps' media sessions if the user grants it notification access.
 * This empty listener is what that permission attaches to; Rooms never reads notifications.
 */
class NowPlayingListener : NotificationListenerService() {
    private val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main)
    private val watched = HashMap<String, MediaController.Callback>()
    private var sessionsListener: MediaSessionManager.OnActiveSessionsChangedListener? = null

    override fun onListenerConnected() {
        val msm = getSystemService(MediaSessionManager::class.java)
        val l = MediaSessionManager.OnActiveSessionsChangedListener { list -> watch(list ?: emptyList()) }
        sessionsListener = l
        runCatching { msm.addOnActiveSessionsChangedListener(l, PhoneMusic.component(this)); watch(msm.getActiveSessions(PhoneMusic.component(this))) }
    }

    override fun onListenerDisconnected() {
        sessionsListener?.let { l -> runCatching { getSystemService(MediaSessionManager::class.java).removeOnActiveSessionsChangedListener(l) } }
    }

    /** Follows Apple Music and Plexamp; when linked and one starts playing, hand it to Sonos. */
    private fun watch(list: List<MediaController>) {
        for (c in list) {
            if (!PhoneMusic.isMovableApp(c.packageName)) continue
            val key = c.sessionToken.toString()
            if (key in watched) continue
            val cb = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) {
                    if (state?.state == PlaybackState.STATE_PLAYING) Link.onPhonePlaying(this@NowPlayingListener, scope)
                }
                override fun onSessionDestroyed() { watched.remove(key) }
            }
            watched[key] = cb
            c.registerCallback(cb)
        }
    }
}

/**
 * "Linked": after a song was moved to Sonos, anything new that starts playing in Apple Music or Plexamp
 * is paused on the phone and sent to the same speakers. Stored in prefs so it works with Rooms closed.
 */
object Link {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("rooms", Context.MODE_PRIVATE)

    fun speakers(ctx: Context): List<String> = prefs(ctx).getString("link", "")!!.split(",").filter { it.isNotBlank() }
    fun isOn(ctx: Context) = speakers(ctx).isNotEmpty()
    fun set(ctx: Context, order: List<String>) { prefs(ctx).edit().putString("link", order.joinToString(",")).apply() }
    fun clear(ctx: Context) { prefs(ctx).edit().remove("link").apply() }

    @Volatile private var busy = false

    fun onPhonePlaying(ctx: Context, scope: kotlinx.coroutines.CoroutineScope) {
        val order = speakers(ctx)
        if (order.isEmpty() || busy) return
        val t = PhoneMusic.current(ctx) ?: return
        if (!t.movable || !t.playing) return
        PhoneMusic.pausePhone(ctx) // as quickly as possible, so the phone stays quiet
        busy = true
        scope.launch {
            try {
                val ip = prefs(ctx).getString("ips", "")!!.split(",").firstOrNull { it.isNotBlank() } ?: return@launch
                val rooms = Sonos.rooms(ip)
                move(ctx, t, order, rooms, Plex(ctx))
            } catch (e: Exception) {
                android.util.Log.w("Rooms", "linked move failed: ${e.message}")
            } finally { busy = false }
        }
    }

    private var apple: Sonos.AppleAccount? = null

    /** The Apple Music account Sonos uses, remembered between runs so it's only searched for once. */
    suspend fun appleAccount(ctx: Context, rooms: List<Room>): Sonos.AppleAccount? {
        apple?.let { return it }
        val pr = prefs(ctx)
        pr.getString("appleSn", null)?.let { sn -> return Sonos.AppleAccount(sn, pr.getString("appleToken", "")!!).also { apple = it } }
        return Sonos.appleAccount(rooms)?.also { a -> apple = a; pr.edit().putString("appleSn", a.sn).putString("appleToken", a.token).apply() }
    }

    private val plexMemo = java.util.concurrent.ConcurrentHashMap<String, Pair<List<Pair<String, String>>, Int>>()

    /** Finds the song on Plex: its album's tracks (stream URL + metadata) and where the song sits in it. Remembered per song. */
    suspend fun plexLookup(plex: Plex, t0: PhoneTrack): Pair<List<Pair<String, String>>, Int>? {
        val key = "${t0.title}\u0000${t0.artist}\u0000${t0.album}"
        plexMemo[key]?.let { return it }
        fun n(x: String) = x.lowercase().trim()
        val hit = plex.search(t0.title).filter { it.type == "track" && it.partKey != null }
            .sortedByDescending { (if (n(it.title) == n(t0.title)) 4 else 0) + (if (n(it.subtitle) == n(t0.artist)) 2 else 0) + (if (n(it.album) == n(t0.album)) 2 else 0) }
            .firstOrNull { n(it.title) == n(t0.title) } ?: return null
        val album = (if (hit.parentKey.isNotEmpty()) runCatching { plex.children(hit.parentKey) }.getOrNull() else null)?.filter { it.partKey != null } ?: listOf(hit)
        val start = album.indexOfFirst { it.ratingKey == hit.ratingKey }.coerceAtLeast(0)
        val payload = album.mapNotNull { x -> plex.streamUrl(x)?.let { u -> u to plex.didl(x, u) } }
        return (payload to start).also { plexMemo[key] = it }
    }

    /** Plays [t] (from Apple Music, Spindle or Plexamp) on the speakers in [order]; returns the room it plays in. */
    suspend fun move(ctx: Context, t0: PhoneTrack, order: List<String>, rooms: List<Room>, plex: Plex): Room = kotlinx.coroutines.coroutineScope {
        val tStart = android.os.SystemClock.elapsedRealtime()
        fun ms() = android.os.SystemClock.elapsedRealtime() - tStart
        PhoneMusic.pausePhone(ctx) // quiet the phone right away; the position is kept in t0
        val quiet = async { PhoneMusic.ensurePaused(ctx, t0.app) }
        // Group the speakers while the song is being looked up.
        val grouping = async { Sonos.arrange(order, rooms).also { android.util.Log.w("Rooms", "move: grouped at ${ms()}ms") } }
        val room: Room
        if (PhoneMusic.isPlexApp(t0.app)) {
            if (!plex.isReady) throw Sonos.SonosError("sign in to Plex first (room page > Plex library)")
            val (payload, start) = plexLookup(plex, t0) ?: throw Sonos.SonosError("couldn't find “${t0.title}” on Plex")
            android.util.Log.w("Rooms", "move: found on Plex at ${ms()}ms")
            room = grouping.await()
            val t = PhoneMusic.current(ctx)?.takeIf { it.title == t0.title } ?: t0
            Sonos.playTracks(room, payload, start)
            android.util.Log.w("Rooms", "move: playing at ${ms()}ms")
            if (t.positionMs > 3000) runCatching { Sonos.seekTo(room.coordinator.ip, t.positionMs) }
        } else {
            val acctJob = async { appleAccount(ctx, rooms) }
            val song = PhoneMusic.findInCatalog(t0) ?: throw Sonos.SonosError("couldn't find “${t0.title}” in Apple Music")
            android.util.Log.w("Rooms", "move: found in catalog at ${ms()}ms")
            val acct = acctJob.await()
                ?: throw Sonos.SonosError("play any Apple Music song on Sonos once from the Sonos app, so Rooms can find your Apple Music account")
            room = grouping.await()
            val t = PhoneMusic.current(ctx)?.takeIf { it.title == t0.title } ?: t0
            Sonos.playApple(room, acct, song.id, song.albumId, song.title, t.positionMs) { android.util.Log.w("Rooms", "move: $it at ${ms()}ms") }
            android.util.Log.w("Rooms", "move: playing at ${ms()}ms")
            // The rest of the album goes in the queue after the song has started.
            runCatching { Sonos.queueAppleSongs(room, acct, song.albumId, song.after) }
            android.util.Log.w("Rooms", "move: album queued at ${ms()}ms")
        }
        quiet.await()
        android.util.Log.w("Rooms", "move: done at ${ms()}ms")
        room
    }
}

/** What a music app on this phone is playing right now. */
data class PhoneTrack(val app: String, val title: String, val artist: String, val album: String, val positionMs: Long, val playing: Boolean, val durationMs: Long = 0, val art: android.graphics.Bitmap? = null) {
    /** Short name of the app it's playing in, e.g. "Apple Music". */
    val source get() = PhoneMusic.appName(app)
    /** Rooms can hand Apple Music songs (Apple's catalog) and Plexamp songs (your Plex server) to Sonos. */
    val movable get() = PhoneMusic.isMovableApp(app)
}

object PhoneMusic {
    const val APPLE_MUSIC = "com.apple.android.music"

    fun component(ctx: Context) = ComponentName(ctx, NowPlayingListener::class.java)

    fun hasAccess(ctx: Context): Boolean {
        val enabled = android.provider.Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: return false
        return enabled.split(":").any { ComponentName.unflattenFromString(it)?.packageName == ctx.packageName }
    }

    const val PLEXAMP = "tv.plex.labs.plexamp"
    const val SPINDLE = "dev.spindle.player"
    /** Apps that play from the Plex server, so Rooms finds the song there. */
    fun isPlexApp(pkg: String) = pkg == PLEXAMP || pkg == SPINDLE
    fun isMovableApp(pkg: String) = pkg == APPLE_MUSIC || isPlexApp(pkg)

    fun appName(pkg: String) = when (pkg) {
        APPLE_MUSIC -> "Apple Music"
        PLEXAMP -> "Plexamp"
        "com.spotify.music" -> "Spotify"
        "com.plexapp.android" -> "Plex"
        "dev.spindle.player" -> "Spindle"
        "com.google.android.apps.youtube.music" -> "YouTube Music"
        else -> pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() }
    }

    /** The music session to show: one that's playing if there is one, else the most recent paused one. */
    private fun controller(ctx: Context): MediaController? = runCatching {
        val msm = ctx.getSystemService(MediaSessionManager::class.java)
        val all = msm.getActiveSessions(component(ctx)).filter { it.packageName != ctx.packageName && it.metadata != null }
        all.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: all.firstOrNull()
    }.getOrNull()

    /** What's playing (or paused) in a music app on this phone; null if nothing (or no access). */
    fun current(ctx: Context): PhoneTrack? {
        if (!hasAccess(ctx)) return null
        val c = controller(ctx) ?: return null
        val md = c.metadata ?: return null
        val title = md.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() } ?: return null
        val st = c.playbackState
        val playing = st?.state == PlaybackState.STATE_PLAYING
        // The reported position is from the last update; add the time since then while playing.
        val pos = st?.let { s ->
            if (playing) s.position + ((android.os.SystemClock.elapsedRealtime() - s.lastPositionUpdateTime) * s.playbackSpeed).toLong() else s.position
        } ?: 0L
        return PhoneTrack(c.packageName, title, md.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: "",
            md.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: "", pos.coerceAtLeast(0), playing,
            md.getLong(MediaMetadata.METADATA_KEY_DURATION).coerceAtLeast(0),
            runCatching { (md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: md.getBitmap(MediaMetadata.METADATA_KEY_ART)) }.getOrNull())
    }

    fun pausePhone(ctx: Context) { runCatching { controller(ctx)?.transportControls?.pause() } }

    /** Carries on in [pkg] on the phone, first jumping to [positionMs] if given. */
    fun resumeOnPhone(ctx: Context, pkg: String, positionMs: Long?) {
        runCatching {
            val c = sessions(ctx, pkg).firstOrNull() ?: return
            positionMs?.let { c.transportControls.seekTo(it) }
            c.transportControls.play()
        }.onFailure { android.util.Log.w("Rooms", "resume on phone failed ($pkg)", it) }
    }

    private fun sessions(ctx: Context, pkg: String): List<MediaController> = runCatching {
        ctx.getSystemService(MediaSessionManager::class.java).getActiveSessions(component(ctx)).filter { it.packageName == pkg }
    }.getOrDefault(emptyList())

    /**
     * Pauses [pkg] on the phone and checks that it really stopped, trying a few times (and the media
     * pause key as a fallback), since some players ignore a single request. Returns true once it's quiet.
     */
    suspend fun ensurePaused(ctx: Context, pkg: String): Boolean {
        repeat(5) { attempt ->
            val playing = sessions(ctx, pkg).filter { it.playbackState?.state == PlaybackState.STATE_PLAYING || it.playbackState?.state == PlaybackState.STATE_BUFFERING }
            if (playing.isEmpty()) { if (attempt > 0) android.util.Log.w("Rooms", "phone paused ($pkg) after $attempt tries"); return true }
            for (c in playing) runCatching {
                c.transportControls.pause()
                if (attempt >= 1) {
                    c.dispatchMediaButtonEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PAUSE))
                    c.dispatchMediaButtonEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_MEDIA_PAUSE))
                }
            }.onFailure { android.util.Log.w("Rooms", "pause failed ($pkg)", it) }
            kotlinx.coroutines.delay(700)
        }
        android.util.Log.w("Rooms", "couldn't pause $pkg on the phone")
        return false
    }

    fun playPausePhone(ctx: Context) {
        runCatching {
            val c = controller(ctx) ?: return
            if (c.playbackState?.state == PlaybackState.STATE_PLAYING) c.transportControls.pause() else c.transportControls.play()
        }
    }

    // ---- Finding the song in the Apple Music catalog (Apple's public search, no sign-in) ----

    /** A catalog song: its id, its album's id, and where it sits in the album (counting all discs). */
    data class CatalogSong(val id: Long, val albumId: Long, val title: String, val indexInAlbum: Int, val after: List<Pair<Long, String>> = emptyList())

    private fun norm(s: String) = s.lowercase(Locale.ROOT)
        .replace(Regex("\\s*[(\\[][^)\\]]*(remaster|version|edit|mono|stereo|live|feat)[^)\\]]*[)\\]]"), "")
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    private suspend fun getJson(url: String): JSONObject = withContext(Dispatchers.IO) {
        val c = URL(url).openConnection() as HttpURLConnection
        try { c.connectTimeout = 5000; c.readTimeout = 8000; JSONObject(c.inputStream.bufferedReader().readText()) } finally { c.disconnect() }
    }

    /** Strips "(Remastered)", "[2009 Remaster]", " - Live", "(feat. …)" and the like, which Apple's stores name differently. */
    fun cleanTitle(s: String): String = s
        .replace(Regex("""\s*[\(\[][^\)\]]*(remaster|version|live|mono|stereo|edit|mix|feat|deluxe|bonus|demo|edition|anniversary)[^\)\]]*[\)\]]""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s+-\s+.*(remaster|version|live|mono|stereo|edit|mix|demo).*$""", RegexOption.IGNORE_CASE), "")
        .trim()

    /** Storefronts to try: German first (James's Apple Music account), then the phone's own country, then US. */
    private fun storefronts(): List<String> = listOf("DE", Locale.getDefault().country, "US").filter { it.isNotEmpty() }.distinct()

    private val catalogMemo = java.util.concurrent.ConcurrentHashMap<String, CatalogSong>()
    private fun memoKey(t: PhoneTrack) = "${t.title}\u0000${t.artist}"

    /** Looks the song up ahead of time (while the strip shows), so a tap can go straight to Sonos. */
    suspend fun prefetch(t: PhoneTrack) { if (t.app == APPLE_MUSIC && !catalogMemo.containsKey(memoKey(t))) runCatching { findInCatalog(t) } }

    suspend fun findInCatalog(t: PhoneTrack): CatalogSong? {
        catalogMemo[memoKey(t)]?.let { return it }
        return searchCatalog(t)?.also { catalogMemo[memoKey(t)] = it }
    }

    private suspend fun searchCatalog(t: PhoneTrack): CatalogSong? {
        val terms = listOf("${t.title} ${t.artist}", "${cleanTitle(t.title)} ${t.artist}", cleanTitle(t.title))
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val nt = norm(t.title); val nct = norm(cleanTitle(t.title)); val na = norm(t.artist)
        val nal = norm(t.album); val ncal = norm(cleanTitle(t.album))
        fun score(o: JSONObject): Int {
            var s = 0
            val n = norm(o.optString("trackName")); val nc = norm(cleanTitle(o.optString("trackName")))
            s += when {
                n == nt -> 5
                nc == nct -> 4
                nc.startsWith(nct) || nct.startsWith(nc) -> 2
                else -> 0
            }
            val a = norm(o.optString("artistName"))
            if (na.isNotEmpty() && (a == na || a.contains(na) || na.contains(a))) s += 3
            val al = norm(o.optString("collectionName"))
            if (nal.isNotEmpty() && al == nal) s += 3 else if (ncal.isNotEmpty() && norm(cleanTitle(al)) == ncal) s += 2
            return s
        }
        for (country in storefronts()) for (term in terms) {
            val q = URLEncoder.encode(term, "UTF-8")
            val res = runCatching { getJson("https://itunes.apple.com/search?term=$q&entity=song&limit=25&country=$country").optJSONArray("results") }
                .onFailure { android.util.Log.w("Rooms", "catalog search failed ($country, $term)", it) }.getOrNull() ?: continue
            val all = (0 until res.length()).map { res.getJSONObject(it) }.filter { it.optString("kind") == "song" }
            val best = all.maxByOrNull { score(it) }
            android.util.Log.w("Rooms", "catalog $country \"$term\": ${all.size} results, best ${best?.optString("trackName")} / ${best?.optString("artistName")} score ${best?.let { score(it) }}")
            // Need the title to match (cleaned) and the artist to match.
            if (best == null || score(best) < 7) continue
            val albumId = best.optLong("collectionId")
            // Work out the song's position in the whole album, so the rest of the album can follow it.
            val tracks = runCatching {
                val songs = getJson("https://itunes.apple.com/lookup?id=$albumId&entity=song&country=$country").optJSONArray("results")!!
                (0 until songs.length()).map { songs.getJSONObject(it) }.filter { it.optString("wrapperType") == "track" }
                    .sortedWith(compareBy({ it.optInt("discNumber") }, { it.optInt("trackNumber") }))
            }.getOrDefault(emptyList())
            val index = tracks.indexOfFirst { it.optLong("trackId") == best.optLong("trackId") }
            val after = if (index >= 0) tracks.drop(index + 1).map { it.optLong("trackId") to it.optString("trackName") } else emptyList()
            return CatalogSong(best.optLong("trackId"), albumId, best.optString("trackName"), index, after)
        }
        return null
    }
}
