# OwnTV Core — Changelog

> Release notes: two parts per version — New features and Fixes. This file feeds the GitHub release body.
>
> **Rule: one line per commit — its subject as a bolded title and its hash, no descriptions.** Only
> commits users notice are listed (no library updates, lint, docs or changelog commits). Each version
> ends with **Closed:** (this repository's own issues and pull requests) and **Thanks:** (community
> contributors), each left out when empty. The detail is in the commit itself. Sections before
> core-1.0.72 keep their old form.


## core-1.0.74-rayge.57 — 2027-01-01

**Upstream core 1.0.74 merged into the fork — TMDB direct, go-back version, Hebrew, player work**

### ✨ New features

- **Upstream 1.0.74 merged into the fork** — film/series details straight from TMDB, Home TMDB rows, go back to the previous version, playlists own order, Hebrew; the fork's playback fixes kept

## core-1.0.74 — 2027-01-01

**Database v60 · Backup v31**

### ✨ New features

- **A sideways swipe in movies, episodes and catch-up can be switched off** `7eee1cf9`
- **Saved audio and subtitle choices can be counted and reset** `f91ce3d9`
- **Sports: a match offers the channel you used last time first** `719f4d47`
- **Recordings keep their programme's description, year, category, rating and episode** `71253840`
- **Film and series details come straight from TMDB, no longer through OwnTV's server** `96a90155`
- **Home can show TMDB's popular, top rated and new titles from your own playlists** `0d2596f1`
- **Teletext subtitles are listed by language when mpv plays the channel** `51142653`
- **A live channel knows how far it is behind live and can jump back** `07daad19`
- **Playlists can be put in your own order, and a category of your own can follow whole folders** `31f86fe9`
- **Go back to the previous version without losing data** `b743a4d8`
- **Popular, top rated and new titles are on Home by default** `27d23f8e`
- **Add league, and choose how early Find channels works** `ad839e74`
- **Hebrew is a shipped language** `e1af7725`
- **The exported error log says why the app was closed** `a341ba2b`
- **Now Trending and the other TMDB rows load fresh when TMDB is asked directly** `378ae190`

### 🐛 Fixes

- **First setup can take the profile and its PIN from another device** `ba914408`
- **Watch from start and rewind agree on how many days a channel keeps** `4d551e4c`
- **Multiview brings channels back after a break and moves the sound when a tile fails** `033a36df`
- **The next episode can start a new season on Stalker and Jellyfin** `e3497a97`
- **A recording cut short by a full drive can be watched and says why it ended** `e4ffa3cc`
- **Opening the file picker keeps a film from a locked category where it was** `59a56a8e`
- **A pause from the notification or a headset still counts when the app returns** `3653a609`
- **Playlist addresses hide the login even in the short form of an M3U link** `d1ed8d91`
- **A guide download that breaks off says so in the app's own words** `90432bf8`
- **The question before deleting a playlist says that its favorites and history go too** `eb48e54f`
- **Settings help says what the app really does, in every language** `4561279f`
- **A guide that stops before its first programme is loaded again instead of counting as done** `3a5a2102`
- **A guide address restored without its login says so instead of being asked for** `9c2d648c`
- **A guide refresh no longer loses programmes when the server answers badly** `89cf6fad`
- **Showing channel numbers and typing them are two separate choices** `70d98ec3`
- **Audio sync, pre-buffer and hardware decoding changed while something plays do the right thing** `8ac47be8`
- **A paused film no longer overwrites the place you reached on another device** `8a5e19f4`
- **Deleting a playlist also removes its favourites and history, and unused subtitles are cleaned up** `393f036f`
- **A backup without a password no longer holds your playlist login** `43fb3d41`
- **Pause while a film starts on ExoPlayer is kept, and Play during a zap leaves the old channel alone** `9f62b8ae`
- **An interrupted recording keeps the time it ended** `4c103de1`
- **A recording in a picked folder is named after what is inside it** `cf75b066`
- **4K channels with Dolby 5.1 no longer play too slowly when the app decodes the sound** `2a367c2e`
- **A live channel on mpv comes back by itself after a longer connection loss** `22077ac5`
- **Pause pressed while a catch-up programme's address is fetched is kept** `4c53686e`
- **A 4K channel that stutters after going back to full screen recovers** `ac6a8b81`
- **Next on a headset or media card changes the live channel, and Play/Pause buttons show Pause while loading** `9ae3ca07`
- **Pause pressed while a live channel is still opening is kept** `cb1cdfe8`
- **A stopped recording frees its channel at once, and an interrupted one on a server is kept** `498ecb1d`
- **DASH channels are recorded without holes, and a picture and sound pair is never lost** `21700551`
- **Timers follow a moved programme, downloads send the playlist's headers, and a folder is tested when picked** `a7ad4d56`
- **Retry tunes a live channel again as a whole, and Pause works while a channel or film still loads** `969411e6`
- **Recordings and rewind read HLS the same way, and recordings survive drops, FAT32 drives and separate sound** `b8296557`
- **Pause and rewind live: a channel opened twice at once shares one connection** `0aaa950b`
- **ExoPlayer live: volume, tracks and quality survive every restart, slow servers get time, one sound repair per channel** `c3a3abd1`
- **Rewind of a live channel goes on for streams that never flag their keyframes** `adee1713`
- **A radio channel opened from the muted preview plays at once** `64b7554c`
- **Sound only stays on when a channel moves to the other engine by itself** `f671e42d`
- **mpv, films and engine switches: surface, speed, pause and place stay right; playlist links, RTSP and Dolby Vision 7 play** `fba2f47d`
- **A rewind after a break in the stream shows how far behind live it really is** `09f657b5`
- **A recording to a Windows share survives a short loss of the network** `da282dd9`
- **Two recordings of one name keep their files in order on every system** `4c65155d`
- **A guide that never writes its closing tag is loaded once, not twice** `44792322`
- **A recording or downloaded episode opens in the player chosen for its section** `f31b19c6`
- **A restore never gives data to the wrong profile, guide or subtitle** `5063ded9`
- **Leaving a screen stops its download at once** `fa2b46dc`
- **A manual recording keeps its times when the clocks change** `9303c560`
- **Pausing a download that has just finished no longer marks it as paused** `5a736c62`
- **Downloaded subtitles and skip times stay with their own film** `257b930f`
- **"New in cinemas and on TV" no longer repeats the titles of Popular** `d2980079`
- **Auto-match asks first when two channel names differ by a word** `e4cbee41`
- **A Stalker portal whose redirect lacks its last slash connects** `c9fbeb7c`
- **Recordings: late DASH pieces, archives cut short, later joins, a file clock that starts at zero** `003a3287`
- **Series timers follow their episode, and the preview gives its connection to a recording** `0db078df`
- **A recording gets the only connection, and waiting for a channel shows the loading ring** `8709fbe0`
- **A channel blocked by a recording says so instead of "Couldn't play this channel"** `e7f845ea`
- **A lost connection is named as one, and a channel that stands still comes back by itself** `863988c1`
- **A 4K channel that keeps stuttering after full screen gets a new decoder** `f0cce935`
- **A recording whose channel set its clock back shows how long it ran** `77ef6346`
- **Rewind goes on smoothly across a piece the provider left out** `6c1769e9`
- **New in cinemas and on TV refreshes again when many titles match** `8016d72c`
- **Sport on your channels now leaves out talk shows and entries without a title** `595ba324`
- **A guide row keeps its next programmes when the provider does not answer** `8a0ec3a9`
- **Retrying a recording keeps the picture and sound it already has** `af2bb833`
- **A series timer takes over a changed title and description** `224a50cc`
- **Restoring a part of a backup says when a profile was left out** `af900a18`
- **Going back survives a power cut between its two file renames** `ff5f2618`
- **Multiview gives a tile's connection back before it asks for a new one** `aed0fb2e`
- **The Kurdish translation is complete** `44646de6`
- **The low zoom warning no longer names a key, and Arabic texts name the right side** `d077e489`
- **Guide rows keep finished programmes when the provider sends only coming ones** `b0676533`
- **Player errors on the phone speak of the device, not of the TV** `33c14d92`
- **Retry on a recording its server could not take keeps what was recorded** `0ec23075`

**Closed:** issues #121, #122, #123 · PRs #109, #111, #114, #115, #117, #124

**Thanks:** @Quad-Plex, @Claniel, @Zigoman, @AuthenticSm1les

## core-1.0.73-rayge.56 — 2026-12-20

**A rebuild no longer fakes "behind live", and a starving feed no longer trips the audio watchdog**

### 🐛 Fixes

- **The "behind live" figure after an audio-watchdog rebuild** — a rebuild reopens the saved copy at its live edge as the byte stream, but the figure was still mapped through the piece the playlist had started from: over a picture at the edge it read 53 s, then 82 s, then 114.7 s behind (S22, 10:39:52–10:41:53 PM), and the catch-up waited on a rejoin that was never needed. Such an open is now metered from its own anchor, like mpv's
- **The audio watchdog no longer rebuilds the player when the feed starves** — four audio underruns in 10 s during buffering said the sink was failing; on a draining feed the audio track runs dry for want of data. Underruns during buffering, and for 5 s after it, are no longer charged to the sink: six false rebuilds on the S22 (10:39:48–10:42:17 PM) each reopened the player with a second of buffer and stalled again

## core-1.0.73-rayge.55 — 2026-12-20

**One open at the tune — the seam is gone**

### 🐛 Fixes

- **A channel's saved copy no longer loads twice at the start** — ExoPlayer was handed the growing byte stream until a piece closed and then moved onto the playlist a second later (two opens, a seam between them). The loopback server now holds the playlist request for the second or two the first piece needs to close, so the tune has one open; the cost is a slightly later first picture

## core-1.0.73-rayge.53 — 2026-12-20

**The playback file is written even with the toggle off**

### 🐛 Fixes

- **The rolling log is no longer behind the diagnostics toggle** — the gate stayed off on a normal install, so the readable location added in .52 held nothing; the capped, redacted file is written always and only the logcat copy follows the setting

## core-1.0.73-rayge.52 — 2026-12-20

**The playback log lives where a tool can read it again**

### 🐛 Fixes

- **The diagnostics file is readable without tapping "Send to support"** — it was written to the app's internal directory, which a release build refuses to expose (`run-as` is refused on a non-debuggable package), so reading a live session always meant a report first; it now lands in the app's own external directory, same redacted lines, reachable over adb

## core-1.0.73-rayge.51 — 2026-12-20

**The saved copy offers its whole length to the player**

### 🐛 Fixes

- **A 15-minute rewind setting is 15 minutes of scrubbing, not 80 seconds** — the served document was capped at 40 segments, which on a healthy feed is ~82 s of a setting that promises 15 minutes (measured on the onn: 40 segments, head moving 1033 → 1059 in 55 s); the ring already trims itself to the rewind length, so the document now lists everything it still holds, with 600 segments kept only as a stop against a pathological list

## core-1.0.73-rayge.50 — 2026-12-20

**The copy's clock follows the window the player is reading**

### 🐛 Fixes

- **The behind-live figure stops standing still on a rolling copy** — the figure was the open's anchor plus the player's position, and the first segment that position is measured from slides forward every time the saved copy trims (measured on the onn: 40 segments, head 1033 → 1059 in 55 s), so the number froze and was withheld 148 times in five hours over a picture with 0 stalls; `TimeshiftSession.wallAt` now maps the position onto the piece under the playhead, walked over the window as it is served, and mpv keeps the old arithmetic because it reads one continuous stream
- **The same mapping answers the catch-up and the parked resume point** — both ask "what is on screen" of the same position, so a rejoin aims at the edge the picture is actually near instead of at a start that moved

## core-1.0.73-rayge.49 — 2026-12-19

**The behind-live figure can no longer be invented by a stopped position**

### 🐛 Fixes

- **A behind-live figure that grows on its own is withheld, not shown** — the saved copy's clock is its start plus the player's position, so a position that stops describing the picture turned a live 19-minute run into "6 min 33 s behind live" on the S22. After 6 s without 400 ms of net progress the figure is no longer published, the pill stops drawing rewind chrome, and one `meter:` line names it in the report
- **The judgement is net progress, never movement** — the broken position lurched ±2 s inside one piece, which passed every "did it move" test; a paused picture is exempt, because there the clock is supposed to grow

## core-1.0.73-rayge.48 — 2026-12-18

**Upstream 1.0.73, with the fork's live-recovery work still on top**

### ✨ New features

- **Everything in upstream 1.0.73** — SMB and WebDAV servers, the Files section and music player, per-section watch history, skip intro/recap/credits, the phone player's swipes and Free frame timing

### 🐛 Fixes

- **The fork's live player, unchanged through the merge** — a starved stall rewinds the saved copy 10 s instead of waiting out the watchdog, the catch-up rejoins 8 s behind the edge, a stream never opens on a torn piece, and the timeshift ring is served as an HLS playlist so ExoPlayer can seek inside it
- **A manifest update check keeps its retry** — upstream's 5xx retry now also covers the fork's GitHub fallback path

## core-1.0.73 — 2026-12-18

**Database v58 · Backup v30**

### ✨ New features

- **SMB and WebDAV servers for Files, downloads and recordings; mpv engine hardening** `8f34186f`
- **Local files, Jellyfin and WebDAV: Files section, music player, server downloads** `8ddf95c3`
- **Watch history per section: Live TV, Movies and Series switches** `390a01d2`
- **Phone player swipes: translations, Translators notes, changelog place** `c0c9c223`
- **Save watch history: one check, Continue watching follows it, translations** `efee4b6b`
- **Skip button "First 30 seconds"; "Rotate screen" string for the phone player** `6a8b828b`
- **Add player swipe settings: sideways zap in Live TV, swipe-down action, brightness/volume swipe toggle** `f984f69b`
- **Add a per-profile Save watch history setting** `437df4b8`
- **Skip intro, recap, end credits and preview from TheIntroDB (core-1.0.73)** `283e783b`

### 🐛 Fixes

- **Pin libmpv 2026.12.1** `8a4d1fc4`
- **The error screen names the player that failed** `297c64e0`
- **Fix the upgrade from database v7 or older ("no such column: nameKey")** `4a95cbec`
- **Phase 2: one SMB connection per file, "file no longer on the server", Free frame timing, mpv surface checks** `eeb4f6d0`
- **Phase 1: servers, recordings, film details, guide ids, Sports and setup fixes** `2a814502`
- **Metadata: keep hyphenated upper-case titles, strip en-dash and no-break-space prefixes** `5eaaf42d`
- **Support phone media panels that send track skips for standalone playback** `4ff07a9a`
- **Expose active Media3 tunneling to the audio menus** `0ec0bc1e`
- **Wait for local engine release before handing live playback to another device** `a88d8493`
- **Cancel interruption resume on a new title, user playback or an explicit pause** `5e8a9277`
- **Explain SDR, custom DNS and tunneled audio timing in every packaged language** `0ae273d6`
- **Classify per-output audio latency as device-specific** `7ef352ec`
- **Scope saved zoom and volume resets to the active profile and clarify shared audio sync** `3702a6fc`
- **Metadata: fall back to English overview from TMDB translations** `2fb81d12`
- **Metadata: strip hyphenated colon/pipe prefixes in TitleNormalizer** `a766073f`
- **Live TV, timeshift and DRM fixes; All channels rule; XZ guides** `b251de18`
- **Open the LAN auto-sync listener while a VPN is the default network** `43145ff9`
- **Pin libmpv 2026.12.0** `f2d114f8`
- **Continue chip: skip history of deleted items; i18n literal records** `2afea28f`
- **Pause and rewind: decrypt AES-128 HLS as it is saved** `bef4f93c`
- **Catch-up keeps its programme's length on the scrub bar** `0453d0aa`
- **Catch-up opens on the direct hardware path; software is learned per channel** `e4a4f456`
- **Surround failsafe: a deinterlaced stream is not a runaway** `0e20420b`
- **Live TV: a cached now/next is not used once its programme has ended** `fdd73589`
- **Stalker: send the episode number with a film-catalogue episode's file** `24fff114`
- **Stalker: link only a film's own file, by its file id; ask again on 429; sync waits on Retry-After 0** `c5d761e5`
- **Stalker: ask again when the portal throttles the request that starts playback** `28159eab`
- **Stalker: link a film or episode by its file id, not the file's storage URL** `31cd80f5`
- **Stalker film files, Kodi drm lines, shortcut actions, sync and update fixes** `59307b71`
- **Translations from Weblate (sv)** `79eed658`

**Closed:** issues #94 · PRs #95, #98, #99, #100, #101, #102, #104, #105, #107, #108, #110
**Thanks:** @Pax24fr, @Zokii0, @imom39a, @Nyx787, @usameje

## core-1.0.72-rayge.43 — 2026-12-14

- **Upstream 1.0.72 merged in: Flussonic catch-up with a VOD playlist and a fallback, "Prefer HLS for catch-up", episode pictures, D-pad Up/Down in the live player, category locks that survive a Merge restore, Force 20:9**
- **Ukrainian and Central Kurdish added**
- **Database 53 → 57: the per-item A/V delay now lives only in `playback_quirks`, and names are indexed in every alphabet**

## core-1.0.72-rayge.42 — 2026-12-13

- **A player rebuild reopens at the live edge instead of the stored piece it last played**

## core-1.0.72-rayge.41 — 2026-12-10

### 🐛 Fixes

- **The probe line reports the worst connect and how many were slow, not only the median**
- **A copy that went backwards is reported as the provider re-anchoring the stream**

## core-1.0.72-rayge.40 — 2026-12-10

### 🐛 Fixes

- **A rejoin only cuts the picture when it gains at least four seconds**
- **A stream that ran dry on a healthy link is named by the bytes pulled, not by the radio**
- **A report no longer prints an old install's crash stack as if it were this build's**

## core-1.0.72-rayge.39 — 2026-12-10

### 🐛 Fixes

- **A stall no longer rewinds into the piece the copy already ran dry at**
- **The playback report gives each session its own verdict, with its own cause**
- **The report reads the bytes the copy received, and names a stream that ran dry while the link held**

## core-1.0.72-rayge.38 — 2026-12-10

### 🐛 Fixes

- **The playback report stops calling a healthy stream "below realtime"**
- **The report's verdict reads the read-ahead floor and the radio, and names the connection only when one of them failed**

## core-1.0.72-rayge.34 — 2026-12-08

### ✨ New

- **The playback report has one builder.** Export and "Send to support" write byte-identical reports.

## core-1.0.72-rayge.33 — 2026-12-08

### 🐛 Fixes

- **A hole in the saved copy is reported, not silent.** A picture that walks over a gap the feed left behind says how many seconds it skipped.
- **The rewind offset re-anchors the moment the picture leaps it.** The badge and rewind bar stop claiming a rewind a hole has already eaten.
- **The playback report counts holes, and no longer calls them "never rejoined".**

## core-1.0.72-rayge.32 — 2026-12-05

### 🐛 Fixes

- **A short feed gap costs a short rewind: 10 s first, escalating to 20 s only if the feed dies again within 90 s.**
- **A rejoin to the live edge is limited to one a minute, so a stall is one jump, not a storm.**

## core-1.0.72-rayge.31 — 2026-12-04

### 🐛 Fixes

- **One honest live edge.** The rewind counter clamps the copy's edge to the wall clock, so the player's badge, the report and the catch-up gate quote the same "behind live".

## core-1.0.72-rayge.30 — 2026-12-04

### 🐛 Fixes

- **The catch-up holds after a rejoin instead of ending.** A picture that lands 8 s behind a copy whose edge then sprints is re-aimed on the next pass.
- **The report no longer blames the provider off the copy line.** A verdict needs the read-ahead floor, not the copy rate.

## core-1.0.72-rayge.29 — 2026-12-03

### 🐛 Fixes

- **A rejoin keeps following the live edge while the copy keeps skipping ahead, and waits out a burst instead of aiming at it**

## core-1.0.72-rayge.28 — 2026-12-03

### 🐛 Fixes

- **The catch-up stays armed while the saved copy is still frozen, and rejoins once it delivers again**

## core-1.0.72-rayge.22 — 2026-12-02

### 🐛 Fixes

- **The report's frozen time counts to the picture coming back, from either engine**
- **A freeze is only blamed on the feed when a copy sample was taken at the time**
- **The export writes one report file instead of a numbered pile**
- **A saved copy whose first connection fails is retried once before the channel plays direct**
- **mpv gets one more open of the same address before the ladder gives up on the channel**
- **The report names the decoder, its resolution and the minimum picture in hand**
- **Steady health ticks are thinned so a long session keeps its own opening**
- **The saved copy counts every byte it pulled**

## core-1.0.72-rayge.21 — 2026-12-01

### 🐛 Fixes

- **The report's session window is a real time range, not the first eight characters twice**
- **A clean run with slow early samples no longer reads as a contradiction**

## core-1.0.72-rayge.20 — 2026-12-01

### 🐛 Fixes

- **The report's frozen-time total counts from the stall, not from the reopen**

## core-1.0.72-rayge.19 — 2026-12-01

### ✨ New features

- **The playback report names its core, the phone and what was playing**
- **The report ends with a verdict: stalls, frozen seconds and the feed's realtime rate**
- **Timeshift failures reach the report, not only Logcat**

## core-1.0.72-rayge.17 — 2026-11-27

### 🐛 Fixes

- **Timeshift says why a channel cannot be saved — reason in More → Error log**
- **Buffer floor is 384 MB, so a nearly full device gets a shorter rewind instead of none**
- **The daily sync window survives a settings backup and restore**

## core-1.0.72-rayge.16 — 2026-11-21

### 🐛 Fixes

- **The engine chip no longer says MPV before the stream starts on ExoPlayer**
- **A decoder that gives up no longer rewinds the saved copy over and over**

## core-1.0.72-rayge.15 — 2026-11-20

### ✨ New features

- **Daily sync window — refresh every source together, once a day**
## core-1.0.72 — 2026-11-22

**Database v57 · Backup v28**

### ✨ New features

- **Episodes keep the provider's own picture (database v57)** `5a131a04`
- **Player buttons: what D-pad Up/Down do in the live player** `ed06cbac`
- **"Archive" in every language; "Prefer HLS for catch-up" on M3U imports** `854bdb14`
- **Unicode search and A-Z, per-profile sizes and searches, subtitles from a folder, migration screen** `0d6d95ef`
- **Catch-up decoding, Prefer HLS for catch-up, college sports, standings per sport, full Central Kurdish** `66296747`
- **Add Ukrainian (99.9% translated)** `4045bcd1`
- **Add Central Kurdish (99.9% translated)** `f9726310`
- **TV Guide category memory, Central Kurdish catalogue, phone lock strings, fixed sort on Favorites/History** `9c5f55e7`
- **Remember the TV Guide's own category per profile** `7275cd1b`

### 🐛 Fixes

- **Category locks survive a Merge restore and local sync; Force 20:9 zoom** `2f5ff536`
- **Guide: the "ids don't match" notice says how to fix it** `df645a0f`
- **Catch-up: mpv → ExoPlayer switch restarts the archive at its beginning** `d3f4cf68`
- **Catch-up guide fill for stale feeds; ExoPlayer's no-frame rescue no longer moves mpv to software** `f90a3104`
- **Guide matches: one core entry point; re-sync the feed when the cache cannot fill the match** `03fe4221`
- **Flussonic catch-up: VOD playlist only with "Prefer HLS for catch-up", MPEG-TS fallback** `5434369c`
- **Catch-up on Flussonic: play a finished programme from its VOD playlist** `7d7dedb1`
- **Translations from Weblate (fr)** `eafa4216`
- **Translations from Weblate (uk)** `ccbecbd6`
- **Catch-up: reopen a frame-dropping programme on the direct path; decoder in the report** `8d3dea0f`
- **Translations from Weblate (ckb,uk)** `5e46d014`
- **Prefer SDR on mpv; HEVC and catch-up timing measured** `47555fe6`
- **Playback engine tests, mpv events on the main thread, stuck-film hand-over fix** `239b0634`
- **Live TV: app hidden on the TV, network back, mpv hand-back, provider lessons kept** `9b9b4e02`
- **Playback edge fixes: tune races, timeshift cancel and replay, stale engine callbacks** `458e286f`

**Closed:** issues #82 · PRs #85, #86, #90, #91, #93
**Thanks:** @Quad-Plex, @Pax24fr, @Sekator778

## core-1.0.71 — 2026-11-09

### ✨ New features

- **🔎 Sports: competitions are found by every name they go by — F1, EPL, La Liga, Formel 1 and more**
- **🎚️ "Show likely channels" in a match page's filter**
- **🎬 Player: title art for the film or show playing, and a 4K check for the badge**
- **⏺️ Recordings: every "Record every showing" rule, with its channel logo, for a list with Stop**

### 🐛 Fixes

- **🏁 Sports: Formula 1 no longer matches Formula E, Ligue 1 no longer Ligue 2, Bundesliga no longer 2. Bundesliga**
- **🏆 Sports: a competition inside a longer name no longer counts (Indian Premier League, CAF Champions League)**
- **📺 Sports: a broadcaster's unrelated channels are no longer "likely" (Apple TV+ Series)**
- **🏎️ Sports: a finished race is matched by its competition, not its first two drivers**
- **📥 Xtream import no longer fails with "Expected a string but was BOOLEAN" (TV #349)**
- **📐 Fit: films use the display shape on both engines, so anamorphic wide films are no longer stretched (TV #347)**

## core-1.0.70 — 2026-11-07

**Database v53 · Backup v26 · Backup: two new playlist fields, each profile's last categories, Settings lock PINs · Moved items keep their place**

### ✨ New features

- **🏆 Sports: 54 more leagues, with Volleyball and Lacrosse**
- **📅 Sports calendar: every followed league's month, saved on the device**
- **🏁 Driver, constructor and tennis rankings**
- **👕 Team pages: fixtures and results, cups included**
- **🗂️ League cards: leader and next match**
- **🔄 Calendar refresh setting**
- **✨ Clean channel names, per playlist** (community PR #46 by @Kevsosmooth)
- **🔢 M3U playlists without channel numbers are numbered in playlist order** (community PR #43 by @Kevsosmooth)
- **🎬 M3U entries that point at a video file go to Movies** (community PR #45 by @Kevsosmooth)
- **📋 Guide priority follows the EPG Sources order** (community PR #38 by @Kevsosmooth)
- **🔎 A guide whose channels match none of the playlist's says so** (community PR #58 by @arch-fan)
- **🎛️ Player buttons: hold OK, short OK, swap channel up/down, number keys** (community PR #48 by @Kevsosmooth)
- **🚀 Start on the last channel in the TV Guide or Live TV** (community PR #49 by @Kevsosmooth)
- **🏷️ Menu labels: off, when focused or always** (community PR #41 by @Kevsosmooth)
- **🎤 Voice search** (community PR #42 by @Kevsosmooth)
- **🔒 Lock a category with its own category lock PIN** (community PR #37 by @Kevsosmooth)
- **🔐 Settings lock: a PIN of its own per profile, optionally for long-press changes too** (community PR #47 by @Kevsosmooth)
- **🛡️ Protected profiles: new profiles, backups, restores and profile edits respect profile and Settings locks**
- **🔀 Restore: a profile with the same name asks Merge, Replace or Keep both**
- **👤 Local sync syncs the profile in use with the one in use on the other device**
- **🔁 Local auto-sync: paired devices keep each other in step by themselves, with what each one allows** (community PR #56 by @igebara)
- **👂 Keep auto-sync listening, as a switch (off by default)**
- **🪟 Picture-in-picture when leaving the app** (community PR #39 by @Kevsosmooth)
- **🔑 Stalker portals: an optional username and password**
- **⌨️ Key hints for the Sports Calendar and Leagues tabs**
- **📚 Home says the library is still loading while a large playlist fills in** (community PR #72 by @DevenP)
- **👁️ Long-press menus: hide actions, and the default order matches the menus**
- **📺 Hide All channels or Catch-up from the Live TV categories** (community PR #73 by @sarmadsoomro)
- **⬇️ Allow downloads per profile; a whole show or season asks first with the episode count**
- **📅 Catch-up channels get their past days in the guide from the provider's archive** (community PRs #64 by @Zangetsu-Sama and TV #324)
- **⏮️ "Start of the programme" first in "Go back to…"** (community PRs #65 by @Zangetsu-Sama and TV #326)
- **🎞️ Auto frame rate: separate switches for films and series, and Live TV (TV #318)**
- **🔓 Ignore connection limit, per playlist (TV #244)**
- **🔀 Sources: the other versions of the channel playing** (idea from community PR TV #317 by @Aaronnn17)
- **🔁 Auto start on boot and on wake-up: strings in every language** (community PR #40 by @Kevsosmooth)
- **📱 Edit a playlist from a browser on another device (TV #250)**
- **👤 Each profile remembers its own last category and channel**
- **🧭 TV Guide follows Live TV's category, as a switch (off by default)** (community PR TV #325 by @Zangetsu-Sama)
- **📺 Live TV restores the remembered category once its list has loaded, and only a category you pick is remembered** (community PR TV #325 by @Zangetsu-Sama)
- **👆 OK previews first: one switch for Live TV, one for the TV Guide (TV #344)**
- **📄 Program details: schedule rows carry their programme (TV #345)**
- **📄 Program details page: a channel's day with whole descriptions and details**

### 🐛 Fixes

- **Cups no longer fetch a table they never have**
- **🗑️ Delete confirmation strings for downloads and recordings**
- **↕️ A Move keeps only the moved items' positions; A–Z sorts everything else (TV #312)**
- **🔁 Older saved list orders are dropped once, Favorites kept**
- **TV guide sync up to 14× faster: adding a guide takes minutes, not a quarter of an hour**
- **M3U entries the playlist now tags as films or series leave Live TV** (community PR #36 by @Kevsosmooth)
- **M3U download retried once after a dropped connection** (community PR #44 by @Kevsosmooth)
- **Playlist re-sync keeps titles in the provider's order; an unchanged re-sync is about 4× faster**
- **Smaller database: seven redundant catalogue indexes dropped**
- **Faster playlist import: title tags read only when present**
- **Guide re-sync looks up what it already has in one read**
- **Catch-up works with `${(b)…}` / `${(e)…}` templates** (community PR #53 by @sarmadsoomro)
- **Xtream passwords with special characters play; short Xtream links and Stalker MACs masked in logs** (community PR #54 by @sarmadsoomro)
- **Settings search: a hint while nothing is typed**
- **Stalker re-sync no longer rewrites every live channel**
- **An Xtream playlist with a refused password says so instead of syncing empty**
- **A refused login answered with HTTP 513 shows the wrong-password message**
- **A changed password, server, username or MAC re-syncs the playlist on save**
- **Restore leaves Xtream playlists without a password unsynced and names them**
- **A new playlist with a name already in use is numbered: "My IPTV 2"**
- **Renamed channels, films and series keep their name on Home and in Continue**
- **Stalker portals behind a redirect to another host stay signed in**
- **Stalker posters sent as server paths load**
- **Stalker sync slows down on portals that refuse parallel requests, remembers it per playlist and loses no page; fast portals keep full speed**
- **Stalker series listed among the films go to Series when the portal has no series section**
- **Playlist rows show the full catalogue once the background download finishes**
- **📞 Phone: a notification sound only turns the sound down; calls, WhatsApp included, pause and resume**
- **🔁 Live TV: a decoder that fails to start is rebuilt up to three times within "Give up after" (TV #321)**
- **🍎 FairPlay entries: inline keys play as ClearKey; real FairPlay says it cannot play on Android**
- **🎨 Dolby Vision profile 5 on mpv opens the device's Dolby Vision decoder (libmpv 2026.11.0, TV #313)**
- **🏀 League cards in basketball, NFL and baseball lead with the best record**
- **Background catalogue download keeps going after a pause; an unfinished category loads when opened** (community PR #68 by @DevenP)
- **Background catalogue download resumes a minute after playback stops (#70)**
- **Films tagged " - CAM" find their poster** (community PR #69 by @DevenP)
- **Stalker series filed under films get their episodes** (community PR #67 by @DevenP)
- **The loading note counts only the playlist Home shows**
- **A phone with no app to save a backup file is told so**
- **Re-test measures the connection limit on Xtream, and the next sync keeps it (TV #244)**
- **Series whose episodes carry two dates load their episodes again (TV #342)** (community PR #78 by @maikelmj94-cpu)
- **A guide download cut off midway no longer deletes the rest of the guide**
- **An offline channel no longer stops a redirecting panel from opening its other channels as HLS** (community PR #76 by @SirKitboard)
- **mpv opens a channel whose .ts address is really an HLS playlist in seconds, not after the 10 s timeout** (community PR #77 by @SirKitboard)
- **Live comes back at the live edge when the TV is switched off and on, and after a pause of over a minute (TV #343)**

## core-1.0.69 — 2026-10-21

### ✨ New features

- **🎚️ FFmpeg audio for ExoPlayer, as a switch (off by default)**
- **💡 A hint to try MPV when a live channel keeps dropping frames**
- **🌗 Prefer SDR when a stream offers both (replaces the HDR switch)**
- **🎧 Audio delay for each output: HDMI, soundbar, Bluetooth, speakers, headphones**
- **🎬 mpv engine 2026.10.4**

### 🐛 Fixes

- **A saved channel plays again after the TV wakes from standby**
- **A live channel ExoPlayer can only show as a slideshow moves to mpv by itself**
- **Full frame rate on mpv after zapping from a 25 fps channel**
- **H.264 catch-up stays on hardware decoding on mpv**
- **Catch-up no longer stays on software decoding for two weeks after one stalled open**
- **Settings hints point to the right menu, in every language**
- **Live H.264 channels no longer freeze or drop frames on some TVs**
- **FFmpeg decodes audio only when the TV has no decoder for it**
- **A frozen live picture gets a new decoder and surface before mpv takes over**
- **Live video never starts on a stand-in surface**
- **Auto frame rate tells 59.94, 29.97 and 23.976 from 60, 30 and 24**
- **Auto frame rate works for films that do not state their frame rate**
- **Hardware decoding changed in Settings reaches Live TV without a restart**
- **No sound or picture left playing under a live error screen**
- **"Software decoding above 1080p" is obeyed on Live TV**
- **mpv resumes a film in one step, to the millisecond**
- **mpv waits for 2 seconds of live video before resuming after a stall**
- **TV speakers get stereo from mpv on Android 12 and older**
- **ExoPlayer plays its audio as a movie, like the rest of the app**
- **Lighter playback logging, with mpv's frame counters in the report**
- **Switching channels on mpv no longer holds up the screen**
- **Each playlist keeps its own category order**
- **A re-sync with many custom-category items finishes, instead of locking the database**

## core-1.0.68 — 2026-10-17

**Database v49 · Backup v25 · Breaking (glass settings)**

### ✨ New features

- **🏆 Sports Hub: live scores, fixtures and match details from ESPN, with the channels in your guide that show each match**
- **🔎 Find channels for a match, from 30 minutes before kick-off to 30 minutes after the end**
- **📺 Broadcasts: who shows a match, from your guide and from ESPN**
- **🔁 Sports data rebuilt on a schedule you choose, or by hand**
- **⭐ My teams, followed leagues, and your own order of sports and leagues**
- **🔔 Goal alerts and match reminders**
- **🏠 Sports row on Home**
- **🕒 Catch-up time zone "Automatic": the Xtream panel's own zone**
- **▶️ External player starts a film or episode where you left it**
- **🎞️ Film buffer follows the seconds you choose (#31)**
- **⚡ Faster zapping on one-session panels (#32)**

### 🐛 Fixes

- **🌍 Channel names written "UK: …" or "IT: …" are read as their country, like "UK| …"**
- **🧹 Sports leaves out playlist divider rows and other matches' event channels**
- **📺 Xtream series no longer lose every episode over one oddly written field**
- **💬 A series whose episode list the provider refused says why instead of "No episodes"**
- **📡 Pause and rewind live TV: a channel comes back by itself after a network outage**
- **▶️ External player picker offers Always again, so one player can be the default**
- **📺 Live TV falls back from mpv to ExoPlayer and gives up on time again**
- **🔊 Opening a previewed channel keeps its volume; unmute returns to the level before**
- **🔈 Changing sound settings during a film on ExoPlayer no longer starts a second copy**
- **🗣️ Audio language and the episode queue survive a reload and the screensaver**
- **🚫 A dead film link shows its error in seconds**
- **📱 Films on mpv keep playing with the phone's screen off**
- **⏪ M3U catch-up: every Kodi/TiviMate placeholder, catch-up-correction and timeshift="N"**
- **⏱️ Xtream rewind counter matches the clock in the picture**
- **🔁 Stalker catch-up Retry gets a fresh link; catch-up remembers player and zoom per channel**
- **🧩 Pause-and-rewind no longer skips segments with signed links**
- **🧠 Memory-pressure trim works on Android 14 and newer**
- **🏷️ Categories keep their country ("UK|") when a list mixes countries**
- **🔁 Retry works after a live channel gives up**
- **👤 "Account already in use" says so, instead of loading forever on a film**
- **🔢 First Xtream import counts a film listed in two categories once**
- **🪟 Glass keeps only on/off and opacity; the old fine-tuning settings are gone**

## core-1.0.67 — 2026-10-12

**Database v48**

### ✨ New features

- **🔐 ClearKey channels whose playlist carries the key itself play**
- **🔎 Search filter buttons: Live TV, TV Shows, Movies, Series**
- **🎞️ Software decoding above 1080p (Video player switch)**
- **⚡ Faster downloads over several connections**
- **💬 A failed download says why**
- **📺 Watch or keep downloading on a one-stream playlist**
- **🗂️ Downloads and recordings whose file is gone say "File missing"**
- **🌍 Basque**

### 🐛 Fixes

- **🔑 A backup that can't be opened no longer asks again for a password that was right**
- **📲 A backup cut off on its way from the phone is refused instead of failing as a wrong password**
- **💾 Opening a large backup needs less memory**
- **🔗 A provider's get.php M3U link is added as Xtream, so movies and series land in their own sections (#238)**
- **🧽 M3U links copied from a web page with "&amp;" work**
- **📺 Shows with a Season 0 load all their episodes on Xtream**
- **📂 Xtream seasons sent in other layouts no longer lose their episodes**
- **🔢 Xtream episodes with no number are numbered in order instead of all showing E0**
- **🔁 A show's episode list retries once when the provider drops the connection**
- **▶️ Play on a new show starts at Season 1 Episode 1; Specials come after the last season**
- **🔤 M3U episodes named "Season 1 Episode 5", "S2019E05" or with four-digit episode numbers are recognised**
- **🧾 One translation-readiness issue per language instead of a new one each day**
- **💾 Big downloads to a FAT32 USB stick fail with a clear reason**

## core-1.0.66 — 2026-10-10

### ✨ New features

- **🔊 ExoPlayer plays DTS, TrueHD, MP2 and other sound the TV can't decode (FFmpeg from the mpv engine)**

### 🐛 Fixes

- **🎧 "Stereo only" now sends two channels on ExoPlayer too**
- **📺 Channels whose sound exceeds what the decoder advertises stay on ExoPlayer instead of moving to mpv**
- **🔇 A film whose sound ExoPlayer can't play goes to mpv instead of playing silent**
- **🔈 Sound switches between passthrough and decoding when a soundbar wakes up mid-play**
- **📊 Stream info shows a film's real bitrate on ExoPlayer instead of 0 Mbps**
- **⏱️ Live latency Low / Stable / Custom now takes effect on mpv**
- **🔊 mpv sends only the surround layouts the TV or receiver really plays**
- **⏳ "Pre-buffer" no longer makes mpv restart a channel that is still filling up**
- **📡 mpv gives up on a dead live connection in 10 s instead of 60, and retries a busy panel (458) without a black screen**
- **🌙 Night mode's limiter on mpv stops just below full scale**
- **📺 Live DASH channels keep their picture through a short outage**
- **🎬 ExoPlayer finds DTS in Blu-ray (.m2ts) files and plays TS channels without access-unit markers**
- **📱 Background playback keeps Wi-Fi awake while ExoPlayer plays**
- **⏯️ The remote's Play/Pause key works when the TV sends only the key release**
- **🔎 Search finds "Spider-Man" from "Spider-M" and lists every match, not the first 40**

## core-1.0.65 — 2026-10-09

### ✨ New features

- **🔄 "Stream interrupted. Reconnecting…" while a live channel recovers by itself** (community PR #13 by @tvdev-android)
- **↩️ Strings for restoring a category, or the playlists shown, to the playlist default** (community PR #11 by @tvdev-android)
- **⏭️ Strings for the phone player's next / previous channel in list buttons**
- **🔄 Auto refresh of playlists and guides shared by both apps**
- **⚠️ String for the first-run restore warning when Sources is unticked**
- **📊 Latest episode progress per series, for series poster progress bars**
- **🎞️ Guide video preview setting, kept in backups**
- **📋 Strings and the Catch-up list for the player's Stage channel, history and category lists**
- **⭐ Favourite movies and series rows for Home**
- **🔎 Programme search by title, the On TV group in Search**
- **⏰ Schedule a recording by day and time on any channel, guide or not (#2)**
- **🎞️ mpv engine 2026.10.2**

### 🐛 Fixes

- **⏺️ Recordings of channels served as a quality list (master playlist) or AES-128 HLS now record the programme (#243)**
- **📡 Live channels keep the last picture through a network outage and come back by themselves** (community PRs #12, #13, #17 by @tvdev-android)
- **⏱️ A live reconnect no longer stalls behind a slow connection or DNS lookup** (community PR #14 by @tvdev-android)
- **🎞️ A live channel ExoPlayer can't decode after it started playing moves to the other player** (community PR #20 by @tvdev-android)
- **🔌 A live channel whose server stops answering mid-stream reconnects in seconds** (community PR #20 by @tvdev-android)
- **📺 4K channels saved by Pause and rewind play on ExoPlayer again instead of losing the picture**
- **⚡ Opening a channel from its preview no longer shows a black screen first** (community PR #19 by @tvdev-android)
- **⏩ Channels with a pre-buffer start faster** (community PR #19 by @tvdev-android)
- **🔊 Surround sound is no longer turned off by a muted preview** (community PR #21 by @tvdev-android)
- **🔐 Stalker portals that reject a device as a "Device conflict" are retried with the box model** (community PR #22 by @atlasafford)
- **🎬 An automatic playlist or guide refresh waits until playback stops**
- **💾 A first-run backup restore opens the app only once everything is restored**
- **🔄 Restored playlists download straight away after a restore**
- **⏪ H.264 catch-up and films are no longer mistaken for video the hardware decoder can't play**
- **🔁 Retrying a catch-up, or coming back to the app during one, keeps playing it as catch-up**
- **🖼️ A catch-up that loses its picture recovers in seconds instead of staying black**
- **🧊 Catch-up no longer freezes on its first frame on TVs with a Realtek chip**
- **🎞️ Catch-up uses the hardware decoder again instead of falling back to software (#229)**
- **📡 A catch-up of a programme still on air switches to live when the provider stops sending**
- **⏱️ A short rewind on a catch-up channel no longer asks for a recording that doesn't exist yet**
- **🏷️ Film and series headlines without a leading provider tag such as "|MULTI|"**

## core-1.0.64 — 2026-10-04

### 🐛 Fixes

- **🧭 The TV rail no longer widens on focus unless you turn it on**

## core-1.0.63 — 2026-10-04

### 🐛 Fixes

- **▶️ Play in external player finds VLC and MX Player on Android 11 and newer**

## core-1.0.62 — 2026-10-03

**Database v47 · Backup v24 · Breaking**

### ✨ New features

- **🎨 Everything the new TV interface needs: settings, texts in every language, backgrounds, the Pixel icon and the owntv wordmark**
- **⏪ Setting for resuming a saved channel: ask, always or never**
- **🗂️ Remove a channel from a custom category**
- **🎞️ mpv engine 2026.10.0**

### 🐛 Fixes

- **⚡ Faster channel switching on providers that mix HLS and TS channels**
- **📼 Catch-up that shows no picture tries the second player instead of a wrong fast-start error (#229)**
- **🗂️ Hiding a provider category no longer empties custom categories, Favorites or History**

## core-1.0.61 — 2026-09-26

### 🐛 Fixes

- **📐 Category panel can go down to 10% when there are only two columns**
- **🌐 French low-zoom warning synced with Weblate**

## core-1.0.60 — 2026-09-26

### 🐛 Fixes

- **🔒 Playlists on servers with the newest Let's Encrypt certificates import again (#208)**

## core-1.0.59 — 2026-09-26

**Breaking**

### ✨ New features

- **🖼️ Match EPG brings the guide's logo, with an "Include guide logos" choice**
- **⚙️ Video player settings in smaller categories**

### 🐛 Fixes

- **💾 A removed USB stick no longer stops downloads**
- **📺 Channel logos on the Android TV home row are no longer cropped** (community PR #6 by @quangtruongnb)
- **📃 Playlists saved with a byte-order mark keep their EPG address** (community PR #7 by @Sekator778)
- **🔤 The EPG logo setting works on the phone**

## core-1.0.58 — 2026-09-26

**Database v46 · Backup v24 · Breaking**

### ✨ New features

- **📺 One live tuner shared by both apps**
- **⏸️ Pause and rewind live TV on channels without catch-up**
- **⏮️ Previous channel**
- **🎬 OwnTV's own mpv engine**
- **🔊 One volume scale on every player, night mode, volume leveling and a passthrough switch**
- **🖼️ Maximum video quality and tunneled playback**
- **🌐 Preferred audio and subtitle language per profile, 50 languages and "Original language"**
- **📶 Film buffer, network timeout and reconnect attempts**
- **😴 Sleep timer**
- **🧠 The player remembers engine choices, sound-only channels and audio delays per stream**
- **🎨 Eight app icons and logos, one switcher**

### 🐛 Fixes

- **🔄 "Restart now" reopens the app after an icon change**

## core-1.0.57 — 2026-09-21

### 🐛 Fixes

- **🗓️ An empty guide source says so instead of spinning for minutes**

## core-1.0.56 — 2026-09-21

### 🐛 Fixes

- **💥 The app would not open after upgrading from database v40**

## core-1.0.55 — 2026-09-21

### ✨ New features

- **⏺️ DASH channels can be recorded**
- **🎞️ Films and episodes show a Format row**

### 🐛 Fixes

- **🔁 An unprotected DASH channel no longer loops into a reconnect storm**
- **⏺️ An interrupted recording is finished on the next run**

## core-1.0.54 — 2026-09-21

### ✨ New features

- **▶️ DASH channels play**
- **🔗 A last-resort address for an Xtream channel that will not open**

### 🐛 Fixes

- **ℹ️ Stream info no longer reports DASH channels as MPEG-TS**
- **🔒 Recording a DRM channel is refused instead of attempted**

## core-1.0.53 — 2026-09-20

### ✨ New features

- **🎬 A layout choice for Movies & Series**
- **📐 The Cinematic detail block's height is its own setting**

## core-1.0.52 — 2026-09-20

### 🐛 Fixes

- **🗓️ A guide sync can finish with the screen off, and no longer restarts from zero**
- **🔄 Local sync hands out a key that opens its own backup**
- **💾 The first-run restore reports what it restored**

## core-1.0.51 — 2026-09-20

### 🐛 Fixes

- **💥 EPG sync, unfavourite, clear history and backup restore work again**
- **💾 Restoring a backup is no longer treated as a sync merge**

## core-1.0.50 — 2026-09-19

### ✨ New features

- **👁️ A watch session says when it opens and closes**

## core-1.0.49 — 2026-09-19

### ✨ New features

- **📦 SQLite now ships inside the app**

### 🐛 Fixes

- **⚡ A re-sync no longer rewrites rows that only moved**
- **⏩ The catalogue sync yields to playback**
- **📶 The stream-limit measurement no longer slows setup**
- **⚠️ A truncated bulk fetch no longer looks like a clean success**

## core-1.0.47 — 2026-09-18

### 🐛 Fixes

- **🎞️ The measured frame rate no longer lands on the wrong standard rate**

## core-1.0.46 — 2026-09-18

**Database v41 · Breaking**

### ✨ New features

- **🗓️ Guide days to keep is the user's choice, not 48 hours**
- **🔄 EPG auto-refresh every N days**

### 🐛 Fixes

- **⚡ The guide no longer reads the whole database to draw one screen**
- **🔎 "Match EPG" lists what the guide really has**
- **🔗 Manual matches survive a deleted and re-added playlist**
- **✅ Auto-match no longer claims success it cannot deliver**
- **🧹 Duplicate programmes are collapsed when stored**

## core-1.0.45 — 2026-09-16

### ✨ New features

- **⚡ Xtream sync fetches all three sections at once**

### 🐛 Fixes

- **📂 A category the provider lists no longer arrives empty**

## core-1.0.44 — 2026-09-15

### ✨ New features

- **📱 A new device can be set up from the one you already have**

## core-1.0.43 — 2026-09-14

### 🐛 Fixes

- **⏪ Stalker catch-up plays**

## core-1.0.42 — 2026-09-14

### ✨ New features

- **📄 The documentation, rewritten to the point**

## core-1.0.41 — 2026-09-14

### ✨ New features

- **⬆️ The playback engine, the database and the build toolchain move up**

## core-1.0.40 — 2026-09-14

### 🐛 Fixes

- **⬇️ The updater asks the right repository**

## core-1.0.39 — 2026-09-13

### ✨ New features

- **🔠 A first-run step that sets how big everything is**

## core-1.0.38 — 2026-09-13

### 🐛 Fixes

- **🔢 One category order instead of two that had to agree**

## core-1.0.37 — 2026-09-13

**Database v40**

### ✨ New features

- **📁 Downloads and recordings can be saved to a folder you pick**
- **📶 How many streams a provider allows, measured rather than assumed**
- **⏺️ Live TV recording**
- **🧪 A playlist's Test button became Info**

### 🐛 Fixes

- **🗓️ The guide, the channel row and the preview pane agree**
- **🐶 One live-engine watchdog, shared by both apps**
- **⬇️ An episode download appears in the Series list**
- **🚫 HTTP 407 is treated as a session limit**

## core-1.0.36 — 2026-09-12

**Database v39**

### ✨ New features

- **📂 A download row says where the file went**
- **⏺️ The Live TV recording engine**

## core-1.0.35 — 2026-09-12

### 🐛 Fixes

- **🔢 The Multiview refusals are real plurals**

## core-1.0.34 — 2026-09-12

### ✨ New features

- **🔲 Multiview's rules, and one owner for the three folder names**

## core-1.0.33 — 2026-09-12

### ✨ New features

- **⬇️ One answer to "is this downloading?", and a download line for the status pill**

## core-1.0.32 — 2026-09-11

### 🐛 Fixes

- **🗓️ Two guides in one playlist header are two guides again** (TV #171)

## core-1.0.31 — 2026-09-11

### ✨ New features

- **📺 The Stalker portal's own guide, so Stalker has EPG and catch-up**
- **📅 When an episode first aired**
- **👤 A picture of your own for a profile**

### 🐛 Fixes

- **🔑 A portal that said "slow down" is no longer read as "logged out"**
- **⏪ Catch-up works on a Stalker portal**

## core-1.0.30 — 2026-09-11

### 🐛 Fixes

- **📃 M3U titles keep their commas, and keep their favourites**
- **🔤 Alphabetical sort reaches the items inside a folder**

## core-1.0.29 — 2026-09-11

### 🐛 Fixes

- **🔄 Local sync keeps the newer of two facts**
- **🔑 Local sync no longer asks for a password it should not**
- **📱 Local sync no longer lists the same device twice**

## core-1.0.28 — 2026-09-11

### ✨ New features

- **💾 The last backup is recorded**
- **⋯ Text for the new More screen**

## core-1.0.27 — 2026-09-07

### ✨ New features

- **⋯ A More section in the main menu**

### 🐛 Fixes

- **🗑️ Nine unused strings removed**

## core-1.0.26 — 2026-09-06

**Database v36**

### ✨ New features

- **🔄 Local sync between devices**
- **🪦 Deletions that survive a merge**
- **👁️ A dry run before anything is applied**

## core-1.0.25 — 2026-09-06

### ✨ New features

- **📡 A player failure for a receiver that cannot play the stream**
- **🔈 The player can say the sound is not coming out of this device**

## core-1.0.24 — 2026-09-06

### ✨ New features

- **✨ The glass arrival shine is a setting**

## core-1.0.23 — 2026-09-06

### ✨ New features

- **📄 The README says how the apps get core**

## core-1.0.22 — 2026-09-06

### ✨ New features

- **👤 One implementation of what a profile is**
- **🔒 The profile gate at launch, decided once**

## core-1.0.21 — 2026-09-06

### ✨ New features

- **🎛️ Now Trending in two shapes**

## core-1.0.20 — 2026-09-06

### ✨ New features

- **🔎 Why the Now Trending row is, or is not, on Home**

## core-1.0.19 — 2026-09-05

### ✨ New features

- **🌍 Three new strings in every packaged language**

## core-1.0.18 — 2026-09-05

### ✨ New features

- **🎨 The shell's region colours moved to core**

### 🐛 Fixes

- **🗓️ The EPG separator lost its spaces**

## core-1.0.17 — 2026-09-05

### ✨ New features

- **🪟 Two more surfaces the glass can be scoped to**

## core-1.0.16 — 2026-09-04

### ✨ New features

- **📱 Settings for a player you can carry around**
- **🎵 Which channels were watched without a picture**

## core-1.0.15 — 2026-09-04

### ✨ New features

- **🪟 One more glass preset**

## core-1.0.14 — 2026-09-04

### ✨ New features

- **✂️ Span selection and bulk rename, shared by both apps**
- **📺 A Stalker portal's expiry date, read in one place**

## core-1.0.13 — 2026-09-03

### ✨ New features

- **🔎 One search for both apps**
- **📱 The settings a phone has and a television does not**
- **📶 Downloads can wait for Wi-Fi**

## core-1.0.12 — 2026-09-02

### ✨ New features

- **🧱 The parts a second app needs, taken out of the TV app**
- **⚙️ Settings for a touch screen**

## core-1.0.11 — 2026-09-02

### ✨ New features

- **🖼️ Cached TMDB posters fill the tiles a provider left blank**

## core-1.0.10 — 2026-09-02

### ✨ New features

- **📱 The playback session can behave like a phone**

### 🐛 Fixes

- **🔊 Audio focus is no longer lost on every pause**

## core-1.0.9 — 2026-09-02

### 🐛 Fixes

- **⚡ EPG auto-match finishes on TV hardware**
- **🌍 EPG auto-match works outside the Latin alphabet**

## core-1.0.8 — 2026-09-02

### ✨ New features

- **🗂️ The content menus and Live TV queries moved to core**
- **▶️ The player pieces both apps need**

## core-1.0.7 — 2026-09-01

### ✨ New features

- **🎨 The colour values moved to core**
- **🧭 The main-menu sections moved to core**

## core-1.0.6 — 2026-09-01

### ✨ New features

- **📱 A non-TV app can use core**
- **🤖 Release automation**

## core-1.0.5 — 2026-08-31

### ✨ New features

- **🧪 A playlist can be tested**
- **🔄 Playlist auto-refresh takes a custom number of days**

## core-1.0.4 — 2026-08-30

### ✨ New features

- **📄 The README describes the release pipeline**

## core-1.0.3 — 2026-08-30

### ✨ New features

- **🏷️ Every core version gets a GitHub Release, which tells the apps to update**

## core-1.0.2 — 2026-08-30

### ✨ New features

- **🌍 Hungarian is a fully translated language**

## core-1.0.1 — 2026-08-29

### 🐛 Fixes

- **©️ The About screen's copyright line reads "© 2026 OwnTV"**

## core-1.0.0 — 2026-08-29

### ✨ New features

- **📦 First release as a standalone library**
