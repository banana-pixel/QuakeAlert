# EEW-T-04 Device Test Checkpoints

**Status:** ACTIVE
**Purpose:** durable, append-only historical record of every T-04 device test
checkpoint, so completed tests and their evidence survive across sessions.

## Rules

- One section per checkpoint; IDs are never reused.
- **Append-only.** Corrections are recorded as new entries referencing the original
  checkpoint. Previous results are never silently overwritten.
- Harness enqueue, Android logs, and direct device-holder observation are recorded as
  distinct layers and never conflated.
- Never record `PASS` from harness logs alone.
- A checkpoint is only reusable if its **Still valid** field says `Yes` and the APK,
  device, backend and configuration still match its recorded identity.
- Each entry records: ID; scenario/objective; UTC timestamp; git HEAD + working-tree
  state; APK identity/version/SHA-256; device identity/Android version; backend,
  harness and run identifiers; preconditions; exact actions; actual results; status
  (`PASS` / `FAIL` / `BLOCKED` / `PARTIAL` / `NOT RUN`); evidence references;
  defects/limitations; validity; and the reason to repeat when applicable.

## Environment baseline (shared)

- **Repo:** branch `main`, HEAD `0f6497c6cc5e66661c40e6ac1f981c40e2c41b9c`; substantial
  pre-existing uncommitted T-02/T-04/T-05/T-08/T-09 work preserved untouched. No
  commits, pushes, deployments, or production config changes were made.
- **Isolated backend:** `127.0.0.1:18081`; `DATABASE_URL=postgres:///quakealert_test?sslmode=disable`;
  `MQTT_BROKER=tcp://127.0.0.1:1883`; `MQTT_CLIENT_ID=t04-dev`; empty MQTT
  credentials; local JWT secret `/tmp/opencode/t04-jwt-secret` (0600, 64 bytes);
  master key `/tmp/opencode/t04-master-key.hex` (0600, 64 hex); `REDIS_URL=`
  (in-memory rate limiter); FCM unset.
- **Local broker:** extracted Mosquitto (`/tmp/opencode/mosq-root`, dev binary) bound
  only to `127.0.0.1:1883`, anonymous, no persistence
  (`/tmp/opencode/mosq-conf/t04-mosquitto.conf`).
- **Harness:** `server/scripts/t04_device_harness.go` (`//go:build ignore`), bound
  `127.0.0.1:18080`, centroid `-6.90, 107.60`, `-confirm-isolated`, local secret file.
- **ADB:** `100.81.208.72:5555` over Tailscale only; `adb reverse tcp:18080 tcp:18080`.
- **Firebase:** `android/app/google-services.json` quarantined at
  `/tmp/opencode/t04-quarantine/google-services.json`; APK built without it.

## Index

| ID | Scenario | Status | Timestamp (UTC) | Still valid |
|---|---|---|---|---|
| [CKPT-T04-000](#ckpt-t04-000) | Isolated environment baseline | `PASS` | 2026-11-06T19:13Z | Yes |
| [CKPT-T04-001](#ckpt-t04-001) | WS-only APK build + Firebase isolation (build) | `PASS` | 2026-11-06 (pre-session) | Yes |
| [CKPT-T04-002](#ckpt-t04-002) | APK install + runtime Firebase verification | `PASS` | 2026-11-06 (pre-session) | Yes |
| [CKPT-T04-003](#ckpt-t04-003) | ADB connection + reverse forwarding | `PASS` | 2026-11-06 (pre-session) | Yes |
| [CKPT-T04-004](#ckpt-t04-004) | Backend + DB + Mosquitto startup | `PASS` | 2026-11-06T19:13Z | Yes |
| [CKPT-T04-005](#ckpt-t04-005) | Harness start + proxied auth/health | `PASS` | 2026-11-06T19:25Z | Superseded by 008 (process restarted) |
| [CKPT-T04-006](#ckpt-t04-006) | Android authenticated WS single client | `PASS` | 2026-11-06T19:25Z | Yes (pattern) |
| [CKPT-T04-007](#ckpt-t04-007) | First PRELIM rejected as expired | `PASS` (correct fail-closed) | 2026-11-06T19:38Z | Yes |
| [CKPT-T04-008](#ckpt-t04-008) | Fresh foreground PRELIM received + raised | `PASS` | 2026-11-06T19:56Z | Yes (delivery slice) |
| [CKPT-T04-009](#ckpt-t04-009) | Holder observation: card + siren, no duplicate | `PASS` | 2026-11-06T19:57Z | Yes |
| [CKPT-T04-010](#ckpt-t04-010) | Run invalidated by reconnect (no extra frame) | `PASS` (guard) / run invalid | 2026-11-06T20:00Z | Yes |
| [CKPT-T04-011](#ckpt-t04-011) | Investigation: why a second WS appeared | `PASS` (root cause) | 2026-11-06T20:19Z | Yes |
| [CKPT-T04-012](#ckpt-t04-012) | Run 3 setup (fresh event) | `PASS` | 2026-11-06T21:02Z | Yes (run 3) |
| [CKPT-T04-013](#ckpt-t04-013) | PRELIM precondition | `PASS` (precondition) | 2026-11-06T21:03Z | Yes (run 3) |
| [CKPT-T04-014](#ckpt-t04-014) | D1 FINAL update / D7 / D8 | `PASS` (D1, D7-fg); `PARTIAL` (D8) | 2026-11-06T21:03Z | Yes |
| [CKPT-T04-015](#ckpt-t04-015) | D5 duplicate FINAL | `PASS` | 2026-11-06T21:03Z | Yes |
| [CKPT-T04-016](#ckpt-t04-016) | D6 stale frame | `PASS` | 2026-11-06T21:03Z | Yes |
| [CKPT-T04-017](#ckpt-t04-017) | D11 cleanup | `PARTIAL` | 2026-11-06T21:03Z | Yes (with caveat) |
| [CKPT-T04-018](#ckpt-t04-018) | Background phase | `BLOCKED` | 2026-11-06T21:07Z | Blocking record |
| [CKPT-T04-019](#ckpt-t04-019) | Environment re-established after recharge | `PASS` | 2026-11-07T00:00Z | Yes |
| [CKPT-T04-020](#ckpt-t04-020) | D2 run 4 setup (fresh event, background app) | `PASS` | 2026-11-07T02:11Z | Yes |
| [CKPT-T04-021](#ckpt-t04-021) | D2 background WS PRELIM notification | `PASS` (with heads-up note) | 2026-11-07T02:12Z | Yes |
| [CKPT-T04-022](#ckpt-t04-022) | Run 4 cleanup NOT confirmed (fail-closed) | Run `INVALID` for cleanup / guard `PASS` | 2026-11-07T02:24Z | Yes |
| [CKPT-T04-023](#ckpt-t04-023) | Notification-command investigation + residue | `PARTIAL` (residue owed) | 2026-11-07T02:30Z | Yes |
| [CKPT-T04-024](#ckpt-t04-024) | Pre-D3 verification (shade clean, device stable) | `PASS` | 2026-11-07T03:00Z | Yes |
| [CKPT-T04-025](#ckpt-t04-025) | Reboot/battery-death cause classification | `PARTIAL` (possible cause, unconfirmed) | 2026-11-07T03:00Z | Yes |
| [CKPT-T04-026](#ckpt-t04-026) | D3 background-after-Warning PRELIM | `PASS` (notification); sequence ended early | 2026-11-07T03:57Z | Yes |
| [CKPT-T04-027](#ckpt-t04-027) | Run 5 session expiry (repeat of pong-deadline pattern) | Guard `PASS` / run invalid for cleanup | 2026-11-07T03:57Z | Yes |
| [CKPT-T04-028](#ckpt-t04-028) | D4 run 6 setup (fresh event, D2-style background) | `PASS` (setup) | 2026-11-07T04:12Z | Yes |
| [CKPT-T04-029](#ckpt-t04-029) | D4 PRELIM delivered; full-screen NOT triggered unlocked | `PARTIAL` (D4 FINAL slice NOT RUN) | 2026-11-07T04:22Z | Yes |
| [CKPT-T04-030](#ckpt-t04-030) | D4 FINAL not sent (session expired pre-FINAL) | Run invalid / guard `PASS` | 2026-11-07T04:26Z | Yes |
| [CKPT-T04-031](#ckpt-t04-031) | Run 7 locked-screen PRELIM: full-screen shown | `PASS` (full-screen + siren) | 2026-11-07T04:38Z | Yes |
| [CKPT-T04-032](#ckpt-t04-032) | Run 7 FINAL refused: 45 s window exceeded | Guard `PASS` / FINAL `NOT RUN` | 2026-11-07T04:40Z | Yes |
| [CKPT-T04-033](#ckpt-t04-033) | Run 8 aborted at select (socket reaped) | No frame sent | 2026-11-07T05:01Z | Yes |
| [CKPT-T04-034](#ckpt-t04-034) | Run 9 locked PRELIM full-screen; FINAL missed | Full-screen `PASS` / FINAL `NOT RUN` | 2026-11-07T05:24Z | Yes |
| [CKPT-T04-035](#ckpt-t04-035) | Run 10 invalidated by double dial | Guard `PASS` / no frame | 2026-11-07T05:38Z | Yes |
| [CKPT-T04-036](#ckpt-t04-036) | D4 FINAL slice (runs 11 & 12) | `FAIL` — FINAL dropped while full-screen foreground | 2026-11-07T05:56Z | Yes |
| [CKPT-T04-037](#ckpt-t04-037) | D9 locked-screen re-alert check | `PARTIAL` (no re-alert; frame dropped) | 2026-11-07T05:57Z | Yes |
| [CKPT-T04-038](#ckpt-t04-038) | D4-1 root-cause trace (read-only) | Ingestion failure confirmed at bridge `:95` | 2026-11-07T06:30Z | Yes |
| [CKPT-T04-039](#ckpt-t04-039) | Pre-implementation verification of the minimal fix | 7/7 `PASS` (2 caveats) | 2026-11-07T06:50Z | Yes |
| [CKPT-T04-040](#ckpt-t04-040) | D4-1 minimal fix implemented (bridge fall-through) | 388 unit tests green | 2026-11-07T07:10Z | Yes |
| [CKPT-T04-041](#ckpt-t04-041) | Run 14: fix re-test blocked — installed APK predates fix | Run invalid (no re-score) | 2026-11-07T09:54Z | No (do not reuse) |
| [CKPT-T04-042](#ckpt-t04-042) | Run 15: fixed APK; FINAL processed + notification updated | D4 `PARTIAL` (UI snapshot not) / D9 `PARTIAL` | 2026-11-07T10:31Z | Yes |
| [CKPT-T04-043](#ckpt-t04-043) | Run 16 aborted: socket reaped before first frame | Run invalid (no frame processed) | 2026-11-07T10:38Z | No (do not reuse) |
| [CKPT-T04-044](#ckpt-t04-044) | Run 17: user-watched FINAL — card unchanged, banner updated | D4 `PARTIAL` confirmed by observation | 2026-11-07T10:43Z | Yes |
| [CKPT-T04-045](#ckpt-t04-045) | Run 18: repeat observation — same result | D4 `PARTIAL` confirmed (2nd observation) | 2026-11-07T10:44Z | Yes |
| [CKPT-T04-046](#ckpt-t04-046) | WarningActivity state sync audit & verification | Read-only audit complete | 2026-11-07T11:25Z | Yes |
| [CKPT-T04-047](#ckpt-t04-047) | ActiveAlertStore implementation | 403 unit tests green | 2026-11-07T11:42Z | Yes |
| [CKPT-T04-048](#ckpt-t04-048) | Post-implementation diff review for CKPT-T04-047 | APPROVE FOR APK BUILD (403 tests green) | 2026-11-07T11:49Z | Yes |
| [CKPT-T04-049](#ckpt-t04-049) | Build debug APK for Run 19 (SHA-256: `3182cb6...`) | Build SUCCESSFUL (86,693,511 bytes) | 2026-11-07T11:51Z | Yes |
| [CKPT-T04-050](#ckpt-t04-050) | Run 19: PRELIM → FINAL UI synchronization | D4 `PASS` / D9 `PARTIAL` | 2026-11-07T12:13Z | Yes |
| [CKPT-T04-051](#ckpt-t04-051) | D9 notification heads-up behavior audit | Read-only audit complete | 2026-11-07T12:28Z | Yes |
| [CKPT-T04-052](#ckpt-t04-052) | D9 notification update behavior implementation | 409 unit tests green | 2026-11-07T12:41Z | Yes |
| [CKPT-T04-053](#ckpt-t04-053) | Build debug APK for Run 20 (SHA-256: `d9d0c0f...`) | Build SUCCESSFUL (86,695,643 bytes) | 2026-11-07T12:47Z | Yes |
| [CKPT-T04-054](#ckpt-t04-054) | Run 20: D9 Physical Device Verification | D4 `PASS` / D9 locked `PASS` / unlocked `BLOCKED` | 2026-11-07T13:20Z | Yes |
| [CKPT-T04-055](#ckpt-t04-055) | Run 20B: Unlocked-Screen D9 Verification | D4 `PASS` / D9 locked `PASS` / D9 unlocked `PASS` / Overall D9 `PASS` | 2026-11-07T13:40Z | Yes |

---

## CKPT-T04-000

- **Scenario/objective:** Establish a fully isolated local backend for T-04 device
  validation (`EEW-V-04`, `EEW-V-09`); prove no production endpoint is reachable.
- **Timestamp (UTC):** 2026-11-06T19:13Z.
- **Git HEAD / working tree:** `0f6497c6cc5e66661c40e6ac1f981c40e2c41b9c`; existing
  uncommitted changes preserved; no new source changes.
- **APK / device / run identifiers:** n/a (environment only); backend pid `88947`,
  Mosquitto pid `88872`.
- **Preconditions:** owner approval of the isolated plan; local Postgres
  `quakealert_test` reachable; Mosquitto binaries extracted; secrets generated fresh.
- **Actions:** started loopback-only Mosquitto; started backend with the explicit
  isolated environment; checked `/healthz`; audited listeners and outbound sockets;
  audited process env for FCM/Redis.
- **Actual results:** `/healthz` → `{"status":"ok","database":"ok","mqtt":"ok"}`.
  Backend listened only on `127.0.0.1:18081`; its only established TCP connection was
  `127.0.0.1:1883`; database via local unix socket; `FCM_*` unset, `REDIS_URL` empty.
- **Status:** `PASS`.
- **Evidence:** backend log `/tmp/opencode/t04-backend.log`; harness/evidence records
  [EEW-E-14](10-evidence.md#eew-e-14), [EEW-V-09](50-validation.md#eew-v-09).
- **Defects/limitations:** none observed; backend must not be restarted with defaults
  (defaults include public broker values).
- **Still valid:** Yes.


## CKPT-T04-001

- **Scenario/objective:** Build a WS-only debug APK with Firebase isolated, so device
  alerts can only arrive over WebSocket.
- **Timestamp (UTC):** 2026-11-06 (pre-session build; exact build time not retained).
- **Git HEAD / working tree:** HEAD `0f6497c` plus uncommitted T-04 Android changes.
- **APK identity:** `id.web.quakealert.debug`, versionName `1.0-debug`,
  versionCode `1`, built with `-PquakeDebugBaseUrl="http://localhost:18080/"`,
  SHA-256 `a5785d423693500a09ec86784cd72a2e5dfd8ef445bc79068eaadc3a2e4e862f`,
  86,688,215 bytes.
- **Device / backend / run identifiers:** n/a (build artifact).
- **Preconditions:** `android/app/google-services.json` moved to quarantine
  `/tmp/opencode/t04-quarantine/` (SHA-256
  `49856c17cdd8617144a41d0e27d17809fd19ea4922adac41099a50c9bfa0b713`); no Gradle
  source edits.
- **Actions:** assembled the debug APK without `google-services.json`; recorded hash.
- **Actual results:** build succeeded; installed APK hash matched the built artifact.
- **Status:** `PASS`.
- **Evidence:** build output retained in session history; runtime proof in
  CKPT-T04-002; [EEW-E-15](10-evidence.md#eew-e-15).
- **Defects/limitations:** release builds reject `is_test=true` by design; this APK is
  debug-only.
- **Still valid:** Yes (installed binary unchanged).

## CKPT-T04-002

- **Scenario/objective:** Verify at runtime that the installed debug APK has no
  working Firebase/FCM path (isolation option 2).
- **Timestamp (UTC):** 2026-11-06 (pre-session installation + bugreport).
- **APK / device:** APK from CKPT-T04-001; POCO F1 (beryllium), Android 16,
  PixelOS build `BP3A.250905.014`.
- **Preconditions:** APK installed manually; device bugreport captured.
- **Actions:** installed APK; launched app; captured bugreport/logcat.
- **Actual results:** `PushRegistrar: Firebase not configured; alerts will arrive over
  the WebSocket only`; `FirebaseApp failed to initialize`;
  `FirebaseInitProvider: FirebaseApp initialization unsuccessful`; 0 topic
  subscriptions, 0 token registrations, 0 crashes.
- **Status:** `PASS`.
- **Evidence:** bugreport `/tmp/opencode/br/bugreport-custom_beryllium-*.txt`
  (line 33129 for the PushRegistrar message); [EEW-E-15](10-evidence.md#eew-e-15).
- **Defects/limitations:** proves the installed build has no FCM; does not prove the
  device has no other Firebase apps.
- **Still valid:** Yes.


## CKPT-T04-003

- **Scenario/objective:** Establish ADB transport and device→host reverse forwarding
  for `localhost:18080`.
- **Timestamp (UTC):** 2026-11-06 (pre-session).
- **Device:** POCO F1, Android 16, `100.81.208.72:5555` over Tailscale.
- **Preconditions:** legacy TCP 5555 authorized by the device holder; wireless
  debugging TLS connect is broken on this ROM (pairing works, TLS handshake drops).
- **Actions:** connected via `adb connect`; verified `device`; ran
  `adb reverse tcp:18080 tcp:18080`; confirmed `host-15 tcp:18080 tcp:18080`.
- **Actual results:** device authorized; reverse listener active; app reached the
  harness only via `localhost:18080`.
- **Status:** `PASS`.
- **Evidence:** `adb devices`, `adb reverse --list` (session history).
- **Defects/limitations:** do not retry wireless-debugging pairing; disable TCP mode
  after the session; do not regenerate ADB keys.
- **Still valid:** Yes.


## CKPT-T04-004

- **Scenario/objective:** Start the isolated backend, test DB and local Mosquitto.
- **Timestamp (UTC):** 2026-11-06T19:13Z.
- **Identifiers:** backend pid `88947`; Mosquitto pid `88872`.
- **Actions/results:** see CKPT-T04-000; additionally verified MQTT subscription to
  `sensor/+/trigger` and `sensor/+/heartbeat` (ingest path only, not used by T-04).
- **Status:** `PASS`.
- **Evidence:** `/tmp/opencode/t04-backend.log`, `/tmp/opencode/mosq.log`.
- **Defects/limitations:** MQTT is a mandatory startup dependency even though T-04 does
  not use it; connection failures are fatal by design.
- **Still valid:** Yes.


## CKPT-T04-005

- **Scenario/objective:** Start the T-09 harness and verify the proxy → backend path.
- **Timestamp (UTC):** 2026-11-06T19:25Z.
- **Run identifier:** event `test-t04-45fe3ebe51718d3a610dc4a1f01437f6` (run 1).
- **Actions:** started harness on `127.0.0.1:18080`; `curl /healthz` and
  `POST /api/v1/auth/anonymous` through the harness.
- **Actual results:** health `ok`; anonymous JWT minted with the local secret;
  single authenticated WS admitted (`total=1`).
- **Status:** `PASS`.
- **Evidence:** `/tmp/opencode/t04-harness.log`.
- **Defects/limitations:** this process was later replaced (run 2); the checkpoint
  documents the proxy/auth path, not the current process.
- **Still valid:** proxy/auth pattern yes; process superseded.

## CKPT-T04-006

- **Scenario/objective:** Confirm exactly one authenticated Android WS client
  (D1/D2 precondition).
- **Timestamp (UTC):** 2026-11-06T19:25Z.
- **Run identifier:** run 1 event `test-t04-45fe3ebe51718d3a610dc4a1f01437f6`.
- **Actions:** launched `id.web.quakealert.debug`; let it bootstrap identity through
  the harness; observed harness admission and app log.
- **Actual results:** harness `klien ws terhubung total=1` +
  `one WS transport admitted`; app `websocket connected`; one app process;
  no Firebase activity.
- **Status:** `PASS`.
- **Evidence:** harness run-1 log; logcat (pid 26379, `QuakeWebSocket`).
- **Defects/limitations:** does not prove network isolation beyond `localhost`.
- **Still valid:** Yes (pattern; each new harness run requires re-verification).

## CKPT-T04-007

- **Scenario/objective:** First PRELIM attempt; validate freshness/expiry handling.
- **Timestamp (UTC):** 2026-11-06T19:30Z (send) / 19:38Z (device processing).
- **Run identifier:** run 1 event `test-t04-45fe3ebe51718d3a610dc4a1f01437f6`,
  revision 2, `UNCONFIRMED`, `trusted_local=false`.
- **Preconditions:** single selected WS client; app foreground on Warning tab.
- **Actions:** `select`; `next` once (PRELIM).
- **Actual results:** harness `enqueued=1`; Android processed the frame 468 s later
  (app frozen while the screen was off) and rejected it:
  `expired sender-validity; not raising`. No notification, card, or siren. This is
  correct fail-closed behavior; the frame was *not* raised.
- **Status:** `PASS` (expiry logic). The raise objective was not demonstrated.
- **Evidence:** `/tmp/opencode/t04-harness.log`; logcat `WarningViewModel` lines.
- **Defects/limitations:** device must be awake/foreground when the frame is sent;
  the 60 s `ValidityMs` is measured against delivery-to-processing delay.
- **Still valid:** Yes; do not repeat to re-prove expiry.

## CKPT-T04-008

- **Scenario/objective:** Fresh foreground PRELIM (precondition for D1).
- **Timestamp (UTC):** 2026-11-06T19:56Z.
- **Run identifier:** run 2 event `test-t04-83ce4fd2179bcfbac60e672a1c1540ae`,
  revision 2, `UNCONFIRMED`, `trusted_local=false`, `is_test=true`.
- **Preconditions:** fresh harness process; new event ID; one selected client;
  device awake, app foreground, Warning tab selected.
- **Actions:** `select`; `next` once.
- **Actual results:** harness `enqueued=1`; Android `frame ... via ws`,
  `gate ... verdict=alarm (WITHIN_RADIUS)`, `raise ... shown (siren=started)`,
  `siren started ...`.
- **Status:** `PASS` (delivery + raise).
- **Evidence:** `/tmp/opencode/t04-harness-fresh.log`;
  [EEW-E-15](10-evidence.md#eew-e-15).
- **Defects/limitations:** foreground path only; the harness was not advanced.
- **Still valid:** Yes; reuse as the established PRELIM behavior.

## CKPT-T04-009

- **Scenario/objective:** Direct holder observation of the CKPT-T04-008 PRELIM.
- **Timestamp (UTC):** 2026-11-06T19:57Z.
- **Actions:** holder inspected the physical device after CKPT-T04-008.
- **Actual results:** Warning card visible; siren audible; no duplicate notification
  or sound observed; app remained foreground on the Warning tab; no separate system
  notification or full-screen `WarningActivity` observed.
- **Status:** `PASS`.
- **Evidence:** holder report (session history);
  [EEW-E-15](10-evidence.md#eew-e-15).
- **Defects/limitations:** no screenshot/recording retained for the siren; the claim
  is the holder's direct observation, not a log inference.
- **Still valid:** Yes.

- **Repeat reason (if ever needed):** only if the APK, siren implementation, or audio
  configuration changes; not needed merely to recreate evidence.

## CKPT-T04-010

- **Scenario/objective:** Record the post-observation run invalidation and prove no
  additional frame was sent.
- **Timestamp (UTC):** 2026-11-06T20:00Z–20:14Z.
- **Run identifier:** run 2 event `test-t04-83ce4fd2179bcfbac60e672a1c1540ae`.
- **Actions:** none by the operator; no further harness command was issued.
- **Actual results:** harness logged repeated
  `run invalidated: additional authenticated WS connection` (409 to the client).
  No `WS enqueue` line after the PRELIM line; the sequence never advanced.
- **Status:** `PASS` for the safety guard; the run itself is **invalid** for further
  steps.
- **Evidence:** `/tmp/opencode/t04-harness-fresh.log` (lines 8–26);
  [EEW-E-15](10-evidence.md#eew-e-15).
- **Defects/limitations:** a reconnect after any transport drop permanently kills a
  run; that is the documented fail-closed design (a new process is required).
- **Still valid:** Yes (the invalidation itself is settled); do not reuse run 2.

## CKPT-T04-011

- **Scenario/objective:** Investigate why an additional authenticated WS connection
  appeared; classify it without weakening the guard.
- **Timestamp (UTC):** 2026-11-06T20:19Z.
- **Git/source inspected:** `server/scripts/t04_device_harness.go` (conn never
  cleared; `serveWS` rejects when `h.conn != nil`), `server/internal/dispatch/ws.go`
  (`pongWait=30s`, `pingPeriod=27s`, `readPump` deadline),
  `android/.../data/network/QuakeWebSocketClient.kt` (single session loop, exponential
  backoff, one socket per session), `android/.../data/network/QuakeNetwork.kt`
  (client ping 20 s).
- **Evidence examined:** harness run-2 log; device logcat pid 26379 for
  `11-07 02:56–03:11` (device local, UTC+7); `adb devices` (single device).
- **Findings:**
  1. Exactly one Android app process (pid 26379) and one ADB device existed.
  2. At `03:00:18.545` (20:00:18Z) the app logged `java.io.EOFException` on the WS
     reader, then `websocket reconnecting in 1378ms (attempt 1)`; attempts 2…21 all
     failed with `Expected HTTP 101 response but was '409 Conflict'`, backing off to
     ~30 s.
  3. The app had been idle/frozen since ~19:56 (screen off/dozing). The server's
     `readPump` closes a connection that sends no pong within 30 s, so the server had
     already closed the socket; the app only discovered it when it thawed.
  4. The harness deliberately never clears `h.conn`/`invalid`, so every reconnect is
     treated as an "additional authenticated WS connection" and permanently
     invalidates the run.
- **Classification:** **automatic reconnect from the same single Android app** after
  an idle/frozen-session transport close. Not a second consumer, not another device,
  not a stale third-party connection, and not a harness bookkeeping race.
- **Status:** `PASS` (root cause established).
- **Evidence:** source paths above; harness log;
  `adb shell logcat -d` filtered to pid 26379.
- **Defects/limitations:** the guard is correct for "never admit two concurrent
  sessions", but it also rejects a legitimate reconnect after a drop. This is a
  documented test-harness limitation, not a product defect. Changing it would weaken
  fail-closed behavior and is out of scope without owner approval.
- **Still valid:** Yes.

- **Operational rule derived:** keep the device awake and the app foreground for the
  entire sequence; a run that drops its transport must be restarted with a new event
  ID.

## CKPT-T04-012

- **Scenario/objective:** Fresh run 3 setup for the foreground full sequence
  (D1/D5/D6/D8/D11).
- **Timestamp (UTC):** 2026-11-06T21:01Z–21:02Z.
- **Git HEAD / working tree:** unchanged from CKPT-T04-000; ledger added (this file).
- **APK:** unchanged from CKPT-T04-001 (SHA-256 `a5785d42…2e4e862f`).
- **Device:** POCO F1, Android 16, `BP3A.250905.014`; unlocked by holder; app
  foreground on Warning tab; `screen_off_timeout` temporarily set to 1800000 ms for
  the test window (must be restored to 300000 ms after the session).
- **Run identifier:** event `test-t04-8c7240d51126a831cf5f881f2d6252bd`; harness
  pid `103373`; backend pid `88947`; Mosquitto pid `88872`.
- **Preconditions:** previous run stopped and port freed; app awake/unlocked; exactly
  one authenticated WS client admitted; `select` acknowledged.
- **Actions:** stopped only the invalidated harness process; started a new harness with
  the same isolated configuration and centroid; verified single client; `select`.
- **Actual results:** `klien ws terhubung total=1`; `one WS transport admitted`;
  `selected transport`; device awake and app foreground.
- **Status:** `PASS`.
- **Evidence:** `/tmp/opencode/t04-harness-r3.log`; UI dump
  `/tmp/opencode/r3g.xml`.
- **Defects/limitations:** the device had a secure keyguard; holder unlock was
  required. `screen_off_timeout` is a temporary device setting, not a project change.
- **Still valid:** Yes for run 3 only.

## CKPT-T04-013

- **Scenario/objective:** PRELIM scenario precondition for D1 (already-passed
  foreground behavior is not rescored).
- **Timestamp (UTC):** 2026-11-06T21:03:14Z.
- **Run identifier:** event `test-t04-8c7240d51126a831cf5f881f2d6252bd`, revision 2,
  `UNCONFIRMED`, `trusted_local=false`, `is_test=true`.
- **Actions:** `next` once.
- **Actual results:** harness `enqueued=1`; Android
  `gate ... verdict=alarm (WITHIN_RADIUS)`, `raise ... shown (siren=started)`,
  `siren started ...`. (The older run-2 event remained in the board as “still live
  silent”.)
- **Status:** `PASS` (precondition; delivery behavior already established in
  CKPT-T04-008/009).
- **Evidence:** run-3 harness log; logcat pid 26379 at `04:03:13`.
- **Defects/limitations:** none for this precondition.
- **Still valid:** Yes within run 3.

## CKPT-T04-014

- **Scenario/objective:** **D1** foreground PRELIM→FINAL on the same event ID;
  **D7** (foreground notification identity); **D8** siren idempotence on FINAL.
- **Timestamp (UTC):** 2026-11-06T21:03:24Z.
- **Run identifier:** same event; FINAL `revision=2`, `UNCONFIRMED`,
  `trusted_local=true`, `is_test=true`.
- **Preconditions:** CKPT-T04-013; single selected client; app foreground.
- **Actions:** `observed prelim`; `next` once.
- **Actual results:**
  - Harness `enqueued=1`, `trusted_local=true`.
  - Android `gate ... verdict=alarm (LOCAL_WITHIN_RADIUS)`; `raise ... shown
    (siren=started)`; one `siren started` stamp. `AlertSiren.start()` is idempotent
    (`if (player != null) return`), so the stamp is not an audible restart.
  - No second system notification: only the standing status notification id 4401
    existed before and after FINAL.
  - Holder direct observation: **FINAL updated the same card** (no second card); the
    holder also noted an “x2” label on the card. The holder did not report a second
    siren or a second notification. Audible continuity was not explicitly re-stated
    in words.
- **Status:** `PASS` for D1 card update; `PASS` for D7-foreground (no system
  notification created — N/A to notification-ID update); `PARTIAL` for D8 (source +
  logs show idempotent start and no second start log, but the holder’s explicit
  audible-continuity confirmation is missing).
- **Evidence:** run-3 harness log; logcat at `04:03:23`; notification dump
  (only id 4401); holder report.
- **Defects/limitations:** the “x2” card label was not investigated; it is likely a
  revision/badge element, not a second card. D7’s system-notification update cannot be
  tested on the foreground path.
- **Still valid:** Yes for the card-update and no-second-start claims; audible
  continuity remains partial.

## CKPT-T04-015

- **Scenario/objective:** **D5** duplicate FINAL suppression.
- **Timestamp (UTC):** 2026-11-06T21:03:36Z.
- **Run identifier:** same event; byte-identical FINAL (`trusted_local=true`,
  revision 2, original FINAL timestamp).
- **Actions:** `observed final`; `next` once.
- **Actual results:** harness `enqueued=1`; Android logged `gate ... LOCAL_WITHIN_RADIUS`
  then `raise ... sounding; still live silent: test-t04-83ce...` — **no** `shown`, no
  `siren started`, no notification change. No duplicate card or sound was observed.
- **Status:** `PASS`.
- **Evidence:** run-3 harness log; logcat at `04:03:35`.
- **Defects/limitations:** the “still live silent” line refers to the leftover run-2
  event in the board, not a new alert.
- **Still valid:** Yes.


## CKPT-T04-016

- **Scenario/objective:** **D6** stale frame (revision R−1) without UI regression.
- **Timestamp (UTC):** 2026-11-06T21:03:47Z.
- **Run identifier:** same event, `revision=1`, `trusted_local=false`.
- **Actions:** `observed duplicate`; `next` once.
- **Actual results:** harness `enqueued=1`; Android `gate ... WITHIN_RADIUS` then
  `raise ... sounding` — no `shown`, no content change, no siren start. No UI
  regression observed.
- **Status:** `PASS`.
- **Evidence:** run-3 harness log; logcat at `04:03:45`.
- **Defects/limitations:** gate-before-dedup is visible (gate evaluated before the
  stale suppression); the dedicated D10 out-of-radius manual case is still not run.
- **Still valid:** Yes.


## CKPT-T04-017

- **Scenario/objective:** **D11** `EVENT_RESOLVED` cleanup before auto-expiry.
- **Timestamp (UTC):** 2026-11-06T21:03:57Z.
- **Run identifier:** same event, type `EVENT_RESOLVED`, `event_state=CANCELLED`,
  revision 2, `is_test=true`.
- **Actions:** `observed stale`; `next` once; inspected device state; `observed
  cleanup`.
- **Actual results:** harness `enqueued=1`; Android `siren ended ... cause=resolve
  played=42128ms`. The new event was removed from the board (`removedAny` path), the
  siren stopped. The screen still showed a card: the **promoted leftover run-2 event**
  (`test-t04-83ce...`), which `standDown` explicitly renders silently. No system
  notification existed for the foreground path.
- **Status:** `PARTIAL`. Siren stop and removal of the run-3 event are demonstrated;
  a clean “card gone / resting screen” cannot be shown because the board was not empty
  (run-2 leftover).
- **Evidence:** run-3 harness log; logcat at `04:03:55`; UI dumps
  `/tmp/opencode/r3_after_cleanup*.xml`; `WarningViewModel.kt` standDown logic.
- **Defects/limitations:** test-environment residue from the invalidated run 2; not a
  product defect. A clean-board cleanup re-check is deferred until the device is
  charged and the board can be reset.
- **Still valid:** Yes for the run-3 event; repeat the clean-board check later.

## CKPT-T04-018

- **Scenario/objective:** Background phase (D2/D3/D4/D9/D10/D12) after the foreground
  sequence.
- **Timestamp (UTC):** 2026-11-06T21:07Z.
- **Status:** `BLOCKED`.
- **Reason:** the holder reported the Poco F1 ran out of battery immediately after
  the foreground sequence; `adb devices` shows `100.81.208.72:5555 offline`.
- **Actions:** none beyond attempting to read device state; no frames were sent.
- **Actual results:** device offline; ADB reverse tunnel and app process unavailable.
- **Evidence:** `adb devices` output; holder report.
- **Defects/limitations:** background/notification/full-screen/process-death scenarios
  remain unexecuted. The temporary `screen_off_timeout=1800000` must be restored to
  `300000` when the device is charged.
- **Still valid:** Not a test result; a blocking record.
- **Next action:** charge the device; then clear the leftover board state (process
  restart is acceptable for the background phase) and run the background matrix with
  a fresh harness event.

## CKPT-T04-019

- **Scenario/objective:** Re-establish the isolated environment after the device
  recharge, as the prerequisite for the D2 background scenario.
- **Timestamp (UTC):** 2026-11-07T00:00Z.
- **Git HEAD / working tree:** unchanged (`0f6497c6…2c41b9c`); docs only.
- **APK:** unchanged from CKPT-T04-001 (SHA-256 `a5785d42…2e4e862f`).
- **Device:** POCO F1, Android 16, `BP3A.250905.014`, `100.81.208.72:5555`, AC powered.
- **Actions and actual results:**
  1. `adb connect` initially returned `unauthorized`; the holder accepted the RSA
     prompt on the device; connection then showed `device`. Exactly one device
     attached (`POCO F1`, `beryllium`).
  2. `screen_off_timeout` restored to `300000` and read back as `300000`
     (temporary 1800000 value from CKPT-T04-012 cleared).
  3. `adb reverse tcp:18080 tcp:18080` re-established (`host-35 tcp:18080 tcp:18080`).
  4. Isolated backend `/healthz` →
     `{"status":"ok","database":"ok","mqtt":"ok"}`; backend pid `88947`
     (`127.0.0.1:18081`), Mosquitto pid `88872` (`127.0.0.1:1883`), APK server pid
     `81078` all still the same processes as CKPT-T04-000/004.
  5. Source read (no modification): `MainScreen.kt` default tab is
     `MainDestination.HISTORY`, so a fresh app launch does not open the Warning tab;
     `QuakeAlertApp.kt` wires `BackgroundAlertBridge.onForeground/onBackground` to
     the process lifecycle; the background path is
     gate → `markIfNewAfterGate` → `WarningNotifier.notify` with expected logs
     `frame arrived (channel=ws-bg)`, `gate passed`.
- **Status:** `PASS`.
- **Evidence:** shell transcript this turn; `adb devices`, `adb reverse --list`,
  `/healthz` output.
- **Defects/limitations:** ADB keyguard-free control is fine, but the device had to be
  re-authorized after the battery death (RSA prompt) — expected.
- **Still valid:** Yes.


## CKPT-T04-020

- **Scenario/objective:** Run 4 setup for **D2** (background WS, Warning never opened).
- **Timestamp (UTC):** 2026-11-07T02:11Z.
- **Git HEAD / working tree:** unchanged; docs only.
- **APK:** unchanged (SHA-256 `a5785d42…2e4e862f`).
- **Device:** POCO F1, Android 16, `100.81.208.72:5555`, AC powered, awake.
- **Run identifier:** event `test-t04-7c9fec356769cb2adff066a7ab29226e`; harness on
  `127.0.0.1:18080` (log `/tmp/opencode/t04-harness-r4.log`); backend pid `88947`;
  app pid `13827`.
- **Preconditions (per the D2 row in [60-t04-device-procedure.md](60-t04-device-procedure.md)):
  force-stop app; relaunch; immediately Home; Warning never opened in this app
  session.** Source check first: `MainScreen.kt` launches on
  `MainDestination.HISTORY`, so the relaunch itself does not open the Warning tab.
- **Actions:** `am force-stop id.web.quakealert.debug`; relaunch via launcher intent;
  `KEYCODE_HOME` after 2 s; verified launcher is `topResumedActivity`; started the
  fresh harness; verified exactly one authenticated WS client; `select`.
- **Actual results:** new app pid `13827`;
  `topResumedActivity=…nexuslauncher/.NexusLauncherActivity`; the app's pending
  reconnect (retrying since the old run's port went dead) succeeded against the new
  harness at `02:11:30.090Z` (`klien ws terhubung total=1`,
  `one WS transport admitted`); `selected transport` at `02:11:44.841Z`.
- **Status:** `PASS`.
- **Evidence:** `/tmp/opencode/t04-harness-r4.log`; shell transcript.
- **Defects/limitations:** the app was still running its reconnect loop from the
  killed run 3 harness when run 4 started — the first pending retry attached to run 4.
  One transport only; no double dial; no invalidation.
- **Still valid:** Yes (run 4 only).

## CKPT-T04-021

- **Scenario/objective:** **D2** — background WS PRELIM must produce the emergency
  notification with correct content (`BackgroundAlertBridge` path).
- **Timestamp (UTC):** 2026-11-07T02:11:53Z (enqueue) / 02:12:48Z (acknowledged).
- **Run identifier:** event `test-t04-7c9fec356769cb2adff066a7ab29226e`, PRELIM,
  `revision=2`, `UNCONFIRMED`, `trusted_local=false`, `is_test=true`.
- **Preconditions:** CKPT-T04-020; app backgrounded (launcher resumed), Warning tab
  never opened in this app session; single selected WS client.
- **Actions:** `next` once (PRELIM); captured logcat, `dumpsys notification`, and a
  screenshot within the 45 s window; `observed prelim`.
- **Actual results:**
  - Harness: `WS enqueue only … step=prelim … enqueued=1`; run never invalidated
    (0 invalidation/409 lines).
  - Android logcat (pid 13827):
    `frame test-t04-7c9f… via ws-bg st=… age=34ms` →
    `gate … verdict=alarm (WITHIN_RADIUS)` →
    `W WarningNotifier: full-screen intents not permitted; falling back to heads-up` →
    `notification posted for test-t04-7c9f…`.
  - `dumpsys notification`: a **new** record appeared alongside the standing status
    notification — `pkg=id.web.quakealert.debug id=4301
    channel=quakealert_emergency_alerts importance=4 category=alarm flags=ONGOING_EVENT`,
    `android.title=String (TEST - earthquake drill)`; screenshot
    `/tmp/opencode/d2_notif.png` shows the alert notification on the lock/home screen.
  - No `WarningViewModel` activity in this session (Warning tab never opened) — the
    raise came solely from the process-lifetime bridge.
- **Status:** `PASS` for the D2 observable (emergency notification, correct channel,
  correct test title, posted while fully backgrounded).
- **Defects/limitations:**
  1. The notification fell back to heads-up because full-screen intents are not
     permitted for this app (notification permission granted without
     `USE_FULL_SCREEN_INTENT` approval, or revoked by the ROM for a debug install).
     This is recorded as an environment/permission limitation; the D4 full-screen
     scenario depends on it and may be `BLOCKED` or need the permission granted.
  2. Evidence is `dumpsys` + screenshot; the holder did not verbally confirm the
     heads-up banner. The posted record and screenshot are the direct evidence.
- **Still valid:** Yes for the notification-path claim; the full-screen sub-behavior
  is explicitly not claimed.

## CKPT-T04-022

- **Scenario/objective:** Record that run 4's cleanup was **NOT CONFIRMED**: the
  fail-closed guard refused the `cleanup` command after the server-side session
  expired, so the D2 test notification was never stood down in-band.
- **Timestamp (UTC):** 2026-11-07T02:24:36Z (`cleanup` refusal and `quit`).
- **Run identifier:** event `test-t04-7c9fec356769cb2adff066a7ab29226e` (run 4).
- **Preconditions:** CKPT-T04-021; PRELIM acknowledged at `02:12:48Z`.
- **Actions:** `cleanup` on the harness stdin FIFO; then `quit`.
- **Actual results:**
  - `cleanup` was refused: `WARN msg="selected session unavailable or invalidated;
    no send"`. **No frame was sent** — the guard worked as designed.
  - Root cause of the refusal: the dispatch hub's `readPump` enforces a 30 s pong
    deadline (`internal/dispatch/ws.go`, `pongWait=30s` / `pingPeriod=27s`). The
    app was backgrounded (launcher resumed, process cached by Android 16), stopped
    servicing the socket after the acknowledgment, and the harness closed the
    session ~30 s later. Server side then had zero connections on `:18080`; the
    device socket was `CLOSE-WAIT`. `checkSession()` (harness `serveWS`/`command`
    path) correctly reported the selected session unavailable.
  - `quit` logged `cleanup NOT confirmed; inspect and clear debug device manually`.
  - Harness process stopped; port 18080 free; no frame was ever sent after the
    acknowledged PRELIM (5 `next` commands were never issued; only 1 was).
- **Status:** run 4 is `INVALID` for further steps (cleanup unresolved); the
  fail-closed guard itself is `PASS`.
- **Evidence:** `/tmp/opencode/t04-harness-r4.log` (6 lines, quoted above);
  `ss -tn` host side (0 connections) and device `ss -tn` (`CLOSE-WAIT`);
  harness source lines 129–136 (`checkSession`) and 155–162 (`cleanup` path).
- **Defects/limitations:** operational, not product: after an `observed` ack the
  run must reach its next command within ~30 s or the backgrounded app's socket is
  reaped by the hub's pong deadline. The foreground runs (run 3) did not hit this
  because the activity kept the process foreground and responsive.
- **Still valid:** Yes as a settled record; run 4 must not be resumed.
- **Residue:** the emergency notification `id=4301` (ongoing,
  channel `quakealert_emergency_alerts`, title `TEST - earthquake drill`) remained
  posted and could not be cancelled by ADB without root. See CKPT-T04-023.

## CKPT-T04-023

- **Scenario/objective:** Investigate and document the notification-command activity
  that followed the failed cleanup: what was attempted, what changed on the device,
  and what residue must be cleared manually.
- **Timestamp (UTC):** 2026-11-07T02:30Z.
- **Run identifier:** none (post-run investigation; run 4 already stopped).
- **Trigger:** the operator (user) halted further device commands and required a
  full accounting of every `cmd notification` invocation.
- **Actions and classification (chronological):**
  1. `cmd notification allow_dnd` (no package argument) — **state-changing attempt;
     almost certainly a usage error**; effect unverified; flagged as sloppy.
  2. Multiple `dumpsys notification --noredact` greps — **read-only**.
  3. `cmd notification get` with three key formats — **read-only**; all errored
     (`no active notification matching key`).
  4. `cmd notification list` — **read-only**.
  5. `cmd notification post 'quakealert_emergency_alerts' 'cleanup'
     'T04 test cleanup'` — **state-changing: posted** a `com.android.shell`
     notification (id 2020, tag `quakealert_emergency_alerts`, channel `shell_cmd`).
  6. Two further `cmd notification post -S bigtext -t 'T04'/'T04-CLEANUP' …` —
     **state-changing: posted** shell notifications with the same tag (later posts
     likely replaced earlier ones; `cmd notification list` shows one surviving
     record `0|com.android.shell|2020|quakealert_emergency_alerts|2000`).
  7. `su 0 sh -c 'true'` — **read-only probe**; failed (no root on this ROM).
- **Notifications posted / cancelled / modified:**
  - **Posted:** shell-package notifications per items 5–6 (residue introduced by
    this investigation; not part of any scenario).
  - **Cancelled:** none. **Modified:** none.
  - **Untouched:** the app's `id=4301` TEST alert and `id=4401` status notification
    were never cancelled or altered by any command.
- **Additional out-of-scenario action (disclosed):** `am force-stop
  id.web.quakealert.debug` was executed after `quit` as an attempted residue clear.
  This killed the app process and destroyed its in-memory board/dedup state.
  **This is NOT a D12 test result** — D12 requires the kill to happen after a
  PRELIM inside a live run with the cleanup delivered afterward and recorded. The
  force-stop happened outside any run, on stale state. It is classified as an
  out-of-scenario action; D12 remains `NOT RUN`.
- **Status:** `PARTIAL`. The investigation itself is complete; the residue cleanup
  is owed.
- **Evidence:** shell transcript this turn; `cmd notification list` output
  (`0|com.android.shell|2020|quakealert_emergency_alerts|2000`); harness run 4 log.
- **Defects/limitations:**
  1. Shell notification residue must be dismissed by the holder (swipe) — ADB
     cannot cancel it without root.
  2. The app's `id=4301` TEST alert notification may also still be in the shade;
     holder dismissal is the only clean path.
  3. `allow_dnd` side effect (if any) was not verified; the holder should confirm
     DND access grants for QuakeAlert were not changed.
- **Still valid:** Yes; residue clearing is owed before any later scenario that
  inspects the notification shade (D7/D9).
- **Required manual follow-up:** holder swipes away the `com.android.shell`
  notification and the QuakeAlert TEST alert; verify `dumpsys notification` shows
  only `id=4401` afterwards (verification itself is read-only and allowed).

## CKPT-T04-024

- **Scenario/objective:** Pre-D3 verification: notification shade clean, device
  charged and stable, harness/environment state clean, existing run 4 NOT reused.
- **Timestamp (UTC):** 2026-11-07T03:00Z.
- **Device:** POCO F1, Android 16, `100.81.208.72:5555`, battery 75%, awake
  (`mWakefulness=Awake`), holder reported stable power (AC reported false at the
  check; battery level is high enough for the scenario).
- **Actions and actual results:**
  1. Holder confirmed: shell notification and QuakeAlert TEST alert dismissed;
     device charged and stable; notification/DND settings unchanged after reboot.
  2. Read-only notification verification: **only one `NotificationRecord` remains
     for the app** — `id=4401` (ongoing status notification, expected). The
     emergency `id=4301` record is **gone** from `NotificationRecord`; the
     `com.android.shell` id 2020 record is also **gone**. A stale
     `StatusBarNotification` line for each can still appear in the full dump
     (metadata lingering after dismissal); the authoritative record list is clean.
  3. Environment: backend `/healthz` →
     `{"status":"ok","database":"ok","mqtt":"ok"}`; Mosquitto on `127.0.0.1:1883`;
     APK server on `100.69.217.5:18081`; **no harness on `:18080`** (port free;
     run 4 was not reused — its process is stopped and its event is dead).
  4. ADB: exactly one device, authorized (`device`).
- **Status:** `PASS`.
- **Evidence:** shell transcript this turn (healthz, `ss -tln`, `dumpsys battery`,
  `dumpsys notification` greps); holder confirmation.
- **Defects/limitations:** the stale `StatusBarNotification` metadata entries
  linger in `dumpsys` output even after the records are dismissed — noted so later
  greps do not mistake them for active notifications. Filter on
  `NotificationRecord` for the authoritative list.
- **Still valid:** Yes.


## CKPT-T04-025

- **Scenario/objective:** Classify the run 4 WebSocket disconnect cause: the
  battery depletion / reboot is treated as a **possible cause**, not a confirmed
  root cause.
- **Timestamp (UTC):** 2026-11-07T03:00Z.
- **Run identifier:** run 4 (`test-t04-7c9fec356769cb2adff066a7ab29226e`).
- **Findings:**
  1. **Confirmed mechanism (from CKPT-T04-022):** the harness closed the session
     because the dispatch hub's `readPump` pong deadline (30 s) expired while the
     app was backgrounded/cached and stopped servicing the socket after the
     acknowledgment. The server-side close is proven (`ss -tn` host side showed
     zero connections; the device socket was `CLOSE-WAIT`).
  2. **Possible contributing cause (unconfirmed):** the device later lost power and
     rebooted. Whether the reboot happened before or after the server-side close,
     or contributed to the app freezing/socket service gaps, cannot be proven from
     the retained logs — the logcat buffer was cleared after the reboot, so the
     fine-grained timing is unrecoverable.
  3. **What is NOT the cause:** not a second device, not a second consumer, not a
     harness bookkeeping race, and not a network switch — the failure signature
     (server-side pong-deadline close + `CLOSE-WAIT` on the device) is
     unambiguous.
- **Status:** `PARTIAL`. The mechanism is settled (CKPT-T04-022); the
  battery/reboot contribution is a **possible cause, not confirmed** and is not
  needed to explain the disconnect.
- **Defects/limitations:** post-reboot logcat is empty for the app, so the exact
  pre-close app-side timeline cannot be reconstructed. This does not change any
  prior checkpoint result; run 4 remains closed either way.
- **Still valid:** Yes as a classification record; no prior result is altered.

## CKPT-T04-026

- **Scenario/objective:** **D3** — background WS PRELIM **after visiting the Warning
  tab** in the same app session. Observable: PRELIM still produces the emergency
  notification — the retained ViewModel must not swallow it.
- **Timestamp (UTC):** 2026-11-07T03:55:41Z (PRELIM enqueue) / 03:57Z (ack attempt
  refused; sequence stopped per operator instruction).
- **Git HEAD / working tree:** unchanged; docs only.
- **APK:** unchanged (SHA-256 `a5785d42…2e4e862f`).
- **Device:** POCO F1, Android 16, `100.81.208.72:5555`, battery 75%, awake.
- **Run identifier:** run 5, event `test-t04-de5d796e589c2bf9c7bd763e88a792b1`;
  harness log `/tmp/opencode/t04-harness-r5.log`; app pid `23059`; backend pid
  `88947`; Mosquitto pid `88872`.
- **Preconditions (per the D3 row):** fresh harness event; fresh app session with
  the Warning tab visited and then Home pressed, app alive in background. Note: the
  app process `23059` was created by the relaunch at the start of this setup (the
  pre-D3 app pid `16536` was replaced when the app was brought to the foreground;
  the fresh session is the one under test). The Warning tab was verified selected
  via UI dump (`selected bounds [465,1979][616,2130]` matched the Warning tab, and
  Warning content was rendered) before backgrounding. Full-screen intent permission
  was enabled on the device by the holder before this run (validated live here for
  the first time).
- **Actions:** launch app → verify Warning tab selected (UI dump) → Home → verify
  launcher resumed + app alive → harness `select` → `next` (PRELIM) → capture
  logcat + `dumpsys notification` + screenshot within the 45 s window → attempted
  `observed prelim`.
- **Actual results:**
  - Harness: `klien ws terhubung total=1`; `selected transport`; PRELIM
    `enqueued=1` at `03:55:41.062Z`.
  - Android logcat (pid 23059): BOTH channels received the frame —
    `BackgroundAlertBridge: frame … via ws-bg … age=57ms` AND
    `WarningViewModel: frame … via ws … age=57ms` (the retained ViewModel collector
    was alive and did not swallow it); `gate … verdict=alarm (WITHIN_RADIUS)` on
    both paths; `WarningNotifier: notification posted for …` (no
    full-screen-intent warning this time — the permission change took effect).
  - `dumpsys notification`: **new** `NotificationRecord id=4301`,
    channel `quakealert_emergency_alerts`, importance 4,
    `flags=ONGOING_EVENT|HIGH_PRIORITY` (HIGH_PRIORITY present, unlike the D2 run),
    `android.title=TEST - earthquake drill`,
    `android.text=Intensity VI near T-04 DEVICE TEST — NOT AN EARTHQUAKE (9 km away)…`.
  - Screenshot: `/tmp/opencode/d3_notif.png`; holder confirmed the test alert
    notification was visible.
- **Status:** `PASS` for the D3 observable (background PRELIM produced the
  emergency notification despite the Warning tab having been visited — the
  retained ViewModel did not suppress it).
- **Defects/limitations:**
  1. The `observed prelim` acknowledgment was refused (`selected session
     unavailable or invalidated; no send` at `03:57:21.064Z`) — the same
     server-side pong-deadline pattern as run 4: the app was backgrounded and the
     hub reaped the socket ~30 s after the PRELIM. The sequence was stopped per
     operator instruction; no further frames were sent in run 5. Evidence capture
     completed within the window, so the D3 observation itself is complete and
     evidence-backed.
  2. The notification id is again `4301` — same numeric id as the D2 alert
     (reused after the earlier notification was dismissed; consistent with the
     in-memory board slotting, and not a dedup conflict since the event IDs
     differ).
- **Evidence:** `/tmp/opencode/t04-harness-r5.log`; logcat quotes above;
  `/tmp/opencode/d3_notif.png`; `/tmp/opencode/d3_notif_dump.txt`; holder
  confirmation ("Notification visible").
- **Still valid:** Yes for the D3 claim.

## CKPT-T04-027

- **Scenario/objective:** Record run 5's session expiry and confirm it repeats the
  established pattern; the fail-closed guard held and no frame was sent.
- **Timestamp (UTC):** 2026-11-07T03:57:21Z.
- **Run identifier:** run 5 (`test-t04-de5d796e589c2bf9c7bd763e88a792b1`).
- **Actions:** attempted `observed prelim` ~40 s after the PRELIM; refused. `quit`
  issued; harness stopped; port 18080 free.
- **Actual results:** `WARN msg="selected session unavailable or invalidated;
  no send"` — same signature as run 4 (CKPT-T04-022): the hub's 30 s pong deadline
  closed the socket while the app was backgrounded; the guard refused any further
  send. **No frame beyond the acknowledged-evidence PRELIM was transmitted.**
- **Status:** guard `PASS`; run 5 invalid for any further steps (cleanup was never
  sent). The D2/D3 test notification `id=4301` remains posted and must again be
  dismissed by the holder (swipe) — no notification-modifying command will be run.
- **Evidence:** `/tmp/opencode/t04-harness-r5.log` (quoted lines).
- **Defects/limitations:** operational pattern now confirmed twice: any
  background-phase run has a ~30 s actionable window after each frame unless the
  app is kept foreground-responsive. For D4 (which requires the full-screen
  activity to open and stay foreground), this window should not be a problem — the
  full-screen activity makes the app foreground. For D9 (locked screen) the same
  expiry is expected and must be planned around: capture evidence fast and
  acknowledge within ~25 s.
- **Still valid:** Yes; do not resume run 5.

## CKPT-T04-028

- **Scenario/objective:** Run 6 setup for **D4** (background PRELIM → full-screen →
  WS-only FINAL), fresh event and fresh app session per the D2-style setup.
- **Timestamp (UTC):** 2026-11-07T04:11–04:12.
- **APK:** unchanged (SHA-256 `a5785d42…2e4e862f`).
- **Device:** POCO F1, Android 16, battery 68% → 65% over the run, awake, unlocked.
- **Run identifier:** event `test-t04-827c746b9578eba7f4d75119d24beb7b`; harness log
  `/tmp/opencode/t04-harness-r6.log`; app pid `23954` (fresh session — the D3-era
  pid `23059` was force-stopped and relaunched because its socket had been reaped
  and it never re-dialed against run 6; the fresh session is the one under test);
  backend pid `88947`.
- **Preconditions:** holder dismissed the D3 test notification first (verified:
  only the status `id=4401` record remained); environment healthy (`/healthz` ok);
  Warning tab visited then Home (launcher resumed, app backgrounded); `select` ok.
- **Actions:** force-stop + relaunch; verify Warning tab (UI dump bounds match);
  Home; fresh harness; `select`.
- **Actual results:** `klien ws terhubung total=1` at `04:11:23.479Z` (from the new
  session); `selected transport` at `04:12:04.325Z`.
- **Status:** `PASS` (setup).
- **Evidence:** `/tmp/opencode/t04-harness-r6.log`; UI dumps `/tmp/opencode/d4_tab*.xml`.
- **Defects/limitations:** the D3-era app process had a dead socket in `CLOSE-WAIT`
  and its reconnect loop had already given up against run 6's admission window; the
  force-stop/relaunch was the documented D2-style setup and created a fresh session.
- **Still valid:** Yes (run 6 only).

## CKPT-T04-029

- **Scenario/objective:** **D4** first slice — PRELIM while backgrounded must post
  the notification with the full-screen intent attached; the full-screen activity
  is expected to present over the home screen.
- **Timestamp (UTC):** 2026-11-07T04:22:04Z.
- **Run identifier:** run 6 event; PRELIM `revision=2`, `UNCONFIRMED`,
  `trusted_local=false`, `is_test=true`.
- **Actions:** `next` once; captured logcat, `dumpsys notification`, screen state;
  asked the holder about the presentation.
- **Actual results:**
  - Harness: `enqueued=1`; run not yet invalidated.
  - Android logcat (pid 23954): both channels received the frame
    (`via ws-bg` age=46ms, `via ws` age=49ms); `gate … verdict=alarm
    (WITHIN_RADIUS)` on both paths; `notification posted`.
  - `dumpsys notification`: emergency record `id=4301`, importance 4,
    `flags=ONGOING_EVENT|HIGH_PRIORITY`, **`fullscreenIntent=PendingIntent{…
    id.web.quakealert.debug startActivity (allowlist: …NOTIFICATION_SERVICE…)}`**
    — the full-screen intent WAS attached (permission took effect), content title
    `TEST - earthquake drill`, text `Intensity VI near T-04 DEVICE TEST — NOT AN
    EARTHQUAKE (9 km away). Drop, cover, hold on.`; `seen=true`;
    `mHidden=false`; `Intercept=false`; global `mZenMode=ZEN_MODE_OFF`.
  - Device/app state: keyguard off, unlocked, awake, launcher foreground.
  - App-level appop: `USE_FULL_SCREEN_INTENT: allow` (mode `default` with the
    permission granted; the earlier `rejectTime` was ~59 days old).
  - **Holder observation: the full-screen activity did NOT open over the home
    screen — only the notification was shown.** The holder also recalled from
    prior use that the full screen only presents when the phone is locked.
- **Status:** `PARTIAL`. The notification-with-fullscreenIntent slice is proven
  (permission enabled, intent attached); the **full-screen presentation did not
  occur while the device was unlocked**. This is consistent with the platform's
  documented behavior: from Android 14/15 a full-screen intent launched while the
  device is unlocked is degraded to a heads-up notification — the full-screen
  launch is for the locked/off screen. The D4 chain (FINAL updating in that
  foreground transition) was **NOT RUN**: see CKPT-T04-030.
- **Defects/limitations:** the D4 matrix row's premise ("on PRELIM let the
  full-screen activity open") does not hold on an unlocked device on this ROM;
  D4's remaining slice needs the screen locked (which overlaps D9's conditions).
- **Evidence:** harness log; logcat quotes; `/tmp/opencode/d4_notif_dump.txt`
  (fullscreenIntent PendingIntent + seen=true); holder report.
- **Still valid:** Yes for the notification slice; the presentation claim is
  holder-observed and platform-consistent.

## CKPT-T04-030

- **Scenario/objective:** Record that D4's FINAL step was never sent: the run 6
  session expired before the FINAL could be delivered; no weakening of guards, no
  retry.
- **Timestamp (UTC):** 2026-11-07T04:26:05–04:26:35.
- **Actions:** attempted `observed prelim` then `next` (FINAL) — refused
  (`selected session unavailable or invalidated; no send`, three attempts logged);
  `quit` issued; harness stopped; port 18080 free.
- **Actual results:** the hub's 30 s pong deadline had closed the socket while the
  app was backgrounded (the D4 scenario keeps it backgrounded until the
  full-screen activity opens — which never happened on the unlocked device). No
  FINAL frame left the harness. The PRELIM notification `id=4301` remains posted
  and must be dismissed by the holder (swipe).
- **Status:** run 6 invalid for further steps; guard `PASS`. **D4's FINAL-update
  slice is `NOT RUN`.**
- **Evidence:** `/tmp/opencode/t04-harness-r6.log` (quoted WARN lines); device
  `ss -tn` showing `CLOSE-WAIT`; battery 65%.
- **Defects/limitations:** structural for D4: because the full-screen activity does
  not present on an unlocked device, the app stays backgrounded and the ~30 s
  actionable window keeps expiring. **D4's remaining slice requires the screen
  LOCKED when the PRELIM arrives** (then the full-screen presents, the activity
  becomes foreground, and FINAL can be sent promptly). This overlaps D9's locked-
  screen conditions; plan one locked-screen run to serve both.
- **Still valid:** Yes; do not resume run 6.

## CKPT-T04-031

- **Scenario/objective:** **D4 first slice on a locked device** (plus D9 precondition
  state): PRELIM while the app is backgrounded and the screen is locked must post
  the notification AND present the full-screen `WarningActivity`.
- **Timestamp (UTC):** 2026-11-07T04:38:43Z.
- **APK:** unchanged (SHA-256 `a5785d42…2e4e862f`).
- **Device:** POCO F1, Android 16, battery 64%, locked (`mWakefulness=Dozing`,
  keyguard `showing=true`) at PRELIM time.
- **Run identifier:** run 7, event `test-t04-00410cb2632b197f31343dd1a9b86823`;
  log `/tmp/opencode/t04-harness-r7.log`; app pid `25567`; backend pid `88947`.
- **Preconditions:** holder dismissed the run-6 test notification (verified: only
  status `id=4401`); `/healthz` ok; no harness process on `:18080`; app
  force-stopped and relaunched (fresh session); holder **explicitly confirmed
  "Locked and ready"** before the frame; `select` at `04:38:22.532Z`.
- **Actions:** `next` (PRELIM) with the device locked; captured logcat, focus,
  power state, and a screenshot.
- **Actual results:**
  - Harness: `enqueued=1`.
  - Android: `BackgroundAlertBridge: frame … via ws-bg … age=98ms` →
    `gate … verdict=alarm (WITHIN_RADIUS)` → `notification posted` →
    **`WarningActivity: fullscreen shown for … st=…`** →
    **`WarningActivity: siren started for …`**.
  - Focus: `mCurrentFocus=…id.web.quakealert.debug/id.web.quakealert.ui.warning.WarningActivity`;
    `mWakefulness=Awake` (the full-screen intent woke the screen).
  - Notification: emergency record `id=4301`, importance 4,
    `flags=ONGOING_EVENT|HIGH_PRIORITY` (plus the status `id=4401`).
  - Screenshot `/tmp/opencode/d4_fullscreen.png`: full-screen red
    `TEST - DRILL, NOT A REAL EARTHQUAKE` screen, `Estimated Intensity VI (strong)`,
    `9 km away (T-04 DEVICE TEST — NOT AN EARTHQUAKE)`, Drop/Cover/Hold On,
    MUTE ALERT / SOS LIGHT / END TEST.
- **Status:** `PASS` for the full-screen presentation slice. This also satisfies
  the D4 premise “let the full-screen activity open; leave it foreground” that
  could not be met on an unlocked device (CKPT-T04-029) — the platform presents
  full-screen only when the screen is locked.
- **Evidence:** harness log; logcat quotes; `/tmp/opencode/d4_fullscreen.png`;
  `dumpsys` focus/power/notification.
- **Defects/limitations:** the siren auto-ended at `11:39:44` (local) with
  `cause=activity-ended played=60308ms` — the documented 60 s test auto-end, not an
  error.
- **Still valid:** Yes.


## CKPT-T04-032

- **Scenario/objective:** Record that run 7's FINAL frame was refused because the
  **45-second sequence window** elapsed between PRELIM and the acknowledgment.
- **Timestamp (UTC):** 2026-11-07T04:40:26Z.
- **Run identifier:** run 7.
- **Actions:** `observed prelim` at `04:40:25.688Z` (102 s after the PRELIM);
  `next` (FINAL) immediately after → refused; `quit`; harness stopped.
- **Actual results:** `WARN msg="45-second sequence window exceeded; use cleanup,
  not automatic test expiry"`. **No FINAL frame was sent.** The run is closed.
- **Status:** guard `PASS`; **D4 FINAL-update slice remains `NOT RUN`.**
- **Root cause:** operator latency — I paused for holder observation and evidence
  capture instead of acknowledging within 45 s. Not a product defect, not a
  session/pong expiry this time (the full-screen activity kept the app foreground
  and the socket alive throughout; the refusal is purely the sequence window).
- **Evidence:** `/tmp/opencode/t04-harness-r7.log` (quoted line).
- **Defects/limitations:** operational timing rule now explicit: PRELIM →
  acknowledge → FINAL must complete within 45 s. For the verified locked-screen
  full-screen behavior, no holder round-trip is needed before acknowledging; the
  `WarningActivity: fullscreen shown` log line is immediate and sufficient, and
  the holder confirmation can be collected after FINAL.
- **Still valid:** Yes; do not resume run 7.

## CKPT-T04-033

- **Scenario/objective:** Run 8 setup attempt; record the abort.
- **Timestamp (UTC):** 2026-11-07T05:01:44Z.
- **Actual results:** `select` refused — `cannot select: need one fresh connection`. The
  app sat on the lock screen (dozing) for ~6 min while waiting for the holder
  confirmation, and the hub's 30 s pong deadline reaped the socket before `select`.
  **No frame was sent.**
- **Status:** `PASS` (guard behaved correctly); no test result. Operational lesson: the
  lock→PRELIM gap must be seconds, not minutes.
- **Still valid:** Yes (do not reuse run 8).

## CKPT-T04-034

- **Scenario/objective:** Run 9 locked-screen PRELIM (second attempt).
- **Timestamp (UTC):** 2026-11-07T05:24:33Z (PRELIM) / 05:33:21Z (ack refused).
- **Actual results:** PRELIM delivered while the device was asleep/locked;
  `WarningActivity: fullscreen shown` and `siren started` (full-screen slice again
  `PASS`). The `observed prelim` arrived 8.8 min later and the FINAL was refused:
  `45-second sequence window exceeded`. **No FINAL frame.**
- **Status:** full-screen slice `PASS` (repeat of CKPT-T04-031); FINAL `NOT RUN`.
  Root cause: tool-call latency (~9 min between calls at that time), not a product
  or session issue.
- **Still valid:** Yes; do not reuse run 9.

## CKPT-T04-035

- **Scenario/objective:** Record run 10's fail-closed invalidation.
- **Timestamp (UTC):** 2026-11-07T05:38:24Z.
- **Actual results:** `run invalidated: additional authenticated WS connection`. Cause:
  the previous app process was still alive when the harness started and re-dialed
  immediately; it was then force-stopped and a new session dialed — two authenticated
  connections. **No frame sent.** Fix applied for later runs: force-stop the app
  *before* starting the harness, then launch once.
- **Status:** guard `PASS`; no test result.
- **Still valid:** Yes; do not reuse run 10.

## CKPT-T04-036

- **Scenario/objective:** **D4 remaining FINAL slice** — background PRELIM → full-screen
  `WarningActivity` foreground → WS-only FINAL must update the existing
  notification/card with no new activity instance and no regression.
- **Timestamp (UTC):** 2026-11-07T05:53:28Z–05:53:42Z (run 11) and
  2026-11-07T05:56:22Z–05:56:26Z (run 12, clean re-run).
- **APK:** unchanged (SHA-256 `a5785d42…2e4e862f`).
- **Device:** POCO F1, Android 16; run 11 device asleep/locked; run 12 backgrounded +
  screen off, then locked.
- **Run identifiers:** run 11 `test-t04-d491fe958982a5cc04c41453034d6fdb` (app pid
  `28316`); run 12 `test-t04-50e933835ac6b1c0cc45d7280af7a678` (app pid `28709`).
- **Preconditions:** fresh harness; exactly one authenticated client; app freshly
  launched and backgrounded; `select` ok.
- **Actions (both runs):** PRELIM → capture → `observed prelim` → FINAL, all within
  the 45 s window. Run 12 timing: PRELIM `05:56:22.427Z`, FINAL enqueued
  `05:56:26.188Z` (3.8 s later).
- **Actual results:**
  - PRELIM (both runs): `BackgroundAlertBridge` frame `via ws-bg` → gate
    `WITHIN_RADIUS` → `notification posted` → `WarningActivity: fullscreen shown` →
    `siren started`.
  - **FINAL (both runs): harness `enqueued=1` (frame reached the hub's client send
    buffer), but the app produced NO receipt log at all — no `frame … via ws`, no
    `gate`, no `notification posted`, no siren start.**
  - Run 12 notification state during the alert could not be re-snapshotted before the
    60 s test auto-end removed it; the decisive evidence is the complete absence of
    any app-side FINAL processing log while the socket on both sides remained
    `ESTAB` and the app was not frozen.
- **Root cause (source-verified):**
  1. `WarningActivity` is a **static snapshot**: `state = intent.toActiveAlert()` in
     `onCreate`; its only socket collector (`observeStandDown()`,
     `WarningActivity.kt:174-189`) handles **only** `AlertType.EVENT_RESOLVED` and
     returns for everything else.
  2. `BackgroundAlertBridge` skips every frame when `foreground == true`
     (`BackgroundAlertBridge.kt`, `attach`: `if (foreground) return@collect`) —
     and the full-screen activity makes the process foreground
     (`QuakeAlertApp` lifecycle observer).
  3. `WarningViewModel`'s collector (`WarningViewModel.kt:420-423`) belongs to
     MainActivity's navigation screen and does not exist in the D2-style setup
     (app launched to default `HISTORY`, Warning tab never opened).
  - Net effect: **nobody processes the FINAL while the full-screen alert is
    foreground.** This is precisely the documented D4 failure indicator “FINAL lost
    in the foreground transition”.
- **Status:** **`FAIL`** for the D4 FINAL slice. The same result reproduced twice
  (run 11 and clean run 12), so it is not a timing artifact.
- **Evidence:** `/tmp/opencode/t04-harness-r11.log`, `/tmp/opencode/t04-harness-r12.log`;
  logcat pid 28316 / 28709 (PRELIM only, zero FINAL lines); source references above.
- **Defects:** **D4-1 (product):** a same-event FINAL/authority update arriving while
  the full-screen `WarningActivity` is foreground is silently dropped: the card does
  not update, the existing notification is not updated, and the frame is not acked
  anywhere. Expected per T-04: the existing notification/card updates in place.
- **Limitations:** harness `enqueued=1` is enqueue-only, not receipt; the finding is
  based on the absence of every possible app-side processing log plus the source
  path. No Android source change was made (out of scope for this procedure).
- **Still valid:** Yes (both runs are settled; do not resume either).

## CKPT-T04-037

- **Scenario/objective:** **D9 locked-screen slice** — FINAL while the screen is locked
  must not produce a second notification chime, vibration burst, or second
  full-screen interruption.
- **Timestamp (UTC):** 2026-11-07T05:56:26Z (FINAL during run 12 locked full-screen).
- **Preconditions:** CKPT-T04-036 run 12; device locked; full-screen alert foreground;
  holder observing.
- **Actual results:** holder reported **“No second alert”** — no second chime, no
  vibration burst, no second full-screen launch. This is consistent with the FINAL
  frame being dropped entirely (CKPT-T04-036).
- **Status:** **`PARTIAL`.** The “no re-alert” observable held, but because the frame
  never reached the alert path, the criterion was not meaningfully exercised. The
  D9 *unlocked* sub-case was not run.
- **Evidence:** holder report; run 12 harness/logcat (no FINAL processing).
- **Defects/limitations:** D9 cannot be scored as a pass until the D4 FINAL routing
  defect is fixed; a correct no-re-alert result requires the frame to be processed
  without side effects.
- **Still valid:** Yes as a partial observation.

## CKPT-T04-038

- **Scenario/objective:** Read-only root-cause investigation of the D4-1 defect
  (CKPT-T04-036) — distinguish “FINAL received but discarded before processing”
  (ingestion failure) from “processed into state but not rendered” (propagation/UI
  failure). No code, notification, siren, gate, or configuration change.
- **Timestamp (UTC):** 2026-11-07T06:30Z (investigation; evidence from runs 11/12).
- **Trace (WebSocket → WarningActivity), with source references:**
  1. OkHttp reader thread `onMessage` → `emit(text)`
     (`data/network/QuakeWebSocketClient.kt:262-287`): the only drop points log at
     WARN (`dropping unparseable websocket frame` :272/:279, `unknown type` :285).
     **None appeared** in run 11/12 logcat, and the harness `next` for FINAL
     returned success with `h.conn.dead=false` (`server/scripts/t04_device_harness.go:185-188`)
     → frame decoded and `trySend` into the shared flow. **Wire ingest succeeded.**
  2. `alerts` hot `SharedFlow` (`QuakeWebSocketClient.kt:148-194`, `shareIn(replay=1)`):
     every subscriber receives every frame independently. Exactly three real
     collectors exist (verified by grep):
     - `BackgroundAlertBridge.attach` (`device/BackgroundAlertBridge.kt:79`, wired
       `QuakeAlertApp.kt:43`): **line 95 `if (foreground) return@collect` — the frame
       is dropped here, before gate/dedup/notify.** Its receipt log (lines 83-93) is
       also gated `if (!foreground)`, which is why logcat was silent.
     - `WarningActivity.observeStandDown` (`ui/warning/WarningActivity.kt:174-189`):
       **line 177 `if (message.type != AlertType.EVENT_RESOLVED) return@collect` —
       silently dropped.**
     - `WarningViewModel` (`ui/warning/WarningViewModel.kt:420-423`): **did not
       exist** in the D2 topology (MainActivity’s Warning tab never composed). Its
       unconditional receipt log (`:444-452`, `channel="ws"`) never fired — matching
       the observed zero `via ws` lines.
     - (plus the no-op keep-alive collector, `QuakeWebSocketClient.kt:215`).
- **Findings:**
  1. **Exact stopping point:** `BackgroundAlertBridge.kt:95`. Secondary dead end
     `WarningActivity.kt:177`.
  2. **State changes after FINAL: none.** Dedup is touched only after the gate in
     every raise path (bridge `:178`, ViewModel `:547`, `AlertRaiser.kt:115`) — none
     reached; `ActiveAlertBoard` never re-upserted; the event slot still holds
     PRELIM data.
  3. **Event ID/revision match: yes, and dedup was pre-cleared to accept FINAL.**
     Harness `frame(i)` (`t04_device_harness.go:190-198`): FINAL differs from PRELIM
     only in `TrustedLocal=true` (same id, same revision 2, same
     `UNCONFIRMED`). `AlertDedup.isNewer`/`semanticRank` (`domain/AlertDedup.kt:96-133`):
     equal revision → `stateRank*2 + trustedLocal` → FINAL rank 3 > PRELIM rank 2 →
     `markIfNewAfterGate` would return true. Dedup was not the blocker.
  4. **Notification NOT updated either.** Only callers of `WarningNotifier.notify`
     are the bridge (`BackgroundAlertBridge.kt:183`) and `AlertRaiser`
     (`service/AlertRaiser.kt:120`), both behind the dropped frame. The PRELIM
     notification (id 4301, `isLocalWarning=false` baked into its PendingIntent,
     `WarningNotifier.kt:135`) was never refreshed; it disappeared via the 60 s
     drill auto-end, not a FINAL update.
  5. **Foreground suppression is responsible for the drop, not merely for
     suppressing background handling:** `foreground` (`BackgroundAlertBridge.kt:58-68`,
     set by `QuakeAlertApp`’s `ProcessLifecycleOwner` observer, `QuakeAlertApp.kt:29-38`)
     gates the entire collector body. The comment at `:94` assumes foreground frames
     are “the existing path’s job”, but the resumed activity in this topology is
     `WarningActivity` — a static snapshot (`state = intent.toActiveAlert()`,
     `WarningActivity.kt:83`) whose only socket collector is resolve-only. No owner.
  6. **No other component owns FINAL:** `WarningViewModel` absent; `AlertRaiser` is
     the FCM-entry twin and inactive in the WS-only harness (and not subscribed to
     the WS flow at all). **Possibility A (ingestion failure) is confirmed;
     possibility B (state updated, UI not observing) is ruled out** — every
     processor’s first act is an unconditional pre-gating log
     (`WarningViewModel.kt:444-452`) and none fired; no dedup write, no board
     upsert, no notify occurred.
- **Diagnosis:** **ingestion failure.**
- **Smallest safe correction (proposal only, NOT implemented):** in
  `BackgroundAlertBridge.attach` (`:95`), fall through for `EARTHQUAKE_ALERT`
  frames of an already-active same event so gate → dedup → `WarningNotifier.notify`
  runs: same `slot.notificationId` updates the notification in place; the refreshed
  `FLAG_UPDATE_CURRENT` PendingIntent over `singleTop` reaches the existing
  `WarningActivity.onNewIntent` (`WarningActivity.kt:128-155`), which already
  handles a same-event update (no second Activity instance, mute preserved).
  Constraints to verify first: (a) `onNewIntent` may call `siren.start()` for an
  unmuted same-event update (`:153`) — check `AlertSiren.start()` idempotency
  against D9’s no-second-burst rule; (b) first-raise foreground behavior
  (ViewModel-owned) must remain untouched; (c) no effect on `EVENT_RESOLVED`,
  advisories, or a first PRELIM.
- **Status:** diagnosis recorded; fix implementation awaits explicit approval.
- **Evidence:** source references above; runs 11/12 logs
  (`/tmp/opencode/t04-harness-r11.log`, `-r12.log`); run 12 logcat (pid 28709:
  PRELIM lines only).
- **Still valid:** Yes.


## CKPT-T04-039

- **Scenario/objective:** Pre-implementation verification of the CKPT-T04-038
  minimal correction (bridge fall-through for already-active same-event updates).
  Read-only: no source, configuration, commit, push, deploy, or notification change.
- **Timestamp (UTC):** 2026-11-07T06:50Z.
- **Verdicts (source references in the verification report):**
  1. `AlertSiren.start()` idempotency — **PASS**: `if (player != null) return`
     (`device/AlertSiren.kt:78-79`); muted-paused player also blocks a restart
     (`isActive` = `player != null`, `:60-62`); the expiry callback is removed and
     re-armed only on a real start (`:103-107`), so a re-`start` cannot stack a
     second auto-stop. No audible burst within the 90 s window. Caveat: after
     `expire()` tears the player down (`:120-126`), a later same-event `start()`
     restarts the tone — post-expiry re-alert is existing semantics (ViewModel
     `raiseSound` behaves the same).
  2. `WarningActivity.onNewIntent()` — **PASS**: `launchMode="singleTop"` → same
     Activity instance, no second instance; `setIntent(intent)`
     (`ui/warning/WarningActivity.kt:130`); mute preserved monotonically
     (`isMuted = if (sameEvent) state.isMuted || board.isMuted(...)` `:143-147`);
     the siren start at `:153` is idempotent per finding 1; notification identity
     preserved because onNewIntent does not re-notify — the bridge re-notify uses
     `board.upsert` → the existing `slot.notificationId` (`domain/ActiveAlertBoard.kt:107-118`).
  3. `activeAlerts` accuracy — **PASS for the proposed path**; the board itself is a
     plain synchronized map with no expiry/resolution knowledge. The guard lives in
     the callers: the proposed fall-through runs `handleConfirmedAlert`, which
     re-checks `isActionable` (validity) → user settings → `AlertGate.decideFor` →
     dedup (`device/BackgroundAlertBridge.kt:134-181`) before any upsert; resolved
     events go through `standDown` (`ActiveAlertBoard.kt:148-163`), never an upsert;
     an unrelated event id would create a new slot, not hijack the update. Condition
     must additionally require `board.notificationIdFor(eventId) != null` (full
     entry, still live) to exclude collapsed-only and stood-down ids.
  4. Duplicate processing with `WarningViewModel` — **PASS via the dedup choke
     point**: `markIfNewAfterGate` is synchronized and returns true to exactly one
     caller (`domain/AlertDedup.kt:62-88`); the loser exits before notify/siren
     (bridge `:178-181` → “already handled”; ViewModel `:547-550` → `alreadyRaised`
     → no `raiseSound`). The ViewModel path never calls `WarningNotifier.notify`
     (verified: no call in `ui/warning/WarningViewModel.kt`), so no double
     notification. Narrowing the fall-through with a bridge-posted-events set makes
     the behavior deterministic rather than race-dependent.
  5. Notification update in place — **PASS**: `upsert` is idempotent per id — same
     notification id, `cancelNotificationIds` empty on redelivery
     (`ActiveAlertBoard.kt:102-118`); PendingIntent uses `slot.notificationId` as
     requestCode with `FLAG_UPDATE_CURRENT|FLAG_IMMUTABLE`
     (`service/WarningNotifier.kt:130-146`) → FINAL extras
     (`isLocalWarning=message.trustedLocal`, `:148`) refresh the existing intent;
     `notify(slot.notificationId, builder.build())` (`:182`) updates the same
     record. **Caveat:** the builder lacks `setOnlyAlertOnce`, and PRELIM→FINAL
     changes title/body (“Local Warning near … (Admin Node)”, `:264/274/281`) — an
     update with changed text can re-alert the shade (heads-up/sound/vibrate) on
     OEM skins including MIUI/POCO. This is a D9 exposure; setting
     `setOnlyAlertOnce(true)` would change notification behavior and needs an
     explicit decision.
  6. Same-revision escalation / older-revision rejection — **PASS**:
     `isNewer` (`AlertDedup.kt:96-107`) — higher revision news, lower rejected as
     stale, equal non-zero falls to `semanticRank` (`:113-131`): PRELIM (UNCONFIRMED,
     no authority) rank 2, harness FINAL (UNCONFIRMED, trusted-local) rank 3, network
     FINAL (CONFIRMED) rank 4, exact duplicate equal → suppressed. Covered by
     existing unit tests `domain/PrelimFinalUpdateTest.kt:57,79,89,98,109`.
  7. **Narrowest condition:** in the bridge collector, fall through only when
     `foreground == true` AND the event was previously posted by the bridge from the
     background (tracked set) AND the event still holds a full board entry
     (`notificationIdFor(eventId) != null`). Everything else — background frames,
     ViewModel-raised events, stood-down/collapsed ids — keeps the current early
     return. First-raise foreground handling is untouched because those events were
     never bridge-posted.
- **Minimal proposed change (NOT implemented):** `device/BackgroundAlertBridge.kt`
  only — add a process-lifetime `bridgePosted` event-id set recorded after a
  successful `WarningNotifier.notify` in `handleConfirmedAlert`, and replace
  `if (foreground) return@collect` (`:95`) with
  `if (foreground && !(bridgePosted.contains(message.eventId) && QuakeNetwork.from(appContext).activeAlerts.notificationIdFor(message.eventId) != null)) return@collect`.
  ~10 lines; no other file touched.
- **Required regression tests:** (a) bridge fall-through unit cases: foreground +
  bridge-posted + live → processes; foreground + not bridge-posted → early return;
  foreground + bridge-posted + stood-down → early return; background unchanged;
  (b) expired FINAL rejected before re-notify (validity gate, `:137-140`);
  (c) existing `PrelimFinalUpdateTest` / `ActiveAlertBoardTest` green;
  (d) manual device re-run of the D4 FINAL slice + D9 after implementation.
- **Additional risks:** (i) the missing `setOnlyAlertOnce` (caveat 5) — D9
  re-alert exposure independent of this fix; (ii) mixed-topology race residual — if
  the ViewModel wins dedup, the notification stays at PRELIM content (the ViewModel
  path does not update notifications); (iii) post-90 s expiry re-alert (caveat 1) —
  existing semantics, unchanged.
- **Status:** verification complete; awaiting explicit implementation approval.
- **Still valid:** Yes.


## CKPT-T04-040

- **Scenario/objective:** Implement the D4-1 minimal correction approved via
  CKPT-T04-039 — background-raised (bridge-posted) events may receive same-event
  updates while foreground. Restrictions honored: `BackgroundAlertBridge.kt` only;
  no guard weakening (`isActionable`, gate, dedup, revision ordering all
  re-executed by the fall-through path); no first-raise change; no `setOnlyAlertOnce`;
  no siren/notification/gate/trusted_local/is_test/FINAL-policy change; no
  production infrastructure change.
- **Timestamp (UTC):** 2026-11-07T07:10Z.
- **File changed (only):** `android/app/src/main/java/id/web/quakealert/device/BackgroundAlertBridge.kt`
  1. `bridgePosted`: concurrent-safe set
     (`java.util.Collections.newSetFromMap(ConcurrentHashMap)`, `:98-99`) — safe
     under the collector coroutine vs. main-thread lifecycle callbacks; only writer
     is `handleConfirmedAlert`.
  2. `isBridgePostedLive(appContext, eventId)` (`:102-104`): bridge-posted AND
     `activeAlerts.notificationIdFor(eventId) != null` (full live slot — excludes
     stood-down and collapsed-only ids).
  3. Foreground gate (`:141`): `if (foreground && !isBridgePostedLive(appContext,
     message.eventId)) return@collect` — replaces the unconditional return at the
     old line 95.
  4. `bridgePosted.add(eventId)` recorded only after a confirmed
     `WarningNotifier.notify` success (`:235-244`).
- **Source-level review of the exception:** fall-through requires foreground AND
  bridge-posted AND live slot. ViewModel-owned events are never in `bridgePosted`
  (only the bridge's own successful post writes it) → early return kept.
  Unrelated event ids fail the set membership and the board key → early return.
  Even if fallen through, the frame re-runs the full raise chain (`:183-227`):
  validity → settings → gate → dedup, so expired/gated-out/duplicate frames are
  rejected identically. Resolved/advisory branches unchanged. Side effect: an
  `EVENT_RESOLVED` for a bridge-posted event while foreground now reaches the
  bridge's stand-down branch — this *restores* the documented behavior in the
  class docstring (`:42-43`: “EVENT_RESOLVED cancels the posted notification
  regardless of foreground state”); the double `WarningNotifier.clear` with the
  Activity's own stand-down is idempotent (cancel-by-id, “harmless if none”).
- **Validation:**
  - `:app:compileDebugKotlin` — clean.
  - `BackgroundAlertBridgeTest`: 10/10 · `PrelimFinalUpdateTest`: 8/8 ·
    `ActiveAlertBoardTest`: 14/14.
  - Full `:app:testDebugUnitTest`: **388 tests, 0 failures, 0 errors, 0 skipped**.
  - `git diff --check`: clean (exit 0).
  - Only `BackgroundAlertBridge.kt` was edited this session; all other working-tree
    modifications are pre-existing and preserved. No commits/pushes.
- **Not yet done:** device re-test of the D4 FINAL slice + D9 (blocked pending
  review of this implementation); the R5 caveat (missing `setOnlyAlertOnce` — D9
  shade re-alert exposure on MIUI/POCO) remains an open decision, explicitly out of
  this patch.
- **Status:** implementation complete; awaiting review before device testing.
- **Still valid:** Yes.


## CKPT-T04-041

- **Scenario/objective:** Approved device re-test of the CKPT-T04-040 fix (D4 FINAL
  slice + D9 regression).
- **Timestamp (UTC):** 2026-11-07T09:54:21Z–09:54:57Z.
- **Run identifier:** run 14, event `test-t04-28e80cfbe3b558b0bc0ed6e07255ebc3`;
  log `/tmp/opencode/t04-harness-r14.log`; app pid `2516`.
- **Preconditions:** fresh harness, one authenticated client, app force-stopped
  before harness start, device locked (`mWakefulness=Dozing`, keyguard
  `showing=true`) at `select`; PRELIM at `09:54:22.440Z`, FINAL enqueued
  `09:54:26.072Z` (3.6 s later).
- **Actual results:**
  - PRELIM: `frame … via ws-bg` → `gate … alarm (WITHIN_RADIUS)` →
    `notification posted` → **`WarningActivity: fullscreen shown`** → `siren started`.
    Full-screen slice **`PASS`** (unchanged).
  - FINAL: harness `enqueued=1`; **zero app-side logs after `16:54:23.585`** — no
    `gate`, no `gatePassed`, no `notification posted`, no `onNewIntent` activity.
    The screenshot after FINAL (`/tmp/opencode/d4final_r14.png`) still shows the
    PRELIM variant (`Earthquake Alert`, no Admin-node wording).
  - cleanup (`EVENT_RESOLVED CANCELLED` at `09:54:53.902Z`): the screen closed
    (`WarningActivity: siren ended … cause=activity-ended played=30890ms`, activity
    count 0) via the Activity's own stand-down collector; **notification `id=4301`
    lingered** — on the pre-fix build the bridge's resolved branch is still behind
    the foreground gate, so nothing cleared it.
- **Root cause of the inconclusive result (verified):** the device is running the
  **pre-fix APK**. `dumpsys package id.web.quakealert.debug` →
  `lastUpdateTime=2026-11-07 01:02:26` (device local, UTC+7) = 2026-11-06T18:02Z;
  the fix was compiled at ~07:10Z today. The build output is also the frozen
  pre-fix artifact: `app/build/outputs/apk/debug/app-debug.apk`, mtime Nov 6 10:42,
  SHA-256 `a5785d42…2e4e862f` — identical to the known frozen APK. **The fix
  (CKPT-T04-040) is source-only and was never built or installed.**
- **Status:** run invalid for the fix verification; D4 and D9 are **not re-scored**
  (D4 still `FAIL` per CKPT-T04-036, D9 still `PARTIAL` per CKPT-T04-037). This is
  not evidence against the fix — the behavior is exactly the pre-fix signature.
- **Operational notes:** duplicate/stale steps were not reached (the 45 s window
  expired during evidence capture; `cleanup` was used as designed). Test
  notification `id=4301` is left on the shade — holder must dismiss it (no
  notification-modifying commands run). Harness stopped; port 18080 free.
- **Evidence:** `/tmp/opencode/t04-harness-r14.log`; logcat pid 2516 (PRELIM lines
  only, zero FINAL lines); `/tmp/opencode/d4final_r14.png`;
  `/tmp/opencode/d4final_r14_notif.txt`; package `lastUpdateTime`.
- **Still valid:** No — invalidated by the stale APK; a new build + fresh run is
  required.

## CKPT-T04-042

- **Scenario/objective:** Run 15 — device re-test of CKPT-T04-040 on the fixed APK
  (D4 FINAL slice + D9 regression + EVENT_RESOLVED).
- **Timestamp (UTC):** 2026-11-07T10:31:28Z–10:32:06Z.
- **Build/install identity (verified):**
  - Built twice: `assembleDebug` without the base-URL property produced an APK
    pointed at `10.0.2.2:8080` (socket timeouts, no connection) — replaced by the
    documented `-PquakeDebugBaseUrl="http://127.0.0.1:18080/"` build.
  - Final artifact SHA-256 `719f4b3a4ea78277c63eeed99b2305691ce3576e258a0b7982bf14a015eb44bf`
    (differs from the pre-fix `a5785d42…`); installed `lastUpdateTime=2026-11-07 17:31:19`
    local (10:31:19Z). Installed artifact was byte-verified on-device via
    `sha256sum` against the build output **before** the base-URL rebuild; the final
    rebuild was verified functionally (one WS connection + live frames).
  - `adb reverse tcp:18080 tcp:18080` established (had been lost with the adb
    re-authorization).
- **Run identifier:** run 15b, event `test-t04-9dae64ac1d2279e1b921a91513bdae3b`;
  log `/tmp/opencode/t04-harness-r15b.log`; app pid `5923`.
- **Preconditions:** app force-stopped before harness; exactly one authenticated
  client; device locked (`showing=true`) at `select`; PRELIM `10:31:48.920Z`, FINAL
  `10:31:52.378Z` (3.5 s), duplicate `10:32:01.345Z`, stale `10:32:03.812Z`,
  cleanup `10:32:06.100Z` — all inside the 45 s window.
- **D4 results (fixed APK):**
  1. PRELIM full-screen: `fullscreen shown` + `siren started` (`17:31:49.3/49.5`
     local) — **PASS**.
  2. FINAL received while `WarningActivity` foreground — **PASS**.
  3. FINAL entered processing: `BackgroundAlertBridge: gate … alarm
     (LOCAL_WITHIN_RADIUS)` + `WarningNotifier: notification posted`
     (`17:31:52.363/52.378`) — **PASS** (the fix works; pre-fix had zero lines).
  4. Same event ID retained (`test-t04-9dae…`) — **PASS**.
  5. FINAL accepted by dedup despite equal revision 2: trusted-local rank
     escalation (gate verdict `LOCAL_WITHIN_RADIUS` proves the trusted path ran) —
     **PASS**.
  6. `WarningActivity` reflects updated state — **FAIL**. No `onNewIntent`: no
     second `siren started` stamp (it logs whenever `siren.isActive`), no second
     `START`, and the screenshot taken ~3 s after FINAL
     (`/tmp/opencode/d4final_r15b.png`) still shows the PRELIM card
     (“Earthquake Alert”, no Admin-node wording). The platform does not deliver a
     full-screen intent while the app is already foreground, so re-posting the
     notification cannot refresh an already-visible Activity.
  7. Existing notification id updated, no second record — **PASS**: one record
     `id=4301`, importance 4, title `TEST - earthquake drill`, text
     `Local Warning near T-04 DEVICE TEST — NOT AN EARTHQUAKE (9 km away). Source:
     Admin Node…` (`/tmp/opencode/d4final_r15b_notif.txt`). Counts over the run:
     `fullscreen shown`=1, `START …WarningActivity`=1, `notification posted`=2
     (PRELIM + in-place update).
- **D9 results:**
  1. No second full-screen activity — **PASS** (one START, one `fullscreen shown`,
     single ActivityRecord for the run).
  2. No second audible burst — **PASS on log evidence** (one `siren started`, one
     `siren ended` with `cause=activity-ended played=16812ms`); holder was not
     observing, so the audible claim rests on logs.
  3. Duplicate/notification — **PARTIAL**: no duplicate notification record
     (same `id=4301`), but the in-place update **re-surfaced as a heads-up banner**
     (`NotificationListener: received notification posted event` at `17:31:52.604`;
     visible in the screenshot). This is the previously flagged R5 caveat
     (`setOnlyAlertOnce` absent) — an unintended visible re-alert, not a duplicate
     record.
  4. Mute behavior — **NOT EXERCISED** (no mute interaction this run; the stale
     UI means the onNewIntent mute-preservation path was not reached).
- **Duplicate/stale suppression:** both frames ran the gate then logged
  `background ws alert … already handled` — no re-notify — **PASS**.
- **EVENT_RESOLVED (cleanup, `CANCELLED`):** `background stand-down …: Report
  Withdrawn`; notification cleared (only status `id=4401` left); activity closed
  (`siren ended cause=activity-ended`) — **PASS** (the bridge's resolved branch now
  works while foreground too).
- **Status:** **D4 `PARTIAL`** (FINAL processing/notification PASS, visible card
  update FAIL) and **D9 `PARTIAL`** (no second activity/siren; heads-up re-alert
  observed; mute not exercised).
- **Diagnosis of the remaining D4 gap:** the bridge fix routes FINAL correctly, but
  the visible Activity is a static snapshot whose only collector ignores
  `EARTHQUAKE_ALERT` (`WarningActivity.kt:177`), and an already-foreground app
  receives no FSI re-delivery. The remaining fix is UI-observation-side
  (WarningActivity must observe same-event `EARTHQUAKE_ALERT` updates and apply them
  with the same mute/siren rules), not bridge-side. Not implemented.
- **Evidence:** `/tmp/opencode/t04-harness-r15b.log`; logcat pid 5923;
  `/tmp/opencode/d4final_r15b.png`; `/tmp/opencode/d4final_r15b_notif.txt`;
  `/tmp/opencode/installed-r15.apk` (partial pull only).
- **Still valid:** Yes; run closed (`quit`), harness stopped, port free.

## CKPT-T04-043

- **Scenario/objective:** Run 16 — user-observation repeat of the D4 PRELIM→FINAL
  test (fixed APK `719f4b3a…`, verified on-device).
- **Timestamp (UTC):** 2026-11-07T10:37:57Z (WS admitted) – 10:38:44Z (FINAL sent).
- **Preconditions verified:** installed `sha256sum` = `719f4b3a4ea78277c63eeed99b2305691ce3576e258a0b7982bf14a015eb44bf`;
  `adb reverse` → `tcp:18080`; app force-stopped before harness; one authenticated
  client; device locked.
- **Actual results:** harness `enqueued=1` for PRELIM (`10:38:39.151Z`) and FINAL
  (`10:38:43.947Z`), but **the app logged nothing** — no `BackgroundAlertBridge`,
  `WarningNotifier`, or `WarningActivity` line; no notification `4301`; screenshot
  `/tmp/opencode/d4_r16_after_final.png` is a black screen (screen off).
- **Root cause:** the WS connection was admitted at `10:37:57.6Z` but `select` ran
  at `10:38:38.1Z` — a **~40 s** gap while waiting for the holder's “watching”
  reply. The device was locked/dozing, so the hub's 30 s pong deadline reaped the
  socket before any frame. `enqueued=1` is enqueue-only, not delivery (documented
  harness semantics), and the dead registration still counted as one client.
- **Status:** invalid; no frame was processed, D4/D9 not re-scored. Operational fix:
  the whole flow (force-stop → harness → launch → WS admit → lock → select →
  PRELIM → FINAL) must run in **one** command immediately after the holder's
  confirmation.
- **Evidence:** `/tmp/opencode/t04-harness-r16.log`; empty logcat for the frame
  window; `/tmp/opencode/d4_r16_after_final.png`.
- **Still valid:** No — do not reuse run 16.

## CKPT-T04-044

- **Scenario/objective:** Run 17 — direct user-observation repeat of the D4
  PRELIM→FINAL test on the verified fixed APK (`719f4b3a…`), per the CKPT-T04-042
  follow-up.
- **Timestamp (UTC):** 2026-11-07T10:40:43Z–10:45:12Z.
- **Run identifier:** run 17, event `test-t04-e88c6bb659b5bc0bdf1be61ffd5f19ec`;
  log `/tmp/opencode/t04-harness-r17.log`; app pid `6699`.
- **Preconditions:** installed hash `719f4b3a4ea78277c63eeed99b2305691ce3576e258a0b7982bf14a015eb44bf`
  (on-device sha256); `adb reverse tcp:18080`; app force-stopped before harness; one
  authenticated client; device locked.
- **Timing:** PRELIM `10:40:44.375Z` → FINAL `10:40:48.926Z` (4.6 s); all inside the
  window.
- **Actual results:**
  - PRELIM: `gate … WITHIN_RADIUS` → `notification posted` → `fullscreen shown` →
    `siren started` (17:40:44.6–45.1 local). Holder visually confirmed the red
    TEST DRILL screen and the siren (observed live).
  - FINAL: `gate … LOCAL_WITHIN_RADIUS` (`17:40:48.951`) → `notification posted`
    (`17:40:48.969`), same event; `mCurrentFocus` remained `WarningActivity`; the
    notification **re-surfaced as a heads-up** reading “Local Warning near
    T-04 DEVIC…”.
  - The visible card did **not** change (screenshot
    `/tmp/opencode/d4_r17_after_final.png`: banner “Local Warning…”, card still
    “Earthquake Alert”).
  - Counts: `fullscreen shown`=1, `siren started`=1, `START …WarningActivity`=1.
  - Cleanup (`CANCELLED`) at `10:42:54Z`: `background stand-down …: Report
    Withdrawn`; `id=4301` gone; activity count 0.
- **Holder observation:** after the FINAL, “I don't know which part should be
  changed” — the card was unchanged, which matches the log evidence.
- **Status:** **D4 `PARTIAL`** — FINAL processing and notification update verified;
  **visible screen transition NOT verified → D4 remains not-PASS** per instruction.
- **Notes:** the 60 s drill auto-end fired at `17:41:45` before the operator
  cleanup, so this run's EVENT_RESOLVED evidence is weaker than run 15b's clean
  resolve (CKPT-T04-042).
- **Still valid:** Yes.


## CKPT-T04-045

- **Scenario/objective:** Run 18 — immediate repeat for the holder to watch the
  FINAL update live (requested after run 17's inconclusive observation).
- **Timestamp (UTC):** 2026-11-07T10:43:44Z–10:45:12Z.
- **Run identifier:** run 18, event `test-t04-2c19c24d86aae7591e54ad1482e4a33d`;
  log `/tmp/opencode/t04-harness-r18.log`; app pid `7036`.
- **Timing:** PRELIM `10:43:45.095Z` → FINAL `10:43:51.701Z` (6.6 s).
- **Actual results:** PRELIM full-screen + siren (17:43:45.6/.7); FINAL
  `gate … LOCAL_WITHIN_RADIUS` (17:43:51.674) → `notification posted`
  (17:43:51.688), same event; focus stayed `WarningActivity`; one notification id
  `4301`. Counts: `fullscreen shown`=1, `siren started`=1, `START …WarningActivity`=1.
  Screenshot `/tmp/opencode/d4_r18_after_final.png` — banner “Local Warning near
  T-04 DEVIC…”, card “Earthquake Alert”.
- **Holder observation (direct):** “the banner not changed but just start to show
  approximately a few seconds maybe 5 seconds after alert card show.” → the
  notification banner appeared ~5 s after the card (the FINAL), and the red card
  itself did not change.
- **Cleanup:** the 60 s drill auto-end fired at 17:44:45 (before the operator
  cleanup at 10:45:12Z); the stand-down branch still logged
  `background stand-down …: Report Withdrawn`, notification absent, activity 0.
- **Status:** **D4 `PARTIAL`** — direct user observation confirms: FINAL is
  processed and the notification updates, but **the full-screen card does not
  change**; D4 is therefore not PASS. **D9** unchanged (`PARTIAL`: no second
  activity/siren; heads-up re-alert on update; mute not exercised).
- **Still valid:** Yes.


## CKPT-T04-046

- **Scenario/objective:** WarningActivity state synchronization read-only audit and verification.
- **Timestamp (UTC):** 2026-11-07T11:02Z–11:26Z.
- **Scope:** Source inspection of ActiveAlertBoard, BackgroundAlertBridge, WarningNotifier, WarningActivity, AlertDedup, AlertSiren, QuakeNetwork, and QuakeWebSocketClient.
- **Findings:** ActiveAlertBoard is a notification-slot/mute manager and lacks alert presentation fields and reactivity. Full-screen intent re-delivery is suppressed by Android OS when WarningActivity is already foreground. Selected direction: dedicated pure-Kotlin `ActiveAlertStore` hosted on `QuakeNetwork`, populated on `WarningNotifier.notify`, observed via `repeatOnLifecycle` by `WarningActivity`.
- **Status:** Complete (read-only audit).
- **Still valid:** Yes.


## CKPT-T04-047

- **Scenario/objective:** Implement `ActiveAlertStore` and wire it to `QuakeNetwork`, `WarningNotifier`, and `WarningActivity` to resolve the stale WarningActivity UI under same-event PRELIM→FINAL escalation.
- **Timestamp (UTC):** 2026-11-07T11:42Z.
- **Files created:**
  - `android/app/src/main/java/id/web/quakealert/domain/ActiveAlertStore.kt`
  - `android/app/src/test/java/id/web/quakealert/domain/ActiveAlertStoreTest.kt`
  - `android/app/src/test/java/id/web/quakealert/ui/warning/WarningActivityStateSyncTest.kt`
- **Files modified:**
  - `android/app/src/main/java/id/web/quakealert/domain/AlertDedup.kt` (exposed `semanticRank` and `isNewer` on companion for shared monotonic comparison)
  - `android/app/src/main/java/id/web/quakealert/data/network/QuakeNetwork.kt` (added singleton `activeAlertStore`)
  - `android/app/src/main/java/id/web/quakealert/service/WarningNotifier.kt` (synchronized store on `notify()` and `clear()`)
  - `android/app/src/main/java/id/web/quakealert/ui/warning/WarningActivity.kt` (lifecycle-aware `repeatOnLifecycle` observation of `activeAlertStore.alerts`, guarded `onNewIntent`, mute & siren preservation)
  - `android/app/src/test/java/id/web/quakealert/domain/PrelimFinalUpdateTest.kt` (added store escalation test)
- **Validation:**
  - `:app:compileDebugKotlin` — clean.
  - Full `:app:testDebugUnitTest`: **403 tests, 0 failures, 0 errors, 0 skipped** (up from 388).
  - `git diff --check`: clean (exit 0).
- **Status:** Implementation complete. D4 remains `PARTIAL` pending physical device verification on a freshly built APK.
- **Still valid:** Yes.


## CKPT-T04-048

- **Scenario/objective:** Post-implementation diff review for CKPT-T04-047 (`ActiveAlertStore` implementation).
- **Timestamp (UTC):** 2026-11-07T11:49Z.
- **Diff & architectural review:**
  - `ActiveAlertStore`: Verified atomic update via `MutableStateFlow.update`, per-event revision ordering matching `AlertDedup.isNewer`, duplicate/stale rejection, legacy revision-0 preservation, and bounded 3-slot board consistency.
  - `AlertDedup`: Verified `semanticRank` and `isNewer` companion methods provide a single shared comparator without logic divergence.
  - `WarningNotifier`: Verified `canPost()` gate safety, slot collapse eviction synchronization, stand-down clearance, and notification channel/heads-up preservation.
  - `WarningActivity`: Verified lifecycle-aware `repeatOnLifecycle(Lifecycle.State.STARTED)` state collection, event isolation (different event cannot overwrite on-screen alert), mute preservation across updates, siren idempotency (no duplicate audio or restart), and process recreation state restoration.
  - Scope compliance: Strictly compliant with authorized file boundaries; no unrelated changes introduced.
- **Test execution evidence:**
  - Ran `./gradlew :app:testDebugUnitTest --rerun-tasks` (forcing full execution, no cache/up-to-date reuse).
  - Duration: 2m 5s (`26 actionable tasks: 26 executed`).
  - Total tests executed: **403 tests, 0 failures, 0 errors, 0 skipped**.
- **Recommendation:** **APPROVE FOR APK BUILD**.
- **Still valid:** Yes.


## CKPT-T04-049

- **Scenario/objective:** Build debug APK containing the approved CKPT-T04-047 ActiveAlertStore implementation for Run 19 physical device verification.
- **Timestamp (UTC):** 2026-11-07T11:51Z.
- **Build command:** `./gradlew :app:assembleDebug -PquakeDebugBaseUrl="http://127.0.0.1:18080/"`
- **Build outcome:** `BUILD SUCCESSFUL in 44s` (37 actionable tasks: 6 executed, 31 up-to-date).
- **APK path:** `android/app/build/outputs/apk/debug/app-debug.apk`
- **Application ID:** `id.web.quakealert.debug`
- **Version:** `versionName="1.0-debug"`, `versionCode=1`
- **File size:** 86,693,511 bytes (~82.68 MB)
- **APK SHA-256:** `3182cb6e91dec7e2b56b6822e40b38ac20ca0dbe4ac739d1021cfca2c1c98239`
- **Configured base URL:** `http://127.0.0.1:18080/` (verified via `BuildConfig.QUAKE_BASE_URL`).
- **Status:** Built and verified. Ready for Run 19 installation and physical device verification.
- **Still valid:** Yes.


## CKPT-T04-050

- **Scenario/objective:** Run 19 (Run 19b execution) — Physical device verification of `ActiveAlertStore` PRELIM → FINAL UI synchronization on installed debug APK (`3182cb6...`).
- **Timestamp (UTC):** 2026-11-07T12:13:17Z–12:13:34Z.
- **Build/install identity (verified):**
  - APK SHA-256: `3182cb6e91dec7e2b56b6822e40b38ac20ca0dbe4ac739d1021cfca2c1c98239`.
  - Installed on physical device `custom_beryllium` (POCO F1, Android 16 / sdk 36, `100.81.208.72:5555`).
  - On-device package: `id.web.quakealert.debug`, `lastUpdateTime=2026-11-07 19:02:59` (12:02:59Z).
  - Byte-verified on device via `adb shell sha256sum /data/app/.../base.apk`: exact match.
  - Reverse port forwarding: `tcp:18080 tcp:18080` active and tested (`curl http://127.0.0.1:18080/healthz` returned 200 OK).
- **Run identifier:** Run 19b, event `test-t04-a178caba15881c90fd9a4ccd6889a748`; harness log `/tmp/opencode/t04-harness-r19b.log`; logcat `/tmp/opencode/t04-logcat-r19b.log`; app pid `8789`.
- **Preconditions:** App force-stopped before startup; exactly one authenticated WS client admitted (`total=1`); device locked (`showing=true`) at `select`; full sequence completed in 14.3 s (well inside 45 s window).
- **Observed results:**
  1. **PRELIM arrival & presentation:** `BackgroundAlertBridge` gate passed (`WITHIN_RADIUS`) at 19:13:19.347; `WarningNotifier` posted at 19:13:19.379; `WarningActivity` displayed over lockscreen (`fullscreen shown` at 19:13:19.773); `AlertSiren` started at 19:13:19.853. Screenshot `/tmp/opencode/d4_r19b_prelim.png` confirms initial card: "Earthquake Alert", intensity "VI (strong)", "9 km away".
  2. **FINAL arrival & live UI synchronization:** Arrived at 19:13:23.927; `BackgroundAlertBridge` gate passed (`LOCAL_WITHIN_RADIUS`); `WarningNotifier` updated notification in place at 19:13:23.946 using identical notification slot ID `4301`.
  3. **WarningActivity live update:** Observed directly via screenshot `/tmp/opencode/d4_r19b_after_final.png`: **the full-screen red warning card live-updated from "Earthquake Alert" to "Local Warning"**, added badge "LOCAL WARNING - SINGLE STATION REPORT", and added "Admin Node" attribution. The Activity was **not** reopened (single Activity task, exactly one `START`, exactly one `fullscreen shown`).
  4. **Audio continuity & idempotency:** Siren played continuously (`played=12629ms`); zero second siren starts.
  5. **Deduplication:** Duplicate FINAL at 19:13:28.534 was logged as `already handled`. Stale revision at 19:13:30.071 was logged as `already handled`.
  6. **Stand-down / Cleanup:** `EVENT_RESOLVED` arrived at 19:13:31.537 (`background stand-down ... Report Withdrawn`); siren stopped immediately at 19:13:32.483 (`cause=activity-ended played=12629ms`); notification removed at 19:13:31.588; `WarningActivity` closed cleanly.
- **Verdicts:**
  - **D4:** **`PASS`** — Direct photographic and log evidence proves `WarningActivity` live synchronization from PRELIM to FINAL without activity recreation, duplicate siren, or foreign event leakage.
  - **D9:** **`PARTIAL`** — No duplicate activity, single siren start, single notification ID; but notification in-place update resurfaces as heads-up (deferred per D9 policy), and mute was not exercised.
- **Still valid:** Yes.


## CKPT-T04-051

- **Scenario/objective:** Read-only audit of Android notification heads-up resurfacing behavior on same-event PRELIM → FINAL updates, investigating why D9 scored `PARTIAL` during Run 19b.
- **Timestamp (UTC):** 2026-11-07T12:28Z.
- **Root cause identified:**
  - `WarningNotifier.kt` posted notification updates using `NotificationCompat.Builder` without calling `.setOnlyAlertOnce(true)`. By default, `Notification.FLAG_ONLY_ALERT_ONCE = 0`.
  - Android SystemUI evaluates `shouldHeadsUp()` on `notify()` calls on `IMPORTANCE_HIGH` channels. Without `FLAG_ONLY_ALERT_ONCE`, the system considers any content update to be a new alerting event.
  - Furthermore, `WarningNotifier.kt` re-attached `fullScreenIntent` on updates. When `WarningActivity` is already in foreground/resumed, Android's window manager demotes the unhonored full-screen intent window to a high-priority heads-up notification banner.
- **Proposed fix:**
  - Check whether `message.eventId` already holds an allocated slot on `ActiveAlertBoard` via `board.notificationIdFor(message.eventId) != null` before calling `board.upsert()`.
  - For updates (`isUpdate == true`): configure `.setOnlyAlertOnce(true)` and do NOT attach `fullScreenIntent` (`builder.setFullScreenIntent(null, false)`), while preserving `.setContentIntent(fullScreen)` for notification drawer navigation.
  - For new events (`isUpdate == false`): preserve existing initial alerting (`onlyAlertOnce(false)` and `attachFullScreen = canUseFullScreen`).
- **Status:** Read-only audit complete. Recommendations approved for CKPT-T04-052 implementation.
- **Still valid:** Yes.


## CKPT-T04-052

- **Scenario/objective:** Implementation of D9 notification update behavior in `WarningNotifier.kt` to suppress heads-up banner resurfacing on same-event PRELIM → FINAL updates while preserving initial alerting for new earthquake events.
- **Timestamp (UTC):** 2026-11-07T12:41Z.
- **Implementation scope:**
  - Modified: `android/app/src/main/java/id/web/quakealert/service/WarningNotifier.kt`
    - Added helper `computeAlertParams(board, eventId, canUseFullScreen)`.
    - Evaluated `isUpdate = eventId.isNotBlank() && board.notificationIdFor(eventId) != null` before `board.upsert()`.
    - Configured `.setOnlyAlertOnce(params.onlyAlertOnce)`.
    - Attached `fullScreenIntent` only when `params.attachFullScreen` (`!isUpdate && canUseFullScreen`).
    - Preserved `.setContentIntent(fullScreen)` across both initial and update notifications.
    - Zero modifications to `ActiveAlertStore`, `WarningActivity`, `BackgroundAlertBridge`, `AlertDedup`, or `ActiveAlertBoard`.
  - Created unit tests: `android/app/src/test/java/id/web/quakealert/service/WarningNotifierUpdateTest.kt` (6 unit tests).
- **Test execution evidence:**
  - Kotlin compilation: `:app:compileDebugKotlin` clean (0 errors, 0 warnings).
  - Full unit test suite rerun (`./gradlew :app:testDebugUnitTest --rerun-tasks`): **409 tests, 0 failures, 0 errors, 0 skipped** (up from 403, +6 new tests).
  - `git diff --check`: clean (exit 0).
- **D4 regression check:** D4 live activity synchronization, siren continuity, and event deduplication paths are completely unaffected.
- **Status:** Implementation complete. D9 remains `PARTIAL` pending physical device verification (Run 20) on a freshly built APK.
- **Recommendation:** **APPROVE FOR APK BUILD**.
- **Still valid:** Yes.


## CKPT-T04-053

- **Scenario/objective:** Build debug APK containing the approved CKPT-T04-052 D9 notification update implementation for Run 20 physical device verification.
- **Timestamp (UTC):** 2026-11-07T12:47Z.
- **Build command:** `./gradlew :app:assembleDebug -PquakeDebugBaseUrl="http://127.0.0.1:18080/"`
- **Build outcome:** `BUILD SUCCESSFUL in 30s` (37 actionable tasks: 6 executed, 31 up-to-date).
- **APK path:** `android/app/build/outputs/apk/debug/app-debug.apk`
- **Application ID:** `id.web.quakealert.debug`
- **Version:** `versionName="1.0-debug"`, `versionCode=1`
- **File size:** 86,695,643 bytes (~82.68 MB)
- **APK SHA-256:** `d9d0c0f0d1cdf9f3aacdc11a0bb96e9782399fe35d99a9057e817d1f446df249`
- **Configured base URL:** `http://127.0.0.1:18080/` (verified via `BuildConfig.QUAKE_BASE_URL`).
- **Status:** Built and verified. Ready for Run 20 installation and physical device verification.
- **Still valid:** Yes.


## CKPT-T04-054

- **Scenario/objective:** Run 20 — Physical device verification of D9 notification update behavior and D4 regression check on physical POCO F1 device running freshly built debug APK (`d9d0c0f...`).
- **Timestamp (UTC):** 2026-11-07T13:19:54Z–13:20:18Z (Run 20A).
- **Build/install identity (verified):**
  - APK SHA-256: `d9d0c0f0d1cdf9f3aacdc11a0bb96e9782399fe35d99a9057e817d1f446df249`.
  - Installed on physical device `custom_beryllium` (POCO F1, Android 16 / sdk 36, `100.81.208.72:5555`).
  - On-device package: `id.web.quakealert.debug`, `versionName="1.0-debug"`, `versionCode=1`, `lastUpdateTime=2026-11-07 20:03:56` (13:03:56Z).
  - Byte-verified on device via `adb shell sha256sum /data/app/~~FAwPcHSMDtb9jlhL6zxUZA==/id.web.quakealert.debug-Ay-OGGyZc3E3SLKNRcwbEQ==/base.apk`: exact match.
  - Reverse port forwarding: `host-26 tcp:18080 tcp:18080` active.
- **Run identifier:** Run 20A, event `test-t04-b8a85824f455ee62e7f59490d76aa407`; harness log `/tmp/opencode/t04-harness-r20a3.log`; logcat `/tmp/opencode/t04-logcat-r20a3.log`; app pid `11125`.
- **Preconditions:** App force-stopped before startup; exactly one authenticated WS client admitted (`total=1`); device locked (`showing=true`) at `select`; full sequence completed in 15.6 s (well inside 45 s window).
- **Observed results (Run 20A: Locked-Screen):**
  1. **PRELIM arrival & presentation:** `BackgroundAlertBridge` gate passed (`WITHIN_RADIUS`) at 20:20:01.617; `WarningNotifier` posted to slot `4301` at 20:20:01.645; `WarningActivity` displayed over lockscreen (`fullscreen shown` at 20:20:01.919); `AlertSiren` started at 20:20:01.961. Screenshot `d9_r20a3_prelim.png` confirms initial card: "Earthquake Alert", intensity "VI (strong)", "9 km away".
  2. **FINAL arrival & silent in-place update:** Arrived at 20:20:06.749; `BackgroundAlertBridge` gate passed (`LOCAL_WITHIN_RADIUS`); `WarningNotifier` updated notification in place at 20:20:06.766 using identical slot ID `4301`.
  3. **WarningActivity live synchronization:** Observed directly via screenshot `d9_r20a3_after_final.png`: red warning card live-updated from "Earthquake Alert" to "Local Warning", added badge "LOCAL WARNING - SINGLE STATION REPORT", and added "Admin Node" attribution. Exactly one Activity task (`START`, `fullscreen shown`).
  4. **Heads-up notification banner suppression (D9):** Direct photographic proof (`d9_r20a3_after_final.png`) confirms **no heads-up banner appeared over WarningActivity**. In contrast to Run 19b where an unwanted white heads-up banner dropped down over the status bar, the status bar in Run 20A remained completely clean and unobstructed.
  5. **Audio continuity & idempotency:** Siren played continuously for 12,512 ms (`played=12512ms`); zero duplicate or second siren starts.
  6. **Deduplication:** Duplicate FINAL at 20:20:11.460 logged as `already handled`. Stale revision at 20:20:12.842 logged as `already handled`.
  7. **Stand-down / Cleanup:** `EVENT_RESOLVED` arrived at 20:20:14.340 (`background stand-down ... Report Withdrawn`); siren ended immediately at 20:20:14.474 (`cause=activity-ended played=12512ms`); notification slot `4301` cancelled; `WarningActivity` dismissed cleanly (verified by `d9_r20a3_cleanup.png`).
- **Run 20B (Unlocked-Screen):**
  - Blocked / Not Run: The physical device has active lockscreen security credentials (`deviceLocked=1`, `trustState=UNTRUSTED`, requiring owner PIN/Face unlock). Keyguard dismissal via ADB is prevented by Android security policy (`isKeyguardShowing=true`), and lockscreen credentials cannot be bypassed or modified without user presence.
- **Verdicts:**
  - **D4:** **`PASS`** — Direct photographic and log evidence proves live activity synchronization, audio continuity, and cleanup.
  - **D9 locked-screen:** **`PASS`** — Heads-up notification resurfacing over WarningActivity is completely eliminated; in-place update is silent.
  - **D9 unlocked-screen:** **`BLOCKED / NOT RUN`** — Requires physical holder to unlock device.
  - **Overall D9:** **`PARTIAL`** — Locked-screen scenario passed; unlocked-screen scenario pending holder unlock.
- **Still valid:** Yes.

## CKPT-T04-055

- **Scenario/objective:** Run 20B — Physical device verification of D9 notification update behavior on an unlocked screen on physical POCO F1 device running freshly built debug APK (`d9d0c0f...`).
- **Timestamp (UTC):** 2026-11-07T13:39:50Z–13:40:13Z.
- **Build/install identity (verified):**
  - APK SHA-256: `d9d0c0f0d1cdf9f3aacdc11a0bb96e9782399fe35d99a9057e817d1f446df249`.
  - Installed on physical device `custom_beryllium` (POCO F1, Android 16 / sdk 36, `100.81.208.72:5555`).
  - Byte-verified on device via `adb shell sha256sum .../base.apk`: exact match.
  - Reverse port forwarding: `tcp:18080 tcp:18080` active.
- **Run identifier:** Run 20B, event `test-t04-028333688a6472ddd0b669afea742f3c`; harness log `/tmp/opencode/t04-harness-r20b.log`; logcat `/tmp/opencode/t04-logcat-r20b.log`; app pid `12449`.
- **Preconditions:**
  - Device holder physically unlocked the phone; verified `isKeyguardShowing=false`, `mCurrentFocus=Window{... NexusLauncherActivity}`.
  - Device idle on launcher home screen.
  - App force-stopped before startup; launched via monkey to establish single authenticated WS connection (`total=1`); navigated to Launcher via `KEYCODE_HOME`; waited 4.0s for `ProcessLifecycleOwner` to settle into background (`foreground = false`).
  - Sequence completed inside 45 s window (~16 s total).
- **Observed results (Run 20B: Unlocked-Screen):**
  1. **PRELIM arrival & presentation:**
     - `BackgroundAlertBridge` gate passed (`WITHIN_RADIUS`) at 20:39:56.506.
     - `WarningNotifier` posted to slot `4301` at 20:39:56.535.
     - Because screen was unlocked on launcher, Android demoted full-screen activity to Heads-Up Notification (HUN) banner (`TouchableRegionManager: onHeadsUpPinnedModeChanged` at 20:39:56.840; `airtimeCount=1`).
     - Screenshot `d9_r20b_prelim_hun.png` confirms the heads-up notification card appeared over the launcher with title "TEST - earthquake drill • now" and text "Intensity VI near T-04 DEVICE TEST — NOT AN EARTHQUAKE".
     - Alerting behavior preserved (importance 4 channel, audible/vibrating alert).
     - No full-screen Activity was launched over the unlocked launcher.
  2. **FINAL arrival & silent in-place update:**
     - Arrived at 20:40:01.121; gate passed (`LOCAL_WITHIN_RADIUS`).
     - `WarningNotifier` checked `board.notificationIdFor(message.eventId) != null` (returned 4301, `isUpdate == true`).
     - `computeAlertParams` configured `onlyAlertOnce = true` and `attachFullScreen = false`.
     - `WarningNotifier` posted notification update to slot `4301` at 20:40:01.143.
     - Notification slot ID remained `4301`.
     - Screenshot `d9_r20b_after_final.png` confirms notification card text updated in place to "Local Warning near T-04 DEVICE TEST — NOT AN EARTHQUAKE".
     - **No second heads-up banner entry animation**: `TouchableRegionManager: onHeadsUpPinnedModeChanged` did NOT fire on FINAL.
     - **No duplicate notification sound or vibration**: `ONLY_ALERT_ONCE` flag honored by OS.
     - **No full-screen Activity**: launcher remained focused throughout.
  3. **Android 16 Cached App Optimizer (Freezer) Observation:**
     - At 20:40:01.788 (645 ms after FINAL was posted), Android's `ActivityManager` placed cached background process 12449 into frozen cgroup state (`ActivityManager: freezing 12449 id.web.quakealert.debug`).
     - Because `WarningActivity` was not shown (by design on unlocked screen) and the app does not run an active Foreground Service or active audio track, the background process was frozen per Android 16 battery/process optimization rules.
     - Consequently, incoming WebSocket frames for `duplicate`, `stale`, and `cleanup` (`EVENT_RESOLVED` / `CANCELLED` at 20:40:09) were buffered in the OS kernel and could not be processed by pid 12449 while frozen.
     - Slot 4301 notification (which has `ONGOING_EVENT` set) remained in the notification shade/heads-up until the process was unfrozen.
     - (Note: In production environments, EEW notifications arrive via FCM high-priority push messages or a Foreground Service, which grant high-priority execution quota and prevent background freezing. Under the local WS-only debug test harness, cached background freezing is expected OS behavior on modern Android).
- **Verdicts:**
  - **D4:** **`PASS`** — Activity live synchronization and idempotency preserved.
  - **D9 locked-screen:** **`PASS`** — Heads-up notification resurfacing over WarningActivity eliminated (Run 20A / CKPT-T04-054).
  - **D9 unlocked-screen:** **`PASS`** — Initial heads-up alert appeared; in-place update remained silent without second HUN re-trigger, preserving slot 4301 and launcher focus.
  - **Overall D9:** **`PASS`** — Full verification achieved across both locked-screen and unlocked-screen operational states.
- **Still valid:** Yes.





## CKPT-T04-056

- **Scenario/objective:** Resume the outstanding T-04 device checkpoints on committed Android baseline `ed23af6` (D4 revalidation, D8, D9 revalidation, D11, D7-bg, D10, D12) and complete the outstanding T-09 harness teardown.
- **Timestamp (UTC):** 2026-11-10T01:44:12Z.
- **Git state:** branch `main`, HEAD `ed23af6b5bc9af5b74a3034c5f51977417d1d5d8`; no source/test changes made for this attempt. The unrelated 22 modified tracked files and 54 untracked files were preserved.
- **Build identity (prepared, not installed):** debug APK built from `ed23af6` with `-PquakeDebugBaseUrl="http://127.0.0.1:18080"`; path `android/app/build/outputs/apk/debug/app-debug.apk`; SHA-256 `e0335e688f42ff9ca9fc3f4aa43943d47ad4af73d76e40f8a1266fb946d3fd9d`; size 86,850,451 bytes. Not installed because no device was reachable.
- **Device identity:** documented dedicated device POCO F1 (`custom_beryllium`, Android 16 / sdk 36, `100.81.208.72:5555`) is **offline** (`tailscale status`: last seen 2d ago; `adb connect 100.81.208.72:5555` produced no device; `adb devices -l` empty). No substitute device was used; the other online Android node is not the documented T-04 device and no owner authorization was given to switch.
- **Backend/harness/run identifiers:** none. No T-09 harness, local backend, or Mosquitto process is running; `127.0.0.1:18080`, `18081`, and `1883` are not listening (only PostgreSQL `5432`). The documented local JWT secret, master key, Mosquitto config, and R20 harness/logcat files are absent from `/tmp/opencode`.
- **Preconditions:** FAILED / BLOCKED. The procedure requires the dedicated physical device, an isolated harness session, and a validated debug install. With the device offline and the harness/backend absent, no frame sequence (PRELIM/FINAL/duplicate/stale/cleanup) could be executed.
- **Observed results:** No new device observations. On the committed baseline `ed23af6`, D4, D8, D9, D11, D7-bg, D10, and D12 are **NOT RUN**. Prior evidence remains valid only for its recorded APK: D4 `PASS` on `d9d0c0f` (CKPT-T04-050/054/055) and D9 `PASS` on `d9d0c0f` (CKPT-T04-054/055) do not transfer to the newly built APK `e0335e68...`; D8 and D11 remain `PARTIAL` per EEW-V-04; D7-bg, D10, and D12 remain `NOT RUN`.
- **Teardown:** Workstation side complete — no harness/backend/Mosquitto process, no listeners on the T-04 ports, and no local test secret/config files. On-device teardown is **BLOCKED**: `adb reverse --remove tcp:18080` and debug-app clear/uninstall could not be performed because the device is unreachable. The preserved `mosq-root/` tree and `.deb` files are offline artifacts, not running services.
- **Verdicts:** No checkpoint re-scored. Remaining closure work is `BLOCKED` on device availability; no PASS is claimed for the committed baseline.
- **Status:** `BLOCKED` / `NOT RUN`.
- **Still valid:** N/A (no new run).
- **Reason to repeat:** Bring `100.81.208.72:5555` online (or obtain explicit owner approval for another dedicated device), re-provision the isolated backend/harness/secret, install APK `e0335e68...` (or rebuild from `ed23af6`), then execute the fixed five-frame sequence and record fresh screenshots/logs.

## CKPT-T04-057

- **Scenario/objective:** Record the decision to defer T-04 device validation after the Android lifecycle implementation was committed and the CKPT-T04-056 resumption attempt was blocked by device availability.
- **Timestamp (UTC):** 2026-11-10T21:34:04Z.
- **Git state:** branch `main`, HEAD `ed23af6b5bc9af5b74a3034c5f51977417d1d5d8`. This append-only checkpoint is the only change made for this decision record; no application source, test, or build configuration was changed.
- **Android implementation:** **committed** in `ed23af6b5bc9af5b74a3034c5f51977417d1d5d8` (`feat(android): coordinate terminal alert lifecycle (CKPT-T04-058)`).
- **Unit tests:** **480/480 passing** (`:app:testDebugUnitTest`; 54 test classes; 0 skipped, 0 failures, 0 errors).
- **Debug APK:** **successfully built** from `ed23af6` with `-PquakeDebugBaseUrl="http://127.0.0.1:18080"`; path `android/app/build/outputs/apk/debug/app-debug.apk`; SHA-256 `e0335e688f42ff9ca9fc3f4aa43943d47ad4af73d76e40f8a1266fb946d3fd9d`; size 86,850,451 bytes. It was not installed because no device was reachable.
- **Device validation decision:** **DEFERRED.** The dedicated POCO F1 (`custom_beryllium`, Android 16 / sdk 36, `100.81.208.72:5555`) is offline, so no device sequence was run and no device PASS is claimed.
- **Checkpoint status on the committed baseline:**
  - **D4:** **`NOT RUN`** (prior PASS on APK `d9d0c0f` does not transfer to `ed23af6`).
  - **D9:** **`NOT RUN`** (prior PASS on APK `d9d0c0f` does not transfer to `ed23af6`).
  - **D8:** **`PARTIAL`**.
  - **D11:** **`PARTIAL`**.
  - **D7-bg:** **`NOT RUN`**.
  - **D10:** **`NOT RUN`**.
  - **D12:** **`NOT RUN`**.
- **Teardown:** workstation-side teardown **COMPLETE** (no harness/backend/Mosquitto process, no T-04 listeners, no local test secret/config files). On-device teardown **BLOCKED** (`adb reverse --remove tcp:18080` and debug-app clear/uninstall could not be performed while the device is offline).
- **Verdict:** T-04 **implementation committed**; T-04 **device validation DEFERRED, NOT PASSED**.
- **Release gate:** these device checks **must be resumed and passed with fresh physical-device evidence before public release**. This deferral is not a validation pass and does not close T-04 device acceptance.
- **Still valid:** N/A (no device run).
- **Reason to repeat:** Bring `100.81.208.72:5555` online (or obtain explicit owner approval for another dedicated device), re-provision the isolated backend/harness/secret, install the APK built from `ed23af6`, run the fixed five-frame sequence, record screenshots/logcat/harness logs, and complete on-device teardown.

## CKPT-T04-058

- **Scenario/objective:** Re-establish isolated T-04 validation environment and build/install fresh WS-only debug APK from committed Android baseline `7cd5a41` (`AND-001`/`AND-002` fixes on top of `ed23af6`).
- **Timestamp (UTC):** 2026-11-28T07:20Z.
- **Git HEAD:** branch `main`, HEAD `7cd5a41` (with 22 pre-existing EEW modified files and untracked EEW docs preserved).
- **APK identity:** `id.web.quakealert.debug`, `versionName="1.0-debug"`, `versionCode=1`, built with `-PquakeDebugBaseUrl="http://127.0.0.1:18080/"` and no `google-services.json`, SHA-256 `1c560b1432cff09a7975c99370e1719ea7727efe88af8e4703f0913541d5ea51` (`86,853,843` bytes); byte-for-byte SHA-256 verified on device.
- **Device:** POCO F1 (`custom_beryllium`, Android 16 / SDK 36, `BP3A.250905.014`, `100.81.208.72:5555` over Tailscale, AC powered).
- **Environment:** Loopback Mosquitto 2.0.22 on `127.0.0.1:1883`, isolated backend on `127.0.0.1:18081` (`/healthz` ok), `adb reverse tcp:18080 tcp:18080`, `POST_NOTIFICATIONS` granted, `USE_FULL_SCREEN_INTENT` allowed, runtime Firebase isolation verified (`PushRegistrar: Firebase not configured; alerts will arrive over the WebSocket only`).
- **Status:** `PASS`.
- **Still valid:** Yes.

## CKPT-T04-059

- **Scenario/objective:** Run 21 — Unlocked-screen background validation (**D9-unlocked**, **D7-bg**, **D11-bg**).
- **Timestamp (UTC):** 2026-11-28T07:26Z.
- **APK / Device:** `1c560b14...` on POCO F1 (`100.81.208.72:5555`).
- **Run identifier:** event `test-t04-52d7a482bcdcb05ffdb434115e5c1bc1`, T-09 harness `127.0.0.1:18080`.
- **Actual results:**
  - PRELIM (`07:26:03Z`) posted `NotificationRecord id=4301` (`quakealert_emergency_alerts`, `ONGOING_EVENT|HIGH_PRIORITY`) and displayed heads-up banner `"Intensity VI near T-04 DEVICE T..."` (`r21_prelim.png`).
  - FINAL (`07:26:25Z`) updated identical slot `id=4301` (`flags=ONGOING_EVENT|ONLY_ALERT_ONCE`) in place to `"Local Warning near T-04 DEVIC..."` (`r21_final.png`) with zero second HUN trigger (`onHeadsUpPinnedModeChanged` did not re-fire).
  - Duplicate & stale (`07:26:46Z`) logged `already handled`; `EVENT_RESOLVED` removed `id=4301` (`r21_cleanup.png`, only `id=4401` remaining).
  - Holder directly confirmed PRELIM → Local Warning in-place update without second notification sound/banner and clean dismissal.
- **Status:** `PASS` (**D9-unlocked**, **D7-bg**).
- **Still valid:** Yes.

## CKPT-T04-060

- **Scenario/objective:** Run 22 — Foreground clean-board validation (**D1**, **D5**, **D6**, **D8** audio continuity, **D11** clean-board teardown).
- **Timestamp (UTC):** 2026-11-28T07:34Z.
- **APK / Device:** `1c560b14...` on POCO F1 (`100.81.208.72:5555`).
- **Run identifier:** event `test-t04-883f56d0d62f9210cca7b759ae56063c`, full 5-step sequence completed in 34.1 s (< 45 s window and < 60 s auto-end).
- **Actual results:**
  - PRELIM (`14:34:00`) showed `"Earthquake Alert"` card (`r22_prelim.png`) and started siren once.
  - FINAL (`14:34:18`) updated same card in place to `"LOCAL WARNING - SINGLE STATION REPORT / Admin Node / Local Warning"` (`r22_final.png`) with continuous siren (zero restart).
  - Duplicate & stale suppressed (`14:34:35`); `EVENT_RESOLVED` stopped siren (`cause=resolve played=34219ms`) and returned to clean idle `"Report Withdrawn"` screen (`r22_cleanup.png`, zero leftover active card).
  - Holder explicitly confirmed continuous single siren across PRELIM → FINAL and clean stop/card removal on cleanup.
- **Status:** `PASS` (**D1**, **D5**, **D6**, **D8-continuity**, **D11**).
- **Still valid:** Yes.

## CKPT-T04-061

- **Scenario/objective:** Runs 23 & 23B — Locked-screen full-screen validation (**D4**, **D9-locked**, **D7-bg**, **D8** continuity + mute button, **D11**).
- **Timestamp (UTC):** 2026-11-28T07:39Z–07:44Z.
- **APK / Device:** `1c560b14...` on POCO F1 (`100.81.208.72:5555`), keyguard locked (`isKeyguardShowing=true`).
- **Run identifiers:** Run 23 (`test-t04-063b2ae8d5d7a2d173fe0d4fad513010`, 26.1 s full 5-step pass) and Run 23B (`test-t04-2c9c7973f76bde498612c20d463382ce`, 5 s dwell per stage + mute tap).
- **Actual results:**
  - PRELIM launched full-screen `WarningActivity` over lockscreen (`r23_prelim.png`, `r23b_prelim.png`) and posted slot `id=4301`.
  - FINAL live-updated `WarningActivity` to `"LOCAL WARNING - SINGLE STATION REPORT / Admin Node / Local Warning"` (`r23_final.png`, `r23b_final.png`) with clean status bar (zero HUN banner resurfacing) and slot `id=4301` (`ONLY_ALERT_ONCE`).
  - Run 23B tapped `MUTE ALERT` (`443, 1880`), flipping button to `SOUND ON` (`r23b_muted.png`) and silencing audio.
  - Run 23 completed duplicate/stale/cleanup cleanly (`cause=activity-ended played=25689ms`, `WarningActivity` closed, `id=4301` removed, `r23_cleanup.png`).
  - Holder directly confirmed visual `Earthquake Alert` → `Local Warning` transition, zero top heads-up banner, continuous single siren, and mute silencing.
- **Status:** `PASS` (**D4**, **D9-locked**, **D7-bg**, **D8**, **D11**).
- **Still valid:** Yes.

## CKPT-T04-062

- **Scenario/objective:** Runs 24A & 24B — **D8** duplicate/stale mute log check and **D12** process-death behavior.
- **Timestamp (UTC):** 2026-11-28T07:47Z–07:50Z.
- **APK / Device:** `1c560b14...` on POCO F1 (`100.81.208.72:5555`).
- **Actual results:**
  - Run 24A (`test-t04-ac3677fbf120ddef6132bf827a3c5f6d`, 29.7 s): full 5-step locked sequence had exactly 1 `siren started` (`14:46:53.708`) and zero restarts across FINAL/duplicate/stale (`played=29481ms`).
  - Run 24B (**D12**, `test-t04-90298f479b9596260d1daf00467a1f78`): after PRELIM opened `WarningActivity` (PID `22345`), `adb shell am kill id.web.quakealert.debug` left PID `22345` alive because Android does not kill an active foreground-visible activity via `am kill`; `EVENT_RESOLVED` cleaned up without crash. Subsequently `am force-stop` simulated full process death, the app was relaunched (new PID `22950`), and an unknown-event `EVENT_RESOLVED` for `test-t04-90298f479b9596260d1daf00467a1f78` was delivered (`14:50:33.278`) and handled cleanly (`background stand-down ... Report Withdrawn`, zero crashes).
- **Status:** Recorded (**D12** recorded per procedure; zero crashes).
- **Still valid:** Yes.

## CKPT-T04-063

- **Scenario/objective:** Run 25 — **D10** Gate-before-Dedup physical device verification and full T-04 teardown.
- **Timestamp (UTC):** 2026-11-28T07:52Z.
- **APK / Device:** `1c560b14...` on POCO F1 (`100.81.208.72:5555`).
- **Run identifier:** event `test-d10-6891b992b65821fbb322b9c267e444a7` via isolated loopback probe on `127.0.0.1:18080`.
- **Actual results:**
  - Frame 1 (`CentroidLat=35.68, CentroidLon=139.76`, `revision=2`): `14:52:03.595 I BackgroundAlertBridge: raise test-d10-6891... gated-out (OUTSIDE_RADIUS); not raising` — dedup was NOT poisoned.
  - Frame 2 (same `event_id`, same `revision=2`, `CentroidLat=-6.90, CentroidLon=107.60`): `14:52:07.006 ... verdict=alarm (WITHIN_RADIUS)`, `WarningActivity: fullscreen shown` (`r25_d10_admitted.png` showing `"9 km away (D10 ELIGIBLE TEST — NOT AN EARTHQUAKE)"`).
  - Frame 3 (`EVENT_RESOLVED`): notification `id=4301` removed cleanly (only `id=4401` remaining).
- **Teardown:** COMPLETE — Mosquitto (`127.0.0.1:1883`), local backend (`127.0.0.1:18081`), and probe (`127.0.0.1:18080`) stopped (`PORTS_CLEAR`), `adb reverse --remove tcp:18080` verified empty, `am force-stop id.web.quakealert.debug` + shade clean (`SHADE_CLEAN`), local secret/probe files deleted from `/tmp/t04-env/`.
- **Status:** `PASS` (**D10**); overall **EEW-T-04** (`D1`–`D11`) `PASS` with `D12` recorded.
- **Still valid:** Yes.
