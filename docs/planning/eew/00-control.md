# EEW Control and Scope

**Status:** ACTIVE  
**Planning date:** 2026-11-02  
**Authority:** execution layer; does not replace `docs/DECISIONS.md`,
`docs/audit/FINDING_LEDGER.md`, or `docs/CURRENT_STATE.md`.

## 1. Scope

This system covers exactly two objectives:

| ID | Objective | Success direction |
|---|---|---|
| `OBJ-1` | Admin Node PRELIM warning | Eligible Admin PRELIM evidence reaches the existing full-alarm path as early as possible without waiting for Regular Node multi-node confirmation. |
| `OBJ-2` | Regular Node warning optimization | Remove unnecessary warning-delivery latency without changing detection or FINAL confirmation criteria. |

## 2. Settled architecture constraints

These are **not open owner decisions**. Do not reopen them or create decision records
for them.

- PRELIM uses the existing full-alarm mechanism.
- PRELIM remains `UNCONFIRMED` until the existing FINAL confirmation criteria are met.
- PRELIM-to-FINAL updates the same notification.
- Existing event lifecycle and notification infrastructure are reused.
- No new audience or radius system is introduced.
- Existing Regular Node multi-node confirmation criteria remain unchanged.
- ESP32 detection algorithms are outside the current scope.
- Current single-Admin deployment is intentional.
- Existing duplicate and stale-frame protection on Android must be preserved.
- Production deployment, activation, and real-user notifications require explicit
  owner authorization outside this planning system.

### Non-goals

- Changing `MinPGAGal`, `MinNodesConfirmed`, independence cells, attach radius, or event
  lifecycle rules.
- Firmware/sensor changes.
- Multi-admin support.
- Dashboard, mapping, or unrelated UI work.
- A new observability subsystem.
- A new FCM/WebSocket audience-selection mechanism.
- Rewriting authoritative project documents.

## 3. Baselines

Record baselines separately. Do not treat one as a substitute for another.

| Baseline | Value | Context |
|---|---|---|
| **Audit baseline** | `0f6497c` plus uncommitted working-tree changes | Source code and tests inspected during the focused EEW audit. The working tree contains D-044 and Android logging changes that are not in `HEAD`. |
| **Implementation baseline** | Current working tree; not a clean commit | Any implementation must begin from the owner-approved implementation baseline and verify the tree before editing. Do not assume `HEAD` contains D-044. |
| **Deployment baseline** | `7464586` | Read-only production checks on 2026-10-27 UTC: `EVENT_TRACKER_ENABLED=true`; `PRELIM_EARLY_WARNING_BROADCAST` unset; `PRELIM_TEST_WARNING` unset/empty; deployed binary does not contain the D-044 production-PRELIM sender. |
| **Planning baseline** | This directory, created 2026-11-02 | No application source, production configuration, or running service was changed by creating this system. |

Before an agent edits code, it must record the actual `git rev-parse HEAD`,
`git status --short`, and relevant dirty paths in the task's completion/validation
evidence. If the tree differs from the implementation baseline, stop and reconcile
scope with the owner or the assigned task owner.

## 4. Authority and source-of-truth boundary

| Source | Authority | How this system uses it |
|---|---|---|
| `docs/DECISIONS.md` | Finalized project decisions and D-numbers | Link to decision records; do not restate or alter them. |
| `docs/audit/FINDING_LEDGER.md` | Append-only accepted audit findings | Link evidence IDs to accepted findings; do not overwrite or rewrite entries. |
| `docs/CURRENT_STATE.md` | Current implementation/deployment state | Use as context; verify live claims read-only when a task depends on them. |
| `contracts/` | Public API/MQTT/FCM contract | Source of truth for wire behavior; do not change without separate approval. |
| Source code and tests | Actual behavior | Verify every important claim against current files before acting. |
| This directory | Execution/coordination layer | Tasks, evidence index, decisions pending, measurements, validation records. |

Never claim a finding is independently verified unless the relevant source was inspected
or a test reproduced it. Use the evidence classes below.

## 5. Evidence classes

| Class | Meaning |
|---|---|
| `VERIFIED-SOURCE` | The behavior was directly verified by reading current source code. |
| `VERIFIED-TEST` | The behavior was reproduced by a safe, isolated test. |
| `VERIFIED-PROD-READONLY` | The behavior was observed through read-only production inspection; no production mutation. |
| `REPORTED` | A prior audit/ledger/issue reports it; independent verification may still be owed. |
| `HYPOTHESIS` | Plausible but not established by source or test; not an executable task by itself. |
| `UNKNOWN` | Evidence is unavailable; do not fill the gap with an assumption. |

An evidence row may carry a verified class for the observed behavior while separately
marking a magnitude or operational impact as `HYPOTHESIS` or `UNKNOWN`.

## 6. Task statuses

| Status | Meaning |
|---|---|
| `PROPOSED` | Recorded but not yet accepted into the backlog. |
| `APPROVED` | Accepted backlog item; implementation has not started. |
| `READY` | Prerequisites are satisfied and the task may be assigned. |
| `IN_PROGRESS` | Actively being implemented. |
| `BLOCKED` | Cannot proceed because of a named dependency, owner decision, environment, or evidence gap. |
| `IMPLEMENTED` | Code/documentation change exists; validation is not complete. |
| `VERIFIED` | Required validation evidence is recorded and passing. |
| `CLOSED` | Accepted/merged and no further action is required. |
| `DEFERRED` | Deliberately not active; promotion requires new evidence and owner approval. |

`IMPLEMENTED` and `VERIFIED` are not interchangeable. Only a linked
[validation record](50-validation.md) may support `VERIFIED`.

## 7. Workflow

1. Read [README.md](README.md) and this control file.
2. Locate the assigned task in [20-tasks.md](20-tasks.md).
3. Read only the linked evidence, decisions, measurements, and validation records.
4. Verify the cited source paths against the current working tree.
5. Confirm the task is `APPROVED`/`READY`, not `BLOCKED` or `DEFERRED`.
6. Record the implementation baseline in the task before editing.
7. Implement only the minimum fix and boundaries stated in the task.
8. Run the specified validation; record actual commands, environment, and results.
9. Update task status and completion evidence.
10. If a new decision is needed, stop and add/link an owner decision; do not decide it
    unilaterally.

## 8. Maintenance rules

- Stable IDs are never reused: `EEW-E-*`, `EEW-T-*`, `EEW-D-*`, `EEW-M-*`, `EEW-V-*`.
- Update current status in place; do not create a second record for the same item.
- Preserve historical validation results; supersede with a new dated result rather than
  deleting the old one.
- Link related records with relative Markdown links.
- Keep one row/section per record; avoid duplicated prose across files.
- Do not put secrets, tokens, FCM registration tokens, or production credentials in this
  directory.
- Do not mark a task `VERIFIED` without an actual test or validation result.
- Do not promote a deferred hypothesis without new evidence and owner approval.

## 9. Known limitations of this control file

- Production runtime latency is not established here; see
  [40-measurements.md](40-measurements.md).
- Some audit findings are source-verified but not yet reproduced by dedicated tests; the
  evidence record says so explicitly.
- The production deployment state is a point-in-time read-only observation, not a
  continuous guarantee.
- Android device behavior and FCM/WS delivery under real network conditions remain
  unverified; see [10-evidence.md](10-evidence.md).