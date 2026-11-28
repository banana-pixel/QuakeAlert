# 05 — sequencing, activation and rollback DRAFT (posture: none of it starts on its own)

- File posture: the deployment/shutdown story the owner adopts WITH the decision, not before. No step here authorizes itself; every step names the human gate it waits for.

## 1. Adoption sequence (each step's gate)

| # | Step | Gate BEFORE it may run |
| --- | --- | --- |
| 1 | Owner adopts doc 17 §3 stop table + the ≥60-band option + D1 approval decision | owner, in review turn — no evidence yet needed |
| 2 | Batteries/replays per doc 17 + evidence phase; `prelim_walltime` production run | VPS read-only re-authorization (M1′/M6′ safeguards precedent) |
| 3 | Criteria adaptation PROPOSED→ACCEPTED (doc 10 §1 form) + `02` §2 checklist assembled | owner, with evidence bundle |
| 4 | Decision turn: adopt/amend/reject `01` + `03` + `04` (D-numbers minted HERE, not before) | owner |
| 5 | Contract addendum merge (inert; server emits nothing, clients unchanged) | adopted decision from step 4 |
| 6 | Server implementation PR with `01` DPEs exactly as adopted; device-side NO change required for correct old-build semantics (03 §3) | code review against the adopted text |
| 7 | Shadow mode: decision-path logging-only provisional evaluations (D-019-style lines, no dispatch) run ≥ one event window | S1 discipline check in review + owner go |
| 8 | Deployment (normal deploy discipline: rollback state recorded first, migrations verified no-op count) | owner deploy authorization (D-042 pattern) |
| 9 | Post-deploy: activation-record repair note (R-009/R-028 tension) — D-036/D-039 activation history gets a filed correction | documentation turn |
| 10 | Natural-event verification, same rule family as D-040's pending e2e (never manufactured) | patience, honesty |

## 2. Rollback story (each level returns to a working FINAL-only world)

| Level | Trigger | Rollback action | Client-world after |
| --- | --- | --- | --- |
| L0 | draft rejected / criteria unmet | nothing deployed; package stays DRAFT | unchanged |
| L1 | addendum merged only (steps 4–6) | revert the contract commits | wire back to pre-E2 bytes; clients never had behavior to lose |
| L2 | server flag off after shadow | disable > rebuild > up | FINAL-only again; shadow rows are research rows |
| L3 | live E2 misbehaving | D-numbered disable + redeploy FINAL-only build | provisional STOPs; withdrawal discipline (DPE-5) still applies to EVERY provisional already dispatched — the FINAL rollback build MUST carry the DPE-5 withdrawal for any provisional emitted in its window (recorded in the activation record) |

## 3. Guard interactions (checked, not renegotiated here)

- **S1/S6 (decision path, no IO):** the PRELIM-edge evaluation runs on the snapshot the PRELIM row ALREADY has; the only new I/O on the path is the same emission-ledger write class FINAL already performs; the DPE-4 FINAL re-evaluation consumes no blocking I/O beyond what the FINAL edge already holds. Anything the gate needs that the row lacks (heartbeat age!) is read the way the FINAL edge reads it today — the mismatch case is DPE-4's explicit withdrawal trigger, which the criteria item 5 forces to be measured (M5) rather than assumed.
- **D-003/D-037 (exactly-once, no-bump):** DPE-3 keeps both edges' statuses independent; no revision bump ever carries the provisional prefix alone.
- **D-040 (all-clear asymmetry):** DPE-5 is the same defect-class closure extended to provisional — one rule, two edges.
- **S2 (fleet = 1):** the provisional path never claims separation; `trusted_local` stays single-station authority; believable scale statements unchanged.
- **Honesty floors (S5/S9):** no rate claim enters adoption; `02` §2 items assemble cell counts only.

## 4. What would make the owner REJECT the package outright (recorded plainly)

1. Any battery row ≥ candidate provisional bar under doc 17 §3 rules before adoption.
2. The standing architectural nulls: crossing instants (F-04) with no approved D1 AND no recorded residual acceptance.
3. Client-change requirement creep (if implementation needs an Android behavior change to be safe, DPE-8's premise is broken and the architecture needs re-review, not more protocol).
