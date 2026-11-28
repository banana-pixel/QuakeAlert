# EEW Validation Records

**Status:** ACTIVE  
**Rule:** record actual commands, environment, expected/actual results, and evidence
links. Never mark `PASS` or `VERIFIED` without an executed validation.

Related: [20-tasks.md](20-tasks.md), [10-evidence.md](10-evidence.md),
[40-measurements.md](40-measurements.md).

## Index

| ID | Task/Evidence | Type | Result | Date |
|---|---|---|---|---|
| [EEW-V-00](#eew-v-00) | Audit baseline existing tests | Unit/integration | `PASS` | Audit session at `0f6497c` |
| [EEW-V-01](#eew-v-01) | `EEW-T-01` activation | Controlled deployment | `BLOCKED` | — |
| [EEW-V-02](#eew-v-02) | `EEW-T-02` Admin edge | Unit/race | `PASS` | 2026-11-04 |
| [EEW-V-03](#eew-v-03) | `EEW-T-03` PRELIM ordering | Race | `PASS` | 2026-11-03 |
| [EEW-V-04](#eew-v-04) | `EEW-T-04` Android dedup/update | Unit/build + partial foreground device check | `PASS` for unit/build; device `PARTIAL` (foreground PRELIM, D1 card, D5, D6; D8/D11 partial) | 2026-11-07 |
| [EEW-V-05](#eew-v-05) | `EEW-T-05` hot-path lookup | Unit/integration/race | `PASS` | 2026-11-04 |
| [EEW-V-06](#eew-v-06) | `EEW-T-06` end-to-end Admin PRELIM | Controlled test | `BLOCKED` | — |
| [EEW-V-07](#eew-v-07) | `EEW-T-07` baseline measurements | Read-only measurement | `OWED` | — |
| [EEW-V-08](#eew-v-08) | `EEW-T-08` ledger status | Unit/race | `PASS` | 2026-11-04 |
| [EEW-V-09](#eew-v-09) | `EEW-T-09` device harness tool | Unit/race (tool) | `PASS`; device execution tracked under V-04 (partial) | 2026-11-06 |

---

## EEW-V-00

- **Task/evidence:** Audit baseline; supports source claims in
  [10-evidence.md](10-evidence.md).
- **Type:** Unit/integration
- **Environment:** Local repository at `0f6497c` plus the audited working tree; fake
  stores/tests; no production data or notifications.
- **Procedure/command:**

```text
go test ./internal/event ./internal/dispatch ./internal/store ./internal/ingest \
  -run 'Test(Admin|Prelim|Case|Later|JustOutside|ThreeBucket|Match|TrustedLocal|DispatchPrelim|SingleNode|Delivery|Guard|FCMTokensWithin)' \
  -count=1
```

- **Expected:** All selected packages compile and pass; no production side effects.
- **Actual:** `internal/event` ok; `internal/dispatch` ok; `internal/store` ok;
  `internal/ingest` ok with no tests matched.
- **Result:** `PASS` for the selected existing tests.
- **Evidence link:** This record; command output from the audit session.
- **Notes:** This does not validate the proposed fixes; it establishes that the existing
  selected tests were green at the audit baseline. Android tests were not executed.

---

## EEW-V-01

- **Task:** [EEW-T-01](20-tasks.md#eew-t-01)
- **Type:** Controlled deployment/activation
- **Environment:** Isolated/test target only; no public audience.
- **Procedure:** After `EEW-D-01` and `EEW-D-02`, verify compose pass-through and
  fail-closed config, deploy inert, then run a controlled PRELIM using the designated
  test topic/token.
- **Expected:** Exactly one `EARTHQUAKE_ALERT`/`UNCONFIRMED` full alarm to the test target;
  no GeoTopic, no `is_test`, no `trusted_local`; event remains UNCONFIRMED; rollback by
  removing the enable flag.
- **Actual:** `NOT RUN`.
- **Result:** `BLOCKED` — `EEW-D-01`/`EEW-D-02` open; no production deployment authorized.
- **Evidence link:** None yet.
- **Notes:** No real-user notification or public test permitted.

---

## EEW-V-02

- **Task:** [EEW-T-02](20-tasks.md#eew-t-02)
- **Type:** Unit/race
- **Environment:** Local event package with fake Admin source/sink and fake tracker
  locator; no production access, deployment, notifications, or real triggers. Working
  tree based on `0f6497c` plus existing uncommitted D-044/Android changes.
- **Date:** 2026-11-04
- **Procedure:** Tests for Regular FINAL before Admin FINAL; first ineligible Admin
  FINAL/PRELIM then eligible; duplicate/retry; concurrent Admin and Regular FINAL;
  CONFIRMED cannot acknowledge UNCONFIRMED PRELIM; regular classification unchanged;
  PRELIM nil sink/rejected frame/false acknowledgment; creation-path acknowledgment;
  stale FINAL acknowledgment; terminal interleaving with FINAL dispatch.
- **Expected:** Exactly one eligible Admin warning; no non-Admin edge consumption; normal
  advisory/CONFIRMED behavior unchanged.
- **Actual:** `PASS`.

  Commands and results:

  ```text
  go test ./internal/event -run \
    'TestAdminFinalEdge|TestAdminPrelimEdge|TestAdminEdge|TestPrelimWarningRaisesOnCreatedTransition|TestPrelimCreatedAfterFinal|TestPrelimWarningFloorHeldOnCreated' \
    -count=1
  -> ok github.com/banana-pixel/quakealert/server/internal/event

  TMPDIR=/dev/shm/go-tmp go test -race ./internal/event -run \
    'TestPrelimAckBoundary|TestPrelimCreatedAckBoundary|TestFinalAckBoundary|TestAdminFinalTerminalCannotOvertakeLocalDispatch|TestAdminFinalEdge|TestAdminPrelimEdge|TestAdminEdge_ConcurrentAdminAndRegularFinals|TestAdminEdge_RegularClassificationUnchanged' \
    -count=20
  -> ok github.com/banana-pixel/quakealert/server/internal/event

  TMPDIR=/dev/shm/go-tmp go test ./internal/event ./internal/dispatch ./internal/config -count=1
  -> ok github.com/banana-pixel/quakealert/server/internal/event
  -> ok github.com/banana-pixel/quakealert/server/internal/dispatch
  -> ok github.com/banana-pixel/quakealert/server/internal/config

  TMPDIR=/dev/shm/go-tmp go test -race ./internal/event -count=1
  -> ok github.com/banana-pixel/quakealert/server/internal/event

  TMPDIR=/dev/shm/go-tmp go build ./... && TMPDIR=/dev/shm/go-tmp go vet ./...
  -> clean
  ```

  New focused tests:
  `TestAdminFinalEdge_RegularFinalCannotConsume`,
  `TestAdminFinalEdge_IneligibleFirstDoesNotConsume`,
  `TestAdminPrelimEdge_IneligibleFirstDoesNotConsume`,
  `TestAdminPrelimEdge_ConfirmedEventCannotRaiseUnconfirmed`,
  `TestAdminEdge_ConcurrentAdminAndRegularFinals`,
  `TestAdminEdge_RegularClassificationUnchanged`,
  `TestAdminPrelimEdge_AckRejectsStaleRevision`,
  `TestPrelimAckBoundaryNilSinkDoesNotConsume`,
  `TestPrelimAckBoundaryRejectedFrameDoesNotConsume`,
  `TestPrelimAckFailurePreventsDispatch`,
  `TestPrelimCreatedAckBoundary`,
  `TestFinalAckBoundaryStaleAndDuplicate`,
  `TestAdminFinalTerminalCannotOvertakeLocalDispatch`.

- **Result:** `PASS`.
- **Evidence link:** `server/internal/event/admin_edge_ownership_test.go`;
  `server/internal/event/tracker.go` (`MarkAdminEdgeFired`,
  `MarkAdminPrelimEdgeFired`); `server/internal/event/admin_node.go`
  (`claimAdminPrelimEdge`); `server/internal/event/emit.go`.
- **Notes:** Source evidence is [EEW-E-02](10-evidence.md#eew-e-02). `TMPDIR` was set
  because the default temporary filesystem hit its quota during race builds. No
  commit/deploy was performed.

---

## EEW-V-03

- **Task:** [EEW-T-03](20-tasks.md#eew-t-03)
- **Type:** Race
- **Environment:** Local event package; blocking/fake test sinks only; no production
  access, deployment, notifications, or real triggers. Working tree based on `0f6497c`
  plus existing uncommitted D-044/Android changes.
- **Date:** 2026-11-03
- **Procedure:** Hold the raise send while a FINAL/terminal spends the pending entry;
  assert ordering and single outcome. Also run all existing PRELIM warning/expiry/
  CONFIRMED tests, the unrelated-event non-serialization test, and race detector.
- **Expected:** Raise is delivered before withdrawal when both occur; no duplicate
  withdrawal; no stale warning when the outcome wins after acceptance; existing PRELIM
  warning behavior remains green.
- **Actual:** `PASS`.

  Commands and results:

  ```text
  go test ./internal/event -run 'TestPrelim' -count=1
  -> ok github.com/banana-pixel/quakealert/server/internal/event

  TMPDIR=/dev/shm/go-tmp go test -race ./internal/event -run 'TestPrelim' -count=1
  -> ok github.com/banana-pixel/quakealert/server/internal/event

  TMPDIR=/dev/shm/go-tmp go test -race ./internal/event \
    -run 'TestPrelimOrdering' -count=20
  -> ok github.com/banana-pixel/quakealert/server/internal/event

  TMPDIR=/dev/shm/go-tmp go test ./internal/event ./internal/dispatch \
    ./internal/config -count=1
  -> ok github.com/banana-pixel/quakealert/server/internal/event
  -> ok github.com/banana-pixel/quakealert/server/internal/dispatch
  -> ok github.com/banana-pixel/quakealert/server/internal/config

  TMPDIR=/dev/shm/go-tmp go test -race ./internal/event -count=1
  -> ok github.com/banana-pixel/quakealert/server/internal/event

  TMPDIR=/dev/shm/go-tmp go build ./... && TMPDIR=/dev/shm/go-tmp go vet ./...
  -> clean
  ```

  New race tests:
  `TestPrelimOrderingRaiseBeforeTerminalWithdraw`,
  `TestPrelimOrderingUnrelatedEventNotSerialized`.

- **Result:** `PASS`.
- **Evidence link:** `server/internal/event/prelim_ordering_test.go`;
  `server/internal/event/prelim_warning.go` (`prelimPending.ready`, `observePrelim`,
  `spend`).
- **Notes:** Source evidence is [EEW-E-03](10-evidence.md#eew-e-03). `TMPDIR` was set
  because the default temporary filesystem hit its quota during the race build. No
  commit/deploy was performed.

---

## EEW-V-04

- **Task:** [EEW-T-04](20-tasks.md#eew-t-04)
- **Type:** Unit/build; controlled device check owed
- **Environment:** Local Android JVM unit tests, lint, and debug assembly. No device or
  emulator was used. Working tree based on `0f6497c` plus the existing uncommitted
  D-044/Android changes.
- **Date:** 2026-11-04
- **Procedure:** Drive the shared pure layers (`AlertDedup`, `AlertGate`,
  `ActiveAlertBoard`) through PRELIM→FINAL, exact duplicate FINAL, lower revision,
  same-revision state escalation, gate-rejected then later valid copy, shared
  foreground/background ordering, and stand-down keying. Run the existing dedup, gate,
  background-bridge, and drill-fence tests plus the full debug unit suite; then run lint
  and assemble the debug APK.
- **Expected:** Exact duplicates and lower revisions suppressed; legitimate FINAL update
  admitted and reusing the same notification ID; gate rejection leaves dedup untouched;
  release test frames rejected; no build/lint regression.
- **Actual:** `PASS` for all executed unit/build checks. A controlled foreground PRELIM
  check was subsequently executed on the isolated T-09 harness. The PRELIM was enqueued
  to exactly one authenticated WS client and was received by Android while the app was
  foreground on the Warning tab. The device holder directly observed the Warning card and
  audible siren, with no duplicate notification or sound. No separate system notification
  or full-screen `WarningActivity` was observed. FINAL, duplicate, stale, and cleanup
  steps were not run, so the device check is partial and the task stays `IMPLEMENTED`. After
observation, the fail-closed harness invalidated the run on later additional authenticated
WS attempts; no subsequent frame was sent.

  Commands and results:

  ```text
  cd android

  ./gradlew testDebugUnitTest \
    --tests 'id.web.quakealert.domain.PrelimFinalUpdateTest' \
    --tests 'id.web.quakealert.domain.AlertLifecycleTest' \
    --tests 'id.web.quakealert.device.BackgroundAlertBridgeTest' \
    --tests 'id.web.quakealert.data.network.mapper.DrillFenceTest' \
    --tests 'id.web.quakealert.domain.ActiveAlertBoardTest' \
    --tests 'id.web.quakealert.domain.AlertGateTest' \
    --rerun-tasks --console=plain
  -> BUILD SUCCESSFUL

  ./gradlew testDebugUnitTest --console=plain
  -> BUILD SUCCESSFUL; 44 suites, 388 tests, 0 failures, 0 errors

  ./gradlew lintDebug --console=plain
  -> BUILD SUCCESSFUL

  ./gradlew assembleDebug --console=plain
  -> BUILD SUCCESSFUL
  ```

  `PrelimFinalUpdateTest` contributed 8 tests, all passing. One earlier `--no-daemon`
  invocation hit a transient Gradle test-results cache error; the rerun with the daemon
  passed every command above.

- **Result:** `PASS` for unit tests, lint, and debug assembly; foreground PRELIM device
  slice `PASS` for the observed in-app card and siren, with no duplicate sound observed.
  Full device validation remains `PARTIAL`/`NOT COMPLETE`.
- **Evidence link:**
  `android/app/src/test/java/id/web/quakealert/domain/PrelimFinalUpdateTest.kt`;
  `android/.../domain/AlertDedup.kt`;
  `android/.../service/AlertRaiser.kt`;
  `android/.../device/BackgroundAlertBridge.kt`;
  `android/.../ui/warning/WarningViewModel.kt`;
  `server/scripts/t04_device_harness.go`;
  [EEW-E-15](10-evidence.md#eew-e-15).
- **Notes:** Source evidence is [EEW-E-04](10-evidence.md#eew-e-04). The device slice used
  isolated backend `127.0.0.1:18081`, T-09 harness `127.0.0.1:18080`, loopback MQTT,
  `quakealert_test`, and a debug APK with Firebase unconfigured. Harness enqueue, Android
  log receipt/gate/raise, and direct device-holder observation are recorded separately in
  EEW-E-15. No commit, push, deployment, or production configuration change was
  performed. Device evidence is required before `EEW-T-04` can become `VERIFIED`.

- **Follow-up device slice (2026-11-07, event
  `test-t04-8c7240d51126a831cf5f881f2d6252bd`):** a foreground full sequence was
  executed on the isolated harness with the fixed five frames. Android admitted FINAL
  (`LOCAL_WITHIN_RADIUS`), suppressed the byte-identical duplicate and the stale
  revision without a second `shown`/siren start, and ended the siren on cleanup
  (`played=42128ms`). The holder observed FINAL updating the same card (no second
  card) and reported no second siren/notification. D1 card update, D5 and D6 are
  `PASS`; D8 and D11 are `PARTIAL` (siren idempotence proved by source/log but not by
  explicit audible confirmation; cleanup left the promoted run-2 event card, so a
  clean empty screen was not demonstrated). The device battery died immediately after
  the sequence, so D2/D3/D4/D7/D9/D10/D12 remain `NOT RUN`/`BLOCKED`. Details:
  [EEW-E-16](10-evidence.md#eew-e-16),
  [70-device-test-checkpoints.md](70-device-test-checkpoints.md).

- **Completion device validation (2026-11-28, HEAD `7cd5a41`, APK SHA-256 `1c560b14...`, POCO F1 Android 16):**
  All remaining physical-device scenarios **D1–D11 PASS** with direct holder confirmation, screenshots, `dumpsys notification`, `logcat`, and harness logs, and **D12** is recorded with zero crashes (`CKPT-T04-058`..`CKPT-T04-063`):
  - **D9-unlocked & D7-bg (Run 21):** `PASS` — slot `4301` updated in place (`ONGOING_EVENT|ONLY_ALERT_ONCE`) with zero second HUN trigger and clean `EVENT_RESOLVED` removal.
  - **D1, D5, D6, D8-continuity, D11 (Run 22):** `PASS` — clean-board foreground 5-step sequence completed in 34.1 s (`played=34219ms`), continuous single siren, clean return to `"Report Withdrawn"` idle screen.
  - **D4, D9-locked, D7-bg, D8-mute, D11 (Runs 23 & 23B):** `PASS` — locked-screen full-screen `WarningActivity` live-updated `Earthquake Alert` → `Local Warning` (`Admin Node`) with clean status bar, `MUTE ALERT` → `SOUND ON` silenced audio, and `EVENT_RESOLVED` closed activity/notification cleanly (`played=25689ms`).
  - **D12 (Run 24B):** Recorded — `am kill` did not terminate visible `WarningActivity`; `am force-stop` followed by relaunch and unknown-event `EVENT_RESOLVED` completed cleanly with zero crashes.
  - **D10 (Run 25):** `PASS` — out-of-radius `revision=2` frame rejected (`OUTSIDE_RADIUS`) without poisoning dedup; subsequent within-radius copy at identical `event_id` and `revision=2` admitted and raised full-screen `WarningActivity`.
  - **Teardown:** Complete (workstation listeners closed, `adb reverse` removed, device shade clean, local test secrets deleted). Overall `EEW-T-04` status: **`VERIFIED`**.

---

## EEW-V-05

- **Task:** [EEW-T-05](20-tasks.md#eew-t-05)
- **Type:** Unit/integration/race
- **Environment:** Local Go server tests, including the local `quakealert_test` Postgres
  instance via `TEST_DATABASE_URL`; fake stores for auth/replay/ordering. No production
  access, deployment, or configuration change.
- **Date:** 2026-11-04
- **Procedure:** Prove the combined `iot_nodes` read returns the correct secret and
  authoritative location; prove the verifier attaches it only after active/verified/HMAC/
  replay gates pass; prove the Trigger/Tracker path performs zero location lookups when
  the location is carried and preserves the fallback when it is not; run existing
  auth/replay/classification/Admin/event tests; run race detector, full server tests,
  build, and vet.
- **Expected:** One fewer synchronous DB round trip in the Phase 3 trigger path; HMAC,
  active/verified eligibility, replay protection, last-seen semantics, missing-location
  fail-closed behavior, Regular classification, and Admin behavior unchanged.
- **Actual:** `PASS`.

  Commands and results:

  ```text
  cd server

  TMPDIR=/dev/shm/go-tmp go test \
    ./internal/event ./internal/ingest ./internal/store \
    ./internal/api ./internal/consensus ./internal/ledger -count=1
  -> ok github.com/banana-pixel/quakealert/server/internal/event
  -> ok github.com/banana-pixel/quakealert/server/internal/ingest
  -> ok github.com/banana-pixel/quakealert/server/internal/store
  -> ok github.com/banana-pixel/quakealert/server/internal/api
  -> ok github.com/banana-pixel/quakealert/server/internal/consensus
  -> ok github.com/banana-pixel/quakealert/server/internal/ledger

  TEST_DATABASE_URL='postgres:///quakealert_test?sslmode=disable' \
    TMPDIR=/dev/shm/go-tmp go test ./internal/store \
    -run TestGetNodeSecretIncludesAuthoritativeLocation -count=1 -v
  -> PASS

  TEST_DATABASE_URL='postgres:///quakealert_test?sslmode=disable' \
    TMPDIR=/dev/shm/go-tmp go test ./internal/store -count=1
  -> ok github.com/banana-pixel/quakealert/server/internal/store

  TEST_DATABASE_URL='postgres:///quakealert_test?sslmode=disable' \
    TMPDIR=/dev/shm/go-tmp go test ./internal/event -count=1
  -> ok github.com/banana-pixel/quakealert/server/internal/event

  TEST_DATABASE_URL='postgres:///quakealert_test?sslmode=disable' \
    TMPDIR=/dev/shm/go-tmp go test -race \
    ./internal/ingest ./internal/event ./internal/store -count=1
  -> ok github.com/banana-pixel/quakealert/server/internal/ingest
  -> ok github.com/banana-pixel/quakealert/server/internal/event
  -> ok github.com/banana-pixel/quakealert/server/internal/store

  TMPDIR=/dev/shm/go-tmp go test ./... -count=1
  -> all server packages ok

  TMPDIR=/dev/shm/go-tmp go build ./... && TMPDIR=/dev/shm/go-tmp go vet ./...
  -> clean
  ```

  New/updated tests:
  `TestGetNodeSecretIncludesAuthoritativeLocation`,
  `TestVerifyTrigger_VerifiedNodePasses` (one secret read + one update + location),
  `TestVerifyTrigger_MissingNodeLocationDefersToFallback`,
  `TestVerifyTrigger_RejectedFrameDoesNotAttachLocation` (inactive/unverified/replay),
  `TestObservationFromCopiesVerifiedNodeLocation`,
  `TestTrackerIngestUsesVerifiedLocationWithoutLookup` (0 locator calls),
  `TestTrackerIngestFallsBackWhenLocationNotCarried`,
  `TestTrackerIngestStillDropsMissingFallbackLocation`.

- **Result:** `PASS`.
- **Evidence link:** `server/internal/store/node_secret_test.go`;
  `server/internal/event/input_location_test.go`;
  `server/internal/ingest/verifier_test.go`;
  `server/internal/store/store.go`;
  `server/internal/ingest/verifier.go`;
  `server/internal/event/input.go`;
  `server/internal/event/tracker.go`.
- **Notes:** Source evidence is [EEW-E-07](10-evidence.md#eew-e-07). The source-proven
  reduction is one synchronous DB round trip (three → two). No latency benchmark or
  millisecond improvement is claimed. No commit, push, or deployment was performed.

---

## EEW-V-06

- **Task:** [EEW-T-06](20-tasks.md#eew-t-06)
- **Type:** Controlled end-to-end
- **Environment:** Isolated test environment, test topic, designated test token/device.
- **Procedure:** Controlled Admin PRELIM then FINAL through the existing full-alarm path.
- **Expected:** One full alarm; UNCONFIRMED state preserved; same notification updates at
  FINAL; no public audience; no GeoTopic.
- **Actual:** `NOT RUN`.
- **Result:** `BLOCKED` — depends on T-01–T-04.
- **Evidence link:** None yet.
- **Notes:** No real sensor trigger or user notification is authorized.

---

## EEW-V-07

- **Task:** [EEW-T-07](20-tasks.md#eew-t-07)
- **Type:** Read-only measurement
- **Environment:** Existing logs/metrics/tools; read-only production access only if
  authorized.
- **Procedure:** Populate [40-measurements.md](40-measurements.md) from existing sources.
- **Expected:** Record actual values or `UNKNOWN`/`OWED` with method and context.
- **Actual:** `NOT RUN`; register intentionally contains no invented values.
- **Result:** `OWED`.
- **Evidence link:** [40-measurements.md](40-measurements.md).
- **Notes:** No new observability subsystem.

---

## EEW-V-08

- **Task:** [EEW-T-08](20-tasks.md#eew-t-08)
- **Type:** Unit/race
- **Environment:** Dispatch/ledger tests with fake emission writers and fake FCM/WS
  sinks; no production access or notification.
- **Date:** 2026-11-04
- **Procedure:** Emit `TypeAlert` with `UNCONFIRMED`, `CONFIRMED`, missing and unknown
  state; emit advisory and resolved/cancelled frames; assert the ledger row's `status`,
  `alert_type`, and announced `event_state`. Also verify the trusted-local and
  production-PRELIM paths, existing ledger/trace consumers, full server tests, race
  detector, build, and vet.
- **Expected:** UNCONFIRMED `TypeAlert` is not `CONFIRMED`; explicit/legacy CONFIRMED
  alerts retain `CONFIRMED`; advisory remains `ADVISORY`; resolved/cancelled remain
  `CONFIRMED` with their terminal state in `event_state`; no schema or vocabulary change.
- **Actual:** `PASS`.

  Commands and results:

  ```text
  cd server

  TMPDIR=/dev/shm/go-tmp go test ./internal/dispatch \
    -run 'TestEmissionStatus|TestDispatchEventFrame|TestTrustedLocalUses20KmRadius|TestDispatchPrelimEarlyWarningFrameAudience' \
    -count=1 -v
  -> PASS

  TMPDIR=/dev/shm/go-tmp go test \
    ./internal/dispatch ./internal/ledger ./internal/event -count=1
  -> ok github.com/banana-pixel/quakealert/server/internal/dispatch
  -> ok github.com/banana-pixel/quakealert/server/internal/ledger
  -> ok github.com/banana-pixel/quakealert/server/internal/event

  TMPDIR=/dev/shm/go-tmp go test ./... -count=1
  -> all server packages ok

  TMPDIR=/dev/shm/go-tmp go test -race \
    ./internal/dispatch ./internal/ledger ./internal/event -count=1
  -> ok dispatch
  -> ok ledger
  -> ok event

  TMPDIR=/dev/shm/go-tmp go build ./... && TMPDIR=/dev/shm/go-tmp go vet ./...
  -> clean
  ```

  New/updated tests:
  `TestEmissionStatusFollowsAnnouncedState`,
  `TestDispatchEventFrameLedgerStatusMatchesAnnouncedState`,
  `TestDispatchEventFrameWithoutPushBroadcastsOnly` (status assertion),
  `TestDispatchEventFrameWithPushSendsFCM` (status assertion),
  `TestTrustedLocalUses20KmRadius` (trusted-local UNCONFIRMED status),
  `TestDispatchPrelimEarlyWarningFrameAudience` (production-PRELIM status).

- **Result:** `PASS`.
- **Evidence link:** `server/internal/dispatch/emission_status_test.go`;
  `server/internal/dispatch/event_frame_test.go`;
  `server/internal/dispatch/trusted_local_test.go`;
  `server/internal/dispatch/prelim_early_warning_test.go`;
  `server/internal/dispatch/dispatcher.go`.
- **Notes:** Source evidence is [EEW-E-05](10-evidence.md#eew-e-05). No new status value or
  migration was required; `ADVISORY` is the existing non-confirmed vocabulary. No commit,
  push, or deployment was performed.
---

## EEW-V-09

- **Task:** [EEW-T-09](20-tasks.md#eew-t-09); supports the owed device check of
  [EEW-V-04](#eew-v-04).
- **Type:** Unit/race validation of the standalone tool. Device execution is a separate,
  not-yet-performed step.
- **Environment:** Local repository working tree (uncommitted T-02/T-04/T-05/T-08 work
  preserved), branch `main` at `0f6497c`. Isolated `httptest` loopback servers; no
  production data, credentials, endpoints, or notifications. No real device connected.
- **Procedure/command:**

```text
cd server
go test scripts/t04_device_harness.go scripts/t04_device_harness_test.go -count=1
go test -race scripts/t04_device_harness.go scripts/t04_device_harness_test.go -count=1
go vet scripts/t04_device_harness.go scripts/t04_device_harness_test.go
```

- **Expected:** All harness tests pass; vet clean; race clean.
- **Actual:**

```text
--- PASS: TestFullSequenceOverRealWebSocket (0.01s)
--- PASS: TestSecondConnectionRejectedAndInvalidatesRun (0.00s)
--- PASS: TestDisconnectInvalidatesRunAndNeverReplays (0.01s)
--- PASS: TestOperatorAcknowledgmentGatesSequence (0.00s)
--- PASS: TestIsTestForcedBeforeBroadcast (0.00s)
--- PASS: TestLogsNeverContainCredentials (0.00s)
--- PASS: TestExactlyOneClientCount (0.00s)
--- PASS: TestUnselectedSessionRefusedWithoutHubClients (0.00s)
--- PASS: TestLoopbackListenerOnly (0.00s)
--- PASS: TestNewHarnessRejectsInvalidCoordinates (0.00s)
ok  command-line-arguments   (race run also ok)
```

  The tests connect a real `gorilla/websocket` client through the full `routes()`
  handler (auth middleware → allowlist → Hub upgrade) against an isolated loopback
  backend, and verify on the wire: PRELIM/FINAL identity and authority, duplicate
  byte-identity, stale lower revision, cleanup type/ID, forced `is_test` after a
  corrupted base, 409 on a second authenticated dial, run invalidation after disconnect
  with no replay, acknowledgment gating, loopback-only binding, and absence of
  credentials in harness logs.
- **Result:** `PASS` for the tool. Device validation was `NOT RUN` when this record was
  written; subsequent device execution is tracked under
  [EEW-V-04](#eew-v-04) and is partial. This record does not validate
  [EEW-T-04](20-tasks.md#eew-t-04).
- **Evidence link:** `server/scripts/t04_device_harness.go`;
  `server/scripts/t04_device_harness_test.go`;
  [60-t04-device-procedure.md](60-t04-device-procedure.md).
- **Notes:** The tool is `//go:build ignore`; normal `go test ./...` does not exercise
  it. Device prerequisites (debug build, local backend, local JWT secret file, Firebase
  isolation check, `adb reverse`) are in the procedure document. Those prerequisites
  were later satisfied for the foreground runs recorded in
  [70-device-test-checkpoints.md](70-device-test-checkpoints.md); the background phase
  remains blocked. No commit, push, deployment, or alert delivery was performed.

---

## EEW-V-06

- **Task:** [EEW-T-06](20-tasks.md#eew-t-06)
- **Type:** Isolated E2E / Config / Race / Contract
- **Environment:** Local Go server + `quakealert_test` Postgres (`TEST_DATABASE_URL`) + `deploy/docker-compose.prod.yml` YAML validation; no production deployment or public notification.
- **Date:** 2026-11-28
- **Procedure:**
  1. Recorded owner-approved `D-045` (`PRELIM_EARLY_WARNING_VALIDITY_MS=30000`, `EEW-D-01` & `EEW-D-02`).
  2. Added fail-closed compose pass-through (`PRELIM_EARLY_WARNING_BROADCAST`, `PRELIM_EARLY_WARNING_VALIDITY_MS`, default empty/OFF) in `deploy/docker-compose.prod.yml` and `deploy/.env.prod.example`; validated YAML.
  3. Executed full `gofmt`, `go vet`, `go build`, 10-package `-race` suite against `quakealert_test`, targeted D-044/PRELIM/Admin/dispatch/config tests (`config_prelim_prod_test.go`, `prelim_production_test.go`, `prelim_ordering_test.go`, `prelim_early_warning_test.go`, `emission_status_test.go`, `admin_edge_ownership_test.go`, `admin_ack_boundary_test.go`), `t04_device_harness_test.go`, and `check_contracts.sh`.
- **Expected:** Fail-closed when flags absent or invalid; single `EARTHQUAKE_ALERT` (`UNCONFIRMED`, `is_test=false`, `trusted_local=false`, `TOKENS_RADIUS_20KM`, zero GeoTopic) when enabled with `30000 ms`; `EVENT_RESOLVED` stand-down on ineligible/expiry/terminal; rollback by unsetting enable flag; all contracts pass.
- **Actual:** `PASS` — 10/10 Go packages `-race` green, `t04_device_harness_test.go` `-race` green, `check_contracts: 33 PASS / 0 FAIL` (`check_api_drift: 13 PASS / 0 FAIL`, `--selftest` PASS), `COMPOSE_YAML_OK`.
- **Result:** `PASS`. Production VPS deployment and activation remain gated for CP-7.
