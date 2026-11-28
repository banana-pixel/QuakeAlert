# B1 obsolete-node disposition (READ-ONLY check, nothing deleted)

- Date: 2026-09-28 UTC. Scope: the five test-remnant nodes
  `NODE-490A4BB4`, `NODE-4DB8D960`, `NODE-B732C1CA`, `NODE-CA2E0002`,
  `NODE-CA3E0003`. `NODE-52960B47` (sole operational node) is excluded from
  every statement below and MUST NOT be modified.
- All database evidence below is metadata/counts/schema text only.

## 1. Findings

- FK graph: the ONLY constraint involving `iot_nodes` in the live database
  is its own `PRIMARY KEY (station_id)`. No foreign key points to it, none
  points out of it — verified via `pg_constraint`. A DELETE therefore
  cascades to nothing and is blocked by nothing.
- History references: the sole node-identity column in the schema is
  `sensor_observations.node_id` (event tables carry only counts, never
  station IDs; migration 000010 explicitly adds no FKs and no audit
  tables). Row counts per `node_id`: `NODE-52960B47` = 122 rows (live
  through 2026-09-28); each of the five remnants = **0 rows**. Deleting
  the five orphans zero history rows.
- Application tolerance: the codebase explicitly anticipates deleted nodes
  — `Observation.Lat/Lon` are nullable with the comment "node dihapus"
  (`server/internal/store/store.go`), missing nodes yield `ErrNodeNotFound`
  (recorded in the ledger, never a crash), and unknown IDs map to API 404,
  not 500.
- No retired/decommissioned mechanism exists (only `is_active` / `verified`
  / `is_admin_node`); nothing requires a tombstone row.

## 2. Recommendation

**SAFE TO DELETE** — hard deletion of exactly the five IDs destroys no
event, audit, sensor, or contributor history and is fully supported by the
application. (Deactivation via `is_active=false` would also work, but it
leaves five verified-capable identities enrolled; deletion is cleaner and,
per §1, equally safe.)

## 3. Exact procedure (DO NOT EXECUTE YET)

Run on the VPS against the live database (password stays inside the
container, as before). Rollback source: the Phase-A backup
`~/backups/b1-pre-rotation-20260928T014322Z/pg.sql` already contains all six
rows.

```sql
BEGIN;
-- Safety gate 1: confirm exactly the five remnants, all with zero observations.
SELECT station_id, is_active, verified
  FROM iot_nodes
 WHERE station_id IN ('NODE-490A4BB4','NODE-4DB8D960','NODE-B732C1CA',
                      'NODE-CA2E0002','NODE-CA3E0003');
SELECT node_id, count(*) FROM sensor_observations
 WHERE node_id IN ('NODE-490A4BB4','NODE-4DB8D960','NODE-B732C1CA',
                   'NODE-CA2E0002','NODE-CA3E0003')
 GROUP BY 1;  -- expect zero rows

DELETE FROM iot_nodes
 WHERE station_id IN ('NODE-490A4BB4','NODE-4DB8D960','NODE-B732C1CA',
                      'NODE-CA2E0002','NODE-CA3E0003');
-- Safety gate 2: exactly 5 deleted, sole operational node untouched.
-- (Check row count = 5 affected; then:)
SELECT station_id, is_active, verified FROM iot_nodes ORDER BY 1;
-- expect exactly one row: NODE-52960B47, t, t.
-- If either gate fails: ROLLBACK; else: COMMIT.
```

Post-commit verification: `NODE-52960B47` heartbeat continues; healthz
`database=ok`; no application restart is required (node rows are read per
verification, and unknown IDs are a handled path).

## 4. Execution result (2026-09-28 UTC, owner-approved)

- Executed as a single atomic `DO` block with all gates as `RAISE EXCEPTION`
  guards: remnants-zero-observations, exactly-5-deleted, exactly-1-remaining,
  sole survivor active+verified. Result `DO` with no error = all gates
  passed, committed atomically. No rollback was needed.
- Post-verification: `iot_nodes` holds exactly one row (`NODE-52960B47`,
  active, verified); `sensor_observations` still 122 rows, all
  `NODE-52960B47`; healthz `ok/ok/ok`; all containers healthy; no restart
  was performed or required.
- No sensor observations, event history, credentials, or firmware were
  modified. Nothing committed or pushed.
