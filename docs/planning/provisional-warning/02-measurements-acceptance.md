# 02 — Measurements owed + adapted acceptance criteria (posture: INSUFFICIENT EVIDENCE today)

- File posture: the acceptance ledger for a future E2 decision. Nothing here is met; the point of the file is that when the owner's run-sheets land, each item below flips with a citation — no re-derivation needed.
- Sources: doc 12 "Missing measurements 1–8" and conclusion #5; doc 13 gate a–g; doc 10 §1 criteria (adaptation called for here in item 3.7); statuses cite the newest fact on record.

## 1. The eight measurements — status after the 2026-10-18 instrumentation phase

| # | Measurement (doc 12) | Serves | Status today | Where it comes from |
| --- | --- | --- | --- | --- |
| 1 | true sample rate | re-scale all STA/LTA constants | MEASURED on the bench unit (≈100.03 Hz, 7 windows, R-013; contradiction with repo source resolved R-029/R-030; INT_RATE diag still not merged to repo) | doc 17 §2 re-run protocol |
| 2 | trigger→PRELIM wall (incl. publish) | DPE-6 validity sizing | TOOL SHIPPED + production run OWED (`prelim_walltime` p50/p95; demo evidence valid only for the tool path) | evidence README runbook (operator) |
| 3 | ingest attempt-1 distribution | server share honesty | TOOL SHIPPED + production run OWED (ingest series attempt-1) | same runbook |
| 4 | intra-event crossing instants + bar window occupancy | DPE-2/FP cell growth | PARTIAL — bar-window occupancy (P vs later) ships in the tool; the TRUE instant remains UNLOGGED (F-04) and needs doc 13 D1 approval | doc 13 §4 D1 |
| 5 | heartbeat continuity through events | DPE-4 withdrawal trigger reliability | NOT STARTED (method exists) | doc 13 §1 M5 |
| 6 | audible tail + in-use/locked | DPE-6 validity floor | INSTRUMENT SHIPPED (stamped chain: frame → gate → posted → FS → siren) — M7 captures NOT YET taken | doc 17 §5 drill matrix |
| 7 | false-positive context at candidate bar | DPE-2 correctness | EMPTY (doc 08 §2 rows) + STOP-margins re-derived (doc 17 §3; owner must adopt) | doc 17 §3 |
| 8 | mount transfer curve | solar/PGA diagnostics context L0 | NOT STARTED (protocol exists) | doc 17 §4 |

## 2. Acceptance criteria for the E2 decision (adaptation of doc 13 §6 gate + doc 10 §1)

ALL must be green (each flipped with an evidence path, never a rate claimed from n<...):

1. **(M1)** measured rate re-affirmed on the repo-merged build after any firmware change; any drift-out-of-tolerance → constants re-derived BEFORE the decision.
2. **(M3/tool)** `prelim_walltime` production run over ≥ all UNCONFIRMED windows on the admin node + the latest CONFIRMED windows, ALL caveats attached (two clocks stated separately; F-04 unresolvable; denominators thin S5/S9).
3. **(battery)** doc 11-A battery classes run under doc 17 §3 adopted stop values; every executed class fills a doc `08-safety` §2 row; zero ≥provisional-bar environmental wrist events (any hit ⇒ battery verdict: candidate bar falsified or revised — never accepted).
4. **(M2/D1)** EITHER the crossing-instant logger approved+run (growth curve real) OR the owner records a signed residual UNKNOWN acceptance per doc 12 (the "owner formally accepts the residual" path) — an unsigned acceptance does not count.
5. **(M5)** continuity baseline captured through ≥1 full event window; heartbeat was never the limiter — OR the withdrawal design (DPE-4) explicitly handles the stale-heartbeat-at-FINAL silent-kill case.
6. **(M7)** audible-tail captured from the stamped chain over the drill matrix (locked/in-use/killed), vendor count stated on every claim.
7. **(replay matrix)** bar-ring + eligibility tables populated for 60/80/100/120/140/160 at BOTH instants with all seven gates and their as-recorded (never invented) heartbeat columns.
8. **(criteria)** owner re-states T_min, FP window/counts, robustness threshold in doc `10-decision.md` §1-adapted form — PROPOSED→ACCEPTED — before any implementation branch.
9. **(no-compounding)** floor change (Problem 1) and provisional bar (Problem 2) decided in separate review turns unless the joint FP table proves both simultaneously (doc 12 #4).

## 3. Verdict-box (fill on each run)

| Run | Date | Evidence path | Item | Outcome | Verdict lines superseded |
| --- | --- | --- | --- | --- | --- |

(currently empty — deliberate.)
