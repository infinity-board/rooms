package dev.spindle.rooms

import org.junit.Assert.assertEquals
import org.junit.Test

/** Checks the parsing against replies shaped like real Sonos S2 ones. */
class SonosParseTest {
    private fun soapWrap(tag: String, inner: String) =
        "<s:Envelope><s:Body><u:R><$tag>${Sonos.escape(inner)}</$tag></u:R></s:Body></s:Envelope>"

    @Test fun topology() {
        val xml = """<ZoneGroupState><ZoneGroups>
          <ZoneGroup Coordinator="RINCON_A01400" ID="RINCON_A01400:1">
            <ZoneGroupMember UUID="RINCON_A01400" Location="http://192.168.1.20:1400/xml/device_description.xml" ZoneName="Küche" ChannelMapSet="x"/>
            <ZoneGroupMember UUID="RINCON_A21400" Location="http://192.168.1.21:1400/xml/device_description.xml" ZoneName="Küche" Invisible="1"/>
          </ZoneGroup>
          <ZoneGroup Coordinator="RINCON_C01400" ID="RINCON_C01400:5">
            <ZoneGroupMember UUID="RINCON_B01400" Location="http://192.168.1.30:1400/xml/device_description.xml" ZoneName="Back Speakers"></ZoneGroupMember>
            <ZoneGroupMember UUID="RINCON_C01400" Location="http://192.168.1.31:1400/xml/device_description.xml" ZoneName="Soundbar &amp; Sub">
              <Satellite UUID="RINCON_S" Location="http://192.168.1.32:1400/x.xml" ZoneName="Soundbar" Invisible="1"/>
            </ZoneGroupMember>
          </ZoneGroup>
        </ZoneGroups><VanishedDevices/></ZoneGroupState>"""
        val rooms = Sonos.parseTopology(Sonos.tag(soapWrap("ZoneGroupState", xml), "ZoneGroupState"))
        assertEquals(2, rooms.size)
        val k = rooms.first { it.coordinator.name == "Küche" }
        assertEquals(1, k.members.size)
        assertEquals("192.168.1.20", k.coordinator.ip)
        val ht = rooms.first { it.coordinator.uuid == "RINCON_C01400" }
        assertEquals("Soundbar & Sub + Back Speakers", ht.name)
    }

    private val didlTrack = """<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns:r="urn:schemas-rinconnetworks-com:metadata-1-0/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"><item id="-1" parentID="-1"><res>x</res><upnp:class>object.item.audioItem.musicTrack</upnp:class><dc:title>Dreams &amp; Things</dc:title><dc:creator>Fleetwood Mac</dc:creator><upnp:album>Rumours</upnp:album></item></DIDL-Lite>"""

    @Test fun track() {
        val pos = "<s:Envelope><s:Body><u:R><TrackURI>x-sonos-spotify:spotify%3atrack%3a1?sid=12&amp;flags=8224</TrackURI><TrackMetaData>${Sonos.escape(didlTrack)}</TrackMetaData></u:R></s:Body></s:Envelope>"
        val media = "<s:Envelope><s:Body><u:R><CurrentURI>x-rincon-queue:RINCON_A01400#0</CurrentURI><CurrentURIMetaData></CurrentURIMetaData></u:R></s:Body></s:Envelope>"
        val s = Sonos.describe("PLAYING", pos, media, emptyList())
        assertEquals("Dreams & Things", s.title)
        assertEquals("Fleetwood Mac · Rumours", s.subtitle)
        assertEquals(true, s.playing)
    }

    @Test fun radio() {
        val track = """<DIDL-Lite xmlns:dc="d" xmlns:r="r"><item><dc:title>x-sonosapi-stream:s1234?sid=254</dc:title><r:streamContent>Khruangbin - Maria También</r:streamContent></item></DIDL-Lite>"""
        val station = """<DIDL-Lite xmlns:dc="d"><item><dc:title>KEXP</dc:title></item></DIDL-Lite>"""
        val pos = "<a><TrackURI>aac://http://x</TrackURI><TrackMetaData>${Sonos.escape(track)}</TrackMetaData></a>"
        val media = "<a><CurrentURI>x-sonosapi-stream:s1234?sid=254&amp;flags=8224</CurrentURI><CurrentURIMetaData>${Sonos.escape(station)}</CurrentURIMetaData></a>"
        val s = Sonos.describe("PLAYING", pos, media, emptyList())
        assertEquals("Khruangbin - Maria También", s.title)
        assertEquals("KEXP", s.subtitle)
    }

    @Test fun lineIn() {
        val pos = "<a><TrackURI>x-rincon-stream:RINCON_T01400</TrackURI><TrackMetaData></TrackMetaData></a>"
        val media = "<a><CurrentURI>x-rincon-stream:RINCON_T01400</CurrentURI></a>"
        val s = Sonos.describe("PLAYING", pos, media, listOf(Player("RINCON_T01400", "Plattenspieler", "1.2.3.4")))
        assertEquals("Line-in", s.title); assertEquals("Plattenspieler", s.subtitle)
    }

    @Test fun favorites() {
        val resMD = """<DIDL-Lite xmlns:dc="d" xmlns:upnp="u"><item id="1004206calbum%3a1" parentID="x"><dc:title>Zuma</dc:title><upnp:class>object.container.album.musicAlbum</upnp:class></item></DIDL-Lite>"""
        val didl = """<DIDL-Lite xmlns:dc="d" xmlns:upnp="u" xmlns:r="r"><item id="FV:2/17" parentID="FV:2" restricted="false"><dc:title>Zuma</dc:title><upnp:class>object.itemobject.item.sonos-favorite</upnp:class><res protocolInfo="x-rincon-cpcontainer:*:*:*">x-rincon-cpcontainer:1004206calbum%3a1?sid=174&amp;flags=108&amp;sn=7</res><r:type>instantPlay</r:type><r:resMD>${Sonos.escape(resMD)}</r:resMD></item>
          <item id="FV:2/2" parentID="FV:2"><dc:title>KEXP</dc:title><res>x-sonosapi-stream:s32537?sid=254&amp;flags=8224&amp;sn=0</res><r:resMD>&lt;DIDL-Lite&gt;&lt;item&gt;&lt;upnp:class&gt;object.item.audioItem.audioBroadcast&lt;/upnp:class&gt;&lt;/item&gt;&lt;/DIDL-Lite&gt;</r:resMD></item></DIDL-Lite>"""
        val favs = Sonos.parseFavorites(Sonos.tag(soapWrap("Result", didl), "Result"))
        assertEquals(listOf("KEXP", "Zuma"), favs.map { it.title })
        val z = favs[1]
        assertEquals("x-rincon-cpcontainer:1004206calbum%3a1?sid=174&flags=108&sn=7", z.uri)
        assertEquals("object.container.album.musicAlbum", z.kind)
        assert(z.meta.startsWith("<DIDL-Lite"))
    }

    @Test fun tidiesIds() {
        assertEquals("NTS 1", Sonos.tidy("27441644-6dc9-4f0e-9a3b-1c2d3e4f5a6b - NTS 1"))
        assertEquals("Plain", Sonos.tidy("Plain"))
    }
}
