# 0hex01 RADIO for Android

Native Android listener app for [0hex01 RADIO](https://0hex01.neocities.org/).
Supports Android 8.0 (API 26) and newer, including Samsung One UI 8.
The application ID is `com.hex01.radio`.

The screen uses the station logo from `0hex01-radio/assets/logo.png` and the
website's dark background, blue controls, red LIVE indicator, and green broadcast
message. The layout scrolls on smaller screens and with larger system fonts.

## Features

- Live/offline status from the same `status.txt` used by the website.
- Live MP3 playback, with Play/Stop and a fresh connection on every start.
- Track title, artist, and artwork from `nowplaying.json`.
- Volume and mute, remembered between sessions.
- Background and screen-off playback, media notification, lock-screen and
  headset controls.
- Audio focus handling and automatic stop when headphones disconnect.
- Three reconnect attempts with backoff, plus a stalled-playback watchdog.
- Copy or share the stream URL, open it in another audio player, visit the
  website, and refresh station information.

Tap **play** to listen. Opening the app only fetches station information;
it does not start audio or create a stream listener connection. **Stop**
closes the audio connection and discards buffered audio. A confirmed OFFLINE
status does the same. A failed status request displays STATUS UNAVAILABLE
without interrupting otherwise healthy audio.

## Integration

The existing Linux broadcasting tools remain the source of the broadcast:

| Purpose | Public URL |
| --- | --- |
| Stream | `https://radio.primarymail.org/0hex01.mp3` |
| Status | `https://0hex01.neocities.org/status.txt` |
| Track and artwork reference | `https://0hex01.neocities.org/nowplaying.json` |
| Website | `https://0hex01.neocities.org/` |

Status and track information refresh about every five seconds while the app is
open or playing. Failed requests can lengthen this interval. Audio uses Media3
ExoPlayer in a foreground service; it is not dependent on a WebView.
The app only uses public listener endpoints and the logo, so no Neocities keys
or broadcasting credentials are included.

## Build

Use JDK 17 or 21 and Android SDK platform 34. The Gradle wrapper downloads
Gradle 8.7; dependencies come from Google Maven and Maven Central.

Point `ANDROID_HOME` at your SDK, or create an untracked `local.properties`:

```properties
sdk.dir=/path/to/Android
```

```sh
./gradlew assembleDebug testDebugUnitTest lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The debug APK is signed automatically and can be installed directly.
A distribution release needs your own release signing configuration.
The project currently targets API 34; publishing on Google Play will also
require meeting the store's target API requirements at the time of submission.

## Device checks

1. With the station offline, verify OFFLINE and that Play explains why there is
   no broadcast. Verify mute, volume, copying, sharing, and player/browser links.
2. During a broadcast, verify title/artwork and audible playback.
3. Leave the app and turn off the screen; audio should continue. Use the media
   controls to stop, then reopen the app and rejoin the current live audio.
4. Disconnect headphones and verify playback stops.
5. Briefly lose connectivity and verify reconnect behavior. After retries are
   exhausted, Play should allow another attempt.
6. Stop the broadcast and verify that OFFLINE stops playback without replaying
   old buffered audio.
