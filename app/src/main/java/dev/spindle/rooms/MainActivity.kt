package dev.spindle.rooms

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Bundle
import android.view.KeyEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.Inet4Address

class MainActivity : Activity(), Actions {
    private val scope: CoroutineScope = MainScope()
    private val m = Model()
    private lateinit var view: RoomsView
    private val prefs by lazy { getSharedPreferences("rooms", Context.MODE_PRIVATE) }
    private var poll: Job? = null
    private lateinit var searchField: android.widget.EditText
    private var searchJob: Job? = null

    private fun hideKeyboard(v: android.view.View) =
        getSystemService(android.view.inputmethod.InputMethodManager::class.java).hideSoftInputFromWindow(v.windowToken, 0)

    /** Waits for a short pause in typing, then asks Plex. Older searches are cancelled. */
    private fun liveSearch(text: String) {
        if (text == m.searchText) return
        m.searchText = text
        searchJob?.cancel()
        val player = (m.screen as? Screen.Library)?.player ?: return
        val q = text.trim()
        m.scrolls.remove("search")
        if (q.length < 2) { m.searchResults = emptyList(); redraw(force = true); return }
        m.searchResults = null
        searchJob = scope.launch {
            delay(350)
            redraw(force = true)
            val found = runCatching { plex.search(q) }.getOrElse { emptyList() }
            m.searchResults = found.filter { !picking || it.type == "artist" || it.type == "album" }.map { t ->
                when (t.type) {
                    "artist" -> Model.Entry(t.title, "Artist", arrow = true) { artist(player, t) }
                    "album" -> Model.Entry(t.title, "Album · ${t.subtitle}", arrow = true) { album(player, t) }
                    else -> Model.Entry(t.title, "Song · ${t.subtitle}", play = true) { playItems(player, t.title, listOf(t), 0) }
                }
            }
            redraw(force = true)
        }
    }
    private var lastDrawn: Any? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Link.clear(this) // the old "keep linked" mode is gone: hand-offs are one-off now
        m.turntable = prefs.getString("turntable", null)
        m.showAudiobooks = prefs.getBoolean("audiobooks", false)
        m.presets = Preset.listFromJson(prefs.getString("presets", null))
        importPreset(intent)
        view = RoomsView(this, m, this)
        // Keep clear of the status bar (Android 15 draws apps edge to edge).
        val frame = android.widget.FrameLayout(this).apply {
            setBackgroundColor(RoomsView.BODY)
            addView(view)
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        searchField = android.widget.EditText(this).apply {
            background = null
            isSingleLine = true
            textSize = 19f
            hint = "Search artists, albums, songs"
            setTextColor(RoomsView.INK)
            typeface = android.graphics.Typeface.Builder(assets, "fonts/Manrope.ttf").setFontVariationSettings("'wght' 500").build()
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            visibility = android.view.View.GONE
            setOnEditorActionListener { v, _, _ -> hideKeyboard(v); true }
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { liveSearch(s?.toString() ?: "") }
            })
        }
        val dens = resources.displayMetrics.density
        frame.addView(searchField, android.widget.FrameLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, (56 * dens).toInt()).apply {
            leftMargin = (20 * dens + 44 * dens).toInt(); rightMargin = (20 * dens + 8 * dens).toInt(); topMargin = (64 * dens + 44 * dens).toInt()
        })
        setContentView(frame)
        m.status = "Looking for speakers…"
    }

    override fun onResume() {
        super.onResume()
        // Check every 15 seconds while the app is open; redraw only when something changed (kind to e-ink).
        poll = scope.launch {
            while (isActive) { refresh(); delay(15_000) }
        }
        phoneTick = scope.launch {
            while (isActive) {
                delay(5_000)
                if (m.screen == Screen.Home) { readPhone(); redraw() }
            }
        }
    }

    private var phoneTick: Job? = null
    override fun onPause() { poll?.cancel(); phoneTick?.cancel(); super.onPause() }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    // ---- Data ----

    private suspend fun knownIp(): String? {
        val cached = prefs.getString("ips", "")!!.split(",").filter { it.isNotBlank() }
        for (ip in cached) if (runCatching { Sonos.rooms(ip) }.getOrNull()?.isNotEmpty() == true) return ip
        val lock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).createMulticastLock("rooms").apply { acquire() }
        try {
            Sonos.ssdp().firstOrNull()?.let { return it }
        } finally { lock.release() }
        val prefix = localPrefix() ?: return null
        m.status = "Still looking…\nChecking the whole Wi-Fi."; redraw(force = true)
        return Sonos.scan(prefix)
    }

    private fun localPrefix(): String? {
        val cm = getSystemService(ConnectivityManager::class.java)
        val addr = cm.getLinkProperties(cm.activeNetwork)?.linkAddresses?.map { it.address }?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
        return addr?.hostAddress?.substringBeforeLast(".")
    }

    private suspend fun refresh() {
        try {
            val ip = m.players.firstOrNull()?.ip?.takeIf { runCatching { Sonos.rooms(it) }.isSuccess } ?: knownIp()
            if (ip == null) { m.status = "No Sonos speakers found.\nIs the Palma on the home Wi-Fi?"; redraw(); return }
            val rooms = Sonos.rooms(ip)
            prefs.edit().putString("ips", rooms.flatMap { it.members }.joinToString(",") { it.ip }).apply()
            val everyone = rooms.flatMap { it.members }
            val states = rooms.map { r -> scope.async { r.coordinator.uuid to runCatching { Sonos.state(r, everyone) }.getOrDefault(RoomState()) } }.awaitAll().toMap()
            m.rooms = rooms; m.states = states; m.status = null
            readPhone()
        } catch (e: Exception) {
            if (m.rooms.isEmpty()) m.status = "Couldn't reach the speakers.\n${e.message ?: ""}".trim()
        }
        redraw()
    }

    private fun redraw(force: Boolean = false) {
        if (::searchField.isInitialized) {
            val show = m.screen is Screen.Library && m.browse.lastOrNull()?.let { it.root && it.entries != null } == true
            if (show && view.height > 0) {
                val want = view.searchBox.top.toInt()
                val lp = searchField.layoutParams as android.widget.FrameLayout.LayoutParams
                if (lp.topMargin != want) { lp.topMargin = want; searchField.layoutParams = lp }
            }
            if (show != (searchField.visibility == android.view.View.VISIBLE)) {
                searchField.visibility = if (show) android.view.View.VISIBLE else android.view.View.GONE
                if (!show) hideKeyboard(searchField)
            }
        }
        val snapshot = listOf(m.rooms, m.states, m.status, m.note, m.screen, m.page, m.favorites, m.turntable, m.showAudiobooks, m.presets, m.phone?.copy(positionMs = (m.phone?.positionMs ?: 0) / 5000, art = null), m.handoff?.copy(art = null), m.linked, m.phoneAccess, m.moveTo.toList(), m.draftName, m.searchText, m.searchResults)
        if (force || snapshot != lastDrawn) { lastDrawn = snapshot; view.invalidate() }
    }

    /** Runs a command, shows any error in a footer note, then re-reads the speakers. */
    private fun run(what: String, block: suspend () -> Unit) {
        m.note = null
        scope.launch {
            try { block() } catch (e: Exception) { m.note = "$what didn't work: ${e.message ?: "no answer"}" }
            delay(500)
            refresh()
        }
    }

    // ---- Actions ----

    override fun open(s: Screen) {
        m.screen = s; m.page = 0; m.note = null; m.edited = false; m.scrolls.clear()
        if (s !is Screen.Library) m.pickingPreset = null
        if (s is Screen.Group) { m.groupDraft.clear(); m.roomOf(s.player)?.let { r -> m.groupDraft.addAll(r.members.map { it.uuid }) } }
        if (s is Screen.MovePhone) { m.moveTo.clear(); m.moveTo.addAll(prefs.getString("lastMove", "")!!.split(",").filter { id -> id.isNotBlank() && m.players.any { p -> p.uuid == id } }); readPhone() }
        // Re-read favorites every time the list opens, so edits made in the Sonos app show up straight away.
        if (s is Screen.Favorites || s is Screen.PresetFavorite) scope.launch {
            val ip = (s as? Screen.Favorites)?.let { m.roomOf(it.player)?.coordinator?.ip } ?: m.players.firstOrNull()?.ip
            if (s is Screen.PresetFavorite) {
                val tvs = m.players.map { p -> async { p.takeIf { Sonos.isHomeTheater(it) } } }.awaitAll().filterNotNull()
                m.sources = tvs.map { Sonos.tvSource(it) } + listOfNotNull(m.turntablePlayer()?.let { Sonos.lineInSource(it) }) + Sonos.plexBrowse
            }
            m.favorites = runCatching { Sonos.favorites(ip!!) }.getOrElse { m.note = "Couldn't load Sonos favorites"; emptyList() }
            redraw()
        }
        if (s is Screen.Library) {
            m.browse.clear(); m.searchText = ""; m.searchResults = emptyList()
            if (::searchField.isInitialized) searchField.setText("")
            startLibrary(s.player)
        }
        redraw(force = true)
    }

    override fun back() {
        val s0 = m.screen
        if (s0 is Screen.Library && m.browse.size > 1) { m.browse.removeAt(m.browse.size - 1); m.page = m.browse.last().page; redraw(force = true); return }
        if (s0 is Screen.Library) { signInJob?.cancel(); m.browse.clear() }
        open(when (val s = m.screen) {
            is Screen.Favorites -> Screen.RoomPage(s.player)
            is Screen.Group -> Screen.RoomPage(s.player)
            is Screen.PresetFavorite -> Screen.PresetEdit(s.index)
            is Screen.Library -> m.pickingPreset?.let { Screen.PresetFavorite(it) } ?: Screen.RoomPage(s.player)
            else -> Screen.Home
        })
    }

    override fun playPause(r: Room) {
        val st = m.stateOf(r)
        m.states = m.states + (r.coordinator.uuid to st.copy(playing = !st.playing, paused = st.playing)); redraw()
        run(if (st.playing) "Pause" else "Play") { if (st.playing) Sonos.pause(r.coordinator.ip) else Sonos.play(r.coordinator.ip) }
    }

    override fun skip(r: Room, forward: Boolean) = run(if (forward) "Next" else "Previous") {
        if (forward) Sonos.next(r.coordinator.ip) else Sonos.previous(r.coordinator.ip)
    }

    override fun volume(r: Room, delta: Int) {
        val st = m.stateOf(r)
        m.states = m.states + (r.coordinator.uuid to st.copy(volume = (st.volume + delta).coerceIn(0, 100))); redraw()
        scope.launch {
            try {
                val v = Sonos.nudgeVolume(r.coordinator.ip, delta)
                m.states = m.states + (r.coordinator.uuid to m.stateOf(r).copy(volume = v)); redraw()
                if (r.members.size > 1) {
                    val each = r.members.associate { it.uuid to runCatching { Sonos.getVolume(it) }.getOrNull() }.mapNotNull { (k, x) -> x?.let { k to it } }.toMap()
                    m.states = m.states + (r.coordinator.uuid to m.stateOf(r).copy(speakerVolumes = each)); redraw()
                }
            } catch (e: Exception) { m.note = "Volume didn't work: ${e.message}"; redraw() }
        }
    }

    private val prefetching = java.util.Collections.synchronizedSet(HashSet<String>())

    private fun readPhone() {
        m.phoneAccess = PhoneMusic.hasAccess(this)
        m.phone = PhoneMusic.current(this)?.takeUnless { moving }
        // Look the song up ahead of time, so tapping Play on Sonos goes straight to the speakers.
        m.phone?.takeIf { it.playing && it.app == PhoneMusic.APPLE_MUSIC }?.let { t -> scope.launch { PhoneMusic.prefetch(t) } }
        m.phone?.takeIf { it.playing && PhoneMusic.isPlexApp(it.app) && plex.isReady }?.let { t -> if (prefetching.add(t.title)) scope.launch { runCatching { Link.plexLookup(plex, t) }; prefetching.remove(t.title) } }
        // Playing on the phone again ends the hand-off to Sonos (unless linked: then it's on its way to Sonos).
        if (m.phone?.playing == true && !Link.isOn(this)) m.handoff = null
        if (!Link.isOn(this) && m.handoff != null && m.phone?.playing == true) m.handoff = null
        m.linked = Link.isOn(this)
        // Linked from an earlier session: show the speakers' card again.
    }

    override fun unlink() {
        Link.clear(this); m.linked = false; m.handoff = null
        open(Screen.Home)
    }

    override fun openApp(pkg: String) {
        packageManager.getLaunchIntentForPackage(pkg)?.let { runCatching { startActivity(it) } }
    }

    private var apple: Sonos.AppleAccount? = null

    override fun playPausePhone() {
        val p = m.phone
        if (p?.playing == true) {
            // Make sure it really stops (some players ignore one request); the card then shows the room again.
            m.phone = p.copy(playing = false); redraw(force = true)
            scope.launch { PhoneMusic.ensurePaused(this@MainActivity, p.app); readPhone(); redraw(force = true) }
            return
        }
        PhoneMusic.playPausePhone(this)
        scope.launch { delay(400); readPhone(); redraw(force = true) }
    }

    override fun backToPhone(r: Room) {
        val h = m.handoff ?: return
        val st = m.stateOf(r)
        Link.clear(this); m.linked = false; m.handoff = null
        m.note = "Back to ${PhoneMusic.appName(h.app)}…"; open(Screen.Home)
        scope.launch {
            runCatching { Sonos.pause(r.coordinator.ip) }
            val phone = PhoneMusic.current(this@MainActivity)?.takeIf { it.app == h.app }
            // Same song as on Sonos: pick up at Sonos's place. Otherwise the phone carries on where it was paused.
            val same = phone != null && PhoneMusic.cleanTitle(phone.title).equals(PhoneMusic.cleanTitle(st.title), true)
            PhoneMusic.resumeOnPhone(this@MainActivity, h.app, if (same) st.positionMs else null)
            delay(600); m.note = null; readPhone(); refresh()
        }
    }

    override fun toggleMoveSpeaker(p: Player) {
        if (!m.moveTo.remove(p.uuid)) m.moveTo += p.uuid
        redraw(force = true)
    }

    private var moving = false

    override fun movePhone() {
        if (moving) return // one tap is enough
        val t0 = m.phone ?: return
        val order = m.moveTo.toList().ifEmpty { return }
        val names = order.mapNotNull { id -> m.players.firstOrNull { it.uuid == id }?.name }.joinToString(" + ")
        moving = true
        prefs.edit().putString("lastMove", order.joinToString(",")).apply()
        // Back home straight away: the strip goes, and a line says it's on its way.
        open(Screen.Home); m.phone = null
        m.note = "Starting “${t0.title}” on $names…"; redraw(force = true)
        scope.launch {
            try {
                Link.move(this@MainActivity, t0, order, m.rooms, plex)
                m.note = null
            } catch (e: Exception) { m.note = "Moving to $names didn't work: ${e.message ?: "no answer"}" }
            finally { moving = false }
            refresh(); readPhone(); redraw(force = true)
        }
    }

    override fun phoneAccessSettings() {
        runCatching { startActivity(android.content.Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")) }
    }

    override fun tvLevel(r: Room, type: String, delta: Int) {
        val st = m.stateOf(r)
        val bar = r.members.firstOrNull { it.uuid == st.homeTheater } ?: return
        val now = ((if (type == "SubGain") st.sub else st.surround) ?: 0) + delta
        if (now !in -15..15) return
        m.states = m.states + (r.coordinator.uuid to if (type == "SubGain") st.copy(sub = now) else st.copy(surround = now)); redraw()
        scope.launch {
            try { Sonos.setEQ(bar, type, now) } catch (e: Exception) { m.note = "Didn't work: ${e.message}"; redraw() }
        }
    }

    override fun speakerVolume(r: Room, p: Player, delta: Int) {
        val st = m.stateOf(r)
        val now = (st.speakerVolumes[p.uuid] ?: 0) + delta
        m.states = m.states + (r.coordinator.uuid to st.copy(speakerVolumes = st.speakerVolumes + (p.uuid to now.coerceIn(0, 100)))); redraw()
        scope.launch {
            try {
                val v = Sonos.nudgeSpeaker(p, delta)
                val s2 = m.stateOf(r)
                m.states = m.states + (r.coordinator.uuid to s2.copy(speakerVolumes = s2.speakerVolumes + (p.uuid to v)))
                // The group volume is the average of the speakers, so re-read it.
                m.states = m.states + (r.coordinator.uuid to m.stateOf(r).copy(volume = runCatching { Sonos.groupVolume(r.coordinator.ip) }.getOrDefault(m.stateOf(r).volume)))
                redraw()
            } catch (e: Exception) { m.note = "Volume didn't work: ${e.message}"; redraw() }
        }
    }

    override fun playFavorite(r: Room, f: Favorite) {
        m.screen = Screen.RoomPage(r.coordinator.uuid)
        m.states = m.states + (r.coordinator.uuid to RoomState(playing = true, title = f.title, volume = m.stateOf(r).volume)); redraw(force = true)
        run("Playing ${f.title}") { Sonos.playFavorite(r, f) }
    }

    override fun turntable(r: Room) {
        val src = m.turntablePlayer() ?: return
        run("Record player") { Sonos.playLineIn(r, src) }
    }

    override fun toggleMember(r: Room, p: Player) {
        val removing = r.members.any { it.uuid == p.uuid }
        if (removing) {
            // Stay with the speakers that keep playing, even if the leader is the one dropped.
            val stay = r.members.firstOrNull { it.uuid != p.uuid }
            val s = m.screen
            if (s is Screen.RoomPage && s.player == p.uuid && stay != null) m.screen = Screen.RoomPage(stay.uuid)
            if (stay != null) {
                val left = r.members.filter { it.uuid != p.uuid }
                val newRoom = r.copy(coordinator = if (r.coordinator.uuid == p.uuid) left.first() else r.coordinator, members = left)
                m.rooms = m.rooms.map { if (it.id == r.id) newRoom else it } + Room(p.uuid, p, listOf(p))
                redraw(force = true)
            }
        }
        if (!removing) {
            // Show the tick straight away: take the speaker out of wherever it was and add it here.
            val rest = m.rooms.mapNotNull { o ->
                if (o.id == r.id) return@mapNotNull r.copy(members = r.members + p)
                val left = o.members.filter { it.uuid != p.uuid }
                when {
                    left.isEmpty() -> null
                    left.size == o.members.size -> o
                    else -> o.copy(coordinator = if (o.coordinator.uuid == p.uuid) left.first() else o.coordinator, members = left)
                }
            }
            m.rooms = rest
        }
        if (m.screen is Screen.Group) m.edited = true
        redraw(force = true)
        run("Grouping") { if (removing) Sonos.leave(p) else Sonos.join(p, r) }
    }

    override fun tickGroup(p: Player) {
        if (!m.groupDraft.remove(p.uuid)) m.groupDraft += p.uuid
        m.edited = true
        redraw(force = true)
    }

    override fun applyGroup(r: Room) {
        val want = m.groupDraft.toSet() + r.coordinator.uuid
        val adds = m.players.filter { it.uuid in want && r.members.none { x -> x.uuid == it.uuid } }
        val drops = r.members.filter { it.uuid !in want }
        back()
        if (adds.isEmpty() && drops.isEmpty()) return
        // Show the new group straight away, then tell Sonos.
        val all = (r.members.filter { it.uuid in want } + adds)
        m.rooms = m.rooms.mapNotNull { o ->
            if (o.id == r.id) return@mapNotNull r.copy(members = all)
            val left = o.members.filter { x -> adds.none { it.uuid == x.uuid } }
            when {
                left.isEmpty() -> null
                left.size == o.members.size -> o
                else -> o.copy(coordinator = if (adds.any { it.uuid == o.coordinator.uuid }) left.first() else o.coordinator, members = left)
            }
        } + drops.map { Room(it.uuid, it, listOf(it)) }
        redraw(force = true)
        run("Grouping") {
            for (p in drops) Sonos.leave(p)
            for (p in adds) Sonos.join(p, r)
        }
    }

    override fun pauseAll() = run("Pause all") {
        for (r in m.rooms) if (m.stateOf(r).playing) runCatching { Sonos.pause(r.coordinator.ip) }
    }

    override fun chooseTurntable(p: Player?) {
        m.turntable = p?.uuid ?: NO_TURNTABLE
        prefs.edit().putString("turntable", m.turntable).apply()
        redraw(force = true)
    }

    override fun toggleAudiobooks() {
        m.showAudiobooks = !m.showAudiobooks
        prefs.edit().putBoolean("audiobooks", m.showAudiobooks).apply()
        redraw(force = true)
    }

    override fun search() {
        prefs.edit().remove("ips").apply()
        m.rooms = emptyList(); m.status = "Looking for speakers…"; m.favorites = null
        open(Screen.Home)
        scope.launch { refresh() }
    }

    // ---- Plex ----

    private val plex by lazy { Plex(this) }
    private var signInJob: Job? = null

    private fun push(title: String, grid: Boolean = false, root: Boolean = false, load: suspend () -> List<Model.Entry>) {
        val lv = Model.Level(title, grid = grid, root = root)
        m.browse += lv; m.page = 0; redraw(force = true)
        scope.launch {
            try { lv.entries = load() } catch (e: Exception) { lv.entries = emptyList(); lv.message = "Couldn't load: ${e.message}" }
            redraw(force = true)
        }
    }

    private fun startLibrary(player: String) {
        when {
            plex.isReady -> libraryRoot(player)
            plex.userToken != null -> chooseServer(player)
            else -> signIn(player)
        }
    }

    private fun signIn(player: String) {
        val lv = Model.Level("Plex", message = "Getting a sign-in code…")
        m.browse += lv
        signInJob = scope.launch {
            try {
                val pin = plex.createPin()
                lv.message = "On your phone or computer, open\nplex.tv/link\nand enter this code:"; lv.big = pin.code; redraw(force = true)
                repeat(120) {
                    delay(3000)
                    val t = plex.checkPin(pin) ?: return@repeat
                    plex.userToken = t
                    m.browse.clear(); chooseServer(player); return@launch
                }
                lv.big = null; lv.entries = emptyList(); lv.message = "The code expired. Go back and try again."
            } catch (e: Exception) { lv.big = null; lv.entries = emptyList(); lv.message = "Couldn't reach Plex: ${e.message}" }
            redraw(force = true)
        }
    }

    private fun chooseServer(player: String) {
        push("Choose server") {
            val servers = plex.servers()
            if (servers.size == 1 && plex.connect(servers[0])) { scope.launch { m.browse.clear(); libraryRoot(player) }; return@push emptyList() }
            servers.map { s -> Model.Entry(s.name, if (s.owned) "Yours" else "Shared with you", arrow = true) {
                scope.launch { if (plex.connect(s)) { m.browse.clear(); libraryRoot(player) } else { m.note = "Couldn't reach ${s.name}"; redraw(force = true) } }
            } }
        }
    }

    private fun libraryRoot(player: String) {
        push("Plex library", root = true) {
            val sections = plex.allMusicSections()
            val pick = if (m.showAudiobooks) sections else sections.filterNot { it.second.contains("audiobook", true) }.ifEmpty { sections }
            listOf(
                Model.Entry("Artists", arrow = true) { lettered("Artists", { plex.artists() }) { a -> Model.Entry(a.title, arrow = true) { artist(player, a) } } },
                Model.Entry("Albums", arrow = true) { lettered("Albums", { plex.albums() }) { a -> Model.Entry(a.title, a.subtitle, arrow = true) { album(player, a) } } },
            ).also { plex.hiddenSections = (sections - pick.toSet()).map { it.first }.toSet() }
        }
    }

    /** Loads a long list once, then shows A–Z keys; each key opens the items starting with that letter. */
    private fun lettered(title: String, load: suspend () -> List<PlexItem>, row: (PlexItem) -> Model.Entry) {
        push(title, grid = true) {
            val all = load()
            fun key(t: String): String {
                val c = t.removePrefix("The ").removePrefix("the ").trim().firstOrNull()?.uppercaseChar() ?: '#'
                val plain = java.text.Normalizer.normalize(c.toString(), java.text.Normalizer.Form.NFD).first()
                return if (plain in 'A'..'Z') plain.toString() else "#"
            }
            val groups = all.groupBy { key(it.title) }
            (listOf("#") + ('A'..'Z').map { it.toString() }).filter { it in groups }.map { k ->
                Model.Entry(k) { push("$title · $k") { groups.getValue(k).map(row) } }
            }
        }
    }

    private fun askSearch(player: String) {
        val field = android.widget.EditText(this).apply {
            isSingleLine = true; textSize = 20f; hint = "Artist, album or song"
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        }
        val box = android.widget.FrameLayout(this).apply {
            val p = (20 * resources.displayMetrics.density).toInt(); setPadding(p, p / 2, p, 0); addView(field)
        }
        lateinit var dialog: android.app.AlertDialog
        fun go() {
            val q = field.text.toString().trim(); dialog.dismiss()
            if (q.isEmpty()) return
            push("“$q”") {
                plex.search(q).map { t ->
                    when (t.type) {
                        "artist" -> Model.Entry(t.title, "Artist", arrow = true) { artist(player, t) }
                        "album" -> Model.Entry(t.title, "Album · ${t.subtitle}", arrow = true) { album(player, t) }
                        else -> Model.Entry(t.title, "Song · ${t.subtitle}", play = true) { playItems(player, t.title, listOf(t), 0) }
                    }
                }.ifEmpty { m.browse.lastOrNull()?.message = "Nothing found for “$q”."; emptyList() }
            }
        }
        dialog = android.app.AlertDialog.Builder(this).setTitle("Search Plex").setView(box)
            .setPositiveButton("Search") { _, _ -> go() }.setNegativeButton("Cancel", null).create()
        field.setOnEditorActionListener { _, _, _ -> go(); true }
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        field.requestFocus()
    }

    private val picking get() = m.pickingPreset != null
    private fun pickPlex(kind: String, item: PlexItem) = pickPresetFavorite(Sonos.plexSource(kind, item.ratingKey, item.title))

    private fun artist(player: String, a: PlexItem) = push(a.title) {
        if (picking) return@push listOf(Model.Entry("Use all songs by ${a.title}", play = true) { pickPlex("artist", a) }) +
            plex.children(a.ratingKey).map { al -> Model.Entry(al.title, arrow = true) { album(player, al) } }
        listOf(Model.Entry("Play all songs", play = true) { scope.launch { runCatching { plex.artistTracks(a.ratingKey) }.onSuccess { playItems(player, a.title, it.filter { t -> t.partKey != null }, 0) } } }) +
            plex.children(a.ratingKey).map { al -> Model.Entry(al.title, arrow = true) { album(player, al) } }
    }

    private fun album(player: String, a: PlexItem) = tracks(player, a.title, a) { plex.children(a.ratingKey) }

    private fun tracks(player: String, title: String, albumItem: PlexItem? = null, load: suspend () -> List<PlexItem>) = push(title) {
        val list = load().filter { it.partKey != null }
        if (picking && albumItem != null) return@push listOf(Model.Entry("Use this album", "${list.size} songs", play = true) { pickPlex("album", albumItem) }) +
            list.map { t -> Model.Entry(t.title, t.subtitle) { pickPlex("album", albumItem) } }
        listOf(Model.Entry("Play all", "${list.size} songs", play = true) { playItems(player, title, list, 0) }) +
            list.mapIndexed { i, t -> Model.Entry(t.title, t.subtitle, play = true) { playItems(player, title, list, i) } }
    }

    private fun playItems(player: String, title: String, list: List<PlexItem>, start: Int) {
        val r = m.roomOf(player) ?: return
        val from = (start - 100).coerceAtLeast(0) // keep queues to a sensible size
        val slice = list.drop(from).take(300)
        val payload = slice.mapNotNull { t -> plex.streamUrl(t)?.let { u -> u to plex.didl(t, u) } }
        m.browse.clear()
        m.screen = Screen.RoomPage(r.coordinator.uuid)
        m.states = m.states + (r.coordinator.uuid to m.stateOf(r).copy(playing = true, title = slice.getOrNull(start - from)?.title ?: title, subtitle = "Starting from Plex…"))
        redraw(force = true)
        run("Playing from Plex") { Sonos.playTracks(r, payload, start - from) }
    }

    // ---- Presets ----

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        if (importPreset(intent)) redraw(force = true)
    }

    /**
     * Adds a preset handed over with adb, e.g. to set one up from a computer:
     * `adb shell am start -n dev.spindle.rooms/.MainActivity --es presetB64 <base64 of the preset JSON>`.
     * A preset with the same name is replaced.
     */
    private fun importPreset(intent: android.content.Intent?): Boolean {
        val b64 = intent?.getStringExtra("presetB64") ?: return false
        intent.removeExtra("presetB64")
        val p = runCatching { Preset.fromJson(org.json.JSONObject(String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT)))) }.getOrNull() ?: return false
        m.presets = m.presets.filter { it.name != p.name } + p
        savePresets()
        return true
    }

    private fun savePresets() { prefs.edit().putString("presets", Preset.listToJson(m.presets)).apply() }

    override fun runPreset(p: Preset) {
        m.note = "Starting ${p.name}…"; redraw(force = true)
        if (p.favorite.kind != "plex") { run(p.name) { Sonos.runPreset(p, m.rooms) }; return }
        run(p.name) {
            if (!plex.isReady) throw Sonos.SonosError("sign in to Plex first (room page > Plex library)")
            val key = p.favorite.uri.substringAfter(":")
            val items = (if (p.favorite.uri.startsWith("plex-artist:")) plex.artistTracks(key) else plex.children(key)).filter { it.partKey != null }.take(300)
            val payload = items.mapNotNull { t -> plex.streamUrl(t)?.let { u -> u to plex.didl(t, u) } }
            if (payload.isEmpty()) throw Sonos.SonosError("nothing to play from Plex")
            val room = Sonos.runPreset(p, m.rooms, play = false)
            Sonos.playTracks(room, payload, 0)
        }
    }

    override fun editPreset(index: Int) {
        val p = m.presets.getOrNull(index)
        m.draftFavorite = p?.favorite
        m.draftName = p?.name ?: ""
        // Drop speakers that no longer exist, so the editor and the saved preset match what's on the network.
        val known = m.players.map { it.uuid }.toSet()
        m.draftVolumes = LinkedHashMap((p?.volumes ?: emptyMap()).filterKeys { known.isEmpty() || it in known })
        open(Screen.PresetEdit(if (p == null) -1 else index))
    }

    override fun pickPresetFavorite(f: Favorite) {
        if (f.kind == "plexbrowse") {
            val idx = (m.screen as? Screen.PresetFavorite)?.index ?: -1
            val player = m.draftVolumes.keys.firstOrNull { id -> m.players.any { it.uuid == id } } ?: m.players.firstOrNull()?.uuid ?: return
            open(Screen.Library(player))
            m.pickingPreset = idx
            redraw(force = true)
            return
        }
        // Keep a name the user typed; otherwise follow the favorite's title.
        if (m.draftName.isEmpty() || m.draftName == m.draftFavorite?.title) m.draftName = f.title
        m.draftFavorite = f
        // TV sound comes from the soundbar, so make sure it's in the preset and leads it.
        if (f.kind == "tv") {
            val tv = f.uri.removePrefix("x-sonos-htastream:").substringBefore(":")
            val vol = m.draftVolumes[tv] ?: m.rooms.firstOrNull { r -> r.members.any { it.uuid == tv } }?.let { (m.stateOf(it).volume / 5 * 5).coerceIn(5, 100) } ?: 20
            val rest = m.draftVolumes.filterKeys { it != tv }
            m.draftVolumes = LinkedHashMap<String, Int>().apply { put(tv, vol); putAll(rest) }
        }
        val idx = m.pickingPreset ?: (m.screen as? Screen.PresetFavorite)?.index ?: -1
        m.browse.clear()
        open(Screen.PresetEdit(idx))
    }

    override fun toggleDraftSpeaker(p: Player) {
        if (m.draftVolumes.remove(p.uuid) == null) {
            val now = m.rooms.firstOrNull { r -> r.members.any { it.uuid == p.uuid } }?.let { m.stateOf(it).volume } ?: 20
            m.draftVolumes[p.uuid] = (now / 5 * 5).coerceIn(5, 100)
        }
        redraw(force = true)
    }

    override fun draftVolume(p: Player, delta: Int) {
        m.draftVolumes[p.uuid] = ((m.draftVolumes[p.uuid] ?: 20) + delta).coerceIn(0, 100)
        redraw(force = true)
    }

    override fun savePreset() {
        val f = m.draftFavorite ?: return
        if (m.draftVolumes.isEmpty()) return
        val i = (m.screen as? Screen.PresetEdit)?.index ?: -1
        val p = Preset(m.draftName.trim().ifEmpty { f.title }, f, LinkedHashMap(m.draftVolumes))
        m.presets = if (i in m.presets.indices) m.presets.toMutableList().also { it[i] = p } else m.presets + p
        savePresets()
        open(Screen.Home)
    }

    override fun renamePreset() {
        val field = android.widget.EditText(this).apply {
            setText(m.draftName.ifEmpty { m.draftFavorite?.title ?: "" })
            setSelectAllOnFocus(true)
            isSingleLine = true
            textSize = 20f
        }
        val box = android.widget.FrameLayout(this).apply {
            val p = (20 * resources.displayMetrics.density).toInt()
            setPadding(p, p / 2, p, 0)
            addView(field)
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Preset name")
            .setView(box)
            .setPositiveButton("OK") { _, _ -> m.draftName = field.text.toString().trim(); redraw(force = true) }
            .setNegativeButton("Cancel", null)
            .show()
            .also {
                field.requestFocus()
                it.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
            }
    }

    override fun deletePreset() {
        val i = (m.screen as? Screen.PresetEdit)?.index ?: return
        if (i in m.presets.indices) { m.presets = m.presets.filterIndexed { j, _ -> j != i }; savePresets() }
        open(Screen.Home)
    }

    override fun page(delta: Int) {
        m.page += delta
        if (m.screen is Screen.Library) m.browse.lastOrNull()?.let { it.page = m.page }
        redraw(force = true)
    }

    // The Palma's volume buttons change the room you're looking at.
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val s = m.screen
        val player = when (s) { is Screen.RoomPage -> s.player; is Screen.Favorites -> s.player; is Screen.Group -> s.player; else -> null }
        val r = player?.let { m.roomOf(it) }
        if (r != null && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            volume(r, if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) 2 else -2); return true
        }
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("Back goes up one screen before leaving the app")
    override fun onBackPressed() {
        if (m.screen != Screen.Home) back() else @Suppress("DEPRECATION") super.onBackPressed()
    }
}
