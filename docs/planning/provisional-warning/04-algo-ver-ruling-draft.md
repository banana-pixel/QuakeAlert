# 04 — `algo_ver` + emission-rows taxonomy ruling DRAFT (governance, no change today)

- File posture: answers the last two governance items doc 12 #6 lists before E2 could live: what `algo_ver` becomes, and what an emission row for a provisional dispatch must look like for every existing replay/metric tool. Drafts here do not alter `docs/DECISIONS.md`.

## 1. `algo_ver`: three options, one recommendation

Where eligibility MEANING changes, `algo_ver` (compile-time constant, stored on rows + emissions) must change too — otherwise historical analysis lies by comparing populations under one label. E2's wrinkle: IF DPE-2a (provisional bar == FINAL floor) holds, the eligibility FORMULA is untouched — the same snapshot is evaluated twice at two instants.

| Option | Meaning | Effect on comparability tooling | Verdict |
| --- | --- | --- | --- |
| V6 (next bump) | every stored eligibility row gets a new label | `scripts/admin_floor_sweep` release-comparison joins break ONE TIME; tables re-recorded | honest but heavy; only needed if a FORMULA change ships with E2 |
| admin-local version (e.g. `algo_ver` stays, dispatch records `policy=E2` column) | eligibility rows unchanged; the PROVENANCE of a new behavior lives on emissions | zero break to eligibility replays; requires the emission-row discipline in §2 | **RECOMMENDATION**, conditional on DPE-2a |
| comparability case (no new marker anywhere) | rejected | every tool silently mixes classes | rejected — exactly the lying-this-ruling exists to prevent |

- The ruling the owner would adopt encodes: ELIGIBILITY unchanged ⇒ `algo_ver` unchanged; eligibility (formula, bar set, or veto relaxation in the stored path) ever changes ⇒ V6 mandatory. Any future split-bar (DPE-2b) IS an eligibility-meaning change and re-opens this ruling automatically.

## 2. `alert_emissions` rows: the taxonomy question (must be answered IN the same decision)

A provisional emission is a NEW row class. Honest options:

1. **`status` value `PROVISIONAL`** (VARCHAR(20), no constraint exists today; additive enum for analysts): replay/metric tools that aggregate `status='CONFIRMED'` rows keep meaning CONFIRMED; nothing counts provisional as confirmed accidentally. Old tooling that assumed only CONFIRMED|ADVISORY fail LOUD (unknown status vs silent miscount) — the acceptable direction.
2. Keep `status='CONFIRMED'` + marker in a free column: rejected — a provisional emission carrying "CONFIRMED" is a lie near the decision path, and dedupe/withdrawal tooling keys on status.

Related row-level obligations (each needs its own line in the decision text): `event_id` NOT NULL for provisional rows (they persist an identity so the DPE-5 withdrawal has a key — distinct from today's advisory rows where `event_id` NULL is the norm); `decided_at` = the PRELIM-edge instant with the same clock-honesty rules as today; `node_count`/`centroid` honestly describe the snapshot evaluated (1 node, PRELIM centroid).

## 3. Definitions the decision text must cite (audit trail)

- `algo_ver` today: compile-time constant read by replay tooling + `GetAdminNodeStatus`-adjacent paths (V5 on record).
- version gap: doc 03/R-008 identified the exact hazard this ruling closes.
- comparability precedent: D-013 operator-asserted params printed first; every tool prints `algo_ver`; sweeps keyed on it (R-029/R-031 runsheets).
