package dev.spindle.rooms

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/** Renders Rooms at the Palma's screen size with made-up data, to check the look without a speaker. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h824dp-xhdpi")
class PreviewTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val out = File(System.getProperty("previewDir") ?: "build/previews").apply { mkdirs() }

    private val five = Player("T", "Record Player", "1")
    private val kueche = Player("K", "Kitchen", "2")
    private val back = Player("B", "Living Room", "3")
    private val bar = Player("S", "TV", "4")
    private val buero = Player("O", "Office", "5")

    private fun model() = Model().apply {
        rooms = listOf(Room("1", back, listOf(back, bar)), Room("2", buero, listOf(buero)), Room("3", kueche, listOf(kueche)), Room("4", five, listOf(five)))
        states = mapOf(
            "K" to RoomState(playing = true, title = "Walk On By", subtitle = "Isaac Hayes · Hot Buttered Soul", volume = 24),
            "O" to RoomState(paused = true, title = "Dead Air", subtitle = "WFMU", volume = 18),
            "B" to RoomState(volume = 30),
            "T" to RoomState(volume = 12),
        )
        favorites = listOf("Champagne & Linen", "Communiqué", "Dead Air", "Desire", "FluxFM", "FM4", "Harvest", "Harvest Moon", "Infidels", "It Still Moves", "KEXP", "Rumours", "WFMU", "Zuma")
            .map { Favorite(it, "x", "", "") }
        presets = listOf(
            Preset("Late night", favorites!!.first { it.title == "Dead Air" }, linkedMapOf("T" to 27)),
            Preset("Morning radio", favorites!!.first { it.title == "KEXP" }, linkedMapOf("K" to 26)),
            Preset("Sunday brunch", favorites!!.first { it.title == "FM4" }, linkedMapOf("K" to 23, "O" to 15)),
        )
    }

    private val none = object : Actions {
        override fun open(s: Screen) {}; override fun back() {}; override fun playPause(r: Room) {}
        override fun skip(r: Room, forward: Boolean) {}; override fun volume(r: Room, delta: Int) {}; override fun speakerVolume(r: Room, p: Player, delta: Int) {}
        override fun playFavorite(r: Room, f: Favorite) {}; override fun turntable(r: Room) {}
        override fun toggleMember(r: Room, p: Player) {}; override fun pauseAll() {}
        override fun chooseTurntable(p: Player?) {}; override fun search() {}; override fun page(delta: Int) {}
        override fun toggleAudiobooks() {}; override fun tvLevel(r: Room, type: String, delta: Int) {}; override fun movePhone() {}; override fun playPausePhone() {}; override fun backToPhone(r: Room) {}; override fun tickGroup(p: Player) {}; override fun applyGroup(r: Room) {}; override fun openApp(pkg: String) {}; override fun unlink() {}; override fun toggleMoveSpeaker(p: Player) {}; override fun phoneAccessSettings() {}
        override fun runPreset(p: Preset) {}; override fun editPreset(index: Int) {}; override fun pickPresetFavorite(f: Favorite) {}
        override fun toggleDraftSpeaker(p: Player) {}; override fun draftVolume(p: Player, delta: Int) {}
        override fun savePreset() {}; override fun renamePreset() {}; override fun deletePreset() {}
    }

    private fun render(name: String, setup: Model.() -> Unit) {
        RoomsView.clock = { java.text.SimpleDateFormat("HH:mm").parse("13:24")!! }
        val m = model().apply(setup)
        val v = RoomsView(ctx, m, none)
        val w = 824; val h = 1648 - 48 // minus the status bar
        v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(bmp))
        FileOutputStream(File(out, "$name.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun previews() {
        render("1-home") {}
        render("2-room") { screen = Screen.RoomPage("K") }
        render("3-favorites") { screen = Screen.Favorites("K") }
        render("4-group") { screen = Screen.Group("B"); groupDraft.clear(); roomOf("B")?.members?.forEach { groupDraft += it.uuid } }
        render("4b-group-edited") { screen = Screen.Group("B"); edited = true; groupDraft.clear(); roomOf("B")?.members?.forEach { groupDraft += it.uuid } }
        render("5-settings") { screen = Screen.Settings }
        render("7-preset-edit") { screen = Screen.PresetEdit(0); draftFavorite = presets[0].favorite; draftName = "Saturday morning"; draftVolumes = LinkedHashMap(presets[0].volumes) }
        render("7b-preset-source") { screen = Screen.PresetFavorite(0); sources = listOf(Sonos.tvSource(bar), Sonos.lineInSource(five), Sonos.plexBrowse) }
        render("7c-preset-tv") { screen = Screen.PresetEdit(-1); draftFavorite = Sonos.tvSource(bar); draftName = "Movie night"; draftVolumes = linkedMapOf("S" to 25, "B" to 20) }
        render("7d-preset-plex") {
            screen = Screen.Library("K"); pickingPreset = -1
            browse += Model.Level("Hot Buttered Soul", listOf(Model.Entry("Use this album", "4 songs", play = true) {}) +
                listOf("Walk On By", "Hyperbolicsyllabicsesquedalymistic", "One Woman", "By the Time I Get to Phoenix").map { Model.Entry(it, "Isaac Hayes") {} })
        }
        render("8b-home-missing-speaker") {
            presets = listOf(Preset("Old movie night", favorites!!.first(), linkedMapOf("GONE" to 30, "S" to 25)), Preset("Gone", favorites!!.first(), linkedMapOf("GONE" to 30)))
        }
        render("1b-home-phone") { phone = PhoneTrack(PhoneMusic.APPLE_MUSIC, "Walk On By", "Isaac Hayes", "Hot Buttered Soul", 191000, true, 720000) }
        render("1c-move-phone") { phone = PhoneTrack("x", "Walk On By", "Isaac Hayes", "Hot Buttered Soul", 60000, true); screen = Screen.MovePhone; moveTo += "K"; moveTo += "O" }
        render("8-home-no-presets") { presets = emptyList() }
        render("9-room-grouped") {
            rooms = listOf(Room("1", kueche, listOf(kueche, buero)), Room("4", five, listOf(five)), Room("3", back, listOf(back, bar)))
            states = mapOf("K" to RoomState(playing = true, title = "NTS 1", subtitle = "NTS Radio", volume = 18, speakerVolumes = mapOf("K" to 22, "O" to 14)))
            screen = Screen.RoomPage("K")
        }
        render("9b-room-all-grouped") {
            rooms = listOf(Room("1", kueche, listOf(kueche, buero, five, back, bar)))
            states = mapOf("K" to RoomState(playing = true, title = "NTS 1", subtitle = "NTS Radio", volume = 18, speakerVolumes = mapOf("K" to 22, "O" to 14, "T" to 10, "B" to 20, "S" to 20)))
            screen = Screen.RoomPage("K")
        }
        render("9c-room-scrolled") {
            rooms = listOf(Room("1", kueche, listOf(kueche, buero, five, back, bar)))
            states = mapOf("K" to RoomState(playing = true, title = "NTS 1", subtitle = "NTS Radio", volume = 18, speakerVolumes = mapOf("K" to 22, "O" to 14, "T" to 10, "B" to 20, "S" to 20)))
            screen = Screen.RoomPage("K"); scrolls["room-1"] = 9999f
        }
        render("9d-room-tv") {
            rooms = listOf(Room("1", bar, listOf(bar)), Room("2", kueche, listOf(kueche)))
            states = mapOf("S" to RoomState(playing = true, title = "TV", volume = 30, homeTheater = "S", surround = 3, sub = -2))
            screen = Screen.RoomPage("S")
        }
        render("10-library-album") {
            screen = Screen.Library("K")
            browse += Model.Level("Hot Buttered Soul", listOf(Model.Entry("Play all", "4 songs", play = true) {}) +
                listOf("Walk On By" to "Isaac Hayes", "Hyperbolicsyllabicsesquedalymistic" to "Isaac Hayes", "One Woman" to "Isaac Hayes", "By the Time I Get to Phoenix" to "Isaac Hayes")
                    .map { (t, a) -> Model.Entry(t, a, play = true) {} })
        }
        render("11-library-signin") { screen = Screen.Library("K"); browse += Model.Level("Plex", message = "On your phone or computer, open\nplex.tv/link\nand enter this code:", big = "K7QX") }
        render("12-library-letters") {
            screen = Screen.Library("K")
            browse += Model.Level("Artists", (listOf("#") + ('A'..'Z').map { it.toString() }).map { Model.Entry(it) {} }, grid = true)
        }
        render("13-library-home") {
            screen = Screen.Library("K")
            browse += Model.Level("Plex library", listOf("Artists", "Albums").map { Model.Entry(it) {} }, root = true)
        }
        render("14-library-search") {
            screen = Screen.Library("K")
            browse += Model.Level("Plex library", listOf("Artists", "Albums").map { Model.Entry(it) {} }, root = true)
            searchText = "isaac"
            searchResults = listOf(Model.Entry("Isaac Hayes", "Artist", arrow = true) {}, Model.Entry("Hot Buttered Soul", "Album · Isaac Hayes", arrow = true) {},
                Model.Entry("Black Moses", "Album · Isaac Hayes", arrow = true) {}, Model.Entry("Walk On By", "Song · Isaac Hayes", play = true) {})
        }
        render("6-searching") { rooms = emptyList(); status = "Looking for speakers…" }
    }
}
