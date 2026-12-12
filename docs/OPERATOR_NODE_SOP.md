# QuakeAlert Operator Node Lifecycle SOP (`DOC-003`)

This SOP defines operator procedures for managing **Regular Nodes** (publicly onboarded) and **Admin Nodes** via `X-Admin-Key` endpoints (`server/internal/api/admin_nodes.go`).

---

## 1. Node Trust & Lifecycle States

| State | DB Condition | Can Trigger Alerts? | Shown in `/api/v1/sensors`? |
|---|---|---|---|
| **Abandoned / Never Heartbeated** | `verified = FALSE`, `last_heartbeat IS NULL` | No | No (visible only in `/admin/nodes/pending`) |
| **Pending** | `verified = FALSE`, `last_heartbeat IS NOT NULL` | No | Yes (`status = "Pending"`, excluded from `active_sensors_count`) |
| **Verified (Online / Offline)** | `verified = TRUE` | Yes (Regular consensus; Admin per D-036/D-044) | Yes (`Online` if `<= 90 s` since ping, else `Offline`) |

---

## 2. Inspecting Pending Nodes

```bash
curl -sS -H "X-Admin-Key: ${ADMIN_API_KEY}" \
  "https://api.quakealert.web.id/api/v1/admin/nodes/pending" | jq .
```

Check before verifying:
1. `station_id` (`NODE-XXXXXXXX`), `sensor_model` (`MPU 6050`), `location_name`, and coordinates (`lat`, `lon`) look legitimate.
2. The node is actively heartbeating (visible as `Pending` in `/api/v1/sensors` or recent `last_heartbeat` in DB) and not flooding triggers.

---

## 3. Verifying a Node (`Pending` → `Verified`)

```bash
curl -sS -X POST -H "X-Admin-Key: ${ADMIN_API_KEY}" \
  "https://api.quakealert.web.id/api/v1/admin/nodes/NODE-XXXXXXXX/verify"
```

- Idempotent: returns `200 OK` (`already_verified` if already verified, `404 NODE_NOT_FOUND` if unknown).
- **Regular vs Admin separation:** Publicly provisioned nodes always start with `is_admin_node = FALSE`. Only an explicit operator DB/admin action grants `is_admin_node = TRUE` (and only one Admin Node exists in Beta 1: `NODE-7AA8B39A`).

---

## 4. Revoking / Deleting an Unverified or Compromised Node

- **Unverified node (`verified = FALSE`):**
  - User-initiated (from wizard discard): `DELETE /api/v1/nodes/{station_id}` with `X-Provisioning-Secret`.
  - Operator-initiated: `DELETE` / deactivate in DB (`is_active = FALSE` for verified nodes so historical `sensor_observations` foreign keys remain intact).
- **Factory reset on device:** If a user loses their NVS or moves a node to a new Wi-Fi/identity, erase NVS (`esptool.py erase_flash`), re-flash, and re-run the Add a Sensor wizard to mint a new `NODE-XXXXXXXX` and HMAC secret.
- **Stale abandoned rows:** `PurgeAbandonedPendingNodes` automatically reaps unverified nodes that never heartbeated within 90 s of `created_at` after the retention window.

---

## 5. Firmware OTA Updates

Nodes running `7.1.0+` check `https://api.quakealert.web.id/firmware/manifest.json` every 24 hours and can be triggered immediately by publishing `"ota"` to `sensor/<station_id>/command`. See [`docs/FIRMWARE_OTA_RUNBOOK.md`](FIRMWARE_OTA_RUNBOOK.md) for the full signing, upload, and verification procedure.
