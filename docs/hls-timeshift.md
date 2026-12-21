# The timeshift ring as an HLS playlist

**Status:** designed, not built. Recorded 2026-12-14 after the first post-1.8 field reports.

## Why

`androidx/media` issue #320, *"Seeking on growing TS file"*: ExoPlayer reads a growing `.ts` as a file whose
duration is fixed at first read, and clamps seeks to that window. The reporter's summary is our symptom —
*"ExoPlayer always return me to 6 minutes even if the file has now 12 minutes"*.

Every live open today is exactly that shape: `TimeshiftServer` hands the player one growing stream
(`/<token>/live.ts` or `/<token>/<piece>.ts`) and never ends it while the channel is saved. So a rewind, a
rejoin, a resume and a mid-stream reconnect are all seeks into a file whose length the parser believes is
frozen. That is the documented cause of the whole family we have been tuning around by hand:

- landing on the wrong piece, or on a torn tail (`ERROR_CODE_PARSING_CONTAINER_MALFORMED`, S22 4:32:20);
- behind-live numbers that drift without the player ever rejoining (Pixel, this morning: 48 s behind for 42
  minutes);
- rejoins that cost a fresh decode of a half-written piece rather than a clean cut.

Google's own troubleshooting page also lists the other classic — an MPEG-TS with no AUD or IDR keyframes
stalls in BUFFERING. That one is **already avoided**: `TsCutter` cuts only on random access points and opens
every piece with PAT/PMT. Our pieces are valid stream starts; they are merely published through an interface
the player does not support well.

## What already exists (and is why this is small)

1. The ring is already a list of **complete, IDR-aligned, PAT/PMT-led pieces** with measured durations — i.e.
   already HLS segments. `TimeshiftSession.pieces` + `durationOfLocked`.
2. `TimeshiftServer` **already accepts** `/<token>/<piece>.m3u8`: it splits on `.` and ignores the extension,
   so today it answers a playlist request with MPEG-TS bytes. That is why the app's own retry produced
   `ERROR_CODE_PARSING_MANIFEST_MALFORMED: Input does not start with the #EXTM3U header` (Pixel, 7:55:41).
   The route exists; it returns the wrong document.
3. The ladder already knows how to choose a start point (`tsFromIndex`, `startableFrom`, `startableAtOrBefore`).

## The change

**1. Route on the extension.** `GET /<token>/<from|live>.m3u8` answers a media playlist; every other
extension keeps the byte stream it answers today.

**2. Build the playlist from complete pieces only.** New pure function in `core/timeshift`:

```
buildPlaylist(fromIndex: Long?, pieces: List<Pair<Long, Long>>, token: String): String
#EXTM3U
#EXT-X-VERSION:3
#EXT-X-TARGETDURATION:<ceil(max duration in window / 1000)>
#EXT-X-MEDIA-SEQUENCE:<first listed index>
#EXTINF:<seconds with 3 decimals>,
<token>/<index>.ts        … one per complete piece, oldest first
```

Rules: **never list an open piece** (that is the atomicity win — a torn start becomes impossible), never list
a piece older than the ring still holds (no 404s), and answer from a snapshot under the session lock so the
downloader is never waited on. **A cold copy is the one exception** (2026-12-20): with no closed piece yet, the
request is held up to 3 s until the first piece closes, so ExoPlayer gets the playlist from its first open and
there is no byte-stream load followed by a move onto the playlist (the tune's double load). Nothing closed in
the hold still answers 503.

**3. ExoPlayer opens the playlist; mpv keeps the byte stream.** One line at the URL choice: live and rewind
opens ask for `.m3u8` when the engine is ExoPlayer. mpv plays our `.ts` fine and is the fallback — leaving it
alone halves the risk and keeps the ladder's last rung intact.

**4. Keep `targetOffsetSec` as it is.** The product's 15 s cushion is unchanged; HLS just stops lying about
duration while delivering it.

## Why this should end the class, not just one bug

| today | with a playlist |
|---|---|
| seek into a file of unknown length (#320) | seek between segments with declared durations |
| rejoin can land on a half-written piece | only complete pieces are listed |
| behind-live drift the player never corrects | live window with a real edge the player can jump to |
| reconnect re-reads a dead tail | refresh the playlist, take the newest segment |

## What it does not fix

Provider starvation (the S22's 0.0 Mbps), carrier DNS death (Pixel, 7:15), a decoder that hangs on one SoC
(Pixel's Exynos at 7:55), and the phone leaving the network. Those stay provider / carrier / device. The
promise is narrower and honest: the **engine-side** failures stop regenerating.

## Phases

- **0. Measure (30 min).** Dump one real ring: piece count, each piece's measured duration vs the wall clock,
  and whether the last pieces are complete. If durations are not within ~±150 ms of the wall clock, fix the
  measurement before building anything on it.
- **1. Builder + route, off by default (a few hours).** `buildPlaylist` with unit tests (complete pieces only,
  media-sequence correct, target duration rounded up, empty ring answers a valid empty playlist), the
  extension route, and a hidden setting. No behaviour change until the setting is on.
- **2. Flip ExoPlayer's live opens to the playlist behind that setting.** mpv untouched; the ladder's
  fallbacks still work; a playlist error drops back to the byte stream on the next rung.
- **3. One drive with it on.** Acceptance: zero `CONTAINER_MALFORMED`, zero torn-start reopens, and no
  behind-live drift that the catch-up cannot see.
- **4. Two clean drives, then make it the default** and delete the growing-file path.

## Risks

- **`EXTINF` accuracy.** If declared durations disagree with the media, the live window misbehaves. Phase 0
  exists to prove this before anything depends on it.
- **Refresh cadence.** A playlist that is slow to answer stalls a live player; the handler must never wait on
  the downloader. Answer from a snapshot under the session lock and return.
- **Ring eviction.** Listing a piece that has since been dropped earns a 404 and an error. The window must be
  trimmed to what the ring guarantees.
- **HLS + timeshift drive pressure.** Segments are pieces; nothing new is stored.

## References

- `androidx/media` #320 — Seeking on growing TS file.
- Android media3 troubleshooting — *Why do some MPEG-TS files fail to play?* (AUD/IDR; already satisfied).
- `docs/behavior-rules.md` — the live contract, CR1–CR12, and the reload rung.
