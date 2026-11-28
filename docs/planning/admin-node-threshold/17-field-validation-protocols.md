# 17 — Field validation protocols: sample-rate, disturbance battery, transfer curve, real-event capture (protocols — owner-executed)

- Purpose: CODE-FREE, owner-executable run-sheets for the measurements doc 12 calls for that CANNOT be produced at a desk: the bench sample-rate verification (doc 12 missing #1), the environmental disturbance battery (missing #1 of its own — false-warning context), the mount transfer curve, and the real-event capture chain. Reconciles everything that moved since docs 11–13 were written (2026-09-11..13) rather than duplicating them.
- Status: PROTOCOL. No measurement in this file has been executed by the author; every status claim cites the ledger evidence it came from.
- Authority note: RESEARCH planning area; `11-hardware-and-timing.md`, `13-evidence-plan-prelim-timing.md` and `scripts/battery_runsheet.md` (R-031 minimal test) remain authoritative for what they cover; this file only re-derives parameters where the deployed state changed (notably the D-038 60-gal floor now LIVE per R-037) and supplies the instrument chain that did not exist before this protocol was written.
- Stop condition (binding, inherited from doc 13): no production change, no firmware flashing from this protocol alone, no VPS access without a separate owner authorization, no threshold/contract/`algo_ver` change.
- Shipped-instrument note: the two new instrument chains cited below were written 2026-10-18 (server measurement tool `server/scripts/prelim_walltime.go`; Android raise-path stamps in `RaiseOutcomeLog`) — they exist on the working tree through the normal review path, never deployed by this file's authority.

## 1. Protocol map against doc 12's eight missing measurements (state of the world)

| doc 12 missing | Measurement (doc 13 ID) | State today | Where to act |
| --- | --- | --- | --- |
| #1 true sample rate | M1 | MEASURED 100.09/99.96/100.10/100.01/99.97/100.05/100.01 Hz (mean ≈100.03) via the bench unit's ISR counter, 7×10 s windows (R-013; R-021 contradiction resolved R-029/R-030 — diagnostic was uncommitted Fedora work, merged then flashed). H-6 not falsified. Residual: single unit; ISR-counter method only (no logic-analyzer cross-check); INT_RATE lines still not in repo firmware | §2 (re-run when the bench is reachable) |
| #2 trigger→PRELIM wall + #3 ingest | M3/M4 (partially) | TOOL SHIPPED: `server/scripts/prelim_walltime.go` + pure logic `server/internal/event/prelim_walltime.go` (CI-tested); demo run archived `docs/evidence/prelim-walltime/2026-10-18-synthetic-fixture-demo/`. Production ledger run OWED (operator reads only) | `docs/evidence/prelim-walltime/` README runbook |
| #4 crossing instants (genuine curve) | M2/D1 | UNCHANGED — design-only; the growth curve is still EXACTLY two points per episode (onset-window peak at PRELIM, peak at FINAL). The shipped tool measures what history can prove (P-window vs later), never the instant inside the gap (F-04) | doc 13 §4 D1 (needs separate approval) |
| #4 false-warning at candidate bars | Battery A (doc 11-A) | STALE premises: run-sheet STOP values (≥70 flag / ≥100 stop / ~130 abort) were derived under the 140-gal floor (R-031); the floor is now 60 LIVE (D-038/R-037) and a bench publish ≥60 gal DISPATCHES a real trusted-local alarm to the 20 km audience (R-033 proved the path end-to-end) | §3 (re-derived stop rule + options) |
| #5 heartbeat continuity through events | M5 | UNCHANGED — no baseline captured; method stays doc 13 M5 (30 s read-only polling; bench unplug/reboot cases) | doc 13 §1 M5 |
| #6 reason-at-PRELIM vs FINAL replay | M6 | PARTIALLY superseded by the shipped tool: bar rings (`terbang@PRELIM` vs `hanya@FINAL`) answer per-history eligibility at the PRELIM window edge vs later; full ratchet/sticky eligibility copy remains doc 13 §3 | doc 13 §3 + shipped tool |
| #7 audible tail | M7 | INSTRUMENT CHAIN NOW SHIPS: device raise-path stamps (latency chain: frame arrival → gate → notification → full-screen → siren start/end) are in the Android raise paths (research-only, no decision reads them) | §5 |
| #8 armed-dispatch cost | M8 | UNCHANGED — offline harness only (doc 13 §1 M8) | doc 13 §1 M8 |

## 2. Sample-rate bench verification (doc 12 missing #1 — follow-up)

Measured answer on record: ~100.03 Hz mean over 7 windows ≈ (0.35 % total spread). This protocol exists because (a) the counter code is NOT in the repository (verify before merge/clean), (b) every re-flash or a new bench unit resets the claim, (c) doc 13 M1's preferred zero-change GPIO15 analyzer path has never run.

Procedure (owner at bench, laptop-side capture only):

1. Connect `/dev/ttyUSB0` at 115200 baud. Caveat on record (R-017): CH340 asserts DTR on open and the node REBOOTS — open the port, note the boot banner, allow the ~45 s warmup, capture only windows after the 4th boot second.
2. Capture ≥ 3 consecutive `INT_RATE` windows (≥30 s) plus each unit's `INT_DIAG` line. Record: `INT_EDGES/n`, `INT_HZ` per window, mean/σ/slope across the block, boot count before/after.
3. Acceptance (verification, not exploration): mean within ±1 % of 100.00 Hz and no window outside ±2 %. Deviation → file ledger, mark H-6 falsified, STOP: every STA/LTA time constant in `config.h` inherits the rescuale (doc 13 M1 impact column) — do not recalibrate as a side effect.
4. If a logic analyzer is available: 60 s GPIO15 edge capture on the SAME node, same session, and report both numbers side by side (this is the never-executed preferred path — the counter measures software-observed edges, the analyzer is the ground the claim rests on).
5. Any new capture: `sha256` the raw serial log, archive under `docs/evidence/prelim-walltime/<date>-sample-rate/` with a one-paragraph README.

Cannot prove (carry forward): another unit's rate, drift over months, DMP-vs-ISR discrepancy.

## 3. Environmental disturbance battery (doc 11-A verbatim; re-derived for the LIVE 60-gal floor)

Classes and per-class discipline stay exactly as doc 11-A/13 §2 define them (verbatim citation, do not paraphrase at run time): fixed mount, 3+ repeats per class, low force first, LTA/warmup/cooldown state recorded, serial log + server rows matched later by `obs_seq`, video clock in frame.

**CHANGED condition (this is the correction this protocol exists to make):** every stop value in `scripts/battery_runsheet.md` (flag ≥70 / stop class ≥100 / abort ≈130) was derived when the production trusted-local gate was FINAL ≥ 140. The deployed gate is now ≥ 60 (D-038, R-037), and the bench unit publishes to the PRODUCTION broker under its production identity (R-013/R-020). A published FINAL ≥ 60 gal and a fresh heartbeat can therefore emit a REAL `EARTHQUAKE_ALERT` FCM message to the real 20 km audience — R-033 is the live proof such emission happens.

Re-derived stop table (PROPOSAL — binding values are the owner's):

| Threshold | 140-floor era (R-031) | 60-floor era (this doc) | Rationale |
| --- | --- | --- | --- |
| Record flag | ≥ 70 gal | ≥ 45 gal | keep ≥1 recorded row margin below every candidate bar touched |
| STOP the class | ≥ 100 gal | ≥ 55 gal | one event-below the live floor; a ≥60 publish can alarm |
| ABORT battery | ≈ 130 gal | 59 gal | anything at/over the live floor must be a deliberate, owner-authorized act |

Options the owner must choose between BEFORE any ≥60 gal class runs:

1. DEFAULT (recommended): disturbe only in the sub-floor band. Every row the battery needs for doc 12 #4 context (footsteps/doors/furniture/appliances/handling/reboot/electrical) is expected to peak below 60 on record; the ≥60 "kick/table slam CONTROLLED" rows of doc 11-A are DEFERRED by default, not deleted.
2. Owner-authorized ≥60 rows: accept that each one may dispatch a real alarm; afterwards run the read-only emission window check (owner-authorized) and file both sides (alarm + battery row) in the SAME evidence folder — a class that fired and a class that did not are NOT comparable unless both emissions are recorded.
3. Broker/identity separation (R-016 options): only with an explicit owner decision — both carrying paths (NVS re-provisioning, second unit sharing keys) have recorded failure modes (production-provisioning loss; `obs_seq`/dedup collision on the shared identity).

After-battery steps, regardless of option:

1. Read the rows: `FROM_TS/TO_TS` → `server/scripts/prelim_walltime.go` on the battery window (read-only; see §5's tool box), plus the sender-side sweep script for the floor band already on record.
2. Fill `08-safety-analysis.md` §2 rows for any class that emerged — never leave an executed class absent from that table.
3. File ledger row (append-only): classes run, peaks, STOP hits, emissions (if any), evidence path.

Cannot prove: a false-warning RATE (S5/S9 — n is tens at one site); any bar-vs-bar comparison until ≥60 rows exist under some authorized scheme.

## 4. Mount transfer curve (doc 11-B / doc 13 Battery B)

R-004 stays the governing honesty rule: external seismometer PGA ≠ ESP32 PGA; no numeric transfer between arbitrary instruments without a transfer measurement. What this bench protocol can produce:

1. SAME mount as everything else (photo + fastener note); zero ambient (phone-face-down reference not required — the curve is mount-response parameterization, and the input reference is the taps' nominal amplitude, SEQUENCED but only self-relatively trusted).
2. ascending nominal tap amplitudes, ≥ 6 points from ~5 gal-equivalent up to the sub-floor stop value; ≥ 3 repeats per point; record reported PRELIM/FINAL PGA pair per tap (server rows, matched by `obs_seq`; serial if attached).
3. Deliverable: reported-vs-nominal ratio per amplitude, linearity region, and the analytic clip headroom restatement (160 gal ≈ 0.16 g ≪ 4 g; approach ±4 g only if a rig exists — otherwise the analytic statement stays as the headroom evidence).
4. Never claim seismic equivalence (frequency/duration differ — doc 11-B verbatim).
5. Output feeds `07-threshold-comparison.md` only as a calibration-context column, never as a bar decision input by itself.

## 5. Real-event capture chain (doc 11-D, extended by what now ships)

Any felt event — capture BOTH sides under one folder `docs/evidence/live-eq-<id>/`:

1. Server side: read-only `prelim_walltime` window run covering `min(received_ts)..max(received_ts)` of the event's rows; archive JSON + stdout + SHA256SUMS in the folder; honesty caveats print with the tool.
2. Device side (the new instrument chain — all lines carry `st=<epoch ms>`, integer-only, no position):
   - `frame <event_id> via <fcm|ws|ws-bg> ...` — frame arrival per channel;
   - `gate <event_id> verdict=alarm (<REASON>)` (suppress side keeps the gatedOut line);
   - `notification posted for <event_id>`;
   - `fullscreen shown for <event_id>`;
   - `siren started/ended for <event_id>` (ended line carries real played ms when known).
   Operation: `adb logcat -d -s AlertRaiser:I WarningActivity:I WarningViewModel:I AlertSiren:I BackgroundAlertBridge:I QuakeMessagingService:I` after the event; archive the pull, never the raw full log.
3. what each side claims: server side measures publish→inbox; device stamps measure inbox→ear. They share `event_id`, never timestamps of the same clock (two clocks, stated separately — no fused latency number is permitted).
4. Seria/heartbeat/audit extras stay doc 11-D verbatim + doc 13 M5 method.

Drill-tail matrix (M7): the same stamp chain is exercised by `runLocalTest` without server involvement; collect at least one locked-screen and one in-use capture per OS-relevant device state (locked / in-use / killed-app) and file each with the drill's logcat excerpt. Single vendor remains UNKNOWN (records, not fills).

## 6. Recording template (shared)

Per run: date UTC, bay identities (node id + broker reachable?), mount/note, ambient, warmup elapsed, per-rep: stimulus class + nominal force, PRELIM PGA, FINAL PGA, `obs_seq`, delay PRELIM-publish-vs-confirmation-claim, bar ring row (from the tool output), STOP-table hits, alarms emitted (none expected under option 1), evidence file + sha256.

## 7. Open owner decisions this protocol depends on

1. Adoption of the §3 re-derived stop table (or explicit written rejection with substituted values).
2. §3 option 1/2/3 choice for the ≥60 gal band.
3. Read-only re-authorization for the battery-window and alarm-window SELECT checks (precedent: M1′/M6′ safeguards).
4. D1 crossing-logger approval (doc 13 §4) — the only path to intra-event growth curve reality.
5. Sample-rate analyzer leg (§2 step 4) when hardware permits.
