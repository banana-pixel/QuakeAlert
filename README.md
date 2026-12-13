<div align="center">
  <img src="docs/brand/exports/play-listing-512.png" alt="QuakeAlert logo" width="120" />
  <h1>QuakeAlert</h1>
  <p>Open-source, crowdsourced earthquake early-warning prototype (ESP32 + Go + Android)</p>
  <p>
    <a href="https://github.com/banana-pixel/QuakeAlert/actions/workflows/ci.yml"><img src="https://github.com/banana-pixel/QuakeAlert/actions/workflows/ci.yml/badge.svg" alt="CI" /></a>
    <a href="https://github.com/banana-pixel/QuakeAlert/actions/workflows/codeql.yml"><img src="https://github.com/banana-pixel/QuakeAlert/actions/workflows/codeql.yml/badge.svg" alt="CodeQL" /></a>
    <a href="https://github.com/banana-pixel/QuakeAlert/releases"><img src="https://img.shields.io/github/v/release/banana-pixel/QuakeAlert?include_prereleases&label=release" alt="Releases" /></a>
    <a href="LICENSING.md"><img src="https://img.shields.io/badge/license-GPLv3%20%2F%20AGPLv3-blue" alt="Licensing" /></a>
  </p>
</div>

QuakeAlert is an open-source earthquake early-warning prototype: ESP32-based seismic sensors publish shaking observations over MQTT, a Go server verifies and tracks events, and an Android app delivers warnings to users.

The project exists to explore low-cost, community-deployable early warning. A few seconds of notice before strong shaking can let people take cover, stop machinery, or trigger automated responses. This repository contains the full system - sensor firmware, backend, and mobile client - as built and operated by the project so far.

> **Safety status.** This is experimental software, not a certified public warning service. Real-earthquake performance has not yet been demonstrated, and nothing here guarantees detection, timely delivery, or coverage. Do not rely on it as your only source of earthquake warning. See [Project status and limitations](#project-status-and-limitations).

> **Download Android APK:** Prebuilt APKs and release notes are published on [**GitHub Releases**](https://github.com/banana-pixel/QuakeAlert/releases).

## Overview

When the ground shakes near a sensor, the system moves through four stages:

1. **Sense.** An ESP32 board with an MPU6050 accelerometer samples ground motion at 100 Hz, applies a 0.5–10 Hz Butterworth bandpass filter, and runs an STA/LTA onset detector. On a confirmed onset it publishes signed trigger messages. See [`firmware/README.md`](firmware/README.md) for wiring and flashing instructions.
2. **Verify.** The Go server checks each trigger's HMAC signature, rejects replays and stale data, and correlates independent observations.
3. **Track.** Verified triggers advance an event lifecycle (detected → unconfirmed → confirmed → resolved / cancelled) with durable state in PostGIS. An event is confirmed only when at least two verified nodes in independent 5 km cells agree within a 20 s correlation window.
4. **Warn.** Confirmed events are dispatched over WebSocket and Firebase Cloud Messaging; the Android app raises a full-screen alert, including a trusted-local path for the designated Admin Node's area.

## Screenshots

*Captured on Android (`v0.9.0-beta.17`).*

<table>
  <tr>
    <td align="center"><img src="docs/screenshots/Screenshot_20261201_204850_QuakeAlert.jpg" alt="QuakeAlert History screen" width="220" /></td>
    <td align="center"><img src="docs/screenshots/Screenshot_20261201_204855_QuakeAlert.jpg" alt="QuakeAlert Sensors map and station status screen" width="220" /></td>
    <td align="center"><img src="docs/screenshots/Screenshot_20261201_204900_QuakeAlert.jpg" alt="QuakeAlert Warning and preparedness screen" width="220" /></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/screenshots/Screenshot_20261201_204907_QuakeAlert.jpg" alt="QuakeAlert Global community chat screen" width="220" /></td>
    <td align="center"><img src="docs/screenshots/Screenshot_20261201_204912_QuakeAlert.jpg" alt="QuakeAlert Settings screen" width="220" /></td>
    <td align="center"><img src="docs/screenshots/Screenshot_20261201_205302_QuakeAlert.jpg" alt="QuakeAlert full-screen earthquake alert drill" width="220" /></td>
  </tr>
</table>

## Architecture

```mermaid
flowchart LR
    ESP32[ESP32 sensor] -->|MQTT over TLS| MQTT[Mosquitto broker]
    MQTT -->|subscribed triggers/heartbeats| Server[QuakeAlert server]
    Server -->|PostGIS| DB[(event + node state)]
    Server -->|WebSocket| Android[Android app]
    Server -->|FCM| Android
    Android -->|provisioning API| Server
    Server -.->|/firmware manifest + .bin via Caddy| ESP32
```

- **Transport.** Nodes publish to `sensor/+/trigger` and `sensor/+/heartbeat` (QoS 0 from the device; the server subscribes with a persistent QoS 1 session). Payloads follow [`contracts/mqtt/`](contracts/mqtt/).
- **Trust.** Each node holds a per-device HMAC secret, provisioned encrypted and verified server-side; an operator-verified Admin Node serves as the trusted reference station. Each node also gets its own MQTT account and topic ACL via Mosquitto Dynamic Security, created at provisioning and removed on revocation.
- **API.** The server exposes REST (`/healthz`, anonymous auth, node provisioning, event history, sensor status, broadcasts, community chat, operator admin routes) and a WebSocket stream, described in [`contracts/openapi/`](contracts/openapi/).
- **Canonical units.** PGA in gal, timestamps in milliseconds epoch UTC, distances in km.

## Repository structure

```text
.
├── firmware/            ESP32 sensor firmware (C++/Arduino, PlatformIO)
├── server/              Go backend: ingest, consensus, events, API, dispatch
├── android/             Kotlin Android client (Jetpack Compose)
├── deploy/              Production Docker Compose stack + operator scripts
├── docs/                Specifications, decisions, and planning notes
├── contracts/           Source-of-truth MQTT schemas, OpenAPI, DB migrations
├── LICENSING.md         Which license applies to which directory
├── THIRD_PARTY_NOTICES.md  Third-party dependencies and attributions
├── TRADEMARK.md         Trademark policy (separate from copyright)
├── SECURITY.md          How to report vulnerabilities
└── CONTRIBUTING.md      Contribution workflow
```

## Features

Implemented and covered by the current tree and its tests:

- On-device STA/LTA onset detection behind a 0.5–10 Hz Butterworth bandpass filter, with peak-hold `PRELIM` / `FINAL` trigger publishes sharing one observation sequence.
- TLS MQTT ingest with per-node HMAC verification, anti-replay, and clock-skew rejection.
- Multi-stage event lifecycle with durable PostGIS state, replay, and timeline reads.
- Operator workflow: node provisioning, pending/verified states, Admin Node designation and revocation.
- Dispatch over WebSocket and FCM, including operator broadcasts and test alerts.
- Android client with live sensor map, warning UI, drill/test mode, community chat, background delivery, and offline-tolerant WebSocket reconnect.
- Community chat channels and messages with operator moderation (delete/mute).
- Device provisioning flow: SoftAP setup portal, server-issued node identity, NVS-backed configuration.
- Per-node MQTT credentials and ACLs (Mosquitto Dynamic Security), handed to the device during provisioning.
- Signed HTTPS OTA firmware updates: ECDSA P-256 signed manifest, SHA-256 verification, downgrade protection, deferral during seismic events, and automatic rollback if the new image fails a 120 s health check. See [`docs/FIRMWARE_OTA_RUNBOOK.md`](docs/FIRMWARE_OTA_RUNBOOK.md).
- Android session token encrypted at rest with Android Keystore.
- Operations: GPG AES-256 encrypted daily database/secret backups to Cloudflare R2, a 5-minute VPS watchdog, a 15-minute external uptime check on GitHub Actions, Healthchecks.io dead-man's switches, and Telegram/Discord alerts. See [`docs/MONITORING_RUNBOOK.md`](docs/MONITORING_RUNBOOK.md).
- Anonymous JWT auth, admin-key operator routes, rate limiting, and structured observability on the server.

## Getting started

Prerequisites depend on the component: Go 1.25 for the server, PlatformIO for firmware, and JDK 21 with the Android SDK for the app. Docker Compose is used for the full stack (PostGIS, Redis, Mosquitto, Caddy).

### Server

```bash
cd server
go build ./...
go test ./...
```

For the full stack, see [`deploy/README.md`](deploy/README.md):

```bash
cd deploy
cp .env.prod.example .env.prod   # fill in every required secret
chmod 600 .env.prod
docker compose -f docker-compose.prod.yml --env-file .env.prod up -d --build
```

### Firmware

```bash
cd firmware
cp src/secrets.h.example src/secrets.h   # fill in Wi-Fi, MQTT, HMAC key
./scripts/check-secrets.sh                # preflight before flashing
pio run                                   # build
# pio run -t upload                       # flash (requires connected hardware)
```

Only the first flash needs USB. Nodes running firmware `7.1.2` or newer update themselves over Wi-Fi from signed releases; see [`docs/FIRMWARE_OTA_RUNBOOK.md`](docs/FIRMWARE_OTA_RUNBOOK.md).

Device setup (SoftAP portal, node identity, first boot) is described in [`firmware/AUDIT.md`](firmware/AUDIT.md) and [`docs/ESP32_SYSTEM_DESIGN.md`](docs/ESP32_SYSTEM_DESIGN.md).

### Android

```bash
cd android
./gradlew assembleDebug
```

The debug APK is produced under `app/build/outputs/apk/debug/`. Unit tests: `./gradlew testDebugUnitTest`. FCM push requires an (uncommitted) `android/app/google-services.json`; without it the app builds and runs with WebSocket alerts only - see [`docs/FIREBASE_SETUP.md`](docs/FIREBASE_SETUP.md).

## Configuration

All secrets (database password, master key, JWT secret, admin key, MQTT passwords, signing keys) are supplied through the environment or local untracked files - never committed. The authoritative variable lists live in [`deploy/.env.prod.example`](deploy/.env.prod.example) and [`firmware/src/secrets.h.example`](firmware/src/secrets.h.example). Tunables are documented alongside the code and in [`docs/`](docs/).

## Testing

- Server: `cd server && go test -race -count=1 ./...` (plus `go vet ./...`).
- Firmware: host-side canonical, onset, detector (including bandpass filter), portal-validation, and OTA-verification tests via `firmware/scripts/canonical-host-test.sh`; on-device behavior is validated on the bench.
- Android: `./gradlew testDebugUnitTest` from `android/`.
- Contract conformance: `bash server/scripts/check_contracts.sh`.

Automated tests verify engineering behavior (parsing, verification, lifecycle, API contracts). They do not prove real-world earthquake detection.

## Documentation

- [System specification](docs/SYSTEM_SPEC.md) and [client specification](docs/CLIENT_SPEC.md)
- [ESP32 system design](docs/ESP32_SYSTEM_DESIGN.md) and [firmware audit/provisioning notes](firmware/AUDIT.md)
- [Firebase setup](docs/FIREBASE_SETUP.md)
- [Hardware onboarding](docs/HARDWARE_ONBOARDING.md) and [operator node SOP](docs/OPERATOR_NODE_SOP.md)
- [Firmware OTA runbook](docs/FIRMWARE_OTA_RUNBOOK.md) and [monitoring runbook](docs/MONITORING_RUNBOOK.md)
- [Multi-instance scaling design (ADR-0005)](docs/adr/0005-multi-instance-scaling-design.md)
- [Server deployment](deploy/README.md)
- [Security policy](SECURITY.md) · [Contributing](CONTRIBUTING.md)
- [Licensing map](LICENSING.md) · [Third-party notices](THIRD_PARTY_NOTICES.md) · [Trademark policy](TRADEMARK.md)

## Security

Report suspected vulnerabilities privately, not through public issues - see [SECURITY.md](SECURITY.md). Never commit secrets, tokens, keystores, or service-account files; the ignore rules refuse the known-sensitive paths.

## Contributing

Contributions are welcome under the project's contribution guidelines - see [CONTRIBUTING.md](CONTRIBUTING.md) and [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md). Architectural and behavioral decisions are owner-governed and recorded in `docs/DECISIONS.md`; propose before implementing.

## Licensing

- Firmware: [GPL-3.0-or-later](firmware/LICENSE)
- Server and deployment: [AGPL-3.0-or-later](server/LICENSE)
- Android: [GPL-3.0-or-later](android/LICENSE), with the [Google Play Services linking exception](android/LICENSE-EXCEPTION) for the single-APK distribution
- Third-party dependencies: [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)
- Trademark (name, logo, "Official QuakeAlert Node"): [TRADEMARK.md](TRADEMARK.md) - separate from copyright
- `docs/`, `contracts/`, and repository meta: license pending, all rights reserved for now - see [LICENSING.md](LICENSING.md)

## Project status and limitations

**Verified.** Multi-component builds (server, firmware, Android) pass with automated unit, contract, and host-side tests; MQTT/TLS ingest with HMAC verification, node provisioning and verification, Admin Node workflow, database migrations, and the licensed release structure have been exercised against live staging/production infrastructure. Signed Wi-Fi OTA updates with automatic rollback, per-node MQTT credential provisioning and revocation, and encrypted off-site backups have also been verified on live hardware and production.

**Not yet established.** Real seismic-event performance (detection reliability, warning lead time, false-alarm rate), background notification behavior across device states and networks at scale, and long-term sensor stability remain field-validation work. Treat any warning from this system as supplementary until such evidence exists.

## Maintainer

QuakeAlert is maintained by the repository owner ([banana-pixel](https://github.com/banana-pixel)). For questions and contributions, use the repository's issues and the process in [CONTRIBUTING.md](CONTRIBUTING.md).
