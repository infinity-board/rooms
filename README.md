# Rooms

A calm Sonos remote for Android e-ink devices (built for the BOOX Palma 3, but it runs on any Android phone). It talks straight to the speakers on your Wi-Fi: there's no Sonos account sign-in and no cloud.

<p align="center">
  <img src="docs/screenshots/home.png" width="30%" alt="Home: presets and rooms">
  <img src="docs/screenshots/home-phone.png" width="30%" alt="Play on Sonos strip">
  <img src="docs/screenshots/room-tv.png" width="30%" alt="Soundbar room with surrounds and sub">
</p>

**[Download the latest APK](../../releases/latest)**

- **Rooms at a glance:** what's playing in each room, its volume, and Pause all
- **Room page:** play/pause, skip, and group volume. In a group, each speaker gets its own volume and a ⊗ to drop it from the group. The player stays fixed while the rest scrolls
- **Soundbars:** the room page shows Surrounds and Sub levels (−15…+15), so you can turn the rears or the sub up or down for each film
- **Sonos favorites:** play any favorite in any room. The list is re-read every time you open it
- **Presets:** something to play, a set of speakers and a start volume for each, all started with one tap. Tap a card to edit it, or ▶ to run it. A preset can play a Sonos favorite, a Plex album or artist, a soundbar's TV sound (for example "Movie night": the soundbar plus the back speakers), or the record player
- **Group with other rooms:** tick speakers in or out, then press Done
- **Record player:** if a speaker has a line-in turntable, "Play the record player" streams it to any room
- **Plex library (optional):** sign in to Plex, then search or browse Artists and Albums. Tracks are queued on the Sonos speakers, which stream straight from your Plex server
- **Play on Sonos:** while Apple Music, Plexamp or Spindle is playing on the phone, a slim strip appears above the bottom buttons. Tap it, tick the speakers, and the song carries on there from the same spot, with the rest of its album queued after it. The phone pauses and the strip goes away. Rooms looks the song up while the strip is showing, so the hand-off takes about two seconds
- **E-ink friendly:** pure white, black and greys, no animations, and it only redraws when something changes. Whatever you tap fades while your finger is on it

## Screenshots

| Home | Room | Grouped, scrolled | Soundbar |
|---|---|---|---|
| ![Home](docs/screenshots/home.png) | ![Room](docs/screenshots/room.png) | ![Grouped](docs/screenshots/room-scrolled.png) | ![Soundbar](docs/screenshots/room-tv.png) |

| Plex library | Search | Preset | Preset source |
|---|---|---|---|
| ![Library](docs/screenshots/library-home.png) | ![Search](docs/screenshots/library-search.png) | ![Preset](docs/screenshots/preset-edit.png) | ![Source](docs/screenshots/preset-source.png) |

| Group | Settings | Phone playing | Play on Sonos |
|---|---|---|---|
| ![Group](docs/screenshots/group-edited.png) | ![Settings](docs/screenshots/settings.png) | ![Phone](docs/screenshots/home-phone.png) | ![Move](docs/screenshots/move-phone.png) |

These are rendered from sample data at the Palma 3's resolution (824 x 1648). To regenerate them, run `./gradlew testReleaseUnitTest`; the images land in `app/build/previews`.

## Settings

- **Record player is plugged into:** choose the speaker with the turntable on its line-in, or "No record player" to hide that option. If you haven't chosen yet, Rooms guesses from speaker names containing "record", "turntable", "vinyl" or "platten"
- **Show Plex audiobooks:** off by default, so Plex libraries with "audiobook" in their name stay out of the music lists
- **Apple Music on this phone:** tap Allow to give Rooms notification access, which is how Android lets an app see what other apps are playing. Over adb: `adb shell cmd notification allow_listener dev.spindle.rooms/dev.spindle.rooms.NowPlayingListener`
- **Search for speakers again**

## How it works

Rooms finds speakers with SSDP and falls back to scanning the local /24 network. It controls them over the speakers' local UPnP/SOAP API on port 1400 (AVTransport, RenderingControl, GroupRenderingControl, ContentDirectory and ZoneGroupTopology). This API isn't official. It works on Sonos S2 today, but a Sonos firmware update could change it.

Presets live only on the phone. Rooms can't read the presets from the Sonos app, because the speakers don't expose them.

For "Play on Sonos", Rooms reads the song from the phone's media session. For Apple Music it finds the song in Apple's public catalog search (the German store first, then the phone's country, then the US) and plays it with the Apple Music account already added to Sonos. Play any Apple Music song on Sonos once from the Sonos app so Rooms can find that account. For Plexamp and Spindle it finds the song on your Plex server. An individual Apple Music plan only streams to one device at a time, which is why the phone pauses as soon as you tap.

For Plex, Rooms shows a 4-letter code: enter it at https://plex.tv/link. Rooms then lists the servers your account can reach, including ones shared with you.

## Install

Download the APK from the [latest release](../../releases/latest) and install it, for example with `adb install -r Rooms-*.apk` (or open it on the device with sideloading allowed).

Presets can also be added from a computer: `adb shell am start -n dev.spindle.rooms/.MainActivity --es presetB64 <base64 of the preset JSON>` (same format the app saves; a preset with the same name is replaced).

## Build

You need JDK 17+ and the Android SDK (platform 35).

    ./gradlew assembleRelease

The release build is signed with your local Android debug key. Use the same key for every update, or Android will refuse to install over the old version.

Install it with `adb install -r app/build/outputs/apk/release/app-release.apk`.

## Font

The app uses [Manrope](https://fonts.google.com/specimen/Manrope) under the SIL Open Font License (see `app/src/main/assets/fonts/OFL.txt`).
