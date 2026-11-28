# 03 — Contract addendum DRAFT: `provisional` marker (inert until server adoption)

- File posture: the exact wire-contract delta E2 would ship. It is additive; applied alone (server does not emit, clients do not read) it changes NO behavior — that is the property that makes the deployment order in file 05 safe.

## 1. FCM data-only payload (`contracts/fcm/alert_payload.json`)

Add ONE optional property beside `trusted_local`, following its exact drafting pattern:

```json
"provisional": {
  "type": "string",
  "enum": ["true", "false"],
  "description": "Tanda PRELIM-provisional (DPE-8, DRAFT): hanya string literal \"true\" berarti frame peringatan dikeluarkan di TEPI PRELIM (sebelum FINAL), memakai evaluasi gerbang yang SAMA. \"false\" atau ketiadaan field berarti frame CONFIRMED biasa -- TIDAK PERNAH dibaca sebagai provisional (arah gagal aman: frame tanpa klaim diperlakukan seperti klaim CONFIRMED, bukan seperti peringatan yang boleh ditarik). Field ini menandai STATUS EMISI, bukan kualitas bukti: klien memperlakukannya identik dengan frame tanpa marker untuk SEMUA keputusan (gerbang jarak, siren, prioritas) dan HANYA boleh menggunakannya untuk tampilan. PAJANGAN DPE-5: frame provisional WAJIB disusul EVENT_RESOLVED oleh aturan penarikan -- frame yang tidak pernah disusul all-clear adalah kegagalan server, bukan data yang membuat klien mendiamkan diri."
}
```

Schema-drift notes (verified against the current file):
- `data.additionalProperties` is `false` and the `required` list does NOT gain `provisional` — presence is optional for every path (pre-provisional FCM frames stay byte-identical).
- All FCM `data` values are strings (FCM constraint) — the marker is `"true"`/`"false"`, exactly like `trusted_local`; absent means CONFIRMED-of-record, never provisional.

## 2. WebSocket frame (`server/internal/dispatch/ws.go` `AlertMessage`)

Add the boolean twin:

```go
// Tanda PRELIM-provisional (DPE-8, DRAFT): frame dikeluarkan di TEPI PRELIM dari
// evaluasi gerbang yang SAMA dengan FINAL. Tidak pernah mengubah keputusan
// klien -- display saja. Aditif dan omitempty: frame-path pra-E2 tetap identik.
Provisional bool `json:"provisional,omitempty"`
```

- `omitempty` keeps every pre-E2 frame byte-identical on the wire; old Android mappers ignore unknown fields (drop-null mapping style already required by `eventState`).

## 3. Old-build semantics proof (why this is additively safe)

1. **Old FCM client:** sees `EARTHQUAKE_ALERT` (+`trusted_local`), warns. `isActionable` consumes `validity_ms` regardless of marker — short validity is the mechanism that protects old builds from a stale provisional frame even without any marker knowledge (this is WHY DPE-6 is mandatory and must not be "absent means long").
2. **Old socket client:** unknown JSON field ignored on the mapper path; the frame raises exactly like a confirmed trusted-local frame.
3. **Withdrawal:** both old and new builds already close on `EVENT_RESOLVED` with a matching `event_id` (`AlertRaiser` stand-down branch). The deliverable is the server discipline in DPE-5, NOT client code.
4. **Failure direction audit:** absence cannot ever mean "provisional" or "more urgent"; presence cannot ever mean "more trustworthy" (client display-only rule, DPE-8). Positive actions ride `type`/`event_state`, which do not change.

## 4. Out of this addendum (rejected while drafting)

1. New `type` value or `event_state` value: the frozen-`type`-enum rule (old clients drop unknown types, which for a withdrawal would leave a full-screen alarm hanging — the recorded design reason the additive pattern exists) holds.
2. `provisional` on `EARTHQUAKE_ADVISORY` frames: the advisory tier stays out of scope entirely (doc 12 #4).
3. Any second PRELIM window/frame: single re-timed window stands (R-022/R-025).
