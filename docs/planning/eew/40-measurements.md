# EEW Measurements

**Status:** ACTIVE  
**Rule:** use existing metrics, logs, and tools only. `UNKNOWN` and `OWED` are valid
values. Never invent a numerical baseline or improvement target.

Related: [EEW-T-05](20-tasks.md#eew-t-05) is source-proven and is **not** blocked by this
measurement register.

## Register

| ID | Objective | Stage | Metric | Method/Source | Baseline | Acceptance | Status |
|---|---|---|---|---|---|---|---|
| [EEW-M-01](#eew-m-01) | OBJ-2 | MQTT receipt → event decision | received-to-decision latency | Existing `sensor_observations.received_ts` and `event_state_log.decided_at` read-only query (`7464586`) | `n=73/73` matched: min `1 ms`, p50 `4.0 ms`, p95 `31.6 ms`, max `58 ms` | Record actual distribution; no invented target | `MEASURED` |
| [EEW-M-02](#eew-m-02) | OBJ-2 | Hot-path DB | query count and latency | Source inspection (`7464586` vs `EEW-T-05`); no query profiling enabled | Count: 3 DB calls (reduced to 2 in `T-05`); latency `UNKNOWN` | `EEW-T-05`: one fewer DB round trip; no ms target | `PARTIAL — COUNT ONLY` |
| [EEW-M-03](#eew-m-03) | OBJ-2 | Event decision → WebSocket enqueue | `event_latency_decided_to_emit_ms` | Existing tracker counters in `7464586` logs (`uptime since 2026-11-08T02:47:29Z`) + `alert_emissions` `NONE` rows | Running counters: `observed=0` (`event_created_total=1`); historical `NONE` rows (`n=73`): `0 ms` | Record actual p50/p95 when sampled | `PARTIAL — ZERO CURRENT SAMPLES` |
| [EEW-M-04](#eew-m-04) | OBJ-1 | Admin edge → PRELIM dispatch | edge-to-dispatch latency | Live PRELIM disabled on `7464586`; historical trusted-local FINAL `alert_emissions` (`n=26`) | Live PRELIM: `UNKNOWN` (disabled); historical FINAL `decided_at→delivery_at` p50 `639.5 ms`, p95 `1999.8 ms` | Record actual or `UNKNOWN`; no target until measured | `PARTIAL — PRELIM DISABLED` |
| [EEW-M-05](#eew-m-05) | OBJ-2 | FCM token lookup → send | lookup and send latency | Existing `alert_emissions` `TOKENS_RADIUS_20KM` (`decided_at`, `delivery_at`, `fcm_attempted`/`succeeded`) on `7464586` | Alert (`n=26`, `650` att / `50` ok): p50 `639.5 ms`, p95 `1999.8 ms`, max `2001 ms`; Resolved (`n=15`, `390` att / `30` ok): p50 `582.0 ms`, p95 `2000.3 ms` | Record actual; no target until measured | `MEASURED` |
| [EEW-M-06](#eew-m-06) | OBJ-2 | Android receipt → notification/siren | receive→post / receive→siren | `RaiseOutcomeLog` stamps on POCO F1 (`Android 16`, `7cd5a41`, APK `1c560b14...`, Runs 22–25) | FG (`n=1`): gate `37 ms`, siren `188 ms`; Locked BG (`n=3`): gate `5–8 ms`, fullscreen `314–399 ms`, siren `367–572 ms` | Capture on a controlled test device; no target until measured | `MEASURED` |
| [EEW-M-07](#eew-m-07) | OBJ-1 | Trigger → PRELIM frame/wall | `prelim_walltime` distribution | Existing `server/scripts/prelim_walltime.go` over read-only prod snapshot (`191` rows, `80` complete PF episodes) | `pDur` p50 `1300 ms` (p95 `1311`); `fDur` p50 `4889 ms` (p95 `15745`); `prov-lead` p50 `3816 ms`, p95 `15505 ms`, max `18416 ms` | Run over authorized data; state clock/provenance caveats | `MEASURED` |

---

## EEW-M-01

**Stage:** MQTT trigger receipt → event decision  
**Why:** separates broker/ingest delay from the event decision.  
**Method:** read-only comparison on production `7464586` (`2026-11-28`, `SET default_transaction_read_only = on`) matching non-timeout `event_state_log.decided_at` against nearest verified `sensor_observations.received_ts` within `[decided_at - 5000ms, decided_at + 50ms]`.  
**Baseline (2026-11-28):** `n=73/73` matched non-timeout transitions: **min `1 ms`**, **p50 `4.0 ms`**, **p95 `31.6 ms`**, **max `58 ms`**.  
**Caveat:** `decided_at` is a server decision timestamp; it is not device-side delivery.

---

## EEW-M-02

**Stage:** hot-path database operations before event decision.  
**Source-verified count:** `GetNodeSecret`, `UpdateLastSeen`, and `GetNodeLocation` are
three synchronous DB operations on the trigger path
([EEW-E-07](10-evidence.md#eew-e-07)).  
**Latency:** `UNKNOWN`; no query profiling enabled on `7464586`.  
**Acceptance for `EEW-T-05`:** the combined-node-read change removes one DB round trip (verified in working tree); tests confirm unchanged auth/anti-replay/event decisions. **No millisecond target is required or permitted without measurement.**  
**Not blocked by this register:** T-05 proceeded from source evidence and is `VERIFIED`.

---

## EEW-M-03

**Stage:** event decision → WebSocket enqueue.  
**Method:** existing tracker periodic counter `event_latency_decided_to_emit_ms` in production container `quakealert-server` (`7464586`, running since `2026-11-08T02:47:29Z`) plus `alert_emissions` `NONE`-audience rows.  
**Baseline (2026-11-28):** current process logs report `event_created_total=1`, `event_latency_decided_to_emit_ms observed=0` (`p50=0, p95=0`); historical `NONE`-audience rows (`n=73` `EARTHQUAKE_ADVISORY`, `n=73` `EVENT_RESOLVED`) show `delivery_at - decided_at = 0 ms`.  
**Caveat:** `observed=0` in the live process counter because no emission occurred since the `2026-11-08` container restart.

---

## EEW-M-04

**Stage:** Admin edge → Admin warning dispatch.  
**Method:** inspection of production container `7464586` env/logs and `alert_emissions` (`TOKENS_RADIUS_20KM`).  
**Baseline (2026-11-28):** live Admin PRELIM dispatch latency is **`UNKNOWN`** (D-044 is not deployed/enabled on `7464586`). Historical trusted-local FINAL emissions (`n=26` `EARTHQUAKE_ALERT`, `TOKENS_RADIUS_20KM`) show combined decision→delivery completion `p50=639.5 ms`, `p95=1999.8 ms`, `max=2001 ms` (which includes FCM send).  
**Related deferred hypotheses:** [EEW-E-08](10-evidence.md#eew-e-08),
[EEW-E-09](10-evidence.md#eew-e-09).

---

## EEW-M-05

**Stage:** FCM token lookup → per-token send.  
**Method:** read-only query on production `alert_emissions` (`TOKENS_RADIUS_20KM`, `decided_at` → `delivery_at`, `fcm_attempted`, `fcm_succeeded`) on `7464586` (`2026-11-28`).  
**Baseline (2026-11-28):**
- `EARTHQUAKE_ALERT` (`n=26`, `fcm_attempted=650`, `fcm_succeeded=50`): **min `529 ms`**, **p50 `639.5 ms`**, **p95 `1999.8 ms`**, **max `2001 ms`**.
- `EVENT_RESOLVED` (`n=15`, `fcm_attempted=390`, `fcm_succeeded=30`): **min `496 ms`**, **p50 `582.0 ms`**, **p95 `2000.3 ms`**, **max `2001 ms`**.  
**Operational finding:** ~25 tokens attempted vs ~2 succeeded per emission; stale tokens push the send tail to the ~2000 ms budget, supporting stale FCM token cleanup in CP-7.

---

## EEW-M-06

**Stage:** Android frame receipt → notification post / siren start.  
**Method:** existing `RaiseOutcomeLog` stamps (`st` device clock domain) captured via `logcat` on controlled physical test device POCO F1 (`Android 16 / SDK 36`, HEAD `7cd5a41`, WS-only debug APK `1c560b14...`) during `EEW-T-04` Runs 22–25 (`2026-11-28`).  
**Baseline (2026-11-28):**
- **Foreground (`WarningViewModel`, Run 22, `n=1`):** `frame → gate = 37 ms`, `frame → siren = 188 ms`.
- **Locked-screen background (`BackgroundAlertBridge` → `WarningActivity`, Runs 23, 24A, 25B, `n=3`):** `frame → gate = 5–8 ms`, `frame → fullscreen = 314–399 ms`, `frame → siren = 367–572 ms` (`fullscreen → siren = 53–211 ms`).  
**Caveat:** controlled WS-only loopback test harness (`adb reverse`), not production FCM.

---

## EEW-M-07

**Stage:** trigger → PRELIM wall-time analysis.  
**Method:** existing `server/scripts/prelim_walltime.go` (read-only) run on `2026-11-28` over a read-only snapshot of all `191` production `sensor_observations` rows (`1787994462936 .. 1794351443631`, `2026-08-29T09:07:42Z .. 2026-11-10T22:57:23Z UTC`). Evidence archive: `docs/evidence/prelim-walltime/2026-11-28-prod-window/report.json` (SHA-256 `2d2d8456fced10c8299b3aaf02551b28940cee275f231ad0a8c70ae31c844016`).  
**Baseline (2026-11-28, `n=80` complete `PF` episodes, `6` `prelim-only`, `0` `final-only`, `25` v1 legacy, `12` onset mismatches):**
- `PRELIM.dur_ms` (sensor clock, `n=80`): min `300 ms`, **p50 `1300 ms`**, **p95 `1311 ms`**, max `1319 ms`.
- `FINAL.dur_ms` (sensor clock, `n=80`): min `1450 ms`, **p50 `4889 ms`**, **p95 `15745 ms`**, max `18715 ms`.
- `gain` sensor (`FINAL - PRELIM`, `n=80`): min `220 ms`, **p50 `3799 ms`**, **p95 `15435 ms`**, max `18415 ms`.
- `prov-lead` at server (`FINAL.received_ts - PRELIM.received_ts`, `n=80`): min `29 ms`, **p50 `3816 ms`**, **p95 `15505 ms`**, max `18416 ms`.
- `ingest attempt-1` (`received_ts - publish_ts`, `n=166`): min `6 ms`, **p50 `27 ms`**, **p95 `1559 ms`**, max `13931 ms`.
- Candidate bar `60 gal`: `18` episodes crossed at PRELIM (`terbang@PRELIM`) vs `19` only at FINAL (`hanya@FINAL`).  
**Caveats:** `dur_ms` is on the sensor clock; `received_ts - publish_ts` and `prov-lead` span node/server clocks (NTP skew included). **Related:** DPE-6 validity decision `EEW-D-01`.

---

## Rules

- No value in this file is a target unless it is a structural acceptance criterion
  (e.g., “one fewer DB round trip”), not a fabricated millisecond number.
- Measurements from different clock domains (sensor, server, device) must not be summed
  into one “end-to-end” figure without explicit caveats.
- `OWED` means the method exists or is feasible but no authorized run has been recorded.
- `UNKNOWN` means neither a value nor a valid measurement is available.
- Promoting a deferred hypothesis to a task requires new evidence showing relevance to
  OBJ-1/OBJ-2; see [10-evidence.md](10-evidence.md).
