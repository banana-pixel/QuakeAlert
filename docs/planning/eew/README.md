# EEW Implementation System — Entry Point

**Status:** ACTIVE  
**Owner:** QuakeAlert project owner  
**Planning date:** 2026-11-02  
**Scope:** execution and coordination for two EEW objectives only

This directory is the Markdown-first, Git-native execution layer for the current
QuakeAlert Earthquake Early Warning work. It links evidence, tasks, owner decisions,
measurements, and validation records with stable IDs.

It does **not** replace the project's authoritative documents:

- [docs/DECISIONS.md](../../DECISIONS.md) — finalized decisions and D-numbers.
- [docs/audit/FINDING_LEDGER.md](../../audit/FINDING_LEDGER.md) — accepted audit findings.
- [docs/CURRENT_STATE.md](../../CURRENT_STATE.md) — current project/deployment state.

If this system and an authoritative document disagree, the authoritative document wins.
Record the discrepancy; do not silently reconcile it here.

## Objectives

| ID | Objective |
|---|---|
| `OBJ-1` | Admin Node PRELIM warning: deliver eligible warnings as early as possible without waiting for Regular Node multi-node confirmation. |
| `OBJ-2` | Regular Node warning optimization: reduce unnecessary warning-delivery latency in the existing pipeline. |

Architectural direction: **Earthquake Early Warning**, not post-earthquake reporting.

## Read order for every AI coding session

1. Read this file.
2. Read [00-control.md](00-control.md), especially the settled constraints and baselines.
3. Identify the assigned task ID in [20-tasks.md](20-tasks.md).
4. Read only the evidence, decisions, measurements, and validation records linked from
   that task.
5. Verify important source references against the current repository state.
6. Respect the task's implementation boundaries and the settled architecture constraints.
7. Do not change project-owner decisions.
8. Do not perform unrelated refactoring or scope expansion.
9. Implement only the assigned task.
10. Update the task record after implementation.
11. Record actual test results and validation evidence; never invent results.
12. Mark incomplete or unverified work honestly.
13. Stop and request owner approval if a new architectural, production, contract, or
    audience decision becomes necessary.

A new session must be able to resume from these files without the prior conversation.

## File index

| File | Purpose |
|---|---|
| [README.md](README.md) | Entry point, objectives, AI execution protocol, index. |
| [00-control.md](00-control.md) | Scope, settled constraints, authority boundary, baselines, status/evidence definitions, maintenance rules. |
| [10-evidence.md](10-evidence.md) | Evidence register; one stable record per verified, reported, deferred, or unknown claim. |
| [20-tasks.md](20-tasks.md) | Active backlog and detailed task records. |
| [30-decisions.md](30-decisions.md) | Two owner decisions only; settled architecture is not reopened. |
| [40-measurements.md](40-measurements.md) | Existing-metric measurement register; `UNKNOWN`/`OWED` are valid. |
| [50-validation.md](50-validation.md) | Validation records: commands, environments, expected/actual results, links. |
| [60-t04-device-procedure.md](60-t04-device-procedure.md) | Device validation procedure for EEW-T-04 via the T-09 harness: prerequisites, invocation, test matrix, pass/fail criteria. |
| [70-device-test-checkpoints.md](70-device-test-checkpoints.md) | Durable, append-only ledger of every T-04 device test checkpoint, its evidence, validity, and repeat reasons. |

## Current execution snapshot

| Item | State |
|---|---|
| `EEW-T-01` production activation | `BLOCKED` by `EEW-D-01` and `EEW-D-02`; no production deployment or activation authorized. |
| `EEW-T-02` Admin edge ownership | `VERIFIED`; corrected ack/dispatch boundary, focused race tests passed, not committed. |
| `EEW-T-03` PRELIM ordering | `VERIFIED`; local race tests passed, not committed. |
| `EEW-T-04` Android dedup/update | `IMPLEMENTED`; same-revision PRELIM→FINAL admitted, gate-before-dedup in all raise paths, unit/lint/assemble passed; foreground device slice now covers D1 card update, D5, D6 (`PASS`), D8/D11 `PARTIAL`; background/notification/full-screen/process-death still owed. |
| `EEW-T-05` hot-path node lookup | `VERIFIED`; secret+location now one `iot_nodes` read, trigger path 3→2 synchronous DB operations, tests/build/vet pass, not committed. |
| `EEW-T-06` controlled Admin PRELIM validation | `BLOCKED` by T-01–T-04. |
| `EEW-T-07` baseline measurements | `APPROVED`; no new observability subsystem. |
| `EEW-T-08` emission ledger status | `VERIFIED`; UNCONFIRMED `TypeAlert` now records `ADVISORY`, CONFIRMED/terminal mappings unchanged, tests passed, not committed. |
| `EEW-T-09` T-04 device harness | `IMPLEMENTED`; WS-only fixed-scenario tool with automated unit/race tests passed; three foreground device runs recorded (expired, PRELIM, full foreground sequence); background matrix pending per [60-t04-device-procedure.md](60-t04-device-procedure.md). |

`EEW-T-02`, `EEW-T-03`, `EEW-T-05`, and `EEW-T-08` are `VERIFIED`; `EEW-T-04` is
`IMPLEMENTED` with a partial foreground device result (D1 card update, D5, D6 pass;
D8/D11 partial; background and full-screen scenarios blocked on device power) and the
broader device check still pending; `EEW-T-09` is `IMPLEMENTED` with the foreground
scenarios recorded and the background matrix pending; all other tasks remain unstarted
or blocked.

## Links that must not be duplicated

- Full constraints: [00-control.md](00-control.md#2-settled-architecture-constraints)
- Owner decisions: [30-decisions.md](30-decisions.md)
- Task details: [20-tasks.md](20-tasks.md)
- Evidence details: [10-evidence.md](10-evidence.md)
- Measurement status: [40-measurements.md](40-measurements.md)
- Validation status: [50-validation.md](50-validation.md)

## Completion and update rules

- Stable IDs are never reused.
- Update the existing record instead of creating a duplicate.
- One record per evidence claim, task, decision, measurement, or validation run.
- Preserve historical decisions and validation results; supersede with a new dated entry
  rather than rewriting history.
- Keep records concise and independently understandable.
- Record commit and working-tree context when collecting evidence.
- Link related records with relative Markdown links.
- Do not create a new active task from a deferred hypothesis without new evidence and
  project-owner approval.