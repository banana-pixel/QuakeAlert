# EEW Evidence Register

**Status:** ACTIVE  
**Purpose:** one concise record per evidence claim. Evidence is not a task, decision, or
measurement record.

Evidence classes and status rules are defined in [00-control.md](00-control.md#5-evidence-classes).
Do not upgrade a record to `VERIFIED-TEST` without a linked test result in
[50-validation.md](50-validation.md). Do not invent production values.

## Index

| ID | Objective | Class | Status | Related tasks |
|---|---|---|---|---|
| [EEW-E-01](#eew-e-01) | OBJ-1 | `VERIFIED-SOURCE`, `VERIFIED-PROD-READONLY` | Verified source/deployment | T-01, T-06 |
| [EEW-E-02](#eew-e-02) | OBJ-1 | `VERIFIED-SOURCE` | Source verified; regression tests recorded in V-02 | T-02, T-06 |
| [EEW-E-03](#eew-e-03) | OBJ-1 | `VERIFIED-SOURCE` | Source verified; race test recorded in V-03 | T-03, T-06 |
| [EEW-E-04](#eew-e-04) | OBJ-1 | `VERIFIED-SOURCE` | Implemented; unit regression in V-04, device check owed | T-04, T-06 |
| [EEW-E-05](#eew-e-05) | OBJ-1 | `VERIFIED-SOURCE` | Implemented; ledger regression recorded in V-08 | T-08 |
| [EEW-E-06](#eew-e-06) | OBJ-1 | `VERIFIED-SOURCE` | Evidence only; no task/decision | none |
| [EEW-E-07](#eew-e-07) | OBJ-2 | `VERIFIED-SOURCE` + latency magnitude `HYPOTHESIS` | T-05 removed one DB round trip; runtime latency `UNKNOWN` | T-05, T-07 |
| [EEW-E-08](#eew-e-08) | OBJ-1 | `VERIFIED-SOURCE` + latency `HYPOTHESIS` | Deferred hypothesis | T-07 |
| [EEW-E-09](#eew-e-09) | OBJ-1 | `VERIFIED-SOURCE` + drop risk `HYPOTHESIS` | Deferred hypothesis | T-07 |
| [EEW-E-10](#eew-e-10) | OBJ-2 | `REPORTED`, source blocking call inspected | Deferred hypothesis; impact unverified | none |
| [EEW-E-11](#eew-e-11) | OBJ-1 | `UNKNOWN` | Production state unverified | T-01, T-06 |
| [EEW-E-12](#eew-e-12) | OBJ-1 | `UNKNOWN` | Android device behavior unverified | T-04, T-06 |
| [EEW-E-13](#eew-e-13) | OBJ-2 | `UNKNOWN` | Runtime delivery unverified | T-07 |
| [EEW-E-14](#eew-e-14) | OBJ-1 | `VERIFIED-SOURCE` | T-09 harness implemented; device execution pending | T-04, T-09 |
| [EEW-E-15](#eew-e-15) | OBJ-1 | `VERIFIED-TEST` (partial) | Foreground PRELIM device slice reproduced; broader matrix pending | T-04, T-09 |
| [EEW-E-16](#eew-e-16) | OBJ-1 | `VERIFIED-TEST` (partial) | Foreground full sequence: D1 card update, D5, D6 pass; D8/D11 partial; background blocked | T-04, T-09 |

---

## EEW-E-01

**Title:** Production Admin PRELIM sender is absent and disabled  
**Objective:** OBJ-1  
**Evidence class:** `VERIFIED-SOURCE`, `VERIFIED-PROD-READONLY`  
**Confidence:** High

**Source:**
- `server/cmd/quakealert/main.go:200-208` — production PRELIM sink wired only when
  `cfg.PrelimEarlyWarningBroadcast` is true.
- `server/internal/config/config.go:280-310` — flag and mandatory explicit validity;
  invalid/missing values turn the path off (fail-closed).
- `server/internal/dispatch/event_frame.go:141-196` — dedicated production PRELIM
  dispatch function exists in the working tree.
- `deploy/docker-compose.prod.yml:131-132` — only the test PRELIM variables are
  forwarded; the production PRELIM variables are absent.
- Read-only production check: deployed commit `7464586`; `EVENT_TRACKER_ENABLED=true`;
  `PRELIM_EARLY_WARNING_BROADCAST` unset; `PRELIM_TEST_WARNING` unset/empty. The
  deployed binary does not contain the D-044 production-PRELIM sender.

**Observed behavior:** The working tree contains the D-044 path, but it is uncommitted,
not deployed, not forwarded by compose, and disabled in production. An eligible Admin
PRELIM therefore produces at most the existing WS advisory, not a full-alarm FCM
notification.

**Impact:** Blocks `OBJ-1`; Admin PRELIM cannot wake background users in production.

**Root cause:** Code is not in the deployed commit, compose does not pass the variables,
the enable flag is unset, and the validity value is not approved.

**Related:** [EEW-T-01](20-tasks.md#eew-t-01),
[EEW-T-06](20-tasks.md#eew-t-06),
[EEW-D-01](30-decisions.md#eew-d-01),
[EEW-D-02](30-decisions.md#eew-d-02).

**Verification status:** Source and deployment read-only evidence verified. No production
activation or notification was performed.

---

## EEW-E-02

**Title:** Admin edge flags can be consumed before eligibility is established  
**Objective:** OBJ-1  
**Evidence class:** `VERIFIED-SOURCE`  
**Confidence:** High

**Source:** `server/internal/event/tracker.go:454-501`.

**Observed behavior:**
- `adminEdgeFired` is set for any contributor that flips to FINAL while the event is
  UNCONFIRMED; it does not require `in.IsAdminNode`.
- A Regular FINAL arriving before the Admin FINAL can consume the flag. The async
  evaluator then finds the Admin still in PRELIM and emits nothing; the later Admin
  FINAL is never queued.
- `adminPrelimEdgeFired` is set before `shadowPrelimVerdict`/`raiseFrameFor` decides
  eligibility. A first Admin PRELIM below the 60 gal floor or otherwise ineligible
  permanently consumes the PRELIM edge for that event.

**Impact:** A valid Admin PRELIM/FINAL warning can be silently lost due to ordering or a
prior ineligible observation. Directly affects `OBJ-1`.

**Root cause:** The “seen” flags are updated in the ingest path before the asynchronous
eligibility result is known, and the FINAL edge is not restricted to the Admin
contribution.

**Related:** [EEW-T-02](20-tasks.md#eew-t-02),
[EEW-T-06](20-tasks.md#eew-t-06).

**Verification status:** Source verified. Regression coverage, including the
acknowledgment/dispatch boundary, is recorded in
[EEW-V-02](50-validation.md#eew-v-02).

---

## EEW-E-03

**Title:** PRELIM raise and withdrawal can be delivered out of order  
**Objective:** OBJ-1  
**Evidence class:** `VERIFIED-SOURCE`  
**Confidence:** High

**Source:** `server/internal/event/prelim_warning.go:330-341` and `:352-455`.

**Observed behavior:** `observePrelim` inserts the pending entry, releases the warning
mutex, and only then sends the raise frame. A concurrent FINAL/terminal path can call
`spend()`, send `EVENT_RESOLVED`, and return before the raise is sent. Spend-once
prevents duplicate outcomes but does not enforce raise-before-withdraw ordering.

**Impact:** A device can receive a withdrawal before the alert, leaving a stale active
warning until validity expiry, or clear a warning before it is shown.

**Root cause:** The pending state is visible before the send side effect completes, with
no per-event ordering state.

**Related:** [EEW-T-03](20-tasks.md#eew-t-03),
[EEW-T-06](20-tasks.md#eew-t-06).

**Verification status:** Source verified. The previously owed blocking-sink race
regression is now recorded in [EEW-V-03](50-validation.md#eew-v-03).

---

## EEW-E-04

**Title:** Android deduplication can suppress a legitimate same-event update  
**Objective:** OBJ-1  
**Evidence class:** `VERIFIED-SOURCE`  
**Confidence:** High

**Source:**
- `android/app/src/main/java/id/web/quakealert/domain/AlertDedup.kt:53-140` — key is
  `type:event_id`; lower revisions are suppressed, while an equal revision with a
  stronger event state or trusted-local authority is admitted as an update.
- `android/app/src/main/java/id/web/quakealert/service/AlertRaiser.kt:87-119` — marks
  dedup only after the notification setting and distance gate approve.
- `android/.../device/BackgroundAlertBridge.kt:134-190` — marks after the setting and
  gate, matching the push path.
- `android/.../ui/warning/WarningViewModel.kt:528-548` — marks after the gate.
- `android/.../domain/ActiveAlertBoard.kt:107-141` — same `event_id` reuses the same
  notification ID.
- `android/app/src/test/java/id/web/quakealert/domain/PrelimFinalUpdateTest.kt` —
  deterministic coverage for PRELIM→FINAL, duplicate/stale suppression, gate
  non-poisoning, shared foreground/background dedup, and notification-ID reuse.

**Observed behavior:** A production PRELIM and a subsequent Admin FINAL/trusted-local
frame can both be `EARTHQUAKE_ALERT` for the same event ID and may carry the same
revision. The FINAL update was therefore suppressed by the earlier PRELIM frame.
Additionally, a gated-out frame marked before the gate could suppress the later FCM/WS copy
at the same revision.

**Impact:** The existing notification would not update to the FINAL/authority state even
though PRELIM-to-FINAL same-notification behavior is settled. Duplicate protection had to
remain intact; revision checks were not removed.

**Root cause:** Dedup treated all same-revision frames as duplicates, and “seen” was marked
before the outcome of the gate was known.

**Related:** [EEW-T-04](20-tasks.md#eew-t-04),
[EEW-T-06](20-tasks.md#eew-t-06).

**Verification status:** Source verified and implemented. JVM unit/build validation is
recorded in [EEW-V-04](50-validation.md#eew-v-04); a controlled device PRELIM→FINAL check
remains owed.

---

## EEW-E-05

**Title:** UNCONFIRMED `TypeAlert` emissions are recorded as `CONFIRMED`  
**Objective:** OBJ-1  
**Evidence class:** `VERIFIED-SOURCE`  
**Confidence:** High

**Source:** `server/internal/dispatch/dispatcher.go:391-465`.

**Observed behavior:** Before T-08, `emissionStatus` derived status from `alert_type`
alone: every `EARTHQUAKE_ALERT` became `CONFIRMED`, including trusted-local and
production-PRELIM frames whose `event_state` was `UNCONFIRMED`. The emission row could
therefore contain `status=CONFIRMED` alongside `event_state=UNCONFIRMED`.

After T-08, the mapping uses the announced state:

- `EARTHQUAKE_ADVISORY` → `ADVISORY` (unchanged);
- `EARTHQUAKE_ALERT` + `event_state=CONFIRMED` → `CONFIRMED` (unchanged);
- `EARTHQUAKE_ALERT` + empty state → `CONFIRMED` (Phase 2 compatibility);
- `EARTHQUAKE_ALERT` + `UNCONFIRMED` or another non-confirmed state → `ADVISORY`;
- `EVENT_RESOLVED` / other legacy types → `CONFIRMED` (unchanged; terminal
  RESOLVED/CANCELLED distinction remains in `event_state`).

**Impact:** Audit/analytics no longer misclassify early warnings as confirmed. Warning
delivery, audience, FCM/WebSocket behavior, and event lifecycle are unchanged.

**Root cause:** The mapping used only `alert_type`, not the announced event state.

**Related:** [EEW-T-08](20-tasks.md#eew-t-08).

**Verification status:** Source verified and implemented. Dispatch/ledger regression
tests are recorded in [EEW-V-08](50-validation.md#eew-v-08).

---

## EEW-E-06

**Title:** WebSocket audience is broader than the 20 km PRELIM FCM audience  
**Objective:** OBJ-1  
**Evidence class:** `VERIFIED-SOURCE`  
**Confidence:** High — **evidence only**

**Source:**
- `server/internal/dispatch/event_frame.go:171-195` — production PRELIM FCM uses
  `TrustedLocalRadiusKm` (20 km) token lookup.
- `server/internal/dispatch/ws.go:229-249` — WebSocket broadcast has no location filter.
- `android/.../domain/AlertGate.kt:125-130,152-170` — production PRELIM has
  `trusted_local=false`, so Android uses the ordinary 200 km gate, not the 20 km local
  gate.

**Observed behavior:** FCM is restricted to 20 km, while any connected WebSocket client
can receive the frame and an Android client within 200 km can act on it.

**Impact:** Foreground/background-alive clients between 20 and 200 km may receive a
warning intended for the narrower FCM audience. This is documented as a delivery-behavior
difference, not a confirmed architecture violation in the current constraints.

**Root cause:** Existing global WS broadcast plus the choice of ordinary alert semantics
for production PRELIM.

**Related:** none. Per owner constraint, this is **not** an active task or owner decision.
If a future requirement establishes a strict 20 km WS audience, reopen this evidence.

**Verification status:** Source verified; no production audience measurement performed.

---

## EEW-E-07

**Title:** Hot-path node lookup originally required three synchronous database operations  
**Objective:** OBJ-2  
**Evidence class:** `VERIFIED-SOURCE`; runtime latency magnitude `HYPOTHESIS`  
**Confidence:** Source count high; latency unknown

**Source:**
- `server/internal/store/store.go:105-158` — `GetNodeSecret` now returns the secret,
  anti-replay state, Admin flag, and authoritative location from ONE `iot_nodes` query.
- `server/internal/ingest/verifier.go:245-263` — attaches that location to the verified
  trigger only after HMAC and atomic replay checks pass.
- `server/internal/event/input.go:38-72` — carries the verified location into `Input`
  without inventing coordinates.
- `server/internal/event/tracker.go:204-221` — skips `GetNodeLocation` when the input
  carries the verified location, retaining the fail-closed fallback for non-trigger
  callers.
- `server/internal/config/config.go:214,341-342` — `IO_TIMEOUT_MS` default 2,000 ms and
  capped at 2,000 ms; the same subscriber context bounds the path.

**Observed behavior:** Before T-05, a trigger crossed three synchronous DB operations
before `Tracker.Ingest` could decide the event: `GetNodeSecret`, `UpdateLastSeen`, and
`GetNodeLocation`. T-05 merges location into the authentication read, leaving two:
`GetNodeSecret` (secret + location) and the atomic `UpdateLastSeen`. The location is
still the authoritative value from the same `iot_nodes` row, read at trigger time, not a
cache; it is attached only to a fully verified trigger.

**Impact:** One fewer synchronous round trip on the Phase 3 trigger path. The actual
latency contribution is still unknown and no millisecond improvement is claimed.

**Root cause:** Node secret and node location were read by separate queries on the same
`iot_nodes` row.

**Related:** [EEW-T-05](20-tasks.md#eew-t-05),
[EEW-T-07](20-tasks.md#eew-t-07),
[EEW-M-02](40-measurements.md#eew-m-02).

**Verification status:** Source and integration/unit tests recorded in
[EEW-V-05](50-validation.md#eew-v-05). Production latency remains unmeasured.

---

## EEW-E-08

**Title:** Admin warning path performs an additional Admin-status DB read  
**Objective:** OBJ-1  
**Evidence class:** `VERIFIED-SOURCE`; latency impact `HYPOTHESIS`  
**Confidence:** Source high; impact unknown

**Source:** `server/internal/event/admin_node.go:220-255,270-308,318-349`;
`server/cmd/quakealert/main.go:490-507`.

**Observed behavior:** Admin trusted-local/PRELIM evaluation launches an async
goroutine and calls `GetAdminNodeStatus` with a 2-second timeout before constructing the
warning. The normal transition frame is already emitted; the Admin warning waits for this
read.

**Impact:** Potential Admin PRELIM warning delay. No runtime measurement exists.

**Root cause:** Design requires fresh designation/verification/heartbeat state at the
edge.

**Related:** [EEW-M-04](40-measurements.md#eew-m-04). Deferred; no active task.

**Verification status:** Source verified; latency `UNKNOWN`.

---

## EEW-E-09

**Title:** PRELIM/trusted-local send has a 2-second budget covering lookup and FCM sends  
**Objective:** OBJ-1  
**Evidence class:** `VERIFIED-SOURCE`; truncation risk `HYPOTHESIS`  
**Confidence:** Source high; impact unknown

**Source:** `server/internal/event/prelim_warning.go:69-72,288-303`;
`server/internal/dispatch/event_frame.go:171-195`.

**Observed behavior:** `prelimWarning.send` creates a 2-second context; the dispatch
function performs WS broadcast, token lookup, and all FCM sends before returning. Slow
lookup or FCM can consume the budget.

**Impact:** Potential partial or missed Admin PRELIM delivery. Not measured.

**Root cause:** One fixed send deadline covers several I/O stages.

**Related:** [EEW-M-04](40-measurements.md#eew-m-04),
[EEW-E-08](#eew-e-08). Deferred; no active task.

**Verification status:** Source verified; runtime behavior `UNKNOWN`.

---

## EEW-E-10

**Title:** Android siren preparation blocks the main thread  
**Objective:** OBJ-2  
**Evidence class:** `REPORTED` (existing APE-001); blocking call inspected in source  
**Confidence:** Source call verified; user-impact magnitude `UNKNOWN`

**Source:** `android/.../ui/warning/WarningActivity.kt:78-89` calls `siren.start()`;
`android/.../device/AlertSiren.kt:74-96` performs `MediaPlayer.prepare()` synchronously
on that call.

**Observed behavior:** The full-screen activity starts the siren during `onCreate`; the
prepare call is blocking.

**Impact:** Possible delay to audible alarm/UI on some devices. Not demonstrated against
warning reception or alarm activation.

**Root cause:** Synchronous `MediaPlayer.prepare()` on the main thread.

**Related:** none. Per owner constraint, retained as a deferred hypothesis; do not
promote without evidence of actual impact.

**Verification status:** Existing reported finding; source read confirms the blocking
call, but impact remains unverified.

---

## EEW-E-11

**Title:** Production Admin designation and heartbeat state are not rechecked  
**Objective:** OBJ-1  
**Evidence class:** `UNKNOWN`  
**Confidence:** Low (lack of evidence)

**Source:** No authorized production read-only check in this planning pass.

**Observed behavior:** Current designation, `verified`, and heartbeat freshness of the
production Admin Node are not established here. The deployed tracker is enabled, but
Admin warning eligibility also depends on these live values.

**Impact:** Activation/validation tasks cannot assume a fresh eligible Admin Node.

**Root cause:** Evidence gap; production state is point-in-time.

**Related:** [EEW-T-01](20-tasks.md#eew-t-01),
[EEW-T-06](20-tasks.md#eew-t-06).

**Verification status:** `UNKNOWN`; requires authorized read-only check before activation
validation.

---

## EEW-E-12

**Title:** Android release/device behavior for PRELIM is not verified  
**Objective:** OBJ-1  
**Evidence class:** `UNKNOWN`  
**Confidence:** Low (lack of evidence)

**Source:** No device/field validation performed.

**Observed behavior:** Source shows production PRELIM is a `TypeAlert` with
`event_state=UNCONFIRMED`; Android accepts it as a full alarm, but no device test confirms
full-screen intent, siren, same-notification update, or behavior on the installed release
build.

**Impact:** End-to-end Admin PRELIM validation cannot be claimed from source alone.

**Root cause:** No field/device evidence.

**Related:** [EEW-T-04](20-tasks.md#eew-t-04),
[EEW-T-06](20-tasks.md#eew-t-06).

**Verification status:** `PARTIAL`; the isolated foreground PRELIM slice is recorded in
[EEW-E-15](#eew-e-15) and the foreground full sequence (D1 card update, D5, D6; D8/D11
partial) in [EEW-E-16](#eew-e-16). Background delivery, system notification, full-screen
behavior, process-death behavior, and the remaining cleanup/siren sub-checks remain
unknown.

---

## EEW-E-13

**Title:** Runtime FCM/WebSocket delivery latency and token health are unmeasured  
**Objective:** OBJ-2  
**Evidence class:** `UNKNOWN`  
**Confidence:** Low (lack of evidence)

**Source:** No production event/notification measurement available; prior audit did not
collect runtime delivery timings.

**Observed behavior:** Server dispatch is asynchronous for normal FCM, token lookup is a
PostGIS query, and FCM sends are per token. No measured end-to-end delivery values exist.

**Impact:** Cannot set numeric latency targets or claim delivery improvements without
measurement.

**Root cause:** No measurement baseline.

**Related:** [EEW-T-07](20-tasks.md#eew-t-07),
[EEW-M-05](40-measurements.md#eew-m-05),
[EEW-M-06](40-measurements.md#eew-m-06).

**Verification status:** `UNKNOWN`; use existing logs/metrics only when available.
---

## EEW-E-14

**Objective:** OBJ-1
**Evidence class:** `VERIFIED-SOURCE`
**Confidence:** High for tool behavior under test; zero for device behavior (no device run).

**Source:** `server/scripts/t04_device_harness.go` and
`server/scripts/t04_device_harness_test.go` (both `//go:build ignore`).

**Observed behavior:** The harness delivers one fixed frame sequence (PRELIM, same-event
same-revision Admin FINAL, duplicate FINAL, stale revision, same-ID `EVENT_RESOLVED`)
over WebSocket through the production `dispatch.Hub` upgrade path, behind the existing
`api.AuthMiddleware` with an explicitly supplied local-only secret, a fixed loopback
backend proxy allowlist, and a fail-closed single-session guard. `is_test=true` is forced
immediately before every broadcast; enqueue counts are never presented as device receipt.

**Impact:** Provides the missing controlled mechanism for the T-04 device check
([EEW-V-04](50-validation.md#eew-v-04)) without FCM, production endpoints, or Android
changes.

**Related:** [EEW-T-09](20-tasks.md#eew-t-09),
[EEW-V-09](50-validation.md#eew-v-09),
[60-t04-device-procedure.md](60-t04-device-procedure.md).

**Verification status:** Automated unit/race tests pass (V-09). Device execution has not
been performed; Android behavior remains unverified (see [EEW-E-12](#eew-e-12)).

---

## EEW-E-15

**Title:** Isolated foreground PRELIM device slice
**Objective:** OBJ-1
**Evidence class:** `VERIFIED-TEST` (partial device validation)
**Confidence:** High for the recorded foreground observation; no claim is made for untested
background, notification, full-screen, or later-sequence behavior.

**Environment:** Poco F1 debug APK over `adb reverse tcp:18080 tcp:18080`; isolated backend
on `127.0.0.1:18081`; T-09 harness on `127.0.0.1:18080`; Mosquitto on
`127.0.0.1:1883`; `quakealert_test`; local-only secrets; Firebase unconfigured; centroid
`-6.90,107.60`. No production endpoint or FCM delivery was used.

**Harness enqueue evidence:** Fresh event
`test-t04-83ce4fd2179bcfbac60e672a1c1540ae`, PRELIM `revision=2`,
`event_state=UNCONFIRMED`, `trusted_local=false`, `enqueued=1`, with exactly one
selected authenticated WS client. The harness was not advanced after PRELIM. After the
holder observation, later authenticated WS attempts caused the fail-closed harness to log
`run invalidated: additional authenticated WS connection`; no frame was retried or sent
after PRELIM. The recorded observation remains valid for the PRELIM delivery that occurred
before invalidation.

**Android log evidence:** Android received the frame via WS, admitted it through the
normal gate, raised it, and started the siren:

```text
WarningViewModel: frame test-t04-83ce4fd2179bcfbac60e672a1c1540ae via ws ...
WarningViewModel: gate ... verdict=alarm (WITHIN_RADIUS)
WarningViewModel: raise ... shown (siren=started)
WarningViewModel: siren started for test-t04-83ce4fd2179bcfbac60e672a1c1540ae
```

**Direct device-holder observation:** Warning card visible; siren audible; no duplicate
notification or sound observed; app remained foreground on the Warning tab. No separate
system notification or full-screen `WarningActivity` was observed.

**What this demonstrates:** Foreground WS PRELIM delivery, normal in-radius alarm gating,
in-app Warning card presentation, siren start, and absence of an observed duplicate effect
for this single PRELIM.

**What remains unverified:** FINAL update, exact duplicate, stale revision, cleanup,
background WS paths, emergency system notification, full-screen `WarningActivity`,
notification identity/update, OS re-alert behavior, and process-death behavior. This
partial result does not make `EEW-T-04` `VERIFIED`; see [EEW-V-04](50-validation.md#eew-v-04).

**Related:** [EEW-T-04](20-tasks.md#eew-t-04), [EEW-T-09](20-tasks.md#eew-t-09),
[EEW-V-04](50-validation.md#eew-v-04), [EEW-V-09](50-validation.md#eew-v-09),
[60-t04-device-procedure.md](60-t04-device-procedure.md).

**Follow-up:** the later foreground full-sequence run is recorded in
[EEW-E-16](#eew-e-16); the “remains unverified” list above was accurate at the time of
this entry and is superseded only for the items E-16 explicitly covers.

---

## EEW-E-16

**Title:** Foreground full-sequence device slice (D1/D5/D6/D8/D11)
**Objective:** OBJ-1
**Evidence class:** `VERIFIED-TEST` (partial device validation)
**Confidence:** High for D1 card update, D5 and D6 suppression; partial for D8 and D11
because the holder’s explicit audible/clean-screen confirmation was not captured.

**Environment:** same isolated setup as E-15; fresh harness run event
`test-t04-8c7240d51126a831cf5f881f2d6252bd`; device unlocked and app foreground on
the Warning tab; `screen_off_timeout` temporarily 1800000 ms.

**Harness evidence:** one `select`; five `next` commands in the fixed order, each
`enqueued=1`; PRELIM `revision=2 trusted_local=false`, FINAL `revision=2
trusted_local=true`, duplicate byte-identical FINAL, stale `revision=1`, cleanup
`EVENT_RESOLVED/CANCELLED`. No frame was sent outside the sequence.

**Android evidence:**

```text
PRELIM  gate verdict=alarm (WITHIN_RADIUS);        raise shown (siren=started)
FINAL   gate verdict=alarm (LOCAL_WITHIN_RADIUS);  raise shown (siren=started)
DUP     gate verdict=alarm (LOCAL_WITHIN_RADIUS);  raise sounding (no shown/start)
STALE   gate verdict=alarm (WITHIN_RADIUS);        raise sounding (no shown/start)
CLEANUP siren ended ... cause=resolve played=42128ms
```

`AlertSiren.start()` is idempotent (`if (player != null) return`), so the FINAL
`siren started` stamp is not an audible restart.

**Direct device-holder observation:** FINAL updated the same card (no second card);
holder described the result as good and noted an “x2” label on the card. The holder
did not report a second siren or second notification. The Poco F1 battery died
immediately after the sequence, before the background phase and before an explicit
cleanup-screen confirmation.

**Results by matrix row:**

- **D1:** `PASS` for the foreground card update and no second card; the audible
  “no second siren start” is supported by source idempotence and the absence of a
  second `shown` log, but was not explicitly re-stated by the holder. Overall `PASS`
  with that note.
- **D5:** `PASS` — duplicate FINAL produced no `shown`, no siren start, no content
  change, no notification change.
- **D6:** `PASS` — stale revision produced no UI/notification/siren change; the gate
  ran before dedup as designed.
- **D7:** foreground path creates no alert system notification, so notification-ID
  update is not applicable; remains `NOT RUN` for the background path.
- **D8:** `PARTIAL` — start idempotence and no second-start log; mute persistence and
  activity recreation were not tested.
- **D11:** `PARTIAL` — cleanup stopped the siren (42.1 s played) and removed the run-3
  event, but the screen showed the promoted leftover run-2 event, so a clean empty
  screen was not demonstrated.
- **D10:** `NOT RUN` — only indirect gate-before-dedup ordering was observed; the
  manual out-of-radius-then-eligible case was not executed.
- **D2/D3/D4/D9/D12:** `NOT RUN`/`BLOCKED` — device battery died.

**What remains unverified:** background WS paths, emergency system notification and
its identity/update, full-screen `WarningActivity`, OS re-alert effects on lock/unlock,
mute persistence and activity-recreation siren idempotence, the clean-board cleanup
screen, the manual gate-before-dedup case, and process-death behavior. `EEW-T-04`
remains `IMPLEMENTED`.

**Related:** [EEW-T-04](20-tasks.md#eew-t-04), [EEW-T-09](20-tasks.md#eew-t-09),
[EEW-V-04](50-validation.md#eew-v-04),
[70-device-test-checkpoints.md](70-device-test-checkpoints.md).
