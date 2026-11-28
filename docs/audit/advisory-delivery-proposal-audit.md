# Audit: Proposed FCM Advisory Delivery (Two-Tier) — Read-Only Verdict

- **Mode:** read-only audit; no code, config, DB, firmware, deployment, or doc changes made for this audit.
- **HEAD:** `a225b8e`. Working tree verified clean of warning-path changes (only pre-existing planning-docs mods).
- **Baseline:** `docs/audit/warning-delivery-taxonomy.md` (written at same HEAD; re-verified, no drift).
- **Evidence tags:** VERIFIED = `file:line` observed; INFERRED = reasoning stated; UNKNOWN = none remaining (all items resolved to evidence).

---

## 1. Verdict: **go-with-changes — no-go as specified**

The proposal is technically feasible but, as written, contradicts four accepted decisions (D-009, D-036, D-040, D-043) and one explicitly blocked question (U-001, whose header forbids resolution by implementation). It is also unmeasurable as specified (no backtestable FCM-advisory frequency exists). Restructured into the phased, decision-first form in §6 it becomes a go.

---

## 2. Findings table

| ID | Area | Sev | Tag | File:line | Description |
|---|---|---|---|---|---|
| F1 | F | **blocker** | VERIFIED `docs/DECISIONS.md:1177-1183` + `ROADMAP.md:440-445` | Item 1 (FCM advisory push) directly resolves U-001, whose text **forbids resolution by implementation** and **blocks any delivery-behaviour change**. Owner decision required first; code cannot precede it. |
| F2 | F | **blocker** | VERIFIED `docs/DECISIONS.md:113-118` | Item 1 contradicts D-009 ("never trigger a push notification" for unconfirmed) — needs formal amendment, not reinterpretation. |
| F3 | F | high | VERIFIED `server/internal/dispatch/dispatcher.go:193-205` | Legacy rollback path **already** pushes advisories at HIGH. Proposal item 1 without removing/gating it creates two live FCM-advisory paths (legacy unconditional + new targeted) — double-send surface. Must be fenced or removed, not reused (verified unsafe: national fallback, NULL identity, timer conflict). |
| F4 | A/F | high | VERIFIED `server/internal/event/emit.go:140-144`; `server/internal/dispatch/event_frame.go:45-60` | Advisory `push` originates in `FrameFor`, not dispatch. Flip must be conditional (admin-eligible/prelim) or the 200km/severe/topic fallback logic in `dispatchFCM` (`dispatcher.go:243-298`) will nationalize single-node advisories. |
| F5 | A | high | VERIFIED `server/internal/dispatch/fcm.go:128-145` | Envelope has **no TTL/collapse/TTL keys** — item 3's collapse key and item 8's short TTL are new contract fields (D-001 contract-first), not tuning of existing ones. |
| F6 | B | high | VERIFIED `AlertRaiser.kt:75`, `BackgroundAlertBridge.kt:103-112`, `WarningViewModel.kt:455-467` | Triple client gates must each be rewritten (drop→notify, empty→notify, banner-only→notification); siren paths must be re-proven unreachable — the dangerous direction (any one missed = siren-capable advisory). |
| F7 | B | high | VERIFIED test files in §3 | 4 test files pin blank-id/no-promotion/dedup invariants and **must** be rewritten; `AlertRaiser:75`/VM-guard have zero direct JVM pins (comments only) — the riskiest gate is the least tested. |
| F8 | C | high | VERIFIED grep: zero `getCollapseKey` in android/; `AlertDedup.kt:77-78` key `TYPE:id` | No client collapse handling exists; same-ID update needs non-blank `event_id` + revision compare — contradicts `WsAlertMessage` empty-id KDoc + 3 mapper tests. Orphan risk: process-death clears in-memory dedup/board (documented limitation), RESOLVED-clear races a repeated advisory, blank-id advisories can't be cancelled per-event. |
| F9 | D | high | VERIFIED `store.go:675-715` (2000 cap nearest-first, 60-day trim); `dispatcher.go:452-482` (16-way, no retry) | 200km advisory inherits silent truncation + stale-token waste (24/2 observed twice); no retry means timeout = silent drop. Per-device rate limiting has **zero** server state today (only REST/chat limiters exist). |
| F10 | E | high | VERIFIED ledger schema + replay tooling exist; per-device FCM state, token history, heartbeat history, device FG/BG state all absent | Tracker-decision backtest: YES read-only. FCM-advisory frequency/rate-limit backtest: **NO** — unmeasurable as specified. Fleet is single-node; CONFIRMED unreachable; advisory denominator = UNCONFIRMED advisories only. |
| F11 | F | medium | VERIFIED `admin_node.go:256-261,280-290`; `ledger/writer.go:48-56` | Admin-20km advisory reusing `TOKENS_RADIUS_20KM` conflates alarm vs advisory in ledger; `trusted_local` must stay unset; `localAlarmed` must stay untouched or D-040 falsely owes all-clear. Needs new audience value (>24ch needs migration) or discriminator column. |
| F12 | G | medium | VERIFIED channel early-return pattern ×3; `AlertPresentationHealth` diagnostic-only | User-demoted advisory channel is undetectable-for-repair (detect yes, repair no); POST-denied = silent nothing; Doze/OEM deferral unprovable statically. |
| F13 | H | medium | VERIFIED `DecidedAt/DeliveryAt/created_at` exist; FCM message-id, per-token finish, client receive/display/siren timestamps all absent | Lead-time proof needs new client→server telemetry + optional message-id column; `setLastAlert.atMs` is the only reusable anchor. |
| F14 | F | medium | VERIFIED M1–M5 still present (rechecked §4) | Proposal **worsens M1** (more advisories × empty-id confusion), **M3** (exception becomes rule), **M5** (flatly contradicts UNCONFIRMED prose); neutral on M4; M2 worsens only if advisory touches `trusted_local`. |

---

## 3. Invariant analysis

- **Before:** "advisory never wakes the phone" — pinned by D-009 text, D10 comments (`emit.go:141`, `event_frame.go:23`), triple client gates, 7+ tests, contract prose (`alert_payload.json:47,91`).
- **After (proposed):** "advisory never sirens and never uses FSI" — strictly weaker; permits background wake + heads-up/sound for unconfirmed tremors.
- **What must change to hold the weaker invariant:** every siren/FSI call site must be re-proven unreachable from advisory frames (`WarningActivity:85,146`, `WarningViewModel:583,621`, bridge `157-162`), plus the FCM→`WarningActivity.intent` `PendingIntent` path (no type check at `WarningActivity:310-330` — any extras start siren). The 4 test files must be rewritten to the new invariant; the currently-untested `AlertRaiser:75`/VM-guard rewrites carry the highest regression risk.

---

## 4. Required decision/doc amendments

- **U-001:** resolve first (background tier exists? priority? silence? reliability evidence?). Blocks everything per its own text.
- **D-009:** amend never-push → defined advisory tier (audience, priority, silence, all-clear debt).
- **D-036:** 20 km is ALERT-only today; admin advisory needs explicit scope.
- **D-040:** advisory all-clear debt undefined (item 4 proposes one — new obligation, needs acceptance).
- **D-043:** background clause + no-`trusted_local` scope must be revisited for the 20 km variant.
- **D-007/D-006:** separate advisory threshold must stay compile-time + `algo_ver` treatment.
- **D-001/contract-first:** `alert_payload.json` (M5 prose, TTL/collapse fields), OpenAPI, `CLIENT_SPEC.md:218-222`, CURRENT_STATE delivery table, Android triple-gate comments.
- **M1–M5:** M1/M3/M5 require prose rewrites under D-001 (worsened by proposal); M2 needs relabel if advisory nears `trusted_local`; M4 neutral with citation hygiene.

---

## 5. Risks and open questions for the owner

1. Do you accept background wake + sound for *unconfirmed* single-node tremors (the S4 alarm-grade-evidence reversal)?
2. What is the advisory all-clear debt (item 4 proposes D-040-like obligation — accept?)?
3. Acceptable false-warning rate and who monitors it (D-038-style reversal criteria)?
4. 20 km vs 200 km vs national for advisories — and the guardrails for the `NodeCount==2` national-fallback trap?
5. Rate-limit state: server-side per-device table (new state) or client-side (unenforceable)?
6. Collapse/update semantics on revision regression and process death?
7. Is per-token 200 km fan-out latency acceptable at fleet scale (16-way, no retry)?
8. Token hygiene (24/2 stale repeatedly) — prune before widening audience?

---

## 6. Suggested phasing

- **Phase 0 (measurement gate, no behavior change):** per-hop timestamp instrumentation (server message-id + client receive/post/siren stamps) + BigQuery `priorityLowered` review + A56 test matrix. Nothing here needs a decision beyond instrumentation approval.
- **Phase 1 (smallest safe step):** admin-only, 20 km, WS-visible-today clients first — i.e., ship the *logging/observation* of who would receive, without FCM push (dry-run audience computation + ledger rows). Gate: measured candidate frequency + token liveness.
- **Phase 2 (expansion):** FCM advisory push behind the Phase-1 evidence, only after U-001/D-009/D-040 amendments are recorded and the 4 test files + triple gates are rewritten to the weaker invariant with green suites.
- Between phases: backtest via replay harness (tracker decisions, read-only — feasible) + live A/B on drill topic.

---

*Working tree untouched by this audit (only pre-existing planning-docs mods, verified no server/android/contract diff); no commits, pushes, deploys, or production contact.*
