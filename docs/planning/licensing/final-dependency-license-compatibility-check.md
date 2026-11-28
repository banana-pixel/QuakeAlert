# Final dependency/license compatibility check — post-0673ac0 (READ-ONLY record)

- Date: 2026-09-27 UTC. Scope: source dependencies of the frozen tree AFTER commit `0673ac0` (Paho replacement), against the intended architecture firmware-GPLv3 / server-AGPLv3 / Android-separate / docs-separate / trademark-separate. Nothing modified for this check.
- Method: `go list -deps ./cmd/quakealert` (compiled-in set, not the module graph), license texts read from module zips / upstream files. "Verified" below means text actually read.

## 1. Firmware (for GPLv3)
- PubSubClient 2.8 — MIT (upstream-confirmed). CLEAR.
- ArduinoJson 6.21.5 — MIT (upstream-confirmed). CLEAR.
- electroniccats/MPU6050 1.4.3 — MIT (upstream LICENSE + registry). CLEAR.
- ESP32 Arduino Core (bench-proven 3.20017.241212 / platform 7.0.1; `platformio.ini` unpinned — pinning still owed, no change made here) — LGPL-2.1 (upstream tag-2.0.17 text read). CLEAR-WITH-PLAN: GPLv3 combination viable (LGPL §3); commercial Node must ship the §6 relink kit (QuakeAlert object files + build scripts + pinned core source reference) + GPLv3 Installation Information. No hardware-design disclosure required.

## 2. Server (for AGPLv3)
- `github.com/256dpi/gomqtt v0.14.4` (pinned) — Apache-2.0 (full text verified). CLEAR.
- Compiled-in transitives, all verified permissive from module texts: `mercury` MIT, `tomb.v2` BSD-style, `backoff` MIT (unused client path), `gorilla/websocket` BSD-style, `chi` MIT, `pgx` family MIT, `go-redis` BSD-style, `xxhash` MIT, `go-rendezvous` MIT, `oauth2`/`x/*`/`protobuf` BSD, `appengine`/`cloud` Apache-2.0. CLEAR.
- Mosquitto/Caddy/Postgres/Redis are deploy-time infra images, not distributed code. No constraint.

## 3. Paho gone — confirmed
Zero `eclipse-paho` references in `server/go.mod`, `server/go.sum`, and all `*.go` (one prose mention in the licensing audit record only). Module cache holds no paho tree for this build.

## 4. Non-clear items
None. The LGPL relink-kit is a planned release artifact, not a compatibility problem. No NEEDS REVIEW, no BLOCKER.

## 5. Android
Unaffected by `0673ac0` (server-only commit). Prior finding stands: original code, no copyleft in-tree, free to select its own license; ship MapLibre BSD attribution; document proprietary Firebase/Play-services components.

## Overall status

**CLEAR FOR LICENSE FILE PREPARATION**

Remaining work is mechanical, not analytical: write the LICENSE files + per-component headers + attribution notices (incl. MIT/BSD texts above and the LGPL relink-kit contents), add the trademark policy, pin the espressif32 platform version. No further compatibility audit required for the current dependency set — re-run this check only if a dependency is added, removed, or re-versioned.
