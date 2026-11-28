# EEW Owner Decisions

**Status:** ACTIVE  
**Authority:** this is an execution-layer decision index. Final decisions remain recorded
in [docs/DECISIONS.md](../../DECISIONS.md) with a `D-xxx` number.

Only two owner decisions are open. Settled architecture constraints are **not** decisions;
see [00-control.md](00-control.md#2-settled-architecture-constraints).

## Decision index

| ID | Question | Status | Blocks |
|---|---|---|---|
| [EEW-D-01](#eew-d-01) | Approve production `PRELIM_EARLY_WARNING_VALIDITY_MS` under DPE-6 | `APPROVED — 30000 ms` ([D-045](../../DECISIONS.md#d-045--production-admin-prelim-validity-30000-ms-and-staged-d-044-commitcompose-authorization-2026-11-28)) | `EEW-T-01` stage 3 (cleared) |
| [EEW-D-02](#eew-d-02) | Authorize committing/deploying D-044, compose pass-through, and controlled activation | `APPROVED — Staged local commit, compose pass-through, and isolated E2E` ([D-045](../../DECISIONS.md#d-045--production-admin-prelim-validity-30000-ms-and-staged-d-044-commitcompose-authorization-2026-11-28)) | `EEW-T-01` stages 4–6 (VPS deploy gated for CP-7) |

---

## EEW-D-01

**Question:** What production `PRELIM_EARLY_WARNING_VALIDITY_MS` value is approved under
DPE-6?

- **Objective:** OBJ-1
- **Owner:** QuakeAlert project owner
- **Status:** `APPROVED — 30000 ms` (2026-11-28, Option A; recorded as `D-045` in `docs/DECISIONS.md` from `EEW-M-07` `prov-lead` max `18416 ms` + `EEW-M-05` FCM `~2000 ms`)
- **Evidence:** [EEW-E-01](10-evidence.md#eew-e-01)
- **Blocks:** [EEW-T-01](20-tasks.md#eew-t-01) stage 3; therefore the whole activation task
- **Decision record:** DPE-6 draft in
  [docs/planning/provisional-warning/01-decision-draft-e2.md](../provisional-warning/01-decision-draft-e2.md);
  final D-number to be recorded in `docs/DECISIONS.md` when adopted

**Options:**

- **A — Approve a measured value.** Owner supplies an explicit positive duration from the
  DPE-6 evidence. No placeholder is promoted.
- **B — Keep production PRELIM disabled.** The current fail-closed behavior remains.
- **C — Defer or reject.** Record the reason; production PRELIM remains off.

**Why this is a real owner decision:** No approved production validity exists. The code is
fail-closed and must not silently use the 90-second test placeholder.

**Constraints:**

- Do not invent a value.
- Do not use `PRELIM_EARLY_WARNING_VALIDITY_MS` from a test placeholder.
- Activation remains blocked until the value is recorded here and in the authoritative
  decision record.

---

## EEW-D-02

**Question:** Does the owner authorize committing/deploying the reviewed D-044 source,
adding production compose pass-through, and activating production PRELIM after validation?

- **Objective:** OBJ-1
- **Owner:** QuakeAlert project owner
- **Status:** `APPROVED — Staged local commit, compose pass-through (default OFF), and isolated E2E (EEW-T-06)` (2026-11-28, `D-045`; VPS push/deploy remains gated for CP-7)
- **Evidence:** [EEW-E-01](10-evidence.md#eew-e-01)
- **Blocks:** [EEW-T-01](20-tasks.md#eew-t-01) stages 4–6
- **Decision record:** D-044 in [docs/DECISIONS.md](../../DECISIONS.md) records the
  architecture; this authorization is an execution gate, not a reopening of D-044

**Options:**

- **A — Authorize staged execution.** Commit only the reviewed D-044 path/tests, deploy
  inert code with flags unset, add compose pass-through, then activate only after
  `EEW-D-01`, source review, code/config validation, and controlled validation.
- **B — Authorize commit/deploy only, not activation.** Deploy inert; keep production
  PRELIM disabled until a later activation approval.
- **C — Defer or reject.** No commit/deploy/activation; current production remains
  unchanged.

**Why this is a real owner decision:** Production deployment and user-facing activation
are outside engineering self-approval. This planning system does not authorize either.

**Constraints:**

- No public audience test or real-user notification.
- Activation must be reversible by removing the enable flag.
- Do not combine this with changes to thresholds, audience, FINAL criteria, firmware, or
  unrelated source.
- Record the eventual decision in `docs/DECISIONS.md` and link it here.

---

## Explicitly not decisions

The following are settled constraints and must not be reopened:

- PRELIM uses the existing full-alarm mechanism.
- PRELIM remains `UNCONFIRMED` until existing FINAL criteria are met.
- PRELIM-to-FINAL updates the same notification.
- Existing event lifecycle and notification infrastructure are reused.
- No new audience/radius system.
- Existing Regular Node multi-node confirmation criteria remain unchanged.
- ESP32 detection algorithms are outside the current scope.
- Current single-Admin deployment is intentional.
- The WS/FCM audience difference is documented as
  [EEW-E-06](10-evidence.md#eew-e-06); it is not an owner decision and not an active
  redesign task.