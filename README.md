# Streama for Android

A native Android client for [Streama](https://github.com/streamaserver/streama), the self-hosted media streaming server. Browse your movies, shows and videos, continue where you left off, and watch with subtitles, all from your phone or tablet, without opening Streama's web page.
<img width="720" height="1640" alt="image" src="https://github.com/user-attachments/assets/00e4436c-e562-439b-9f38-387d3069f875" />

- Android **5.0 (API 21) and up**: tested on Android 15 (Xiaomi Redmi) and Android 7.1 (Nexus 7)
- Built from the command line: **no Android Studio needed**
- Small and fast: plain Kotlin, screens built in code, one media library (Media3)

---

## Features

**Browsing**
- Tabs for **Continue Watching**, **Movies**, **Shows**, **Videos** and **Search**
- Continue Watching shows a progress bar on each poster. It keeps one entry per video at its furthest position, because Streama stores a new row for every progress save
- Shows open with season tabs and an episode list with thumbnails and summaries
- Posters are cached on the device, so covers you have seen still show when you're offline
- Streama **profiles** supported ("Who's watching?"), since Continue Watching is kept per profile

**Player** (our own controls on top of Google's Media3 / ExoPlayer)
- Plays MP4, MKV, WebM and most audio tracks
- **Subtitles**: all subtitle tracks of a video are downloaded and switchable. The app reads each file's content to tell WebVTT from SRT, because Streama serves converted VTT files under a `.srt` name. Old Windows-1252 `.srt` files are converted to UTF-8 so accents show correctly
- Subtitle and audio track menus, three subtitle sizes
- Tap to show/hide controls, double-tap left/right to skip back/forward 10 seconds
- **Resume** from where you stopped, or start from the beginning
- **Next episode** button, and a card at the end of an episode

**Every command is confirmed by the server**
- Your position is saved every 5 seconds while playing. The player shows *saving…*, then **✓ saved** or **✗ not saved** from the server's own reply
- When you leave a video past 95%, it is marked as watched. The app then reads Continue Watching back to **confirm** the server really removed it, and tells you if it didn't

**Security**
- **Port knocking** (optional): before logging in, the app knocks a sequence of ports so your firewall opens the Streama port for your IP. It runs one TCP attempt per port with a 201 ms timeout, 1 second apart, plus 1 second before the login, which matches `nmap -Pn --host-timeout 201 --max-retries 0` in a shell loop. If the port closes again later (knock window over), the app knocks again by itself and retries the request, including when the player reconnects after a seek
- Optional acceptance of a **self-signed HTTPS** certificate for home servers
- Automatic re-login when the server session expires

**Languages**

The interface follows Android's language setting, including Android 13+ per-app language: **English, Portuguese, Spanish, French, German, Italian**. Other languages fall back to English.

---

## Setup in the app

1. On first launch enter the **server address** (e.g. `http://192.168.1.10:8080`), your **username** and **password**.
2. Optional: tick **Accept self-signed HTTPS certificate** if your server uses one.
3. Optional: tick **Use port knocking before connecting** and enter your knock ports in order (e.g. `7000, 8000, 9000`).
4. Tap **Connect**. Settings are saved and the app connects automatically from then on.

> The password is kept in the app's private storage on the device. It is not encrypted, so the app needs no extra security library.

---

## How it talks to Streama

The app uses the same endpoints as Streama's own web client:

| Purpose | Endpoint |
|---|---|
| Login (AJAX style, follows the 302 to `ajaxSuccess`) | `POST /login/authenticate` |
| TMDB image settings | `GET /theMovieDb/hasKey.json` |
| Profiles (sent back as the `profileId` header) | `GET /profile/getUserProfiles.json` |
| Lists | `GET /dash/listMovies.json`, `listShows.json`, `listGenericVideos.json` |
| Continue Watching | `GET /dash/listContinueWatching.json` |
| Search | `GET /dash/searchMedia.json?query=` |
| Details | `GET /video/show.json`, `/tvShow/show.json`, `/tvShow/episodesForTvShow.json` |
| Video and subtitle files | `GET /file/serve/{id}.{ext}` |
| Progress | `GET /viewingStatus/save.json`, `/viewingStatus/markCompleted.json` |

---

## Building

### Tools used

| Tool | Version |
|---|---|
| Android SDK command-line tools | platform `android-35`, build-tools `35.0.0` |
| Gradle (via wrapper) | 8.13 |
| Android Gradle Plugin | 8.13.2 |
| Kotlin | 2.1.21 |
| Java | OpenJDK 17 (**JDK**, not only the JRE) |
| Media3 (ExoPlayer + UI) | 1.5.1 |
| Target / min SDK | 35 / 21 |

No Android Studio and no emulator: the whole project builds from a terminal, and testing is done on a real device over `adb`.

### Steps

```bash
# 1. Point Gradle to your Android SDK
export ANDROID_HOME=/path/to/android-sdk
echo "sdk.dir=$ANDROID_HOME" > local.properties

# 2. Build the debug APK
./gradlew assembleDebug

# 3. Install on a phone with USB debugging enabled
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The APK ends up at `app/build/outputs/apk/debug/app-debug.apk`.

`build.sh` is the author's own wrapper around the same steps. It sets `ANDROID_HOME` and `GRADLE_USER_HOME` for his machine; edit those paths for yours.

### Project layout

```
app/src/main/java/pt/peterpt/streama/
├── Api.kt             Streama client: login, lists, details, progress, files, port knocking
├── MainActivity.kt    Setup, profiles, browsing tabs, details, seasons/episodes, About
├── PlayerActivity.kt  Media3 player with own controls, subtitles, resume, next episode
├── Images.kt          Poster loader with memory + disk cache
└── Ui.kt              Colours, view helpers, settings, shared session state
app/src/main/res/
├── values*/strings.xml   Translations (en, pt, es, fr, de, it)
├── drawable/             Vector icons
└── mipmap*/              Launcher icon (adaptive on Android 8+)
```

---

## Credits

- **Idea, requirements, testing and port-knocking design:** Pedro ([peterpt](https://github.com/peterpt))
- **Code:** written by **Claude Opus 5.5** ([Anthropic](https://www.anthropic.com)), working with Pedro. The design follows his Linux desktop client and an older (2019) Streama app he supplied for reference
- **Streama**, the server this app connects to: [github.com/streamaserver/streama](https://github.com/streamaserver/streama)
- **Media3 / ExoPlayer** by Google, used for video decoding
