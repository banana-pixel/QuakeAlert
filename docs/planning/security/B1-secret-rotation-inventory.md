# B1 secret rotation inventory (READ-ONLY, values redacted)

- Date: 2026-09-27 UTC. Method: file/history inventory with value-redacted
  matching only. **No secret value is recorded in this file.** Production
  credentials were NOT changed, nothing was pushed or deployed, no evidence
  was deleted, no history was rewritten.
- Baseline: licensing commit `7556570`; previous production SHA `a5a6f59`.

## 1. The exposure

- `session-ses_f6d9.md` (553 KB, Sep 11) contains a live production `Env`
  dump captured via `docker inspect quakealert-server` over SSH during the
  release-readiness audit (transcript line ~7776), plus compose content
  referencing the same credential set (~lines 3530–3990).
- Status of that file: **untracked, gitignored** (`.gitignore:91`
  `session-ses_*`), **never present in any reachable commit** (verified via
  `git log --all` on the path). All other session transcripts on disk
  (`f4dd`, `f736`, `f7b2`, `f7ee`, both firmware timestamp files) contain
  **zero** resolved secret markers.
- The dumped values were live production credentials at capture time. The
  current production compose still wires the identical variable set from
  VPS-side `.env.prod`, and no rotation has occurred since — therefore every
  resolved value below is treated as **presumed production-active**.
  Rotation is required regardless of any further live verification.

## 2. Secrets requiring rotation (all resolved ONLY in the transcript)

| # | Secret type | Where resolved | Prod-active | Note |
|---|-------------|----------------|-------------|------|
| 1 | PostgreSQL role password (+ `DATABASE_URL` embedding it) | `session-ses_f6d9.md` Env dump | Presumed yes | The known B1 item |
| 2 | `MASTER_KEY_HEX` (AES-256 key wrapping node `secret_key_enc`) | same dump | Presumed yes | Highest blast radius: rotating it invalidates encrypted node secrets → nodes must be re-keyed/re-enrolled |
| 3 | MQTT passwords (server container `MQTT_PASSWORD`; node/server/monitor roles in the Mosquitto passwd DB on VPS) | same dump + VPS passwd DB | Presumed yes | Rotate as a set; passwd DB is rebuilt by `init-mqtt-users.sh` from `.env.prod` |
| 4 | `JWT_SECRET` | same dump | Presumed yes | Low blast radius: only anonymous tokens invalidate |
| 5 | `ADMIN_API_KEY` | same dump | Presumed yes | Update operator environment (`broadcast.sh` reads env) after rotation |
| 6 | `REDIS_URL` | same dump | N/A | Checked: carries **no** password → NO rotation |

## 3. Items verified clean — no rotation, repository cleanup only or nothing

- **Git history**: `git log -S` hits for the five key names resolve (via
  redacted inspection at commits `0822d35`, `6f2f841`, `1e09a6b`) to variable
  *references* (`${VAR:?…}`, `getEnv("VAR")`), empty template assignments,
  comments, and CI-ephemeral `openssl`-generated values only. **No resolved
  production value exists in any reachable commit.**
- **Tracked templates/config**: `deploy/.env.prod.example`, `firmware/src/`
  `secrets.h.example`, `google-services.json.example`, both compose files,
  `deploy/scripts/*`, `.github/workflows/*` — references/placeholders only.
- **Sim dev defaults**: 4-char local-only MQTT password in tracked
  `server/scripts/sim_dual_event.sh:251` and `sim_multi_node.sh:242`,
  localhost-scoped. Dev-only, never production-active. Hygiene note only.
- **Firebase client configs**: root `google-services-{debug,release}.json`
  (real structure) and `android/app/google-services.json` exist locally,
  all gitignored, never tracked. Client API keys are public-by-design; keep
  ignored, never `git add -f`. No rotation.
- **FCM service-account JSON**: lives on VPS only (`FCM_CREDENTIALS_FILE`
  path); only the path appears in the transcript; no `private_key` material
  anywhere in repo or transcripts. No rotation.
- **SSH key `~/.ssh/quakealert.key`**: exists on this dev machine, outside
  the repo, never tracked. Not a repository blocker. Optional hardening:
  rotate/replace when decommissioning this machine's VPS access.
- **Ignore coverage (verified)**: `.gitignore:14` (`*.env`), `:22`
  (`firmware/src/secrets.h`), `:40` (`android/local.properties`),
  `:64` (`deploy/.env.prod`), `:77` (`deploy/secrets/*`),
  `:91–92` (session dumps), `:97` (`google-services*.json`).

## 4. Remediation sequence (DO NOT EXECUTE YET — ordered plan)

1. On the VPS: generate replacements for items §2.1–2.5 (keep Redis as is).
2. Write them to VPS `.env.prod`; rebuild the Mosquitto passwd DB via
   `init-mqtt-users.sh`; restart the stack (`docker compose`); verify
   health, MQTT auth, API admin auth, and node traffic.
3. Re-key/re-enroll nodes against the new `MASTER_KEY_HEX` (planned
   outage/maintenance window — this is the disruptive step).
4. Update operator-side `ADMIN_API_KEY` copies; confirm anonymous-token
   behavior after `JWT_SECRET` rotation.
5. Repository cleanup: after rotations are verified live, secure-delete the
   local `session-ses_f6d9.md` (optionally retain an encrypted offline copy
   with recorded hashes as incident evidence); leave all other transcripts
   (verified clean) under existing ignore rules.
6. No `git filter-repo`/history rewrite is needed for B1 (nothing resolved
   was ever committed). No code, config-template, or migration changes are
   needed (compose is already fully env-driven).

## 5. Remediation completion record (Phase A executed 2026-09-28 UTC)

- Protected backup first: `~/backups/b1-pre-rotation-<timestamp>/` on the VPS
  (pg dump + `.env.prod` copy + Mosquitto passwd copy, mode 600) — verified
  present by size; rollback path preserved. No backup contents were printed.
- Rotated (Phase A, no node impact): PostgreSQL role password, MQTT server +
  monitor passwords (passwd DB rebuilt via `init-mqtt-users.sh`), JWT_SECRET,
  ADMIN_API_KEY. New values are hex from the OS CSPRNG, written only to VPS
  `.env.prod` (mode 600). `MQTT_NODE_PASSWORD` and `MASTER_KEY_HEX`
  deliberately untouched in this phase.
- Restart: `postgis` + `migrate` + `server` + `mosquitto` recreated via
  compose (caddy/redis untouched — zero proxy downtime). Migrate exited 0 on
  the new DSN; server start therefore also proves the new DSN.
- Verification (codes/statuses only, no values printed): mosquitto
  `healthy` (new monitor credential), `pg_isready` OK, healthz
  `status=ok database=ok mqtt=ok`, admin probe with new key 200 / without
  key 401 / with OLD key 401 (old key invalidated), anonymous auth 201 (JWT
  re-signing works), server-log leak scan zero hits.
- No application code, schema, template, or dependency was changed. No
  secret value appears in chat, logs, reports, or git. Nothing committed,
  pushed, or deployed beyond the in-place production restart.
- DEFERRED to a field maintenance window (Phase B): `MQTT_NODE_PASSWORD`
  and `MASTER_KEY_HEX` rotation — both require reflashing all 6 production
  nodes (no OTA support; the /config portal cannot update MQTT user/pass or
  node secrets), and physical device access is not available from here.
  Per STOP conditions, Phase B was not attempted.
- `session-ses_f6d9.md` NOT deleted (still exposes Phase-B values) — retained
  locally under existing ignore rules until Phase B completes.

## 7. Phase-B completion record — fresh-node cutover (2026-09-28 UTC)

- Fresh ESP32 erased, flashed (new `MQTT_NODE_PASSWORD` baked in), clean
  boot, first-run identity (then app-provisioned as `NODE-7AA8B39A` via the
  normal user flow — no remote portal injection used).
- Broker cutover proven: new node credential authenticates, wrong password
  refused. (Lesson recorded: Mosquitto `HUP` does NOT reload the passwd
  file — required `--force-recreate`.)
- `NODE-7AA8B39A` admin-verified, designated Admin Node; admin badge revoked
  from `NODE-52960B47`; old row deleted. Its 128 observations remain intact
  under the retired ID (history preserved, app-tolerated nil location).
- `MASTER_KEY_HEX` rotated: new key generated on the bench, node's secret
  migrated server-side (decrypt-old/encrypt-new, `key_version` 1→2,
  byte-exact roundtrip proven in memory), server restarted on the new key.
  Heartbeats continue on 60s cadence post-restart; healthz `ok/ok/ok`.
- One self-corrected mishap, contained with zero production impact: an
  intermediate `.env.prod` write left the value empty (heredoc stdin
  clash); caught by the 64-hex format gate while the server was still
  stopped, corrected via temp-file handoff, verified before restart.
- Live-trigger HMAC proof awaits the first real seismic event (unforceable
  remotely); heartbeat continuity + roundtrip equality + admin ops verify
  the migrated path to the maximum extent remotely provable.
- All exposed credentials are now dead: PG/JWT/ADMIN (Phase A), MQTT node
  password, master key (Phase B). Transcript deletion is the final step
  (not yet executed).

## 8. B1 CLOSED (2026-09-28 UTC)

- `session-ses_f6d9.md` secure-wiped (`shred -u`): verified absent from the
  working tree, still gitignored, never present in any reachable commit
  (re-confirmed: related git objects contain zero secret markers).
- Workspace search confirms no copies remain (name search + size-twin
  search, excluding `.git` internals which were content-verified clean).
- Every credential the transcript contained has been rotated and proven
  dead; the fresh deployment (`NODE-7AA8B39A`, sole verified admin node)
  is healthy with 60s heartbeat cadence.
- **B1 status: CLOSED.** No secret values were recorded in any file, log,
  report, or commit at any stage.

## 6. CORRECTION — node classification (read-only, 2026-09-28 UTC)

- Prior inventory §4/§5 wrongly treated all 6 enrolled devices as active
  production assets. Corrected operational reality:
- **Sole operational node: `NODE-52960B47`** — `is_active=t, verified=t,
  is_admin_node=t`, last heartbeat minutes before the check (2026-09-28
  ~01:50 UTC). The only live ESP32. Do NOT disrupt it.
- **Obsolete test remnants (5): `NODE-490A4BB4`, `NODE-4DB8D960`,
  `NODE-B732C1CA`, `NODE-CA2E0002`, `NODE-CA3E0003`** — last heartbeats
  Aug 25–26, development/testing leftovers. No reflash, re-key, or field
  maintenance applies to them, ever.
- Residual authorization of the remnants (verified live 2026-09-28,
  non-secret columns only): all 5 remain `is_active=t AND verified=t`, so
  the verifier WOULD count a correctly-HMAC-signed trigger from any of
  them toward consensus. At MQTT level all devices share the single
  `quakealert-node` user (ACL: write `sensor/+/trigger|heartbeat|status`),
  so per-identity revocation at the broker is impossible — attribution is
  HMAC-only.
- Actual exploitability today: forging a remnant trigger requires its
  per-node plaintext secret, obtainable only via live DB access (whose
  password was rotated in Phase A) or physical device dump. Transcript
  holders retain only the shared MQTT password (Phase B pending) — enough
  for nuisance publishes, which fail at the HMAC gate. The remnants are
  therefore a latent, not an active, compromise path.
- Safest revocation (NOT executed — STOP per instructions): one reversible
  server-side statement, `UPDATE iot_nodes SET is_active = false WHERE
  station_id IN (the 5 remnants)`, which silences their consensus voice
  while preserving audit history (deactivate, never delete). No admin-API
  deactivate endpoint exists, so this is a direct-DB action. Zero touch to
  `NODE-52960B47` (excluded by explicit ID list); no device interaction.
- Phase B still required — but rescoped to the single live node:
  `MQTT_NODE_PASSWORD` rotation still needs a reflash of `NODE-52960B47`
  (credential baked in firmware, no OTA, portal cannot update it), and
  `MASTER_KEY_HEX` rotation still must retire the exposed key wrapping that
  node's secret (either combined with the reflash via a fresh plaintext, or
  via a server-side decrypt-old/encrypt-new migration with key_version
  bump). The blocker shrinks from a 6-device field campaign to physical
  access for ONE device reflash.

## Verdict

- **A. Secrets requiring rotation**: PostgreSQL password (+DATABASE_URL),
  MASTER_KEY_HEX, all three MQTT role passwords, JWT_SECRET, ADMIN_API_KEY.
- **B. Secrets requiring only repository cleanup**: none with resolved
  values — the sole resolved-value file (`session-ses_f6d9.md`) is already
  ignored/untracked; it needs secure deletion only after rotation.
- **C. Production changes required**: credential rotation + stack restart +
  node re-keying + operator env updates (sequence §4).
- **D. Git-history cleanup required**: none for B1.
- **E. Next remediation sequence**: §4 steps 1–6, in order, starting with
  generating replacements on the VPS.
- **F. Final status: READY FOR ROTATION**
