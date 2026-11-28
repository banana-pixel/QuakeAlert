# QuakeAlert Warning/Alert Delivery — Complete Audit

- **Scope:** entire warning system (regular + Admin, PRELIM/FINAL, advisory/alert/all-clear, FCM/WS/trusted-local, foreground/background/screen-off).
- **Method:** read-only source verification at HEAD `a225b8e`; no code, config, DB, firmware, deployment, or doc changes made for this audit.
- **Authority note:** where docs and code disagree, §10 lists each mismatch explicitly.

---

## 1. Executive summary

QuakeAlert has exactly **one siren-capable message** (`EARTHQUAKE_ALERT` via FSI-gated `WarningActivity`), **two** transports with opposite wake semantics (FCM HIGH wakes; WS never wakes a dead/background phone by itself), and **three** frame types frozen by D11. Every "warning" below siren grade is either a foreground banner or a silent drop. The D-043 prelim advisory is, by recorded decision and verified implementation, a WS-only banner refresh for connected clients — it cannot and does not reach background phones. Five documentation mismatches found (two stale-prose, one stale label, one legacy-rollback exception, one acknowledged-historical doc); zero code defects found in the traced paths.

---

## 2. Warning/alert matrix

| Trigger / Condition | State | Event Type | Audience | Transport | FCM? | FCM Priority | WebSocket? | Trusted Local? | Foreground | Background | Screen-off | Siren? | FSI? | Banner? | All-clear? | Notes |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| Single obs, peak<16.6 | DETECTED | none | — | — | No | — | No | No | nothing | nothing | nothing | No | No | No | No | `classify.go:17`; ledger row only |
| First obs ≥16.6, <quorum | →UNCONFIRMED rev+1 | ADVISORY | all WS clients | WS only | No (`push=false`) | — | Yes | No | banner nudge if Idle | dropped | dropped | No | No | Yes (Idle only) | — | `emit.go:140-144`; row `AudienceNone` |
| Quorum (≥3 nodes, ≥2 cells ≥5km) | →CONFIRMED rev+1 | ALERT | 200 km tokens else national topic | WS + FCM | Yes async | HIGH | Yes | No | banner→alarm screen+siren if gated-in | FCM wakes→alarm | FCM wakes→FSI→siren (platform-permitting) | **Yes** | Yes (if granted) | Yes | Yes (RESOLVED later) | Only global siren path |
| Admin FINAL, UNCONFIRMED, designated+verified+own FINAL+own PGA≥60+hb≤5m (D-037) | no transition (evidence-only) | ALERT + trusted_local | 20 km tokens only, never topic | WS + FCM | Yes async | HIGH | Yes | **Yes** | same as above (local copy) | same | same | **Yes (20 km)** | Yes | Yes | Yes, token-only (D-040) | `admin_node.go:111-134,184-247` |
| Admin FINAL, any gate fails | no transition | — | — | — | No | — | No | No | nothing | nothing | nothing | No | No | No | No | Fail-closed, silent |
| Admin PRELIM into already-UNCONFIRMED, no own-transition (D-043) | no transition | ADVISORY | all WS clients | WS only | No (`push=false` hardcoded) | — | Yes | **No** | banner refresh if Idle | dropped | dropped | No | No | Yes (Idle only) | No (D-040 owes nothing) | Same id/revision; exactly-once/event |
| Terminal + EverConfirmed | →RESOLVED rev+1 | RESOLVED | alarm audience (200 km/topic) | WS + FCM | Yes | HIGH | Yes | No | stand-down, siren released | clears notification | clears | No (stops siren) | No | stand-down text | Self | `push=EverConfirmed` |
| Terminal, never confirmed, no prior local alarm | →RESOLVED | RESOLVED | WS clients | WS only | No | — | Yes | No | stand-down | dropped | dropped | No | No | conditional | Self | No one was woken |
| Terminal, never confirmed, local alarm owed (D-040) | →RESOLVED | RESOLVED + trusted_local | WS all + 20 km tokens | WS + FCM | Yes | HIGH | Yes | Yes (all-clear only) | stand-down | clears notification | clears | No (stops) | No | stand-down text | Self | Token-only, no fallback |
| Operator broadcast | n/a | ADMIN_BROADCAST | national or regional tokens | WS + FCM | Yes | NORMAL | Yes | No | list row | LOW silent notification | delayed (NORMAL) | No | No | list | n/a | No emission row; regional never falls back |
| Drill (debug only) | n/a | ALERT + is_test | test_alerts topic | WS + FCM | Yes | HIGH | Yes | No | TEST badge + auto-end 60 s | same (debug only) | same | Yes (debug) | Yes | Yes | auto RESOLVED | Release drops at parse; never persisted |
| Legacy rollback (tracker off) advisory | →advisory | ADVISORY | WS + FCM | WS + FCM | Yes | HIGH | Yes | No | banner | **wakes (legacy)** | wakes | No | No | Yes | — | Phase-2 only; contradicts D-009 unless tracker on |
| Tombstone/same-state/below-floor absorbs, sweeps, reconcile-no-op | none | — | — | — | No | — | No | No | nothing | nothing | nothing | No | No | No | — | No frame, no row, no revision |

Non-existent categories (explicit): no PRELIM FCM push; no CONFIRMED WS-only mode; no per-region siren except 20 km trusted-local; no MQTT alert publish (U-006 open); no background advisory delivery (U-001 open).

---

## 3. Regular-node flow

PRELIM (verified, HMAC, dedup) → if peak≥16.6: event created, `DETECTED→UNCONFIRMED rev 1`, **one WS-only advisory**, emission row `NONE`, log row appended. First phone-visible warning = foreground banner only. No FCM, no wake, no siren — ever — until quorum (≥3 nodes, ≥2 cells): `→CONFIRMED` → WS + FCM HIGH (200 km tokens or national topic) → background wake → FSI → siren if gated-in and permitted. FINAL phase alone changes nothing for regular nodes (only admin edge reads phase). Sub-floor peaks: ledger rows only, zero frames.

---

## 4. Admin-node flow

Same as regular, plus two evidence-only edges evaluated async with fresh DB state: **D-037** (first admin FINAL while UNCONFIRMED + 60 gal floor + gates → `ALERT`+`trusted_local`, WS + 20 km FCM HIGH, `localAlarmed` armed, no revision/log); **D-043** (first admin PRELIM while UNCONFIRMED with no own-transition → `ADVISORY`, `push=false`, WS-only, same id/revision, no `trusted_local`, no `localAlarmed`, no floor/final gates). Ineligible evaluations (any gate fails, incl. non-admin contributors) emit nothing. **D-043 is therefore: foreground evidence update only — not background, not FCM, not siren-capable** (verified, not inferred).

---

## 5. Server dispatch analysis

`DispatchEventFrame`: WS broadcast always (all clients, non-blocking) → FCM iff `push` → emission row always (`NONE` with configured-flag when WS-only). Trusted-local: 20 km token-only, never topic even if severe/empty. Fan-out: one HTTP request per token, 16-way parallel, ≤2000 tokens, 60-day idle trim; 10 s ctx/client; **no retry anywhere** (log-and-count). No TTL/collapse/`restricted_package` keys exist. Test-alerts: HIGH to `test_alerts` only + auto RESOLVED in 20 s, never persisted. Broadcasts: NORMAL, no emission rows. Resolve: 90 s timer (CONFIRMED-only in legacy), `push=EverConfirmed` in tracker.

---

## 6. Android client analysis

FCM data-only → `onMessageReceived` (parse → `applicationScope.launch`, returns immediately; `runBlocking` only on broadcast branch) → `AlertRaiser`: RESOLVED clears; ADVISORY returns (never wakes — comment-cited safety invariant); stale/dedup/disabled/gated-out return; else gate → `WarningNotifier` (HIGH channel, `PRIORITY_MAX`, `CATEGORY_ALARM`, FSI iff `canUseFullScreenIntent()` else heads-up) → `WarningActivity.onCreate` starts `AlertSiren` (USAGE_ALARM, 90 s loop) unconditionally — gate already ran. Pre-notify work: 3 local DataStore reads + in-memory dedup/gate; **zero network/API/JWT/Room/WorkManager/FGS/wake-lock** (wake-lock permission declared, never acquired). Background bridge mirrors with empty advisory branch; foreground VM renders banner/advisories and sounds siren in-app; cold-start REST seed can also siren. `is_test` dropped on release at parse + never subscribed.

---

## 7. Foreground vs background vs screen-off

- **Foreground:** everything receivable (FCM, WS incl. advisories→banner, REST seed); siren in-app or via FSI.
- **Background, process alive:** FCM ALERT/RESOLVED processed (bridge); advisories dropped; WS advisories dropped; FSI can launch.
- **Screen-off, process alive:** same as background; FSI launches immediately per platform (verified code path; timing is platform-controlled).
- **Killed/deep-idle:** only FCM HIGH data-only wakes (cold start → same raise path); WS dead; advisories/broadcasts never wake; POST-denied/channel-demoted/FSI-denied convert delivery into silence-or-heads-up (never siren).

---

## 8. True-alert definition

`EARTHQUAKE_ALERT` ≠ `EARTHQUAKE_ADVISORY` (verified). **Only `EARTHQUAKE_ALERT` can**: trigger FSI, start siren, wake background (via FCM HIGH), use trusted-local delivery. Advisory can do none of these on any path (triple-gated: raiser return, bridge empty branch, VM Idle-banner-only). RESOLVED clears; never sirens.

---

## 9. All-clear flow

Terminal + `EverConfirmed` → `EVENT_RESOLVED`, `push=true` → WS all + FCM HIGH to the alarm's audience (re-evaluated severity). Terminal never-confirmed → WS only. Terminal never-confirmed *with prior local alarm* → additionally token-only trusted-local RESOLVED to 20 km (D-040). Client: clears notification, releases siren/torch, renders stand-down wording (resolved vs cancelled), collapses board silently.

---

## 10. Documentation-vs-code discrepancies (5; no fix applied)

- **M1** `event_id` on advisory: `CLIENT_SPEC.md:219` + `WsAlertMessage.kt` KDoc claim empty; code fills it since Phase 3 (`emit.go:160-179`), and `CLIENT_SPEC.md:220` contradicts :219. Stale prose.
- **M2** trusted-local labeled PROPOSED in contracts/code comments; DECISIONS records ACCEPTED (+ production dispatch evidence). Stale label.
- **M3** Legacy rollback path still FCM-pushes advisories at HIGH, contradicting D-009/contract — live only when tracker disabled.
- **M4** `SYSTEM_SPEC.md` warning sections superseded (doc itself banners HISTORICAL) — acknowledged, not silent.
- **M5** FCM contract prose "only CONFIRMED" vs trusted-local UNCONFIRMED push — stale prose; D-036/D-037 exception governs.

---

## 11. Flow diagrams

```
REGULAR NODE → PRELIM ─┬─ peak<16.6 → DETECTED → ledger only → (nothing)
                        └─ peak≥16.6 → UNCONFIRMED rev1 → WS ADVISORY (banner if foreground; dropped otherwise)
   ↓ (more nodes)    CONFIRMED (3 nodes/2 cells) → WS + FCM HIGH → background wake → FSI → SIREN
   ↓ (+90 s quiet)   RESOLVED → WS + FCM HIGH → stand-down, siren released
ADMIN NODE ── same as above, plus: first FINAL while UNCONFIRMED (+60 gal+gates) → D-037 ALERT+trusted_local (WS+20 km FCM, siren 20 km) → D-040 token all-clear if never confirmed;
             first PRELIM while UNCONFIRMED w/o own transition → D-043 ADVISORY refresh (WS-only, same id/rev, never alarm, never all-clear debt)
```

---

## 12. Sixteen practical answers

1. First phone-visible warning (regular): foreground banner on UNCONFIRMED advisory; background phones learn nothing until CONFIRMED (D-009/U-001 gap, by design).
2. True emergency alert: only CONFIRMED quorum (global) or eligible trusted-local (20 km).
3. Admin first phone-visible: same as regular (transition advisory banner if foregrounded; prelim edge adds a second banner refresh if foregrounded).
4. Admin PRELIM wakes background: **No** (WS-only + dropped).
5. Regular PRELIM wakes background: **No** (same).
6. Siren-capable: only `EARTHQUAKE_ALERT` (normal, trusted-local, debug drill).
7. Foreground-only: advisories (banner), REST seeds, WS broadcast list, in-app siren without notification.
8. FCM HIGH: ALERT (all audiences), test-alerts, RESOLVED-with-EverConfirmed, D-040 local all-clear.
9. WS-only: all advisories (transition + D-043), never-confirmed RESOLVED, any frame when FCM unconfigured.
10. Trusted-local: D-037 alarm + D-040 all-clear only.
11. Can wake screen-off/deep-idle (platform-permitting): FCM HIGH data-only ALERT/RESOLVED. Cannot: WS alone, advisories, broadcasts, anything with process dead except via FCM.
12. PRELIM-to-background mechanism today: **none exists**.
13. Intentional: **yes** — D-009 + D10 + triple client gates + U-001 explicitly undecided.
14. Admin vs regular PRELIM delivery: identical transport (WS-only advisory); admin's additionally triggers edge evaluation, which succeeds only into already-UNCONFIRMED events.
15. Earliest phone-visible: UNCONFIRMED advisory on a foregrounded WS client (~1.3 s post-onset single-node).
16. Earliest siren: CONFIRMED quorum (global timeline) or eligible admin FINAL (local timeline).

---

## 13. Ambiguities / unprovable-from-source

- Actual FCM transport latency, Doze/Samsung deferral magnitudes, and cold-start cost: platform behavior, needs the instrumented device matrix (per-hop timestamps not yet in the app).
- Installed DEBUG APK's exact build config/base URL: needs the phone.
- Production deployment state at any instant: needs authorized live checks (not performed in this task).
- Whether any real background phone holds a live WS socket at advisory time: operational, unknowable statically.
- Legacy rollback path behavior only matters if the tracker is ever disabled (documented as retained rollback).
