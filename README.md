<p align="center">
  <picture>
    <source media="(prefers-color-scheme: light)" srcset="extras/brand/app-logos/logo_eggshell_light.png">
    <img src="extras/brand/app-logos/logo_eggshell.png" alt="OwnTV" width="360">
  </picture>
</p>

<p align="center">
  <b>The shared engine behind the OwnTV apps</b><br>
  <sub>Data · sync · parsers · EPG · playback — everything that isn't a screen</sub>
</p>

<p align="center">
  <img alt="Platform" src="https://img.shields.io/badge/platform-Android%20library-3DDC84?logo=android&logoColor=white">
  <img alt="Kotlin" src="https://img.shields.io/badge/Kotlin-2.5.0-7F52FF?logo=kotlin&logoColor=white">
  <img alt="minSdk" src="https://img.shields.io/badge/minSdk-26-3DDC84">
  <img alt="Player" src="https://img.shields.io/badge/engines-libmpv%20%2B%20ExoPlayer-FB8C00">
  <img alt="License" src="https://img.shields.io/badge/license-GPLv3-blue">
  <img alt="Built with the help of AI" src="https://img.shields.io/badge/built%20with-the%20help%20of%20AI-8A2BE2">
  <a href="https://hosted.weblate.org/engage/owntv/">
    <img alt="Translation status" src="https://hosted.weblate.org/widget/owntv/svg-badge.svg">
  </a>
</p>

<p align="center">
  <a href="https://github.com/ahXN00/OwnTV_Core/actions/workflows/build.yml">
    <img alt="Core CI" src="https://github.com/ahXN00/OwnTV_Core/actions/workflows/build.yml/badge.svg">
  </a>
  <a href="https://github.com/ahXN00/OwnTV_Core/actions/workflows/i18n.yml">
    <img alt="i18n" src="https://github.com/ahXN00/OwnTV_Core/actions/workflows/i18n.yml/badge.svg">
  </a>
  <a href="https://github.com/ahXN00/OwnTV_Core/actions/workflows/publish.yml">
    <img alt="Publish core" src="https://github.com/ahXN00/OwnTV_Core/actions/workflows/publish.yml/badge.svg">
  </a>
</p>

---

OwnTV Core is the **headless half** of [OwnTV](https://github.com/ahXN00/OwnTV), the open-source
IPTV **player** for Android TV. Everything that is not a screen lives here: the Room database and
every migration, playlist sync and parsing for **M3U / Xtream / Stalker**, EPG, backup and restore,
profiles, downloads, settings storage, **every user-visible string**, and the **dual playback
engine** — libmpv (FFmpeg) plus Media3/ExoPlayer.

Neither module renders anything. They use the Compose **runtime** for state, but no `compose-ui`,
no `compose-foundation`, no `androidx.tv.*` and no navigation — that is exactly what lets one engine
back both the Android TV app and the phone/tablet app.

> ⚠️ OwnTV provides **no** channels, playlists, subscriptions, streams or media content. This is
> library code for building a player; the sources are the user's own.

---

## 💬 Community

Questions, ideas, bug reports — or just want to follow along? **Join the OwnTV Telegram group:**

### 👉 [t.me/owntvplayer](https://t.me/owntvplayer)

Scan to join from your phone:

<a href="https://t.me/owntvplayer"><img src="extras/qr-codes/telegram_qr_code.jpg" alt="Scan to join the OwnTV Telegram group" width="170"></a>

---

## 📦 The two modules

Published together, always on one version — two artifacts that must be used as a pair should not
have numbers that can disagree.

| Module | Namespace | What it is |
|---|---|---|
| **`:core`** | `tv.own.owntv.core` | Room database and migrations, sync, parsers, EPG, backup, profiles, downloads, settings, metadata, and every string. |
| **`:player-core`** | `tv.own.owntv.playercore` | The playback engine — libmpv plus the Media3/ExoPlayer handoff, the fallback ladder, watchdogs, live tuning shared by both apps (`LiveTuneController`) and stream diagnostics. Depends on `:core`. |

## ✨ What's inside

### 🎬 Playback (`:player-core`)
- Saved zoom and volume belong to the active profile. All profiles share each stream’s audio
  correction. Output-specific delays stay on the device.
- Both engines support Prefer SDR. ExoPlayer uses the app’s DNS settings and mpv uses system DNS.
- **Dual engine** — libmpv (FFmpeg) for maximum codec compatibility, ExoPlayer (Media3) for
  near-instant Live TV, with an automatic fallback ladder between them
- **Every sound format on both engines** — ExoPlayer falls back to the FFmpeg that ships with the mpv
  engine for audio the device can't decode (DTS, TrueHD, MP2…), after the device's own decoders and
  passthrough
- **HLS, MPEG-DASH and raw MPEG-TS**, chosen from what the playlist declares, what the response
  actually is, and what the panel has already been caught doing — plus **Widevine / ClearKey** for
  channels that publish a licence server, and ClearKey keys written into the playlist itself
  (ExoPlayer only; mpv has no CDM)
- **Watchdogs that assume the stream is hostile** — no-frame detection, stall recovery, surface
  resets, reconnect logic, and a live diagnostics log
- Zero-copy **4K HDR** direct rendering, frame-rate matching, throughput tracking, resolution and
  codec reporting, volume boost, subtitle shift and language selection
- Live timeline geometry for catch-up/rewind, hero and preview engines for browse screens
- How far a live channel is behind live (where an engine can measure it), and the jump back
- **Skip intro, recap, end credits and preview** — times from [TheIntroDB](https://theintrodb.org/),
  asked from the device with the user's optional key, kept in memory only; the end credits drive the
  next-episode card

### 🗄️ Data & sync (`:core`)

- **Jellyfin 10.10+** sign-in with Quick Connect or a password, movie and series playback with two-way resume, and live music browsing. Movies and episodes can download to the device or a writable WebDAV or SMB folder.
- **Network storage** supports read-only browsing, signed SMB sessions, optional mandatory SMB3 encryption and a shared download and recording location. Password-protected backups include saved server credentials. Playback can use the platform trust store plus the bundled certificate roots for mpv HTTPS checks.
- **Room** database with the full migration chain, plus paging
- Source parsing and sync for **M3U**, **Xtream Codes** and **Stalker/Ministra (MAC portal)** —
  incremental upserts, category fallbacks, and relinking of favourites, history and progress
- **EPG** (XMLTV) ingest, catch-up, and the guide's data model
- Backup and restore, including encrypted password backup, and cross-device companion transfer
- **Local sync** — two OwnTV devices on the same Wi-Fi exchanging their data directly, with no
  account and no cloud: discovery, pairing, the merge rule (the newer of two facts wins), the
  tombstones that make a deletion survive it, and a payload the two devices seal between
  themselves without ever asking the user for a passphrase
- Profiles, downloads, settings storage, TMDB metadata and trending, weather, update checks
- Local video and audio browsing, folder queues, and matching subtitle files
- The user's playlist order in every list across playlists, and custom categories that follow whole
  provider folders

### 🌍 Strings & translations (`:core`)
- Six Android resource components, **26 packaged locales**, and the toolkit that guards them:
  hardcoded-literal inventory, plural/CLDR validation, number-locale checks, overflow checks

## 🧱 Tech stack

Kotlin 2.5.0 · AGP 9.5.3 · Room 2.8.5 · SQLite 3.50 (bundled) · Media3 1.11.2 · libmpv ·
Koin 4.2.2 · OkHttp 5 · Coroutines 1.11.0 · WorkManager · DataStore · Paging 3 · KSP 2.3.16 ·
minSdk 26

## 🔗 Who depends on this

- **[OwnTV for Android TV](https://github.com/ahXN00/OwnTV)** — televisions and set-top boxes, shipping.
- **[OwnTV for mobile](https://github.com/ahXN00/OwnTV_Mobile)** — phones and tablets, shipping.

**A change here affects both.** Nothing is released from here until the TV app has been rebuilt
against it. There is no such thing as a change that only affects one app.

Both apps are updated automatically. Publishing a release here opens a pull request on each of them
that moves its `owntvCore` pin and refreshes its copy of `tools/i18n/locales.json`, and each app
merges that pull request itself once it has confirmed the two files agree with this repository. No
app pins a core version by hand.

## 🛠️ Building

Requires **JDK 25** and an Android SDK. Put the SDK path in `local.properties`:

```properties
sdk.dir=C:/Path/To/Android/Sdk
```

Then:

```bash
./gradlew :core:assembleRelease :player-core:assembleRelease   # build both AARs
./gradlew :core:testDebugUnitTest :player-core:testDebugUnitTest
./gradlew build                                                # everything, including lint
```

Instrumentation tests need a device or emulator, and are **never** run against a real TV that holds
real data — installing a test APK wipes the catalog, playlists, profiles and history.

```bash
./gradlew :core:assembleDebugAndroidTest        # compiles the test APK, installs nothing
```

## 📥 Consuming core from an app

Core publishes `tv.own.owntv:core` and `tv.own.owntv:player-core` to OwnTV's own Maven repository —
public, **no account or token needed**. It also serves `tv.own.owntv:libmpv`, the mpv engine built by
[OwnTV_libmpv](https://github.com/ahXN00/OwnTV_libmpv), which `player-core` depends on.

```kotlin
// settings.gradle.kts
maven {
    url = uri("https://ahxn00.github.io/OwnTV_Core/maven")
    content { includeGroup("tv.own.owntv") }
}

// build.gradle.kts
implementation("tv.own.owntv:core:1.0.58")
implementation("tv.own.owntv:player-core:1.0.58")
```

The repository is this repo's `gh-pages` branch, written only by the publish workflows (the newest 30
core versions are kept). Versions up to 1.0.57 were also published to GitHub Packages, which needs a
token.

### Local development against core's source

```properties
owntv.corePath=E:/Path/To/OwnTV_Core
```

The app's `settings.gradle.kts` picks that up and includes this repo as a **composite build**, so a
core edit shows up in the next app build with no publish step. Leave the property unset and the app
resolves the published artifact instead, which is what CI does.

### Hooks an app must supply

Core deliberately knows nothing about the app hosting it. Five hooks are assigned in the
application's `onCreate`, **before Koin starts** — `CrashRecorder` reads the version before the
container exists:

| Hook | Supplies |
|---|---|
| `CoreBuildInfo` | versionName, versionCode, edgeKey, devTools, debug, diagnosticBuild |
| `CrashRecorder.diagnostics` | the live diagnostics log |
| `LiveSessionLimit.report` | per-provider stream quirks |
| `SubtitleFontAssets.resourceOf` | the app's bundled subtitle fonts |
| `AppIconSwitcher.mainActivityClass` | the app's `MainActivity`; the icon colours are it + `AppIcon.activitySuffix` |

`onCreate` also **returns at once when `AppIconSwitcher.isRestartProcess(this)`** — the few
milliseconds core's `AppRestartActivity` runs in its own process to reopen the app after an icon
change, where nothing may start. After Koin it calls `AppIconSwitcher.start()` and
`PlaybackStartup.start(...)`. The two engines are built with player-core's `ownTVPlayer()` and
`livePreviewEngine()` inside the app's own Koin module (player-core ships none).

One more is supplied from the playback screen rather than `onCreate`, because it is a live signal
rather than a value:

| Hook | Supplies |
|---|---|
| `WatchSession` | which playlist is on screen — `open(sourceId)` / `close(sourceId)` |

`WatchSession` is what lets core's background work step out of the user's way. The playback engines
in `:player-core` are handed a URL and have no notion of a `sourceId`, and fullscreen playback never
claims against `OpenStreamRegistry` — that register is the connection budget for Multiview and
recordings. So the host screen, which holds the row, is the only place the answer exists. An app that
does not supply it still works; its background catalogue drain simply never yields to playback.

An app also needs `android.nonTransitiveRClass=false` in its `gradle.properties` if it references
core's strings as a bare `R.string.*`.

## 🌍 Translations

<!-- i18n-contribution:start -->
## Help translate OwnTV

If your language is already available, contribute interface translations across OwnTV's six Android resource components on [Hosted Weblate](https://hosted.weblate.org/projects/owntv/). If it is not listed, [open a language request ticket](https://github.com/ahXN00/OwnTV/issues/new?template=feature_request.yml&title=%5BLanguage%5D%20Add%20) first. A maintainer will review the request, register the locale, and prepare its base translation files on Hosted Weblate. Once the language appears on Hosted Weblate, you can start translating it there. See the [language contributor guide](tools/i18n/README.md) for identifiers, validation, and promotion policy.
<!-- i18n-contribution:end -->

New user-visible text is never English-only: a string is not finished until it exists in every
packaged locale. All four validators must pass before any string change lands:

```bash
python tools/i18n/validate_strings.py
python tools/i18n/check_hardcoded_strings.py verify --bootstrap
python tools/i18n/gen_supported_locales.py check
python tools/i18n/check_text_overflow.py
```

## 🔢 Versioning

Core versions are **independent of the TV app's `v4.x` releases** and must never be confused with
them. Tags are prefixed — `core-1.0.0` — and pushing one publishes both modules from CI. The
**Release core** workflow (Actions tab → Run workflow) pushes that tag for you: it reads `coreVersion`
from `main` and refuses if the tag already exists or `CHANGELOG.md` has no section for it.

Every published version also gets a [**GitHub Release**](https://github.com/ahXN00/OwnTV_Core/releases),
and the order is deliberate: CI runs the full gate, publishes both artifacts to the Maven repository, waits
until they are served, and only then publishes the release. So a release exists only for a version that actually built and
shipped — and it is the release, not the tag, that opens the pull request moving each app onto the
new version. A tag whose tests fail stops there, with nothing downstream moved.

## 🤝 Contributing

Contributions, bug reports and ideas are welcome. Two things to know before opening a pull request:

- **Core never imports from an app.** The dependency arrow is one-way: app → `:player-core` →
  `:core`. If core needs something from the host, it takes a hook the app assigns.
- **Core stays UI-framework-neutral.** `compose-runtime` is the only Compose artifact allowed.
  Anything else makes core unusable from the mobile app.

## 🙏 Credits

<img src="extras/partner-logos/Weblate_logo.svg" alt="Weblate" width="200">

Core holds every string in the suite, and it speaks 29 languages because people translate it on
[**Weblate**](https://weblate.org/), which hosts the project free of charge for libre software.
Thank you to Weblate and to every translator who has given OwnTV their language.

<img src="extras/partner-logos/tmdb_logo.svg" alt="TMDB" width="200">

Movie & series metadata and trailers are provided by [TMDB](https://www.themoviedb.org/).
**This product uses the TMDB API but is not endorsed or certified by TMDB.**

<img src="extras/partner-logos/opensubtitles_logo.svg" alt="OpenSubtitles" width="200">

Subtitle search and downloads are powered by [OpenSubtitles](https://www.opensubtitles.com/).

<img src="extras/partner-logos/theintrodb_logo.svg" alt="TheIntroDB" height="120">

**Lyrics and album art** are provided by [LRCLIB](https://lrclib.net/), [MusicBrainz](https://musicbrainz.org/) and the [Cover Art Archive](https://coverartarchive.org/).

Skip times for intros, recaps, end credits and previews come from [TheIntroDB](https://theintrodb.org/),
a free database built by its community — anyone can add the times a title is still missing there. The
TheIntroDB logo is the project's own artwork, used unchanged under CC BY-SA 4.0.

### ▶️ Playback engines

[libmpv / mpv](https://mpv.io/) (FFmpeg), built for OwnTV by [OwnTV_libmpv](https://github.com/ahXN00/OwnTV_libmpv) from
[jarnedemeulemeester/libmpv-android](https://github.com/jarnedemeulemeester/libmpv-android) · [Media3 / ExoPlayer](https://developer.android.com/media/media3)

### 🧩 Built with

[Room](https://developer.android.com/jetpack/androidx/releases/room) ·
[Koin](https://insert-koin.io/) ·
[OkHttp](https://square.github.io/okhttp/) ·
[Kotlin Coroutines](https://kotlinlang.org/docs/coroutines-overview.html) ·
[WorkManager](https://developer.android.com/topic/libraries/architecture/workmanager) —
and the wider Kotlin / AndroidX open-source ecosystem. Thank you to all their maintainers. See each
project for its own license.

### 🎨 Brand

The lowercase **owntv** wordmark was designed for OwnTV by [@m3th0d93](https://github.com/m3th0d93)
in [issue #227](https://github.com/ahXN00/OwnTV/issues/227).

## ⚖️ Legal

OwnTV Core is media **player** infrastructure only. It ships with no channels, playlists,
subscriptions or content, and does not endorse or facilitate access to unauthorized streams. Users
of the apps built on it are solely responsible for the sources they add.

## 📄 License

Released under the **GNU General Public License v3.0 (GPLv3)** — see [LICENSE](LICENSE).

In short: you're free to use, study, modify and redistribute this library, including commercially —
but any redistributed version must also be licensed under GPLv3 and its source made available.

---

<sub>OwnTV is an open-source, player-only project, built with the help of AI.</sub>
