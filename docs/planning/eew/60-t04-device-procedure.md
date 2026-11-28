# EEW-T-04 Device Validation Procedure (via EEW-T-09 Harness)

**Status:** ACTIVE
**Task:** [EEW-T-04](20-tasks.md#eew-t-04) — device validation is the remaining gate
between `IMPLEMENTED` and `VERIFIED`.
**Tool:** [EEW-T-09](20-tasks.md#eew-t-09) standalone harness
(`server/scripts/t04_device_harness.go`).
**Rule:** the harness proves WS enqueue only. Device receipt, notification identity,
sound, vibration, full-screen behavior, and cleanup are operator observations. Never
record `PASS` from harness logs alone.

---

## 1. Scope and non-goals

This procedure validates the T-04 Android inbound paths (WS foreground, WS background,
notification update, dedup, gate ordering) for one controlled event sequence:

1. PRELIM (`UNCONFIRMED`, `trusted_local=false`, revision R)
2. Same-event, same-revision Admin FINAL (`UNCONFIRMED`, `trusted_local=true`)
3. Duplicate FINAL (byte-identical to step 2)
4. Stale frame (same event, revision R−1)
5. `EVENT_RESOLVED` cleanup (same event ID, test-marked)

**Not covered:** FCM delivery, detection latency, real-earthquake end-to-end, production
EEW validation, release-build behavior (release rejects test frames by design), Admin
eligibility, MQTT, node authentication, ledger persistence.

---

## 2. Prerequisites (all mandatory)

1. **Dedicated debug device** — a physical device or emulator used only for testing; not
   a daily-carry phone. Record its model and Android version.
2. **Debug build installed** — `id.web.quakealert.debug` built with
   `assembleDebug`. Release builds drop `is_test=true` frames and cannot be used.
3. **Debug base URL override** — the build's `quakeDebugBaseUrl` must point at the
   harness listener (e.g. `http://127.0.0.1:<port>` reachable via `adb reverse tcp:<port>
   tcp:<port>`). Do not edit Gradle source for this; use the existing property.
4. **Isolated local backend** — a development server instance (real auth + location
   APIs, test DB) running on `127.0.0.1:<backend-port>` on the workstation. The harness
   proxies only `POST /api/v1/auth/anonymous`, `GET /healthz`, `GET /api/v1/events`,
   `GET /api/v1/sensors`, `PUT /api/v1/users/location` to it. No admin routes.
5. **Local-only JWT secret file** — a fresh random ≥32-byte secret in a `0600` regular
   file, used by both the harness (verification) and the local backend (minting). Never
   a production secret; never committed.
6. **Firebase isolation verified BEFORE the run** — the debug APK subscribes to normal
   Firebase topics in addition to `test_alerts` (see `PushRegistrar.kt`). A localhost
   API URL does NOT isolate Firebase. Confirm at least one of:
   - the device's Google account/Firebase project is a dedicated test project, or
   - the device has no working FCM path (airplane data off is NOT sufficient — verify
     in device settings that no `google-services.json` production project is reachable),
   - or record explicitly that FCM may deliver unrelated traffic and treat any
     notification not caused by this harness as out-of-scope noise.
7. **Screen recording or systematic screenshots** — notification identity, sound, and
   full-screen behavior cannot be proven from logs.
8. **`adb` available** — for `adb reverse`, log capture, and process-death simulation.

---

## 3. Harness invocation

```bash
cd server
go run scripts/t04_device_harness.go \
  -port 18080 \
  -backend-port <local-backend-port> \
  -local-jwt-secret-file /path/to/local-test-secret \
  -latitude -6.2 -longitude 106.8 \
  -confirm-isolated
```

Behavior:

- Binds IPv4 `127.0.0.1` only. Exposed to the device via
  `adb reverse tcp:18080 tcp:18080`.
- Generates one `test-t04-<32hex>` event ID per process; prints it at startup.
- WS route: `GET /ws` (no query), bearer JWT required (HS256, the local secret).
- Commands (stdin only; there is no HTTP control surface and no frame injection):

| Command | Effect |
|---|---|
| `select` | Locks the single connected transport as the device under test. Refused if zero or already selected. |
| `next` | Sends the next fixed frame. Refused if no selected live session, a step is pending acknowledgment, or the 45-second window is exceeded. |
| `observed <step>` | Acknowledges operator inspection of the pending step's device outcome. |
| `cleanup` | Emergency jump to the cleanup step mid-sequence; permitted even when the last receipt is uncertain. |
| `quit` | Exits; warns if cleanup was never confirmed. |

- Fail-closed rules: any second authenticated WS connection (409), any disconnect
  (wrapper observes read/write/Close on the hijacked conn), a failed enqueue, or an
  exceeded 45-second window invalidates the run permanently. There is no replay and no
  reconnect recovery — restart the process for a new run with a new event ID.
- Log lines record step, event ID, revision, state, trusted_local, and enqueue count.
  They never contain credentials or tokens and never prove device receipt.

---

## 4. Device test matrix

Perform every scenario with a **fresh harness process** (fresh event ID) unless noted.
Record observations per row; a row passes only on the stated observable, never on a log
line.

| # | Scenario | Setup | Observable that must hold | Failure indicates |
|---|---|---|---|---|
| D1 | Foreground WS PRELIM→FINAL | App open on Warning tab; run sequence | PRELIM card appears in-app; FINAL updates the same card's authority/content without a second audible start; **no system notification is required** from this path | ViewModel path broken; duplicate sound |
| D2 | Background WS, Warning never opened | Force-stop app; relaunch; immediately Home; harness `select`+`next` | PRELIM produces the emergency notification with correct content | BackgroundAlertBridge path broken |
| D3 | Background WS after visiting Warning | Open Warning tab, press Home (app alive in background), harness sends PRELIM | `PASS` — notification posted and visible (CKPT-T04-026) | Ownership race: hidden collector consumed the frame |
| D4 | Background PRELIM → full-screen → WS-only FINAL | D2 setup; on PRELIM let the full-screen activity open; leave it foreground; harness sends FINAL | `PARTIAL` — full-screen presents when locked; FINAL now processed and notification updated in place (run 15b) but the visible WarningActivity card is a static snapshot and does not re-render (no FSI re-delivery / resolve-only collector) | FINAL lost in the foreground transition |
| D5 | Duplicate FINAL | Run steps 1–3 | Byte-identical FINAL causes no new post, no new activity, no content change, no second alert effect | Dedup exact-duplicate broken |
| D6 | Stale frame | Run steps 1–4 | Revision R−1 causes no notification change, no card regression, no alert effect | Stale suppression broken |
| D7 | Notification identity | Compare notification before/after FINAL (screenshot + `adb shell dumpsys notification`) | Same package, same notification ID, one record for the event; only content/authority changed | Second notification created |
| D8 | Siren behavior | During FINAL/duplicate | No second siren start; mute (if pressed) persists; after `adb` recreation of the activity (`adb shell am stack` navigation), siren does not restart for the same event | AlertSiren idempotence broken |
| D9 | OS re-alert effects | FINAL while screen locked and again while unlocked | `PARTIAL` — locked-screen: no second full-screen activity, single siren start, single notification id; but the in-place FINAL update re-surfaces as a heads-up (no `setOnlyAlertOnce`) and mute was not exercised (run 15b) | Notifier re-alerting on same ID |
| D10 | Gate before dedup | (Manual, outside harness): deliver an out-of-radius test frame, then an eligible same-ID/revision copy | Rejected frame produces no warning; the later eligible copy is admitted and updates | Gate-before-dedup ordering broken |
| D11 | Cleanup before auto-expiry | Run all 5 steps, acknowledging each within the 45-second window (well under the 60-second test auto-end) | After cleanup: notification gone, card removed, activity closed, sound/torch stopped — before any automatic test expiry fires | Cleanup broken or masked by auto-expiry |
| D12 | Process death | After PRELIM only: `adb shell am kill <debug-pkg>`; then deliver cleanup | Record behavior explicitly: dedup/board state loss is expected; cleanup must still remove what it can and must not crash | Crash on unknown-event cleanup |

**Execution discipline:**

- Use `observed <step>` only after physically inspecting the device for that step.
- If a step fails, run `cleanup` immediately (it is permitted mid-sequence), record the
  failure, and restart the harness for the next scenario.
- Do not artificially background the app during D4 to make FINAL pass; the foreground
  transition is the point of the test.
- Do not treat the 60-second automatic test ending as successful cleanup (D11).

---

## 5. Pass/fail criteria

**Overall T-04 device validation PASSES** when D1–D11 all pass with evidence
(screenshots/recording + harness log correlation). D12 is recorded, not pass/fail —
its purpose is to document known limitations, not to require exactly-once semantics
across processes.

Any failure in D1–D11 keeps `EEW-T-04` at `IMPLEMENTED` (or reopens it), records the
defect in the validation record, and requires a separate owner-approved Android fix —
this procedure does not authorize Android source changes.

---

## 6. Known limitations (document, do not paper over)

1. **WS enqueue ≠ device receipt.** `Broadcast` returning 1 proves the frame entered
   the client's send buffer; it proves nothing about the network, the OS, or the app.
2. **Notification ID reuse is in-memory.** After process death the board slot and dedup
   state are gone; redelivery creates a fresh notification. This is expected, not a bug.
3. **Debug-only.** Release builds reject `is_test=true` frames; a debug pass cannot
   validate release behavior or real end-to-end delivery.
4. **Firebase is not isolated by localhost routing.** Section 2.6 must be honestly
   completed; unrelated FCM notifications during the run are out-of-scope noise, not
   harness output.
5. **Loopback is exposure reduction, not authentication.** Any local workstation process
   can reach the listener; ADB reverse does not identify the Android package. Use a
   dedicated session; remove `adb reverse` afterward.
6. **Latency is not measured.** This harness is fixed-scenario, not a timing benchmark;
   latency belongs to EEW-T-07.
7. **"Siren started" log lines are not reliable player-start counts** — callers may log
   them after an idempotent no-op. Audio verification must be by ear/recording.

---

## 7. Teardown

1. `quit` the harness; confirm the "cleanup NOT confirmed" warning is absent (or that a
   manual device cleanup was performed).
2. `adb reverse --remove tcp:18080`.
3. Stop the local backend; delete the local test secret file.
4. Uninstall or clear data of the debug app if it should not receive further test
   traffic.
5. Record results in [50-validation.md](50-validation.md#eew-v-04) before changing any
   task status.
