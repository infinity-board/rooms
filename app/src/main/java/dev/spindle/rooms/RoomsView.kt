package dev.spindle.rooms

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.view.MotionEvent
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed class Screen {
    object Home : Screen()
    /** A room, remembered by one of its speakers so it survives regrouping. */
    data class RoomPage(val player: String) : Screen()
    data class Favorites(val player: String) : Screen()
    data class Group(val player: String) : Screen()
    object Settings : Screen()
    /** Pick the speakers that should take over what the phone is playing. */
    object MovePhone : Screen()
    /** Editing a preset: [index] into the saved list, or -1 for a new one. */
    data class PresetEdit(val index: Int) : Screen()
    data class PresetFavorite(val index: Int) : Screen()
    /** Browsing Plex for a room; the levels themselves live in [Model.browse]. */
    data class Library(val player: String) : Screen()
}

const val NO_TURNTABLE = "none"

class Model {
    var rooms: List<Room> = emptyList()
    var states: Map<String, RoomState> = emptyMap() // by coordinator uuid
    var favorites: List<Favorite>? = null
    var screen: Screen = Screen.Home
    var page = 0
    /** How far each list is scrolled, by list. */
    val scrolls = HashMap<Any, Float>()
    /** Shown instead of the list, e.g. "Looking for speakers…". */
    var status: String? = null
    /** A short note in the footer, e.g. an error from the last command. */
    var note: String? = null
    /** Set once speakers were ticked or unticked on the Group screen, to show Done. */
    var edited = false
    /** Group screen: the speakers ticked so far (applied only when Done is tapped). */
    val groupDraft = mutableSetOf<String>()
    var turntable: String? = null // uuid of the speaker the record player is plugged into
    var presets: List<Preset> = emptyList()
    /** The preset being made or changed; volumes keep the order speakers were ticked in. */
    /** Plex browsing levels, deepest last. A null entry list means still loading. */
    class Entry(val title: String, val subtitle: String = "", val arrow: Boolean = false, val play: Boolean = false, val onTap: () -> Unit)
    class Level(val title: String, var entries: List<Entry>? = null, var message: String? = null, var big: String? = null, var page: Int = 0, val grid: Boolean = false, val root: Boolean = false)
    /** Find-as-you-type on the library's first page. Null results = still searching. */
    var searchText: String = ""
    var searchResults: List<Entry>? = emptyList()
    val browse = ArrayList<Level>()
    var draftFavorite: Favorite? = null
    var draftName: String = ""
    var draftVolumes: LinkedHashMap<String, Int> = LinkedHashMap()

    val players get() = rooms.flatMap { it.members }.sortedBy { it.name.lowercase() }
    fun roomOf(player: String) = rooms.firstOrNull { r -> r.members.any { it.uuid == player } }
    fun stateOf(r: Room) = states[r.coordinator.uuid] ?: RoomState()
    /** Show Plex libraries with "audiobook" in their name. Off by default. */
    var showAudiobooks = false
    /** TV inputs and record player shown above the favorites when choosing what a preset plays. */
    var sources: List<Favorite> = emptyList()
    /** Set while the Plex library is open to pick something for a preset (the preset's index, -1 = new). */
    var pickingPreset: Int? = null
    /** Apple Music playing (or paused) on this phone, and whether Rooms may look at it. */
    var phone: PhoneTrack? = null
    var phoneAccess = false
    /** Speakers ticked on the Move screen, in the order they were ticked (the first leads). */
    val moveTo = LinkedHashSet<String>()
    /** Set after the phone's song was moved to Sonos: the card then follows that room until the phone plays again. */
    data class Handoff(val app: String, val lead: String, val title: String, val art: android.graphics.Bitmap?)
    var handoff: Handoff? = null
    /** New songs from the phone follow to the linked speakers. */
    var linked = false

    /** What the player card shows: the phone's song, or (after a move) what that room is playing. */
    /** The strip on home: only while the phone plays something Rooms can hand to Sonos. */
    fun cardTrack(): Pair<PhoneTrack, Room?>? = phone?.takeIf { it.playing && it.movable }?.let { it to null }
    fun turntablePlayer() = if (turntable == NO_TURNTABLE) null else players.firstOrNull { it.uuid == turntable }
        ?: players.firstOrNull { p -> listOf("platten", "turntable", "record", "vinyl").any { p.name.contains(it, true) } }
}

interface Actions {
    fun open(s: Screen)
    fun back()
    fun playPause(r: Room)
    fun skip(r: Room, forward: Boolean)
    fun volume(r: Room, delta: Int)
    fun speakerVolume(r: Room, p: Player, delta: Int)
    fun playFavorite(r: Room, f: Favorite)
    fun turntable(r: Room)
    fun toggleMember(r: Room, p: Player)
    /** Group screen: tick or untick a speaker (nothing changes on Sonos until Done). */
    fun tickGroup(p: Player)
    fun applyGroup(r: Room)
    fun pauseAll()
    fun chooseTurntable(p: Player?)
    fun toggleAudiobooks()
    fun tvLevel(r: Room, type: String, delta: Int)
    fun movePhone()
    fun playPausePhone()
    /** Stop on Sonos and carry on in the phone app, at Sonos's place if it's the same song. */
    fun backToPhone(r: Room)
    fun openApp(pkg: String)
    fun unlink()
    fun toggleMoveSpeaker(p: Player)
    fun phoneAccessSettings()
    fun search()
    fun page(delta: Int)
    fun runPreset(p: Preset)
    fun editPreset(index: Int)
    fun pickPresetFavorite(f: Favorite)
    fun toggleDraftSpeaker(p: Player)
    fun draftVolume(p: Player, delta: Int)
    fun renamePreset()
    fun savePreset()
    fun deletePreset()
}

/**
 * The whole app is this one view, drawn in plain black and white for e-ink:
 * no animation, no scrolling (lists turn pages), big tap targets.
 */
class RoomsView(context: Context, val m: Model, val act: Actions) : View(context) {
    companion object {
        val BODY = Color.WHITE
        val INK = Color.rgb(0x1E, 0x1E, 0x1E)
        val SOFT = Color.rgb(0x8A, 0x8A, 0x8A)
        var clock: () -> Date = { Date() }
    }

    private val d = resources.displayMetrics.density
    private val pad = 20 * d
    private val headerH = 64 * d
    private val footerH = 64 * d

    private fun font(file: String, weight: Int) = try {
        Typeface.Builder(context.assets, "fonts/$file").setFontVariationSettings("'wght' $weight").build()
    } catch (e: Exception) { Typeface.DEFAULT_BOLD }

    // Manrope (SIL Open Font License, assets/fonts/OFL.txt): one clean family in a few weights.
    private val heavy = font("Manrope.ttf", 750)
    private val semi = font("Manrope.ttf", 650)
    private val sans = font("Manrope.ttf", 500)
    private val sansBold = font("Manrope.ttf", 700)
    private val light = font("Manrope.ttf", 300)

    private fun tp(size: Float, face: Typeface, color: Int = INK, align: Paint.Align = Paint.Align.LEFT) =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = size * d; typeface = face; this.color = color; textAlign = align }

    private val titleP = tp(27f, heavy).apply { letterSpacing = -0.02f }
    private val clockP = tp(18f, sans, SOFT, align = Paint.Align.RIGHT)
    private val nameP = tp(22f, semi).apply { letterSpacing = -0.01f }
    private val wordP = tp(15f, sansBold, align = Paint.Align.RIGHT)
    private val lineP = tp(17f, sans)
    private val softP = tp(15f, sans, SOFT)
    private val bigP = tp(30f, heavy, align = Paint.Align.CENTER).apply { letterSpacing = -0.02f }
    private val subP = tp(18f, sans, align = Paint.Align.CENTER)
    private val btnP = tp(19f, sansBold, align = Paint.Align.CENTER)
    private val rowP = tp(20f, semi)
    private val volP = tp(40f, light, align = Paint.Align.CENTER)
    private val signP = tp(36f, sans, align = Paint.Align.CENTER)
    private val chipP = tp(17f, semi, align = Paint.Align.CENTER)
    private val softCenterP = tp(17f, sans, SOFT, align = Paint.Align.CENTER)
    private val capsP = tp(12f, sansBold, SOFT).apply { letterSpacing = 0.12f }
    private val softRowP = tp(20f, semi, SOFT)
    private val smallSignP = tp(26f, sans, align = Paint.Align.CENTER)
    private val volSmallP = tp(20f, semi, align = Paint.Align.CENTER)
    private val sectionP = tp(22f, heavy).apply { letterSpacing = -0.01f }
    private val phoneTitleP = tp(17f, sansBold, INK)
    private val pillP = tp(15f, sansBold, INK)
    private val pillSoftP = tp(15f, sansBold, Color.rgb(0x8A, 0x8A, 0x8A))
    private val timeP = tp(11f, sans, Color.rgb(0x4A, 0x4A, 0x4A))
    private val softFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0xA8, 0xA8, 0xA8) }
    private val cogP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0x1E, 0x1E, 0x1E); strokeWidth = 3.2f * d; strokeCap = Paint.Cap.ROUND }
    private val roomChipP = tp(16f, sansBold, INK).apply { textAlign = Paint.Align.CENTER }
    private val cardTitleP = tp(18f, sansBold, INK).apply { letterSpacing = -0.01f }
    private val cardSubP = tp(14f, sans, Color.rgb(0x4A, 0x4A, 0x4A))
    private val glyphFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0x4A, 0x4A, 0x4A) }
    private val glyphStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0x4A, 0x4A, 0x4A); style = Paint.Style.STROKE; strokeWidth = 1.8f * d; strokeCap = Paint.Cap.ROUND }
    private val letterP = tp(24f, semi, align = Paint.Align.CENTER)
    private val tileP = tp(20f, sansBold).apply { letterSpacing = -0.01f }
    private val codeP = tp(56f, heavy, align = Paint.Align.CENTER).apply { letterSpacing = 0.15f }
    private val centerP = tp(19f, sans, align = Paint.Align.CENTER)

    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = INK }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = INK; style = Paint.Style.STROKE; strokeWidth = 2 * d }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0xD6, 0xD6, 0xD4) }
    private val rule = Paint().apply { color = INK; strokeWidth = 1.5f * d }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val lightFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0xF2, 0xF2, 0xF0) }
    private val lightStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0xF2, 0xF2, 0xF0); style = Paint.Style.STROKE; strokeWidth = 1.8f * d; strokeCap = Paint.Cap.ROUND }
    private val plusFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0xDE, 0xDE, 0xDC) }
    private val plusLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = INK; strokeWidth = 2.2f * d; strokeCap = Paint.Cap.ROUND }
    private val hairBox = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0xB0, 0xB0, 0xB0); style = Paint.Style.STROKE; strokeWidth = 1.5f * d; pathEffect = android.graphics.DashPathEffect(floatArrayOf(6 * d, 5 * d), 0f) }
    private val shadowP = Paint()
    private val hair = Paint().apply { color = Color.rgb(0xC8, 0xC8, 0xC8); strokeWidth = 1.5f * d }

    private val taps = ArrayList<Pair<RectF, () -> Unit>>()
    private var downAt: Pair<Float, Float>? = null
    private var pressed: RectF? = null
    /** Height of the home screen's content last time it was drawn, for scrolling. */
    private var homeContentH = 0f
    private val pressVeil = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(0x99, 0xFF, 0xFF, 0xFF) }

    /** Rows per page on list screens, worked out when drawn. */
    var perPage = 8
        private set

    // Redraw once a minute for the clock (one quiet e-ink refresh).
    private val minute = object : Runnable {
        override fun run() { invalidate(); postDelayed(this, 60_000 - System.currentTimeMillis() % 60_000 + 50) }
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); post(minute) }
    override fun onDetachedFromWindow() { removeCallbacks(minute); super.onDetachedFromWindow() }

    override fun onDraw(c: Canvas) {
        taps.clear(); scrollArea = null; scrollKey = null; tapClip = null
        c.drawColor(BODY)
        val s = m.screen
        val room = when (s) {
            is Screen.RoomPage -> m.roomOf(s.player)
            is Screen.Favorites -> m.roomOf(s.player)
            is Screen.Group -> m.roomOf(s.player)
            is Screen.Library -> m.roomOf(s.player)
            else -> null
        }
        if ((s is Screen.RoomPage || s is Screen.Favorites || s is Screen.Group || s is Screen.Library) && room == null) { m.screen = Screen.Home; return onDraw(c) }
        when (s) {
            Screen.Home -> home(c)
            is Screen.RoomPage -> roomPage(c, room!!)
            is Screen.Favorites -> favorites(c, room!!)
            is Screen.Group -> group(c, room!!)
            Screen.Settings -> settings(c)
            Screen.MovePhone -> movePhoneScreen(c)
            is Screen.PresetEdit -> presetEdit(c, s.index)
            is Screen.PresetFavorite -> presetFavorite(c)
            is Screen.Library -> library(c, room!!)
        }
        // While a finger is down, whatever was tapped fades: a half-white veil over its whole area.
        pressed?.let { c.drawRoundRect(it, 16 * d, 16 * d, pressVeil) }
    }

    // ---- Pieces ----

    private fun header(c: Canvas, title: String, back: Boolean) {
        val y = headerH * 0.66f
        var x = pad
        if (back) {
            val p = Path().apply { moveTo(pad + 10 * d, y - 18 * d); lineTo(pad, y - 9 * d); lineTo(pad + 10 * d, y) }
            c.drawPath(p, line)
            x += 22 * d
            tap(RectF(0f, 0f, width * 0.6f, headerH)) { act.back() }
        }
        c.drawText(fit(title, titleP, width - x - 90 * d), x, y, titleP)
        c.drawText(SimpleDateFormat("HH:mm", Locale.getDefault()).format(clock()), width - pad, y, clockP)
        c.drawLine(pad, headerH, width - pad, headerH, rule)
    }

    private fun footerButtons(c: Canvas, vararg buttons: Pair<String, () -> Unit>) {
        val top = height - footerH
        c.drawLine(pad, top, width - pad, top, hair)
        m.note?.let { c.drawText(fit(it, softP, width - 2 * pad), pad, top - 10 * d, softP) }
        val w = (width - 2 * pad - (buttons.size - 1) * 12 * d) / buttons.size
        buttons.forEachIndexed { i, (label, f) ->
            val l = pad + i * (w + 12 * d)
            button(c, RectF(l, top + 10 * d, l + w, height - 10 * d), label, f = f)
        }
    }

    private fun button(c: Canvas, r: RectF, label: String, filled: Boolean = false, p: TextPaint = btnP, f: () -> Unit) {
        when {
            filled -> c.drawRoundRect(r, 10 * d, 10 * d, ink)
            p === signP || p === smallSignP -> { // volume − / + : round soft grey keys
                val rad = minOf(r.width(), r.height()) / 2
                c.drawCircle(r.centerX(), r.centerY(), rad, plusFill)
            }
            else -> c.drawRoundRect(r, 10 * d, 10 * d, line)
        }
        p.color = if (filled) BODY else INK
        c.drawText(fit(label, p, r.width() - 12 * d), r.centerX(), r.centerY() + p.textSize * 0.35f, p)
        p.color = INK
        tap(r, f)
    }

    /** A slim track: light grey with the level in black. */
    private fun bar(c: Canvas, box: RectF, value: Int) {
        val h = 6 * d
        val r = RectF(box.left, box.centerY() - h / 2, box.right, box.centerY() + h / 2)
        c.drawRoundRect(r, h / 2, h / 2, track)
        val w = r.width() * value.coerceIn(0, 100) / 100f
        if (w > 0) c.drawRoundRect(RectF(r.left, r.top, r.left + w.coerceAtLeast(h), r.bottom), h / 2, h / 2, ink)
    }

    private fun centered(c: Canvas, text: String) {
        var y = height / 2f - 20 * d
        for (l in text.split("\n")) { c.drawText(l, width / 2f, y, centerP); y += 30 * d }
    }

    /** The list being scrolled by the current drag, with its on-screen area. */
    private var scrollKey: Any? = null
    private var scrollArea: RectF? = null
    private var scrollMax = 0f

    /** Draws a list between [top] and [bottom] that scrolls with a finger drag. [key] remembers its position. */
    private fun <T> list(c: Canvas, items: List<T>, top: Float, bottom: Float, draw: (Canvas, T, RectF) -> Unit, key: Any = m.screen, onTap: (T) -> Unit) {
        val rowH = 64 * d
        val area = RectF(0f, top, width.toFloat(), bottom)
        val max = (items.size * rowH - (bottom - top) + 8 * d).coerceAtLeast(0f)
        val off = (m.scrolls[key] ?: 0f).coerceIn(0f, max)
        m.scrolls[key] = off
        scrollKey = key; scrollArea = area; scrollMax = max
        val first = (off / rowH).toInt()
        val last = ((off + bottom - top) / rowH).toInt().coerceAtMost(items.size - 1)
        c.save()
        c.clipRect(area)
        for (i in first..last) {
            val item = items[i]
            val y = top + i * rowH - off
            val r = RectF(pad, y, width - pad, y + rowH)
            draw(c, item, r)
            c.drawLine(pad, r.bottom, width - pad, r.bottom, hair)
            val visible = RectF(r.left, maxOf(r.top, top), r.right, minOf(r.bottom, bottom))
            if (visible.height() > 8 * d) tap(visible) { onTap(item) }
        }
        c.restore()
        // A slim position marker on the right edge when the list is longer than the screen.
        if (max > 0f) {
            val trackH = bottom - top
            val thumbH = (trackH * trackH / (items.size * rowH)).coerceAtLeast(24 * d)
            val ty = top + (trackH - thumbH) * (off / max)
            c.drawRoundRect(RectF(width - 7 * d, ty, width - 3 * d, ty + thumbH), 2 * d, 2 * d, ink)
        }
    }

    // ---- Screens ----

    private fun home(c: Canvas) {
        header(c, "Rooms", back = false)
        val st = m.status
        if (st != null || m.rooms.isEmpty()) {
            centered(c, st ?: "No speakers found.")
            footerButtons(c, "Search again" to { act.search() }, "Settings" to { act.open(Screen.Settings) })
            return
        }
        // Everything between the header and the footer scrolls when it doesn't fit.
        val panelTop = m.cardTrack()?.let { height - footerH - phonePanelH } ?: (height - footerH)
        val area = RectF(0f, headerH, width.toFloat(), panelTop)
        val max = (homeContentH - area.height()).coerceAtLeast(0f)
        val off = (m.scrolls["home"] ?: 0f).coerceIn(0f, max)
        m.scrolls["home"] = off
        c.save(); c.clipRect(area); tapClip = area
        val start = headerH + 4 * d - off
        var top = start
        top = presetChips(c, top)
        val fitH = (panelTop - 24 * d - top) / m.rooms.size
        val cardH = fitH.coerceIn(104 * d, 116 * d)
        m.rooms.forEachIndexed { i, r ->
            val box = RectF(pad, top + i * cardH, width - pad, top + (i + 1) * cardH)
            card(c, r, m.stateOf(r), box)
            if (i < m.rooms.size - 1) c.drawLine(pad, box.bottom, width - pad, box.bottom, hair)
            tap(box) { act.open(Screen.RoomPage(r.coordinator.uuid)) }
        }
        c.restore(); tapClip = null
        val total = top + m.rooms.size * cardH + 16 * d - start + 4 * d
        if (kotlin.math.abs(total - homeContentH) > 1f) { homeContentH = total; postInvalidate() }
        scrollKey = "home"; scrollArea = area; scrollMax = max
        if (max > 0f) {
            val thumbH = (area.height() * area.height() / total).coerceAtLeast(24 * d)
            val ty = area.top + (area.height() - thumbH) * (off / max)
            c.drawRoundRect(RectF(width - 7 * d, ty, width - 3 * d, ty + thumbH), 2 * d, 2 * d, ink)
        }
        homeFooter(c)
    }

    private val phonePanelH get() = 68 * d

    /** Home footer: the phone's player card (when something plays on the phone), then two small grey buttons. */
    private fun homeFooter(c: Canvas) {
        val top = height - footerH
        val ct = m.cardTrack()
        m.note?.let { c.drawText(fit(it, softP, width - 2 * pad), pad, top - (if (ct != null) phonePanelH else 0f) - 10 * d, softP) }
        ct?.let { (t, r) -> phoneCard(c, t, r, top - phonePanelH) }
        val anyPlaying = m.rooms.any { m.stateOf(it).playing }
        // Two compact grey pills with a small icon and a word, centred.
        val h = 44 * d
        val cy = top + footerH / 2
        val l1 = if (anyPlaying) "Pause all" else "All quiet"
        val l2 = "Settings"
        val w1 = pillP.measureText(l1) + 58 * d
        val w2 = pillP.measureText(l2) + 58 * d
        var x = (width - w1 - w2 - 12 * d) / 2
        val p1 = RectF(x, cy - h / 2, x + w1, cy + h / 2)
        c.drawRoundRect(p1, h / 2, h / 2, plusFill)
        val ix = p1.left + 24 * d
        val barP = if (anyPlaying) ink else softFill
        c.drawRoundRect(RectF(ix - 6 * d, cy - 7 * d, ix - 2 * d, cy + 7 * d), 1.5f * d, 1.5f * d, barP)
        c.drawRoundRect(RectF(ix + 2 * d, cy - 7 * d, ix + 6 * d, cy + 7 * d), 1.5f * d, 1.5f * d, barP)
        c.drawText(l1, p1.left + 40 * d, cy + 6 * d, if (anyPlaying) pillP else pillSoftP)
        tap(p1) { if (anyPlaying) act.pauseAll() }
        x = p1.right + 12 * d
        val p2 = RectF(x, cy - h / 2, x + w2, cy + h / 2)
        c.drawRoundRect(p2, h / 2, h / 2, plusFill)
        val gx = p2.left + 24 * d
        for (i in 0 until 8) {
            val a = Math.toRadians(i * 45.0)
            c.drawLine(gx + (4.5f * d * Math.cos(a)).toFloat(), cy + (4.5f * d * Math.sin(a)).toFloat(),
                gx + (8.5f * d * Math.cos(a)).toFloat(), cy + (8.5f * d * Math.sin(a)).toFloat(), cogP)
        }
        c.drawCircle(gx, cy, 5.5f * d, ink); c.drawCircle(gx, cy, 2.5f * d, plusFill)
        c.drawText(l2, p2.left + 40 * d, cy + 6 * d, pillP)
        tap(p2) { act.open(Screen.Settings) }
    }

    private fun clock(ms: Long): String { val s = ms / 1000; return "%d:%02d".format(s / 60, s % 60) }

    /** The phone's player, fixed above the footer; the list scrolls underneath it (with a soft shadow on top). */
    private fun phoneCard(c: Canvas, t: PhoneTrack, @Suppress("UNUSED_PARAMETER") onRoom: Room?, top: Float) {
        // White backing so the scrolled list doesn't show through, and a soft shadow above it.
        c.drawRect(0f, top, width.toFloat(), height - footerH, Paint().apply { color = BODY })
        val sh = 10 * d
        shadowP.shader = android.graphics.LinearGradient(0f, top, 0f, top - sh, Color.argb(0x22, 0, 0, 0), Color.argb(0, 0, 0, 0), android.graphics.Shader.TileMode.CLAMP)
        c.drawRect(0f, top - sh, width.toFloat(), top, shadowP)
        // One slim grey strip: what the phone plays, and a black "Play on Sonos" pill.
        val strip = RectF(pad, top + 8 * d, width - pad, top + phonePanelH - 4 * d)
        c.drawRoundRect(strip, strip.height() / 2, strip.height() / 2, plusFill)
        val label = "Play on Sonos"
        val ph = strip.height() - 12 * d
        val pw = pillP.measureText(label) + 32 * d
        val pill = RectF(strip.right - 6 * d - pw, strip.centerY() - ph / 2, strip.right - 6 * d, strip.centerY() + ph / 2)
        c.drawRoundRect(pill, ph / 2, ph / 2, ink)
        val lp = Paint(pillP).apply { color = Color.WHITE; textAlign = Paint.Align.CENTER }
        c.drawText(label, pill.centerX(), pill.centerY() + 6 * d, lp)
        val tx = strip.left + 20 * d
        val tw = pill.left - 12 * d - tx
        c.drawText(fit((if (t.app == PhoneMusic.SPINDLE) "Plex" else t.source).uppercase(), capsP, tw), tx, strip.centerY() - 5 * d, capsP)
        val tp = android.text.TextPaint(softP).apply { color = Color.rgb(0x1E, 0x1E, 0x1E) }
        c.drawText(fit(listOf(t.title, t.artist).filter { it.isNotEmpty() }.joinToString(" — "), tp, tw), tx, strip.centerY() + 15 * d, tp)
        tap(strip) { act.open(Screen.MovePhone) }
    }

    private fun movePhoneScreen(c: Canvas) {
        header(c, "Play on Sonos", back = true)
        val t = m.phone
        var y = headerH + 8 * d
        if (t == null) { centered(c, "Nothing is playing\non this phone."); return }
        run {
            c.drawText(fit(t.title, rowP, width - 2 * pad), pad, y + 26 * d, rowP)
            c.drawText(fit(listOf(t.artist, t.album).filter { it.isNotEmpty() }.joinToString(" · "), softP, width - 2 * pad), pad, y + 50 * d, softP)
        }
        y += 70 * d
        c.drawLine(pad, y, width - pad, y, hair)
        c.drawText("PLAY ON", pad, y + 30 * d, capsP)
        y += 40 * d
        val rowH = 64 * d
        for (p in m.players) {
            val box = RectF(pad, y, width - pad, y + rowH)
            val on = p.uuid in m.moveTo
            val b = RectF(box.left, box.centerY() - 14 * d, box.left + 28 * d, box.centerY() + 14 * d)
            c.drawRoundRect(b, 5 * d, 5 * d, line)
            if (on) c.drawRoundRect(RectF(b.left + 6 * d, b.top + 6 * d, b.right - 6 * d, b.bottom - 6 * d), 3 * d, 3 * d, ink)
            c.drawText(fit(p.name, rowP, box.width() - 44 * d), box.left + 44 * d, box.centerY() + 8 * d, rowP)
            tap(box) { act.toggleMoveSpeaker(p) }
            c.drawLine(pad, box.bottom, width - pad, box.bottom, hair)
            y += rowH
        }
        val n = m.moveTo.size
        val top = height - footerH
        m.note?.let { c.drawText(fit(it, softP, width - 2 * pad), pad, top - 10 * d, softP) }
        if (n > 0) button(c, RectF(pad, top + 6 * d, width - pad, height - 10 * d), if (n == 1) "Play here" else "Play on $n speakers", filled = true) { act.movePhone() }
        else c.drawText("Tick one or more speakers", width / 2f, top + footerH / 2 + 6 * d, softP.apply { textAlign = Paint.Align.CENTER }).also { softP.textAlign = Paint.Align.LEFT }
    }

    /** Preset cards, two per row: tap a card to set it up, tap its play button to start it. */
    private fun presetChips(c: Canvas, start: Float): Float {
        var y = start + 12 * d
        // Section title with a round "+" on the right, like a shelf header.
        val plus = 44 * d
        c.drawText("Presets", pad, y + 30 * d, sectionP)
        val pr = RectF(width - pad - plus, y, width - pad, y + plus)
        c.drawOval(pr, plusFill)
        c.drawLine(pr.centerX() - 9 * d, pr.centerY(), pr.centerX() + 9 * d, pr.centerY(), plusLine)
        c.drawLine(pr.centerX(), pr.centerY() - 9 * d, pr.centerX(), pr.centerY() + 9 * d, plusLine)
        tap(RectF(pr.left - 12 * d, pr.top - 8 * d, pr.right, pr.bottom + 8 * d)) { act.editPreset(-1) }
        y += plus + 14 * d
        if (m.presets.isEmpty()) {
            val r = RectF(pad, y, width - pad, y + 64 * d)
            c.drawRoundRect(r, 14 * d, 14 * d, hairBox)
            c.drawText("Tap + to make your first preset", r.centerX(), r.centerY() + 6 * d, softCenterP)
            tap(r) { act.editPreset(-1) }
            return r.bottom + 16 * d
        }
        val gap = 12 * d
        val w = (width - 2 * pad - gap) / 2
        val h = 78 * d
        val shown = m.presets.take(6)
        shown.forEachIndexed { i, p ->
            val col = i % 2; val row = i / 2
            val r = RectF(pad + col * (w + gap), y + row * (h + gap), pad + col * (w + gap) + w, y + row * (h + gap) + h)
            presetCard(c, r, p, i)
        }
        y += ((shown.size + 1) / 2) * (h + gap) + 6 * d
        return y
    }

    private val cardShades = intArrayOf(Color.rgb(0x2A, 0x2A, 0x2A), Color.rgb(0x55, 0x55, 0x55), Color.rgb(0x3E, 0x3E, 0x3E), Color.rgb(0x6A, 0x6A, 0x6A))

    private fun presetCard(c: Canvas, r: RectF, p: Preset, i: Int) {
        c.drawRoundRect(r, 16 * d, 16 * d, plusFill)
        // Play button on the right: a black circle with a white triangle.
        val cx = r.right - 26 * d; val cy = r.centerY()
        c.drawCircle(cx, cy, 16 * d, ink)
        val tri = Path().apply { moveTo(cx - 4 * d, cy - 7 * d); lineTo(cx + 8 * d, cy); lineTo(cx - 4 * d, cy + 7 * d); close() }
        c.drawPath(tri, lightFill)
        val textW = r.width() - 14 * d - 48 * d
        c.drawText(fit(p.name, cardTitleP, textW), r.left + 14 * d, r.top + 34 * d, cardTitleP)
        // Leading speaker (+ how many more) and its start volume.
        // Speakers that are gone (unplugged, or bonded into another room) are left out.
        val here = p.speakers.filter { id -> m.players.any { it.uuid == id } }
        val lead = m.players.firstOrNull { it.uuid == here.firstOrNull() }
        val more = here.size - 1
        val vol = p.volumes[here.firstOrNull()] ?: 0
        val volLabel = "$vol"
        val volW = cardSubP.measureText(volLabel) + 22 * d
        val where = (lead?.name ?: "Speaker missing") + if (more > 0) " +$more" else ""
        val whereFit = fit(where, cardSubP, textW - volW - 8 * d)
        val sy = r.top + 60 * d
        c.drawText(whereFit, r.left + 14 * d, sy, cardSubP)
        var vx = r.left + 14 * d + cardSubP.measureText(whereFit) + 10 * d
        speakerGlyph(c, vx, sy - 6 * d)
        vx += 18 * d
        c.drawText(volLabel, vx, sy, cardSubP)
        tap(r) { act.editPreset(i) }
        tap(RectF(r.right - 52 * d, r.top, r.right, r.bottom)) { act.runPreset(p) }
    }

    /** Simple drawn transport symbols, centred in [r]. */
    private fun transportIcon(c: Canvas, r: RectF, kind: String, paint: Paint) {
        val cx = r.centerX(); val cy = r.centerY(); val h = 11 * d
        fun tri(x: Float, dir: Float) = Path().apply { moveTo(x, cy - h); lineTo(x + dir * 1.6f * h, cy); lineTo(x, cy + h); close() }
        when (kind) {
            "play" -> c.drawPath(tri(cx - 0.7f * h, 1f), paint)
            "pause" -> {
                c.drawRoundRect(RectF(cx - 9 * d, cy - h, cx - 3 * d, cy + h), 1.5f * d, 1.5f * d, paint)
                c.drawRoundRect(RectF(cx + 3 * d, cy - h, cx + 9 * d, cy + h), 1.5f * d, 1.5f * d, paint)
            }
            "prev" -> {
                c.drawRoundRect(RectF(cx - 13 * d, cy - h, cx - 9 * d, cy + h), 1 * d, 1 * d, paint)
                c.drawPath(tri(cx + 9 * d, -1f), paint)
            }
            "next" -> {
                c.drawPath(tri(cx - 9 * d, 1f), paint)
                c.drawRoundRect(RectF(cx + 9 * d, cy - h, cx + 13 * d, cy + h), 1 * d, 1 * d, paint)
            }
        }
    }

    /** A tiny speaker-with-sound-wave mark, drawn so it matches the text colour. */
    private fun speakerGlyph(c: Canvas, x: Float, cy: Float) {
        val body = Path().apply {
            moveTo(x, cy - 3 * d); lineTo(x + 3 * d, cy - 3 * d); lineTo(x + 7 * d, cy - 7 * d)
            lineTo(x + 7 * d, cy + 7 * d); lineTo(x + 3 * d, cy + 3 * d); lineTo(x, cy + 3 * d); close()
        }
        c.drawPath(body, glyphFill)
        c.drawArc(RectF(x + 5 * d, cy - 5 * d, x + 13 * d, cy + 5 * d), -55f, 110f, false, glyphStroke)
    }

    private fun presetEdit(c: Canvas, index: Int) {
        header(c, if (index < 0) "New preset" else "Edit preset", back = true)
        var y = headerH
        val fav = m.draftFavorite
        val nameBox = RectF(pad, y, width - pad, y + 76 * d)
        c.drawText("NAME", pad, y + 28 * d, capsP)
        val shownName = m.draftName.ifEmpty { fav?.title ?: "" }
        c.drawText(fit(shownName.ifEmpty { "Tap to name" }, rowP, nameBox.width() - 60 * d), pad, y + 58 * d, if (shownName.isEmpty()) softRowP else rowP)
        c.drawText("Edit", nameBox.right, y + 58 * d, softP.apply { textAlign = Paint.Align.RIGHT }); softP.textAlign = Paint.Align.LEFT
        tap(nameBox) { act.renamePreset() }
        y = nameBox.bottom
        c.drawLine(pad, y, width - pad, y, hair)
        val favBox = RectF(pad, y, width - pad, y + 76 * d)
        c.drawText("PLAYS", pad, y + 28 * d, capsP)
        c.drawText(fit(fav?.title ?: "Choose what plays", rowP, favBox.width() - 30 * d), pad, y + 58 * d, if (fav == null) softRowP else rowP)
        chevron(c, RectF(favBox.left, favBox.top + 20 * d, favBox.right, favBox.bottom))
        tap(favBox) { act.open(Screen.PresetFavorite(index)) }
        y = favBox.bottom
        c.drawLine(pad, y, width - pad, y, hair)
        c.drawText("SPEAKERS · START VOLUME", pad, y + 30 * d, capsP)
        y += 40 * d
        val rowH = 64 * d
        for (p in m.players) {
            val box = RectF(pad, y, width - pad, y + rowH)
            val on = m.draftVolumes.containsKey(p.uuid)
            val b = RectF(box.left, box.centerY() - 14 * d, box.left + 28 * d, box.centerY() + 14 * d)
            c.drawRoundRect(b, 5 * d, 5 * d, line)
            if (on) c.drawRoundRect(RectF(b.left + 6 * d, b.top + 6 * d, b.right - 6 * d, b.bottom - 6 * d), 3 * d, 3 * d, ink)
            val sq = 44 * d
            val volW = sq * 2 + 56 * d
            c.drawText(fit(p.name, rowP, box.width() - 44 * d - (if (on) volW + 8 * d else 0f)), box.left + 44 * d, box.centerY() + 8 * d, rowP)
            tap(RectF(box.left, box.top, box.right - (if (on) volW else 0f), box.bottom)) { act.toggleDraftSpeaker(p) }
            if (on) {
                val v = m.draftVolumes[p.uuid] ?: 20
                val right = box.right
                button(c, RectF(right - sq, box.centerY() - sq / 2, right, box.centerY() + sq / 2), "+", p = smallSignP) { act.draftVolume(p, 5) }
                c.drawText("$v", right - sq - 28 * d, box.centerY() + 8 * d, volSmallP)
                button(c, RectF(right - volW, box.centerY() - sq / 2, right - volW + sq, box.centerY() + sq / 2), "−", p = smallSignP) { act.draftVolume(p, -5) }
            }
            c.drawLine(pad, box.bottom, width - pad, box.bottom, hair)
            y += rowH
        }
        if (m.draftVolumes.size > 1) {
            val lead = m.players.firstOrNull { it.uuid == m.draftVolumes.keys.first() }?.name ?: ""
            c.drawText(fit("$lead leads the group", softP, width - 2 * pad), pad, y + 26 * d, softP)
        }
        val ready = fav != null && m.draftVolumes.isNotEmpty()
        if (index >= 0) footerButtons(c, "Delete" to { act.deletePreset() }, (if (ready) "Save" else "Save…") to { if (ready) act.savePreset() })
        else footerButtons(c, (if (ready) "Save" else "Pick a favorite and speakers") to { if (ready) act.savePreset() })
    }

    private fun presetFavorite(c: Canvas) {
        header(c, "Choose what plays", back = true)
        val favs = m.favorites
        if (favs == null) { centered(c, "Loading Sonos favorites…"); return }
        val all = m.sources + favs
        if (all.isEmpty()) { centered(c, "No Sonos Favorites yet.\nAdd some in the Sonos app."); return }
        list(c, all, headerH + 8 * d, height - 16 * d, { cv, f, box ->
            cv.drawText(fit(f.title, rowP, box.width() - 30 * d), box.left, box.centerY() + 8 * d, rowP)
            if (f.kind == "plexbrowse") chevron(cv, box)
        }) { act.pickPresetFavorite(it) }
    }

    private fun card(c: Canvas, r: Room, s: RoomState, box: RectF) {
        var y = box.top + 30 * d
        val word = s.word
        val wordW = if (word.isEmpty()) 0f else wordP.measureText(word) + 16 * d
        c.drawText(fit(r.name, nameP, box.width() - wordW), box.left, y, nameP)
        if (s.playing) {
            // A small filled tag so "Playing" stands out at a glance.
            val tw = wordP.measureText(word) + 14 * d
            val t = RectF(box.right - tw, y - 18 * d, box.right, y + 5 * d)
            c.drawRoundRect(t, 6 * d, 6 * d, ink)
            wordP.color = BODY; c.drawText(word, box.right - 7 * d, y - 1 * d, wordP); wordP.color = INK
        } else if (word.isNotEmpty()) c.drawText(word, box.right, y - 1 * d, wordP)
        y += 24 * d
        val what = listOf(s.title, s.subtitle).filter { it.isNotEmpty() }.joinToString(" — ").ifEmpty { "Nothing playing" }
        c.drawText(fit(what, if (s.title.isEmpty()) softP else lineP, box.width()), box.left, y, if (s.title.isEmpty()) softP else lineP)
        y += 18 * d
        if (box.bottom - y > 8 * d) {
            bar(c, RectF(box.left, y - 2 * d, box.right - 44 * d, y + 10 * d), s.volume)
            c.drawText("${s.volume}", box.right, y + 10 * d, softP.apply { textAlign = Paint.Align.RIGHT })
            softP.textAlign = Paint.Align.LEFT
        }
    }

    private fun roomPage(c: Canvas, r: Room) {
        header(c, r.name, back = true)
        val s = m.stateOf(r)
        val w = width - 2 * pad
        val grouped = r.members.size > 1
        var y = headerH + (if (grouped) 56 else 70) * d
        if (s.title.isEmpty()) {
            c.drawText("Nothing playing", width / 2f, y, subP.apply { color = SOFT }); subP.color = INK
        } else {
            val lines = wrap(s.title, bigP, w, if (grouped) 1 else 2)
            for (l in lines) { c.drawText(l, width / 2f, y, bigP); y += 38 * d }
            c.drawText(fit(s.subtitle, subP, w), width / 2f, y + 4 * d, subP)
        }
        // Transport
        y = headerH + (if (grouped) 130 else 200) * d
        val bw = (w - 24 * d) / 3
        val bh = 64 * d
        val prevR = RectF(pad, y, pad + bw, y + bh)
        val playR = RectF(pad + bw + 12 * d, y, pad + 2 * bw + 12 * d, y + bh)
        val nextR = RectF(pad + 2 * bw + 24 * d, y, width - pad, y + bh)
        button(c, prevR, "") { act.skip(r, false) }
        button(c, playR, "", filled = true) { act.playPause(r) }
        button(c, nextR, "") { act.skip(r, true) }
        transportIcon(c, prevR, "prev", ink)
        transportIcon(c, playR, if (s.playing) "pause" else "play", lightFill)
        transportIcon(c, nextR, "next", ink)
        // Volume
        y += bh + 34 * d
        val sq = 72 * d
        button(c, RectF(pad, y, pad + sq, y + sq), "−", p = signP) { act.volume(r, -3) }
        button(c, RectF(width - pad - sq, y, width - pad, y + sq), "+", p = signP) { act.volume(r, 3) }
        c.drawText("${s.volume}", width / 2f, y + 34 * d, volP)
        bar(c, RectF(pad + sq + 18 * d, y + 48 * d, width - pad - sq - 18 * d, y + 62 * d), s.volume)
        y += sq + 18 * d
        // Everything below the player scrolls; the player itself stays put.
        val area = RectF(0f, y - 4 * d, width.toFloat(), height.toFloat() - (if (m.note != null) 40 * d else 8 * d))
        val skey = "room-" + r.id
        val contentTop = y
        // Height of what scrolls: speaker rows (when grouped) plus the option rows.
        val handedHere = m.handoff?.let { h -> r.members.any { it.uuid == h.lead } } == true
        val optionCount = 3 + (if (m.turntablePlayer() != null) 1 else 0) + (if (handedHere) 1 else 0)
        val tvRows = listOfNotNull(s.surround?.let { Triple("Surrounds", "SurroundLevel", it) }, s.sub?.let { Triple("Sub", "SubGain", it) })
        val contentH = (if (grouped) 28 * d + r.members.size * 56 * d else 12 * d) + (if (tvRows.isEmpty()) 0f else 28 * d + tvRows.size * 56 * d) + optionCount * 64 * d + 8 * d
        val max = (contentH - (area.bottom - contentTop)).coerceAtLeast(0f)
        val off = (m.scrolls[skey] ?: 0f).coerceIn(0f, max)
        m.scrolls[skey] = off
        y -= off
        c.save(); c.clipRect(area); tapClip = area
        // In a group, each speaker gets its own smaller − / + under the group volume.
        if (grouped) {
            c.drawText("EACH SPEAKER", pad, y + 14 * d, capsP)
            y += 22 * d
            val small = 44 * d
            val rowH2 = 56 * d
            for (p in (listOf(r.coordinator) + (r.members - r.coordinator))) {
                val box = RectF(pad, y, width - pad, y + rowH2)
                val v = s.speakerVolumes[p.uuid]
                val right = box.right
                val volW = small * 2 + 56 * d
                // Black circle with a white x: drops this speaker out of the group.
                val xr = 13 * d; val xc = pad + xr; val yc = box.centerY()
                c.drawCircle(xc, yc, xr, ink)
                c.drawLine(xc - 4.5f * d, yc - 4.5f * d, xc + 4.5f * d, yc + 4.5f * d, lightStroke)
                c.drawLine(xc + 4.5f * d, yc - 4.5f * d, xc - 4.5f * d, yc + 4.5f * d, lightStroke)
                tap(RectF(box.left - 6 * d, box.top, box.left + 2 * xr + 14 * d, box.bottom)) { act.toggleMember(r, p) }
                c.drawText(fit(p.name, rowP, box.width() - volW - 8 * d - 2 * xr - 12 * d), pad + 2 * xr + 12 * d, box.centerY() + 8 * d, rowP)
                button(c, RectF(right - small, box.centerY() - small / 2, right, box.centerY() + small / 2), "+", p = smallSignP) { act.speakerVolume(r, p, 2) }
                c.drawText(v?.toString() ?: "–", right - small - 28 * d, box.centerY() + 8 * d, volSmallP)
                button(c, RectF(right - volW, box.centerY() - small / 2, right - volW + small, box.centerY() + small / 2), "−", p = smallSignP) { act.speakerVolume(r, p, -2) }
                y += rowH2
            }
            y += 6 * d
        } else y += 12 * d
        // Soundbar: how loud the surrounds and the sub are, relative to the front.
        if (tvRows.isNotEmpty()) {
            c.drawText("SURROUNDS & SUB", pad, y + 14 * d, capsP)
            y += 22 * d
            val small = 44 * d
            for ((label, type, v) in tvRows) {
                val box = RectF(pad, y, width - pad, y + 56 * d)
                val right = box.right
                val volW = small * 2 + 56 * d
                c.drawText(label, pad, box.centerY() + 8 * d, rowP)
                button(c, RectF(right - small, box.centerY() - small / 2, right, box.centerY() + small / 2), "+", p = smallSignP) { act.tvLevel(r, type, 1) }
                c.drawText(if (v > 0) "+$v" else if (v < 0) "−${-v}" else "0", right - small - 28 * d, box.centerY() + 8 * d, volSmallP)
                button(c, RectF(right - volW, box.centerY() - small / 2, right - volW + small, box.centerY() + small / 2), "−", p = smallSignP) { act.tvLevel(r, type, -1) }
                y += 56 * d
            }
            y += 6 * d
        }
        // Rows
        val rows = buildList {
            if (handedHere) m.handoff?.let { h -> add("Back to phone (${PhoneMusic.appName(h.app)})" to { act.backToPhone(r) }) }
            add("Sonos favorites" to { act.open(Screen.Favorites(r.coordinator.uuid)) })
            add("Plex library" to { act.open(Screen.Library(r.coordinator.uuid)) })
            m.turntablePlayer()?.let { add("Play the record player" to { act.turntable(r) }) }
            add("Group with other rooms" to { act.open(Screen.Group(r.coordinator.uuid)) })
        }
        c.drawLine(pad, y, width - pad, y, hair)
        for ((label, f) in rows) {
            val box = RectF(pad, y, width - pad, y + 64 * d)
            c.drawText(label, pad, box.centerY() + 8 * d, rowP)
            chevron(c, box)
            c.drawLine(pad, box.bottom, width - pad, box.bottom, hair)
            tap(box, f)
            y += 64 * d
        }
        c.restore(); tapClip = null
        scrollKey = skey; scrollArea = area; scrollMax = max
        // Once scrolled, a soft shadow under the fixed player shows that the list slides beneath it.
        if (off > 0f) {
            val sh = 10 * d
            shadowP.shader = android.graphics.LinearGradient(0f, area.top, 0f, area.top + sh,
                Color.argb(0x26, 0, 0, 0), Color.argb(0, 0, 0, 0), android.graphics.Shader.TileMode.CLAMP)
            c.drawRect(0f, area.top, width.toFloat(), area.top + sh, shadowP)
        }
        if (max > 0f) {
            val trackH = area.bottom - contentTop
            val thumbH = (trackH * trackH / contentH).coerceAtLeast(24 * d)
            val ty = contentTop + (trackH - thumbH) * (off / max)
            c.drawRoundRect(RectF(width - 7 * d, ty, width - 3 * d, ty + thumbH), 2 * d, 2 * d, ink)
        }
        m.note?.let { c.drawText(fit(it, softP, w), pad, height - 24 * d, softP) }
    }

    private fun library(c: Canvas, r: Room) {
        val lv = m.browse.lastOrNull() ?: Model.Level("Plex").also { m.browse += it }
        header(c, lv.title, back = true)
        val hint = if (m.pickingPreset != null) "Pick an album or artist for the preset" else "Plays in ${r.name}"
        c.drawText(fit(hint, softP, width - 2 * pad), pad, headerH + 28 * d, softP)
        lv.big?.let { code ->
            var y = headerH + 120 * d
            for (l in (lv.message ?: "").split("\n")) { c.drawText(l, width / 2f, y, centerP); y += 30 * d }
            c.drawText(code, width / 2f, y + 60 * d, codeP)
            return
        }
        val entries = lv.entries
        if (entries == null) { centered(c, lv.message ?: "Loading…"); return }
        if (lv.root) { libraryHome(c, lv, entries); return }
        if (entries.isEmpty()) { centered(c, lv.message ?: "Nothing here."); return }
        if (lv.grid) { letterGrid(c, entries, headerH + 48 * d); return }
        list(c, entries, headerH + 40 * d, height - 16 * d, key = lv, draw = { cv, e, box ->
            val tw = box.width() - (if (e.arrow || e.play) 34 * d else 0f)
            val p = if (e.play) rowP else rowP
            if (e.subtitle.isEmpty()) cv.drawText(fit(e.title, p, tw), box.left, box.centerY() + 8 * d, p)
            else {
                cv.drawText(fit(e.title, p, tw), box.left, box.top + 28 * d, p)
                cv.drawText(fit(e.subtitle, softP, tw), box.left, box.top + 50 * d, softP)
            }
            if (e.arrow) chevron(cv, box)
            if (e.play) {
                val cx = box.right - 10 * d; val cy = box.centerY()
                cv.drawPath(Path().apply { moveTo(cx - 12 * d, cy - 10 * d); lineTo(cx + 4 * d, cy); lineTo(cx - 12 * d, cy + 10 * d); close() }, ink)
            }
        }) { it.onTap() }
    }

    /** Where the live search field sits (the activity lays a real text box over it). */
    val searchBox: RectF get() {
        // Centered with the tiles while idle; at the top once you start typing.
        val top = if (m.searchText.isBlank()) ((height - 196 * d) / 2f).coerceAtLeast(headerH + 44 * d) else headerH + 44 * d
        return RectF(pad, top, width - pad, top + 56 * d)
    }

    /** Search box up top; three big tiles below, or the live results once you type. */
    private fun libraryHome(c: Canvas, lv: Model.Level, tiles: List<Model.Entry>) {
        val box = searchBox
        c.drawRoundRect(box, 14 * d, 14 * d, line)
        // Magnifier glyph.
        val gx = box.left + 22 * d; val gy = box.centerY() - 2 * d
        c.drawCircle(gx, gy, 8 * d, line)
        c.drawLine(gx + 6 * d, gy + 6 * d, gx + 12 * d, gy + 12 * d, line)
        var y = box.bottom + 20 * d
        if (m.searchText.isBlank()) {
            val gap = 12 * d
            val w = (width - 2 * pad - gap * (tiles.size - 1)) / tiles.size
            val h = 120 * d
            tiles.forEachIndexed { i, t ->
                val r = RectF(pad + i * (w + gap), y, pad + i * (w + gap) + w, y + h)
                c.drawRoundRect(r, 16 * d, 16 * d, plusFill)
                c.drawText(fit(t.title, tileP, r.width() - 16 * d), r.left + 16 * d, r.bottom - 18 * d, tileP)
                tap(r, t.onTap)
            }
            return
        }
        val res = m.searchResults
        when {
            res == null -> c.drawText("Searching…", pad, y + 14 * d, softP)
            res.isEmpty() -> c.drawText(if (m.searchText.trim().length < 2) "Keep typing…" else "Nothing found.", pad, y + 14 * d, softP)
            else -> {
                list(c, res, y - 8 * d, height - 16 * d, key = "search", draw = { cv, e, b ->
                    val tw = b.width() - 34 * d
                    cv.drawText(fit(e.title, rowP, tw), b.left, b.top + 28 * d, rowP)
                    cv.drawText(fit(e.subtitle, softP, tw), b.left, b.top + 50 * d, softP)
                    if (e.arrow) chevron(cv, b)
                    if (e.play) {
                        val cx = b.right - 10 * d; val cy = b.centerY()
                        cv.drawPath(Path().apply { moveTo(cx - 12 * d, cy - 10 * d); lineTo(cx + 4 * d, cy); lineTo(cx - 12 * d, cy + 10 * d); close() }, ink)
                    }
                }) { it.onTap() }
            }
        }
    }

    /** Big letter keys, five across, for jumping into a long list. */
    private fun letterGrid(c: Canvas, entries: List<Model.Entry>, top: Float) {
        val cols = 5
        val gap = 10 * d
        val w = (width - 2 * pad - (cols - 1) * gap) / cols
        val h = w.coerceAtMost(76 * d)
        entries.forEachIndexed { i, e ->
            val col = i % cols; val row = i / cols
            val r = RectF(pad + col * (w + gap), top + row * (h + gap), pad + col * (w + gap) + w, top + row * (h + gap) + h)
            button(c, r, e.title, p = letterP, f = e.onTap)
        }
    }

    private fun favorites(c: Canvas, r: Room) {
        header(c, "Sonos favorites", back = true)
        val favs = m.favorites
        if (favs == null) { centered(c, "Loading Sonos favorites…"); return }
        if (favs.isEmpty()) { centered(c, "No Sonos Favorites yet.\nAdd some in the Sonos app."); return }
        c.drawText(fit("Plays in ${r.name}", softP, width - 2 * pad), pad, headerH + 28 * d, softP)
        list(c, favs, headerH + 40 * d, height - 16 * d, { cv, f, box ->
            cv.drawText(fit(f.title, rowP, box.width() - 30 * d), box.left, box.centerY() + 8 * d, rowP)
        }) { act.playFavorite(r, it) }
    }

    private fun group(c: Canvas, r: Room) {
        header(c, "Group", back = true)
        c.drawText(fit("Tick the speakers that play with ${r.coordinator.name}", softP, width - 2 * pad), pad, headerH + 28 * d, softP)
        val others = m.players.filter { it.uuid != r.coordinator.uuid }
        val bottom = if (m.edited) height - footerH - 8 * d else height - 16 * d
        list(c, others, headerH + 40 * d, bottom, { cv, p, box ->
            val inRoom = p.uuid in m.groupDraft
            val b = RectF(box.left, box.centerY() - 14 * d, box.left + 28 * d, box.centerY() + 14 * d)
            cv.drawRoundRect(b, 5 * d, 5 * d, line)
            if (inRoom) cv.drawRoundRect(RectF(b.left + 6 * d, b.top + 6 * d, b.right - 6 * d, b.bottom - 6 * d), 3 * d, 3 * d, ink)
            cv.drawText(fit(p.name, rowP, box.width() - 50 * d), box.left + 44 * d, box.centerY() + 8 * d, rowP)
        }) { act.tickGroup(it) }
        if (m.edited) {
            val top = height - footerH
            button(c, RectF(pad, top + 6 * d, width - pad, height - 10 * d), "Done", filled = true) { act.applyGroup(r) }
        }
    }

    private fun settings(c: Canvas) {
        header(c, "Settings", back = true)
        c.drawText("Record player is plugged into:", pad, headerH + 32 * d, softP)
        val chosen = m.turntablePlayer()?.uuid
        val rows: List<Player?> = listOf<Player?>(null) + m.players
        val toggleTop = height - footerH - 136 * d
        list(c, rows, headerH + 44 * d, toggleTop - 8 * d, { cv, p, box ->
            val cx = box.left + 14 * d
            cv.drawCircle(cx, box.centerY(), 13 * d, line)
            if (p?.uuid == chosen) cv.drawCircle(cx, box.centerY(), 7 * d, ink)
            cv.drawText(fit(p?.name ?: "No record player", rowP, box.width() - 50 * d), box.left + 44 * d, box.centerY() + 8 * d, rowP)
        }) { act.chooseTurntable(it) }
        // Audiobooks switch
        val tb = RectF(pad, toggleTop, width - pad, toggleTop + 64 * d)
        c.drawLine(pad, tb.top, width - pad, tb.top, hair)
        c.drawText("Show Plex audiobooks", pad, tb.centerY() + 8 * d, rowP)
        val sw = RectF(tb.right - 52 * d, tb.centerY() - 15 * d, tb.right, tb.centerY() + 15 * d)
        c.drawRoundRect(sw, 15 * d, 15 * d, if (m.showAudiobooks) ink else plusFill)
        c.drawCircle(if (m.showAudiobooks) sw.right - 15 * d else sw.left + 15 * d, sw.centerY(), 11 * d, if (m.showAudiobooks) lightFill else ink)
        tap(tb) { act.toggleAudiobooks() }
        // Permission to see what Apple Music plays on this phone (for "Move to").
        val ab = RectF(pad, tb.bottom, width - pad, tb.bottom + 64 * d)
        c.drawLine(pad, ab.top, width - pad, ab.top, hair)
        c.drawText("Apple Music on this phone", pad, ab.centerY() + 8 * d, rowP)
        c.drawText(if (m.phoneAccess) "Allowed" else "Allow", ab.right, ab.centerY() + 8 * d, softP.apply { textAlign = Paint.Align.RIGHT }); softP.textAlign = Paint.Align.LEFT
        tap(ab) { act.phoneAccessSettings() }
        footerButtons(c, "Search for speakers again" to { act.search() })
    }

    // ---- Helpers ----

    private fun chevron(c: Canvas, box: RectF) {
        val x = box.right - 6 * d; val y = box.centerY()
        c.drawPath(Path().apply { moveTo(x - 9 * d, y - 9 * d); lineTo(x, y); lineTo(x - 9 * d, y + 9 * d) }, line)
    }

    /** While drawing a scrolled area, taps are cut to what is visible. */
    private var tapClip: RectF? = null
    private fun tap(r: RectF, f: () -> Unit) {
        val clip = tapClip
        if (clip == null) { taps += r to f; return }
        val v = RectF(r)
        if (v.intersect(clip) && v.height() > 8 * d) taps += v to f
    }

    private fun fit(s: String, p: TextPaint, w: Float) = TextUtils.ellipsize(s, p, w, TextUtils.TruncateAt.END).toString()

    private fun wrap(s: String, p: TextPaint, w: Float, max: Int): List<String> {
        val out = ArrayList<String>()
        var rest = s.trim()
        while (rest.isNotEmpty() && out.size < max) {
            if (out.size == max - 1 || p.measureText(rest) <= w) { out += fit(rest, p, w); break }
            var cut = p.breakText(rest, true, w, null)
            val space = rest.lastIndexOf(' ', cut)
            if (space > 0) cut = space
            out += rest.substring(0, cut).trim()
            rest = rest.substring(cut).trim()
        }
        return out
    }

    private var lastY = 0f
    private var dragging = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downAt = e.x to e.y; lastY = e.y; dragging = false
                // Outline the button under the finger so the press shows even on slow e-ink.
                pressed = taps.lastOrNull { it.first.contains(e.x, e.y) }?.first?.let { RectF(it) }
                if (pressed != null) invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val start = downAt ?: return true
                val area = scrollArea; val key = scrollKey
                if (area != null && key != null && scrollMax > 0f && area.contains(start.first, start.second)) {
                    if (!dragging && kotlin.math.abs(e.y - start.second) > 10 * d) { dragging = true; pressed = null }
                    if (dragging) {
                        m.scrolls[key] = ((m.scrolls[key] ?: 0f) + (lastY - e.y)).coerceIn(0f, scrollMax)
                        lastY = e.y
                        invalidate()
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                val start = downAt; downAt = null
                val hadPress = pressed != null; pressed = null
                if (!dragging) {
                    val hit = taps.lastOrNull { it.first.contains(e.x, e.y) }
                    if (start != null && hit != null && hit.first.contains(start.first, start.second)) hit.second()
                }
                dragging = false
                if (hadPress) invalidate()
            }
            MotionEvent.ACTION_CANCEL -> { downAt = null; dragging = false; if (pressed != null) { pressed = null; invalidate() } }
        }
        return true
    }
}
