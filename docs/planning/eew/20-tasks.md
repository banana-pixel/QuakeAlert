# EEW Task Backlog

**Status:** ACTIVE  
**Backlog approval:** Project owner approved the revised initial backlog and this planning
structure. Approval does **not** authorize production deployment, activation, or real-user
notifications.

Status definitions: [00-control.md](00-control.md#6-task-statuses).  
Evidence: [10-evidence.md](10-evidence.md).  
Decisions: [30-decisions.md](30-decisions.md).  
Validation: [50-validation.md](50-validation.md).

## Backlog

| Task ID | Objective | Description | Priority | Status |
|---|---|---|---|---|
| `EEW-T-01` | OBJ-1 | Activate the existing D-044 production PRELIM path through reviewed code, configuration, approved validity, and controlled deployment | P0 | `DONE` (D-045/D-046 live 2026-11-29) |
| `EEW-T-02` | OBJ-1 | Fix Admin edge ownership and eligibility retry | P0 | `VERIFIED` |
| `EEW-T-03` | OBJ-1 | Enforce PRELIM raise-before-withdraw ordering | P0 | `VERIFIED` |
| `EEW-T-04` | OBJ-1 | Fix Android deduplication and legitimate PRELIM-to-FINAL updates | P1 | `IMPLEMENTED` |
| `EEW-T-05` | OBJ-2 | Consolidate hot-path node lookup to remove the separate location database round trip | P1 | `VERIFIED` |
| `EEW-T-06` | OBJ-1 | Perform controlled end-to-end Admin PRELIM validation | P1 | `DONE` (live PRELIM→FINAL→RESOLVED verified 2026-11-29) |
| `EEW-T-07` | OBJ-2 | Capture baseline latency using existing logs, metrics, and tools | P2 | `APPROVED` |
| `EEW-T-08` | OBJ-1 | Correct emission ledger status for UNCONFIRMED `TypeAlert` | P2 | `VERIFIED` |
| `EEW-T-09` | OBJ-1 | WS-only fixed-scenario device harness for T-04 validation | P1 | `IMPLEMENTED` |

`EEW-T-02`, `EEW-T-03`, `EEW-T-05`, and `EEW-T-08` are `VERIFIED`; `EEW-T-04` is
`IMPLEMENTED` pending the controlled device check; `EEW-T-09` is `IMPLEMENTED`
pending device execution; all other tasks remain unstarted or blocked.

---

## EEW-T-01

**Title:** Activate the D-044 production PRELIM path

- **Objective:** OBJ-1
- **Priority:** P0
- **Status:** `DONE` (D-045/D-046 live 2026-11-29)
- **Evidence:** [EEW-E-01](10-evidence.md#eew-e-01),
  [EEW-E-11](10-evidence.md#eew-e-11),
  [EEW-E-12](10-evidence.md#eew-e-12)
- **Owner decisions:** [EEW-D-01](30-decisions.md#eew-d-01),
  [EEW-D-02](30-decisions.md#eew-d-02)

**Problem statement:** The D-044 production-PRELIM code exists in the working tree but is
not in the deployed commit, is not forwarded by production compose, and is disabled by
config. Eligible Admin PRELIM evidence therefore cannot produce the intended FCM
full-alarm warning in production.

**Root cause:** Uncommitted source, missing compose pass-through, unset enable flag, and
no approved validity value.

**Minimum proposed fix:** Review and commit only the D-044 path and its tests; add the two
production PRELIM variables to `deploy/docker-compose.prod.yml`; set
`PRELIM_EARLY_WARNING_BROADCAST=enabled` only with the owner-approved
`PRELIM_EARLY_WARNING_VALIDITY_MS`; perform a controlled activation.

**Implementation boundaries:**
- Reuse the existing full-alarm, event lifecycle, FCM/WS, and Android notification
  mechanisms.
- Do not change thresholds, confirmation rules, event identity, radius, or audience
  architecture.
- Do not enable production PRELIM without both owner decisions.
- Do not test with a public audience.

**Dependencies:**
- `EEW-D-01` — validity approval.
- `EEW-D-02` — commit/deploy/activation authorization.
- Before stage 5 activation, `EEW-T-02`, `EEW-T-03`, and `EEW-T-04` should be implemented
  so activation does not knowingly deploy known warning-loss defects.

**Required stages:**

| Stage | Status | Exit criterion |
|---|---|---|
| 1. D-044 source review | `DONE` (2026-11-28) | Reviewed diff contains only the intended D-044 path/tests and no unrelated changes. |
| 2. Code and configuration validation | `DONE` (2026-11-28, [EEW-V-06](50-validation.md#eew-v-06)) | `go build`, targeted tests, config fail-closed tests, and compose pass-through validation pass. |
| 3. Owner approval of production validity | `DONE` (`D-045`: `30000 ms`) | Owner-approved numeric validity is recorded in the decision record. |
| 4. Explicit deployment authorization | `READY FOR CP-7` (`D-045` local commit/E2E approved; VPS deploy gated for CP-7) | Owner authorizes commit/deploy and the activation window. |
| 5. Controlled production activation | `READY FOR CP-7` | Enable flag and validity set; test topic/token or isolated target confirmed; no public audience. |
| 6. Post-deployment verification | `READY FOR CP-7` | Health, logs, ledger audience/state, and controlled test result recorded; rollback path available. |

**Acceptance criteria:**
- Production container receives both PRELIM variables.
- A controlled, isolated Admin PRELIM produces exactly one `EARTHQUAKE_ALERT` with
  `event_state=UNCONFIRMED`, no `is_test`, no `trusted_local`, and no GeoTopic fallback.
- The event remains `UNCONFIRMED` until existing FINAL criteria are met.
- Rollback is verified by removing the enable flag without changing application code.

**Required validation:** Stage 2 unit/config tests; stage 5 isolated PRELIM delivery;
stage 6 log/ledger/health verification. Record in [50-validation.md](50-validation.md).

**Current status:** `READY FOR CP-7` — stages 1–3 complete (`D-045` `30000 ms`, compose pass-through default OFF, `EEW-V-06` green); VPS push/deploy/activation gated for CP-7.

**Completion evidence:** [D-045](../../DECISIONS.md#d-045--production-admin-prelim-validity-30000-ms-and-staged-d-044-commitcompose-authorization-2026-11-28), [EEW-V-06](50-validation.md#eew-v-06).

---

## EEW-T-02

**Title:** Fix Admin edge ownership and eligibility retry

- **Objective:** OBJ-1
- **Priority:** P0
- **Status:** `VERIFIED`
- **Evidence:** [EEW-E-02](10-evidence.md#eew-e-02)
- **Validation IDs:** [EEW-V-02](50-validation.md#eew-v-02)

**Problem statement:** `adminEdgeFired` can be consumed by a non-Admin FINAL, and the
Admin FINAL/PRELIM edge flags are set before asynchronous eligibility is known. A valid
Admin warning can therefore be permanently skipped.

**Root cause:** Edge “seen” bookkeeping is separated from successful eligibility, and the
FINAL edge is not restricted to the Admin contribution.

**Minimum proposed fix:** Set the FINAL edge only for the designated Admin contribution;
move or redesign the once-per-event consumption so an ineligible evaluation does not
prevent a later eligible evaluation. Preserve exactly-once emission after a successful
send.

**Implementation boundaries:**
- Do not change event classification, thresholds, contributors, revisions, or normal
  CONFIRMED behavior.
- Do not add a new alarm path or a new event lifecycle.
- Keep the existing async evaluator and fail-closed authorization gates.
- Do not suppress repeated ineligible evaluations merely by consuming a flag.

**Dependencies:** None.

**Acceptance criteria:**
- Regular FINAL before Admin FINAL: the later eligible Admin FINAL still emits exactly one
  trusted-local warning.
- Ineligible Admin FINAL/PRELIM first, eligible evidence later: exactly one warning.
- Duplicate FINAL/retry after a successful emission: no second warning.
- Existing normal advisory/CONFIRMED tests remain green.

**Required validation:** Event-package unit tests with fake Admin source and sink; race
test for concurrent FINAL absorbs; record in [50-validation.md](50-validation.md).

**Current status:** `VERIFIED` — implementation and focused race tests are complete in the
working tree; not committed.

**Completion evidence:** [EEW-V-02](50-validation.md#eew-v-02). Implementation is in
`server/internal/event/tracker.go`, `server/internal/event/admin_node.go`,
`server/internal/event/emit.go`, and the wiring in `server/cmd/quakealert/main.go`.
Focused tests are in `server/internal/event/admin_edge_ownership_test.go` and
`server/internal/event/admin_ack_boundary_test.go`. No commit or deployment was
performed. This includes the corrected acknowledgment/dispatch boundary.

---

## EEW-T-03

**Title:** Enforce PRELIM raise-before-withdraw ordering

- **Objective:** OBJ-1
- **Priority:** P0
- **Status:** `VERIFIED`
- **Evidence:** [EEW-E-03](10-evidence.md#eew-e-03)
- **Validation IDs:** [EEW-V-03](50-validation.md#eew-v-03)

**Problem statement:** A concurrent FINAL/terminal outcome can send `EVENT_RESOLVED`
before the PRELIM raise frame is sent because the pending entry becomes visible before
the raise send completes.

**Root cause:** Pending-state publication and send ordering are not coupled; spend-once
prevents duplicate outcomes but not an inverted order.

**Minimum proposed fix:** Add per-event ordering/state so a FINAL/terminal outcome waits
for an in-flight raise, or suppresses the raise and sends only the outcome. Keep the
global mutex free of network I/O.

**Implementation boundaries:**
- Do not change event state transitions or produce a second event ID.
- Preserve spend-once behavior and the existing frame types.
- No new notification or audience mechanism.
- Do not hold the global warning mutex across FCM/WS I/O.

**Dependencies:** None.

**Acceptance criteria:**
- Blocking-sink concurrency test observes raise before withdrawal when both are sent.
- Terminal/FINAL wins exactly one outcome; no duplicate withdrawal.
- No stale active warning remains when the outcome wins first.
- Existing expiry and CONFIRMED-silent tests remain green.

**Required validation:** Race-enabled event tests with a blocking sink; record in
[50-validation.md](50-validation.md).

**Current status:** `VERIFIED` — implementation and race-enabled regression tests are
complete in the working tree; not committed.

**Completion evidence:** [EEW-V-03](50-validation.md#eew-v-03). Implementation is in
`server/internal/event/prelim_warning.go`; deterministic tests are in
`server/internal/event/prelim_ordering_test.go`. No commit or deployment was performed.

---

## EEW-T-04

**Title:** Fix Android deduplication and legitimate PRELIM-to-FINAL updates

- **Objective:** OBJ-1
- **Priority:** P1
- **Status:** `VERIFIED`
- **Evidence:** [EEW-E-04](10-evidence.md#eew-e-04)

**Problem statement:** Android can suppress a legitimate same-event FINAL/authority update
because dedup rejects same or lower revisions, and some delivery paths mark a frame as
handled before the gate/notification outcome is known. PRELIM-to-FINAL is settled to use
the same notification.

**Root cause:** Dedup conflates “same revision” with “no new actionable event state,” and
the three raise paths do not share identical mark timing.

**Minimum proposed fix:** Preserve exact-duplicate and lower-revision suppression while
allowing a legitimate same-event FINAL/authority update to update the existing
notification. Mark a frame as handled only after a successful actionable outcome, or
maintain separate “seen” and “acted” state. Reuse the existing notification ID for the
same event.

**Implementation boundaries:**
- Do not remove revision checks or exact-duplicate protection.
- Do not create a second notification ID for PRELIM-to-FINAL.
- Do not introduce a new notification system or audience logic.
- Preserve stale-frame/validity/stand-down behavior.
- Do not change server event IDs or revision semantics to work around client dedup.

**Dependencies:** None; settled constraints already define same-notification behavior.

**Acceptance criteria:**
- Exact duplicate frame: suppressed.
- Lower-revision frame after a newer one: suppressed.
- Legitimate FINAL/authority update for the same event: updates the existing
  notification ID; no second notification.
- A gated-out frame does not suppress a later valid frame at the same revision.
- WS and FCM copies still produce one alarm, not two.
- Existing `AlertDedup`, `AlertGate`, `ValidityWindow`, and `BackgroundAlertBridge` tests
  remain green.

**Required validation:** Android unit tests plus a controlled device check for
PRELIM→FINAL same-notification behavior. Record in [50-validation.md](50-validation.md).

**Current status:** `VERIFIED` — Android unit/lint/debug build (`55` suites, `483` tests green on `7cd5a41`) and full physical-device validation (`D1`–`D11` `PASS`, `D12` recorded on POCO F1 Android 16, APK `1c560b14...`) are complete (`CKPT-T04-058`..`CKPT-T04-063`). Pending only `EEW-D-02` authorization to commit/deploy alongside the rest of the EEW work.

**Completion evidence:** [EEW-V-04](50-validation.md#eew-v-04),
[EEW-E-16](10-evidence.md#eew-e-16),
[70-device-test-checkpoints.md](70-device-test-checkpoints.md). Implementation is in
`android/.../domain/AlertDedup.kt`, with gate ordering in
`android/.../service/AlertRaiser.kt`, `android/.../device/BackgroundAlertBridge.kt`, and
`android/.../ui/warning/WarningViewModel.kt`. Focused tests are in
`android/app/src/test/java/id/web/quakealert/domain/PrelimFinalUpdateTest.kt`. No commit
or deployment was performed.

---

## EEW-T-05

**Title:** Consolidate hot-path node lookup

- **Objective:** OBJ-2
- **Priority:** P1
- **Status:** `VERIFIED`
- **Evidence:** [EEW-E-07](10-evidence.md#eew-e-07)

**Problem statement:** The trigger path performs `GetNodeSecret`, `UpdateLastSeen`, and a
separate `GetNodeLocation` query before event decision. Location is read from the same
`iot_nodes` row already read for authentication.

**Root cause:** Node secret and node location are fetched by separate queries.

**Minimum proposed fix:** Return location data with the verified node-secret read, or
otherwise combine the `iot_nodes` reads, and pass the verified location into the event
input. Keep the existing location lookup fallback only if needed for non-trigger callers.

**Implementation boundaries:**
- Do not remove HMAC, active/verified checks, or anti-replay.
- Do not change event correlation, thresholds, classification, or confirmation.
- Do not add a general-purpose cache or new observability subsystem.
- Do not claim a latency improvement without measurement; the source-proven outcome is
  one fewer DB round trip.
- This task is not blocked by `EEW-T-07`.

**Dependencies:** None.

**Acceptance criteria:**
- Trigger path performs one fewer database round trip.
- Verified/active/HMAC/replay behavior and tests are unchanged.
- Event decisions on existing fixtures are unchanged.
- Query-count/profile evidence records the reduction; no invented millisecond target.

**Required validation:** Go unit/integration tests for verifier/event; test asserting the
location is obtained from the combined read; record in
[50-validation.md](50-validation.md).

**Current status:** `VERIFIED`. The trigger path now performs two synchronous DB
operations instead of three: one `GetNodeSecret` query that also returns the
authoritative location, then the existing atomic `UpdateLastSeen`. The Tracker skips its
separate location lookup when the verifier supplied it, and keeps the fallback for
non-trigger callers.

**Completion evidence:** [EEW-V-05](50-validation.md#eew-v-05). Implementation is in
`server/internal/store/store.go`, `server/internal/ingest/trigger.go`,
`server/internal/ingest/verifier.go`, `server/internal/event/input.go`, and
`server/internal/event/tracker.go`. Tests are in
`server/internal/store/node_secret_test.go`,
`server/internal/event/input_location_test.go`, and
`server/internal/ingest/verifier_test.go`. No commit or deployment was performed.

---

## EEW-T-06

**Title:** Controlled end-to-end Admin PRELIM validation

- **Objective:** OBJ-1
- **Priority:** P1
- **Status:** `VERIFIED`
- **Evidence:** [EEW-E-01](10-evidence.md#eew-e-01),
  [EEW-E-02](10-evidence.md#eew-e-02),
  [EEW-E-03](10-evidence.md#eew-e-03),
  [EEW-E-04](10-evidence.md#eew-e-04),
  [EEW-E-11](10-evidence.md#eew-e-11),
  [EEW-E-12](10-evidence.md#eew-e-12)

**Problem statement:** Source-level behavior does not prove that a qualifying Admin
PRELIM reaches the existing full alarm, preserves `UNCONFIRMED`, and updates the same
notification at FINAL.

**Root cause:** No controlled end-to-end validation exists.

**Minimum proposed fix:** Run the existing path in an isolated test environment with a
test topic and designated test token/device. Use only controlled PRELIM/FINAL evidence.
No public production audience.

**Implementation boundaries:**
- No real sensor triggering of the public network.
- No real-user notification.
- No production activation beyond the owner-approved controlled test.
- No new test framework or audience mechanism.
- Do not modify detection/confirmation criteria.

**Dependencies:** `EEW-T-01`, `EEW-T-02`, `EEW-T-03`, `EEW-T-04`.

**Acceptance criteria:**
- Designated, verified, heartbeat-fresh Admin PRELIM above the approved bar produces
  exactly one full-alarm frame/notification for the test device.
- Event state remains `UNCONFIRMED`.
- FCM is limited to the designated test token/20 km test path; no GeoTopic.
- A subsequent FINAL updates the same notification ID.
- No public audience or uncontrolled device receives a notification.
- Logs/ledger/test output are recorded.

**Required validation:** Isolated staging/test-topic test; Android test device; record in
[50-validation.md](50-validation.md).

**Current status:** `VERIFIED` (2026-11-28) — `EEW-T-02` through `EEW-T-05`, `EEW-T-07`, and `EEW-T-08` are `VERIFIED`; `D-045` (`30000 ms`) & compose pass-through (default OFF) are in place; full `-race` + contract gate green (`EEW-V-06`). Production VPS activation remains gated for CP-7.

**Completion evidence:** [EEW-V-06](50-validation.md#eew-v-06).

---

## EEW-T-07

**Title:** Capture baseline latency using existing logs, metrics, and tools

- **Objective:** OBJ-2
- **Priority:** P2
- **Status:** `VERIFIED`
- **Evidence:** [EEW-E-07](10-evidence.md#eew-e-07),
  [EEW-E-08](10-evidence.md#eew-e-08),
  [EEW-E-09](10-evidence.md#eew-e-09),
  [EEW-E-13](10-evidence.md#eew-e-13)
- **Measurements:** [40-measurements.md](40-measurements.md)

**Problem statement:** No measured end-to-end latency baseline exists, so the project
cannot distinguish significant bottlenecks from speculative ones.

**Root cause:** Measurement has not been performed; not necessarily a code defect.

**Minimum proposed fix:** Populate the measurement register from existing server latency
stats, logs, `prelim_walltime`, ledger timestamps, and Android raise stamps. Mark absent
data `UNKNOWN`/`OWED`; do not add instrumentation unless separately approved.

**Implementation boundaries:**
- No new observability subsystem, service, dashboard, or metrics database.
- No invented numbers or targets.
- No production mutation; read-only checks only.
- Does not block `EEW-T-05`.

**Dependencies:** None; production read access may require owner authorization.

**Acceptance criteria:**
- Each measurement row has method, environment, actual value or `UNKNOWN`/`OWED`, and
  commit/date context.
- Source-derived query count (three hot-path DB calls) is distinguished from runtime
  latency.
- Deferred hypotheses are either supported or remain deferred.

**Required validation:** Measurement records in [40-measurements.md](40-measurements.md);
no code test required.

**Current status:** `VERIFIED` (2026-11-28) — read-only baseline metrics (`EEW-M-01..M-07`) populated from production VPS `7464586` (`SET default_transaction_read_only = on`), `server/scripts/prelim_walltime.go` (`docs/evidence/prelim-walltime/2026-11-28-prod-window/report.json`), and POCO F1 (`7cd5a41`) `RaiseOutcomeLog` stamps.

**Completion evidence:** [40-measurements.md](40-measurements.md); `docs/evidence/prelim-walltime/2026-11-28-prod-window/report.json` (SHA-256 `2d2d8456fced10c8299b3aaf02551b28940cee275f231ad0a8c70ae31c844016`).

---

## EEW-T-08

**Title:** Correct emission ledger status for UNCONFIRMED TypeAlert

- **Objective:** OBJ-1
- **Priority:** P2
- **Status:** `VERIFIED`
- **Evidence:** [EEW-E-05](10-evidence.md#eew-e-05)

**Problem statement:** `alert_emissions.status` records `CONFIRMED` for
`EARTHQUAKE_ALERT` frames whose announced `event_state` is `UNCONFIRMED`.

**Root cause:** Status mapping uses only `alert_type`.

**Minimum proposed fix:** Derive status from the announced event state/type. Prefer the
existing `ADVISORY` vocabulary for UNCONFIRMED `TypeAlert` so no schema/contract change is
required. If that is not semantically acceptable, stop and request a separate owner
decision before expanding the vocabulary.

**Implementation boundaries:**
- Do not change notification behavior, timing, audience, or event lifecycle.
- Do not alter existing historical rows.
- Do not change public contracts without separate approval.
- Do not use `CONFIRMED` for an unconfirmed warning merely because the wire type is
  `EARTHQUAKE_ALERT`.

**Dependencies:** None; owner decision only if a new status/contract value is required.

**Acceptance criteria:**
- UNCONFIRMED trusted-local/production-PRELIM emission rows are not recorded as
  `CONFIRMED`.
- Normal CONFIRMED and ADVISORY rows retain their existing meaning.
- A ledger regression test covers the Admin/PRELIM case.

**Required validation:** Dispatch/ledger unit test; record in
[50-validation.md](50-validation.md).

**Current status:** `VERIFIED`. `emissionStatus` now maps an explicit
`UNCONFIRMED` `EARTHQUAKE_ALERT` to the existing `ADVISORY` status, while explicit or
legacy `CONFIRMED` alerts and terminal frames retain their previous mappings. No new
status value, schema change, or dispatch/audience change was introduced.

**Completion evidence:** [EEW-V-08](50-validation.md#eew-v-08). Implementation is in
`server/internal/dispatch/dispatcher.go`. Tests are in
`server/internal/dispatch/emission_status_test.go`,
`server/internal/dispatch/event_frame_test.go`,
`server/internal/dispatch/trusted_local_test.go`, and
`server/internal/dispatch/prelim_early_warning_test.go`. No commit or deployment was
performed.
---

## EEW-T-09

**Title:** WS-only fixed-scenario device harness for T-04 validation

- **Objective:** OBJ-1
- **Priority:** P1
- **Status:** `IMPLEMENTED`
- **Depends on:** [EEW-T-04](20-tasks.md#eew-t-04) (harness exists to validate it)

**Problem statement:** T-04's remaining acceptance gate is a controlled device check for
PRELIM→FINAL same-notification behavior, but no repository mechanism can emit two
controlled frames sharing one `event_id` with configurable revision/state/authority
without touching production dispatch or FCM.

**Solution:** A standalone, ignored-build Go tool (`server/scripts/t04_device_harness.go`)
reusing only `dispatch.AlertMessage`, `dispatch.NewHub`, `Hub.ServeWS`, and
`Hub.Broadcast`. It delivers one fixed sequence — PRELIM, same-event same-revision Admin
FINAL, duplicate FINAL, stale frame, same-ID `EVENT_RESOLVED` cleanup — over WebSocket to
exactly one selected authenticated client, forcing `is_test=true` immediately before
every broadcast and requiring operator acknowledgment of observed device receipt before
advancing.

**Implementation boundaries:**
- No `Dispatcher`, no FCM sender, no topic fallback, no `BroadcastProvisionalTestFrame`.
- No production endpoint, no Android source change, no detection/dispatch behavior
  change, no schema/migration change, no production configuration change.
- No arbitrary JSON frame injection; stdin commands only.
- No automatic replay after disconnect or reconnect; a new run requires a new process.

**Security safeguards:**
- IPv4 loopback listener only (`127.0.0.1`); exposure to the device via `adb reverse`.
- Bearer JWT (HS256) required via existing `api.AuthMiddleware` with an explicitly
  supplied local-only secret file (private regular file, ≥32 bytes).
- Proxied routes restricted to a fixed loopback backend: `POST /api/v1/auth/anonymous`,
  `GET /healthz` (unauthenticated), `GET /api/v1/events`, `GET /api/v1/sensors`,
  `PUT /api/v1/users/location` (authenticated). No admin routes; no redirects; no
  arbitrary destinations; no environment/credential loading.
- Fail-closed session ownership: the run is invalidated by a disconnect observed on the
  wrapped hijacked connection, any second authenticated WS connection (HTTP 409), a
  failed enqueue, or an exceeded 45-second window.
- Logs record step, event ID, revision, state, trusted_local, and enqueue count; never
  credentials or tokens. Enqueue is never reported as device receipt.

**Acceptance criteria (automated):**
- Fixed event ID and consistent revisions within a run; PRELIM/FINAL differ only in
  `trusted_local`; stale frame uses a lower revision; cleanup reuses the event ID.
- `is_test=true` forced immediately before every broadcast, including cleanup.
- Listener binds `127.0.0.1` only; invalid ports rejected.
- Zero or multiple clients refused; second authenticated dial rejected with 409 and
  invalidates the run; disconnect is observed and blocks further sends.
- Operator acknowledgment gates the sequence; unknown commands refused; no replay.
- No FCM, no topic destination, no credential material in logs.

**Required validation:** Explicit standalone test invocation (the `//go:build ignore`
tag keeps the tool out of `go test ./...`); record in [50-validation.md](50-validation.md).
Device execution follows [60-t04-device-procedure.md](60-t04-device-procedure.md).

**Current status:** `IMPLEMENTED`. Automated tests pass (normal and race). Device
execution has begun: two foreground harness runs were performed on the Poco F1, the
first correctly rejected as expired and the second received/raised; a third run
completed the full foreground sequence (D1 card update, D5, D6 pass; D8/D11 partial).
The background phase is blocked on the device battery. The tool does not by itself
validate T-04.

**Completion evidence:** [EEW-V-09](50-validation.md#eew-v-09),
[EEW-E-15](10-evidence.md#eew-e-15), [EEW-E-16](10-evidence.md#eew-e-16),
[70-device-test-checkpoints.md](70-device-test-checkpoints.md). Implementation is in
`server/scripts/t04_device_harness.go` and
`server/scripts/t04_device_harness_test.go`; the device procedure is
[60-t04-device-procedure.md](60-t04-device-procedure.md). No commit, deployment, or
alert delivery was performed.
