# Behaviour rules — the player, the saved copy, and how a stall is allowed to end

Ray, 2026-12-06: *"before we make any changes it is a must to check all past changes on myowntv and
myownmobile, have a section for it so you can easily compare and decide which way to go."*

This file is that section for everything **this repo implements** — the player, the timeshift ring,
the stall ladder, the catch-up. Both apps inherit it, so a rule changed here changes on the TV and
the phone at once. App-level behaviour (screens, lists, settings surfaces) lives in each app's own
`docs/regression-contract.md`.

## The gate (do this before changing any of it)

1. `own-hist "<topic>"` — every past line about it, from both apps' changelogs and from here.
2. Find the rule below. Read the capture that produced it, not just the rule.
3. **A change that repeats a rule is a stop.** Either the rule is wrong (say which capture proves it
   wrong) or the change does not ship.
4. **A capture being contradicted by the field is the bug.** Write the failing test first, then fix.
5. Afterwards: update the row, or add one with the capture named. A rule with no capture is a guess.

## Rules

| # | Rule | Guard |
|---|------|-------|
| CR1 | A live channel answers Left with its **own saved copy** first. The other engine is never the first answer to a freeze: an engine swap cannot produce a byte the ring does not have. | `test:` starved-copy tests |
| CR2 | A stall with media **still buffered ahead** of the playhead is not a rewind — above 750 ms ahead the ladder owns it (`STARVED_AHEAD_MS`). | `read:` |
| CR3 | A starved copy (≤750 ms ahead) is rewound **short and escalating**: 10 s first, ×2 up to 20 s, at most 6 per tune, and a quiet 90 s resets the depth. | `test:` |
| CR4 | Once a rewind has replayed a piece, a give-up asking for **that same piece** never replays it: it opens the live edge — the address the HUD's Live button opens (`/live.m3u8` for ExoPlayer, `/live.ts` for mpv). One dead feed costs one rewind, then live. | `test:` drained-copy guards |
| CR5 | A **decoder that gave up** (saturation) is never rewound: the same heavy piece fails the same way ~20 s later. | `read:` `isDecoderSaturation` |
| CR6 | A rewind that worked is walked back to **8 s behind the edge**, at most **one rejoin a minute**, and the job stays armed through a frozen or skipping copy (24 passes ≈ 6 min). | `test:` catch-up tests |
| CR7 | A rejoin is only aimed at an edge that has **settled**: a frozen edge makes "close to live" a lie, and an edge sprinting at 120–300% of realtime loses the ground again within seconds. | `read:` `catchUpStep` |
| CR8 | One honest "behind live": the badge, the playback report and the catch-up gate all **clamp the copy's edge to the wall clock**. | `test:` report tests |
| CR9 | Pause and rewind need **384 MB free** + start margin. Below it the channel plays live and the reason is printed in More → Error log. | `test:` `TimeshiftRules` |
| CR10 | A refused or dropped copy connection is **retried**, with the ring keeping what it already has; a gap in the ring is a gap, not a rewind target. | `test:` retry tests |
| CR11 | The stall ladder escapes **forward**: tuning failure → retry, mid-stream failure → engine handover, exhausted budget → error. A give-up never re-opens the same dead address. | `test:` ladder tests |
| CR12 | The behind-live meter never quotes a **playing engine's position that has stopped advancing**: after 6 s without 400 ms of net progress the figure is withheld (and the bad meter logged), never grown. Judged on net progress, so a position that lurches backwards and forwards inside one piece is caught; a paused engine is exempt. | `log:` 2026-12-19 9:49 PM S22 |
| CR13 | A tune opens the saved copy **once**: ExoPlayer is handed the playlist from the start, and the loopback server holds a cold playlist request for the first piece to close (≤3 s, then 503). No byte-stream tune followed by a move onto the playlist. | `test:` TimeshiftServer hold tests |
| CR14 | After a rebuild at the live edge ExoPlayer reads the copy's **byte stream**, and the "behind live" figure is metered from that open's own anchor (like mpv's) — never through the piece the playlist had started from before the rebuild. | `log:` 2026-12-20 10:39:52–10:41:53 PM S22 |
| CR15 | The audio watchdog charges an underrun to the sink only on a player **fed continuously**: underruns while the player is `STATE_BUFFERING`, or within 5 s of leaving it, are the stream's and do not count toward the 4-in-10 s rule. | `log:` 2026-12-20 10:39:48–10:42:17 PM S22 |

## Captures (why each rule exists)

- **CR1/CR4 — 2026-11-15, 21:23, Ray's onn, NBC 4 NY.** A feed stopped at a piece wall and ExoPlayer
  flapped 12 times in 771 ms. The ladder gave up three times and every give-up's rewind resolved back
  onto `157.ts`, replaying the same 21.3 s in 48 s until Ray pressed Live. A rewind cannot carry new
  bytes — so a repeat ask on the same piece now opens the live feed instead.
- **CR2 — 2026-11-15, cell hand-off.** 31 ms buffered ahead, feed silent: the ladder handed to mpv,
  which opened the *same* loopback URL and timed out after 10 s; the identical URL opened in 716 ms
  once data returned.
- **CR3 — 2026-12-05.** A 20 s rewind for a 3 s feed gap was more whiplash than the gap: a short gap
  now costs a 10 s rewind, escalating only if the feed dies again.
- **CR6 — 2026-12-02, drive.** The catch-up fired once, its single 30 s check found the buffer still
  filling and returned, and the picture sat 51–55 s behind live for eleven minutes.
- **CR6 — 2026-12-05, S22.** One stall produced four rejoins in a minute (22:41:28, :58, 22:42:13,
  :28), each reopening the player.
- **CR7 — 2026-12-03/04, drive.** A rejoin aimed at an edge running at 300% of realtime lost the
  ground again in 16 s; a frozen edge reported "close to live" while the viewer was furthest behind.
- **CR8 — 2026-12-04, drive.** The raw chain's wall starts ran ahead of the clock: the report read
  39.9 s behind live while the gate read 10 s off the same piece.
- **CR9 — 2026-11-26.** A nearly full box played the channel with every rewind setting On and no ⏪,
  because the refusal was only in logcat.
- **CR4 (repeat, read this one) — 2026-12-06 06:56, onn, USA CNN UHD\*.** The provider dropped the
  copy's feed (timeout, then HTTP 404). The stall rewind went 10 s back — the badge read 22 s behind
  live — replayed the 13 s of footage that ended at the gap, and CR4 opened the live feed 28 s
  further on. Ray reported "a rewind 22 s, then it forwarded to live a few seconds later".
  **This is the rule working, not a defect.** The provider had no bytes to give.
- **Positive control — 2026-12-06 22:16–22:34, onn, USA: NBC 4 NY FHD.** The same box that stalled on
  the MSG channels all evening held this channel with **zero** stalls twice: 10 minutes with
  *Pause and rewind* off (direct from the provider) and 7 minutes with it **on** (playing the saved
  copy), app CPU 30–31% both ways. So the copy path itself is not a starver — a healthy feed records
  and plays fine. The MSG failures were that feed: the copy fetched its segments at 30–33 kB/s in
  24 of 24 samples (~250 kbps) while this channel played. **Before blaming a rewind, run this A/B:**
  same channel, rewind off then on, five minutes each. If both are clean, the channel is the problem.
  Ray, same evening: *"MSG has issues at times"* — the MSG feeds are known to be flaky at this
  provider, so a stall loop there is not evidence about the player until the A/B says otherwise.
- **Positive control — 2026-12-07 16:07–16:18, S22, MS NOW: PRO (mobile 1.4j, no VPN after AdGuard
  was uninstalled).** 11½ minutes with **zero stalls, zero rewinds**, read-ahead floor **5.7 s**
  (median 9.2 s), 0 dropped frames — while the **copy line read 81% median and stayed below 100% in
  70 of 83 samples** (~2.5× per 8 s window). So the copy percentage is bookkeeping, exactly as
  rayge.30 says: with the ring already at 9 s it can sit under 100% all day and never starve. The
  provider host was slow that session (probes 90–596 ms, one at 1981 ms) and it still played.
  AdGuard's fingerprint is gone: no `network: now vpn` line, no `Connection reset`, no blackout.
- **Cold tune starves where steady playback does not — 2026-12-07 16:18:40, S22, MS NOW: PRO.** A
  fresh tune (empty ring) on that same under-realtime feed drained the read-ahead to **208 ms** and
  cost 3 stalls + 2 rewinds in 25 s, then rejoined at 16:19:50 and played 2 clean minutes at 9–11 s
  ahead. A warm ring absorbs a feed running at 81%; a cold one cannot — so a stall cluster that
  starts *at* the tune is the cold-ring case, not a mid-session failure.
- **A manual rewind is a real cushion, and it persists — 2026-12-07 21:42–22:02, S22 on the car
  hotspot, ESPN 1080: ETV.** Ray rewound by hand (landing **~35 s behind live**) and drove: **20
  minutes, 0 stalls, 0 rewinds**, while the feed went dead in bursts — copy samples at **−81%, −41%,
  −28%, −11%, −4% of realtime**, gaps up to ~16 s — and the playhead never moved from 34.5–35.4 s
  behind. The catch-up is armed only by a stall, so a rewound position is not pulled back to the edge:
  the cushion sat there for the whole drive and ate every gap. Same evening, same provider, the
  *other* ESPN entry (`USA FHD: ESPN 1080/59`) was starving on the TV at 36–45% of realtime — so
  "which duplicate" can matter more than the channel: ETV delivered 11 Mbps here while the /59 feed
  could not keep up.
- **The meter, not the picture — 2026-12-19 9:37:49–9:56:22 PM, S22, CBS 2 NY: ETV (mobile 1.8d,
  core rayge.48).** A 19-minute run with **0 stalls, 0.0 s frozen, 0 dropped frames, 76,603 frames
  rendered**, WiFi 5 GHz −35…−47 dBm at a 47 Mbps link, probes 79 ms median, copy median 92% — and a
  report reading **`behind live: 393.3s`**. It cannot be true from its own numbers: the playlist the
  player reads is 955 bytes (40 segments, ~80 s) from the first poll to the last, so a playhead 6½
  minutes back would be asking for pieces the ring had already dropped; read-ahead never left
  17.8–32.7 s; and frames kept arriving at 60/s throughout. At **9:49:30 PM** the reported position
  stopped advancing (857,778 → 869,779 → a ±2 s lurch inside one piece) while the copy kept
  delivering, and `behind live` then grew at exactly **1 s per second**. Ray: *"I didn't notice any
  skipping, it looked live — but I did notice the amber pill over 6 min behind when I parked."* The
  picture was live; the saved copy's clock is start + player position, so a position that stops
  describing the picture turns into a rewind the viewer never asked for. Hence CR12, and the root
  cause of the standstill (why an ExoPlayer position on the `/‹piece›.m3u8` path lurches and holds)
  is still open — the `meter:` line now names it in the next report.
- **The tune's double load — 2026-12-20, S22 report (mobile 1.8q) and Ray: "I want the seam gone; I
  can't get over the double load."** A cold copy has no closed piece when ExoPlayer is handed its URL,
  so `localUrl` fell back to the growing `/live.ts`, the picture came up, and about two seconds later
  the playlist move reopened the player on `/0.m3u8` — two loads with a visible seam (the report's
  10:29:51.899 `play() …/live.ts`, 10:29:52.391 first frame, 10:29:53.913 `play() …/0.m3u8`). The
  playlist request is now held on the server until the first piece closes (3 s cap, then 503), so
  the tune has one open; the first picture is that much later.
- **The phantom "behind live" after a rebuild — 2026-12-20, S22 report (mobile 1.8q), 10:39:48–10:42:20
  PM.** The feed had drained and spent all six rewinds; six audio-watchdog rebuilds then reopened
  ExoPlayer on the copy's live edge (`/live.ts`) while the controller still anchored the position at
  piece 253 (the 10:38:51 PM rejoin). The meter read 53 s, 82 s, 114.7 s behind at 10:39:52, 10:40:52,
  10:41:53 PM over a picture at the copy's edge (< 2 s), and the catch-up kept "waiting for the buffer
  before rejoining the edge". The audio watchdog itself also fired falsely: "4× in 10s" verdicts 2–3.5 s
  after buffering recoveries, each rebuilding with ~1 s buffered and stalling again 2–3 s later.

## Done — the live contract, and what a report has to prove (Ray, 2026-12-14)

Ray asked whether this will ever end. It ends here, because the app's side of a bad link is now a
**contract**, and every report is measured against it instead of becoming a new work item.

**The contract (what the app promises on a bad feed):**

1. It never wedges: no dead screen that needs a tap to escape (CR11).
2. It never loses the stream permanently: engine death, a drained ring and a refused copy all end in a
   reload, not in an error card.
3. It recovers a starve by itself: rewind inside the ring, walk back when the link settles (CR3, CR6).
4. It never lies: the report names who failed, and "behind live" cannot go negative (CR8).
5. It tells the provider apart from itself: `the feed stopped, not the engine`, the copy's rate, the
   probe, the DNS error, the decoder name.

**What it does NOT promise, and no build will:** live television during a dead feed; no jump cuts ever;
no rewind; zero freezes at a tower handoff. A single provider whose edge starves, over a cell link that
changes towers, cannot be made glitch-free. The 15–20 s cushion *is* the product.

**So a report is a defect only if it shows:**

- a wedge (error card, black screen, spinner that never ends, or a stall that needs input), or
- a lie (a number in the report the code did not measure, a wrong engine/version named), or
- a loss (the stream ends and does not come back), or
- a *regression* against a CR row.

A stall that recovered, a rewind, a rejoin, a DNS failure, a dead provider edge, a decoder hang on one
SoC, or a phone leaving the network are **findings, not bugs.** They get classified and named in the
reply — provider / carrier / device / app — and only `app` gets code. Freezing the recovery heuristics
is part of the contract: they are not tuned again without a capture that breaks one of the four lines
above.

**Deferred, not rejected — the reload rung (Ray, 2026-12-14).** When the ring has nothing older *and*
the copy's edge has not advanced, the only structural move left is to re-open the provider address
itself, bypassing the ring: one bounded reload of the same provider, then re-establish the copy. With
several sources the same rung simply walks a list — length 1 is the reload, length N is the switch — so
there is no special case and no dead code for the single-provider panel, which is the normal one. Costs
one black screen, which CR4 already pays; must not fire while the ring still holds unwatched bytes, and
needs a minimum gap so a bad stretch cannot become a reload loop. Not built yet, and not to be built
until 1.4x has been field-confirmed.

**Built, not deferred any more — the reload rung (2026-12-14).** When the ladder is spent *and* nothing has
arrived from the provider for eight seconds, the channel is reloaded from the provider: ring dropped, one
bounded re-open, copy re-established. It fires only on both conditions, costs a two-minute gap and two
reloads per tune, and counts as the last rung rather than a new loop. With several sources this walks a
list; a single-source panel is a list of one. The capture that earned it: S22, 2026-12-14 4:32:35 —
`no fallback left`, then two and a half minutes of frozen picture with `copy: 0% of realtime` while the log
repeated "keeping the catch-up armed" until the user stopped it by hand.

Two companion rules from the same capture:

- **A stream never opens on a torn piece.** Rewind and rejoin targets walk forward to the first whole
  piece; a resume walks back to the newest whole piece at or before the saved spot. Measured 4:32:20: a
  rejoin onto a torn piece answered `ERROR_CODE_PARSING_CONTAINER_MALFORMED` and cost the channel its last
  rung.
- **A stall that recovered is still a finding, not a bug** — S22 and Pixel both reported one 3-second stall
  in ten minutes on the afternoon of 2026-12-14, each recovered on a frame in under 150 ms, while the feed
  itself ran at 48% of realtime. That is the contract holding.

## Rejected, so it is not proposed again

- **"Decline the rewind when the copy's edge is frozen"** (proposed 2026-12-06, not shipped). At the
  stall instant a frozen edge is indistinguishable from a two-second blip, and the rewind is the only
  thing that keeps a picture on screen through a blip. CR4 already ends the dead-feed case with one
  jump instead of a loop, so the change would remove the case that works and buy nothing visible.
- **"Hand a starved copy to the other engine"** (rejected 2026-11-15): it opens the same loopback URL
  and cannot fetch a byte the ring lacks.
- **"Aim the rejoin straight at the live edge"** (rejected): no read-ahead at the edge, so the next
  blip freezes the picture again. It aims 8 s back (CR6).
- **"Rejoin on every catch-up pass"** (rejected 2026-12-05): four player re-opens inside a minute.
- **"Trust the copy's raw edge for 'behind live'"** (rejected 2026-12-04): it invents a gap when the
  chain's wall starts run ahead of the clock. Clamp to the wall clock (CR8).
- **"Judge a rewind's gain by playhead position inside a piece"** (rejected 2026-11-15): watching
  21.3 s of a replayed piece is not gain; the piece id is what matters (CR4).
