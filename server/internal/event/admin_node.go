// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package event

import (
	"context"
	"time"

	"github.com/banana-pixel/quakealert/server/internal/dispatch"
)

// --- Kelayakan peringatan lokal Admin Node (D-036 PROPOSED) ---
//
// Lapisan kecil, murni, dan deterministik: dari status operator (designation +
// verifikasi + umur heartbeat, dimuat SEKALI oleh pemanggil) dan satu Snapshot,
// ia menjawab layak/tidak beserta alasannya. Tidak menyentuh basis data,
// tidak menyentuh jam, tidak mengubah state apa pun — sehingga seluruh
// matriks positif/negatif/batas dapat diuji tanpa Postgres.
//
// Ambangnya konstanta compile-time (D-007): ia menyertai biner yang membuat
// keputusan, dan operator yang dapat mengubahnya saat runtime dapat mengubah
// arti peringatan tanpa keputusan tercatat.
//
// Yang SENGAJA tidak ada di sini: perubahan klasifikasi (classify utuh),
// perubahan kuorum/independensi, state keenam, dan pembacaan heartbeat sebagai
// bukti kegempaan — kesegaran denyut murni gerbang kelayakan dispatch.
const (
	// AdminNodeMinPGAGal adalah PGA puncak (gal) minimum pada KONTRIBUSI node
	// admin sendiri agar memenuhi syarat: yang membenarkan peringatan lokal
	// adalah guncangan yang diukur node itu, bukan puncak event dari node
	// lain.
	//
	// V2 = 30.0 gal (D-046, simetris PRELIM & FINAL, pemasangan Admin Node yang
	// kokoh/ketat, dapat dibalik). Sebelumnya V1 = 60.0 (D-038), awal 140.0 (D-007).
	// Tetap di atas lantai konsensus (16.6 gal) agar event UNCONFIRMED terbentuk,
	// sekaligus menangkap guncangan ringan-sedang (MMI IV) lebih dini untuk audiens
	// 20 km. Tetap konstanta compile-time (D-007): lihat alasan di komentar paket
	// di atas.
	AdminNodeMinPGAGal = 30.0

	// AdminNodeHeartbeatMaxAge adalah umur last_heartbeat maksimum agar
	// memenuhi syarat. Basi menahan peringatan lokal, tetapi TIDAK PERNAH
	// membuatnya — dan tidak mempengaruhi ingest/UNCONFIRMED normal sama
	// sekali.
	AdminNodeHeartbeatMaxAge = 5 * time.Minute
)

// Kosakata tertutup alasan keputusan: satu nilai per gerbang, dipakai log dan
// uji. Bukan teks bebas — penolakan yang tidak bernama tidak dapat diagregasi.
const (
	ReasonAdminNodeEligible       = "ADMIN_ELIGIBLE"
	ReasonAdminNodeNoneDesignated = "NO_ADMIN_DESIGNATED"
	ReasonAdminNodeUnverified     = "ADMIN_UNVERIFIED"
	ReasonAdminNodeNotUnconfirmed = "NOT_UNCONFIRMED"
	ReasonAdminNodeNoContribution = "NO_ADMIN_CONTRIBUTION"
	ReasonAdminNodeNotFinal       = "ADMIN_NOT_FINAL"
	ReasonAdminNodeBelowFloor     = "ADMIN_PGA_BELOW_FLOOR"
	ReasonAdminNodeHeartbeatStale = "ADMIN_HEARTBEAT_STALE"
	// Dua alasan khusus tepi-PRELIM (keputusan D-043): kelayakan advisory
	// memakai gerbangnya sendiri — tanpa syarat FINAL dan tanpa lantai PGA
	// alarm — supaya kosakata alarm tidak tercampur kosakata informatif.
	ReasonAdminNodePrelimEligible = "ADMIN_PRELIM_ELIGIBLE"
	ReasonAdminNodeNotPrelim      = "ADMIN_NOT_PRELIM"
)

// AdminNodeState adalah separuh operator dari kelayakan: designation,
// verifikasi, dan umur heartbeat pemegang is_admin_node, dibaca dalam satu
// query (store.GetAdminNodeStatus) agar tidak tercampur dua waktu baca.
// Zero value berarti tidak layak (tidak ditunjuk).
type AdminNodeState struct {
	Designated bool
	StationID  string
	Verified   bool
	// HeartbeatAge adalah NOW() - last_heartbeat saat dibaca; negatif sudah
	// dijepit pemuat menjadi nol.
	HeartbeatAge time.Duration
}

// AdminNodeSource memuat AdminNodeState dari luar paket event — produksi dari
// store lewat adaptor tipis di main, uji dari fake. Satu metode agar jahitannya
// sempit; ok=false berarti "tidak ada status tepercaya" (gagal-tertutup:
// tanpa itu tidak ada peringatan lokal).
type AdminNodeSource interface {
	GetAdminNodeState(ctx context.Context) (AdminNodeState, bool)
}

// AdminNodeSourceFunc mengadaptasi fungsi biasa menjadi AdminNodeSource,
// seperti http.HandlerFunc.
type AdminNodeSourceFunc func(ctx context.Context) (AdminNodeState, bool)

// GetAdminNodeState memenuhi AdminNodeSource.
func (f AdminNodeSourceFunc) GetAdminNodeState(ctx context.Context) (AdminNodeState, bool) {
	return f(ctx)
}

// AdminNodeDecision adalah hasil murni evaluasi: layak atau tidak, dan gerbang
// mana yang menentukan.
type AdminNodeDecision struct {
	Eligible bool
	Reason   string
}

// EvaluateAdminNodeEligibility menilai satu Snapshot terhadap status operator.
//
// Urutan gerbang (tercantum agar log forensik stabil): designation, verifikasi,
// state UNCONFIRMED, kontribusi milik admin, FINAL, lantai PGA, kesegaran
// heartbeat. HANYA transisi UNCONFIRMED yang dipertimbangkan — CONFIRMED,
// RESOLVED, CANCELLED, dan DETECTED tidak pernah menghasilkan frame lokal
// (CONFIRMED memakai jalur normalnya yang tidak berubah).
func EvaluateAdminNodeEligibility(state AdminNodeState, s Snapshot) AdminNodeDecision {
	switch {
	case !state.Designated:
		return AdminNodeDecision{Reason: ReasonAdminNodeNoneDesignated}
	case !state.Verified:
		return AdminNodeDecision{Reason: ReasonAdminNodeUnverified}
	case s.To != StateUnconfirmed:
		return AdminNodeDecision{Reason: ReasonAdminNodeNotUnconfirmed}
	}

	contrib := adminContribution(state.StationID, s.Evidence.Contributors)
	switch {
	case contrib == nil:
		return AdminNodeDecision{Reason: ReasonAdminNodeNoContribution}
	case contrib.Phase != PhaseFinal:
		return AdminNodeDecision{Reason: ReasonAdminNodeNotFinal}
	case contrib.PeakPGA < AdminNodeMinPGAGal:
		return AdminNodeDecision{Reason: ReasonAdminNodeBelowFloor}
	case state.HeartbeatAge > AdminNodeHeartbeatMaxAge:
		return AdminNodeDecision{Reason: ReasonAdminNodeHeartbeatStale}
	default:
		return AdminNodeDecision{Eligible: true, Reason: ReasonAdminNodeEligible}
	}
}

// adminContribution menemukan kontribusi milik node admin dalam potret bukti.
// Satu node menyumbang tepat satu entri (PRELIM dan FINAL satu node adalah
// satu kontributor), jadi kecocokan pertama sudah cukup.
func adminContribution(stationID string, cs []ContributorEvidence) *ContributorEvidence {
	for i := range cs {
		if cs[i].NodeID == stationID {
			return &cs[i]
		}
	}
	return nil
}

// EvaluateAdminNodePrelim menilai satu snapshot tepi-PRELIM untuk advisory
// informatif (keputusan D-043): gerbang otorisasi dan audiens SAMA dengan
// alarm (designation, verifikasi, UNCONFIRMED, kesegaran heartbeat), tetapi
// TANPA syarat FINAL dan TANPA lantai PGA alarm — PRELIM adalah pembaruan
// bukti, bukan peringatan. Hasil layak TIDAK PERNAH membangun
// EARTHQUAKE_ALERT; pemakaian satu-satunya adalah emitTrustedPrelim di bawah.
func EvaluateAdminNodePrelim(state AdminNodeState, s Snapshot) AdminNodeDecision {
	switch {
	case !state.Designated:
		return AdminNodeDecision{Reason: ReasonAdminNodeNoneDesignated}
	case !state.Verified:
		return AdminNodeDecision{Reason: ReasonAdminNodeUnverified}
	case s.To != StateUnconfirmed:
		return AdminNodeDecision{Reason: ReasonAdminNodeNotUnconfirmed}
	}

	contrib := adminContribution(state.StationID, s.Evidence.Contributors)
	switch {
	case contrib == nil:
		return AdminNodeDecision{Reason: ReasonAdminNodeNoContribution}
	case contrib.Phase != PhasePrelim:
		return AdminNodeDecision{Reason: ReasonAdminNodeNotPrelim}
	case state.HeartbeatAge > AdminNodeHeartbeatMaxAge:
		return AdminNodeDecision{Reason: ReasonAdminNodeHeartbeatStale}
	default:
		return AdminNodeDecision{Eligible: true, Reason: ReasonAdminNodePrelimEligible}
	}
}

// TrustedLocalFrameFor membangun frame peringatan lokal dari satu Snapshot
// bila dan hanya bila memenuhi syarat: tipe tetap EARTHQUAKE_ALERT dengan
// trusted_local=true, event_id/revisi/timestamp seperti frame normal — tanpa
// state baru, tanpa enum FCM baru. ok=false berarti "jangan emisikan".
//
// Satu-satunya choke point konstruksi frame lokal: pemanggil tidak menilai
// sendiri, sehingga frame lokal tidak dapat lahir tanpa lolos evaluator.
func TrustedLocalFrameFor(state AdminNodeState, s Snapshot) (*dispatch.AlertMessage, bool) {
	if d := EvaluateAdminNodeEligibility(state, s); !d.Eligible {
		return nil, false
	}
	return &dispatch.AlertMessage{
		Type:                 dispatch.TypeAlert,
		EventID:              s.EventID,
		MMI:                  s.MMIScale,
		IntensityLabel:       s.IntensityLabel,
		PGAGal:               s.PeakPGA,
		CentroidLat:          s.CentroidLat,
		CentroidLon:          s.CentroidLon,
		LocationName:         s.LocationName,
		Timestamp:            s.DecidedAt,
		NodeCount:            s.NodeCount,
		EventState:           string(s.To),
		EventRevision:        s.Revision,
		OriginTS:             s.OriginTS,
		OriginTSSource:       s.OriginTSSource,
		IndependentCellCount: s.IndependentCells,
		TrustedLocal:         true,
	}, true
}

// adminNodeLoadTimeout membatasi pembacaan status operator pada jalur emisi
// lokal. Deadline sendiri (bukan ctx pemanggil) agar goroutine yatim tidak
// menumpuk saat store macet — dan orang tua yang dibatalkan tidak ikut
// membatalkan peringatan yang sedang dievaluasi.
const (
	adminNodeLoadTimeout = 2 * time.Second
	localFanoutTimeout   = 15 * time.Second
)

// emitTrustedLocal mengevaluasi kelayakan Admin Node untuk satu Snapshot dan
// mendispatch frame lokal bila layak. Aditif penuh terhadap emisi normal di
// EmitTransition: filter To==UNCONFIRMED dan ketiadaan hook tidak menyentuh
// I/O sama sekali, dan seluruh I/O kelayakan berjalan di goroutine sendiri —
// basis data yang lambat hanya menunda frame lokal, tidak pernah peringatan
// normal (S1).
func (b *Bridge) emitTrustedLocal(ctx context.Context, s Snapshot) {
	if s.To != StateUnconfirmed {
		return
	}
	src, sink := b.adminSource, b.adminSink
	if src == nil || sink == nil {
		return
	}
	go func() {
		tctx, cancel := context.WithTimeout(context.Background(), adminNodeLoadTimeout)
		defer cancel()
		state, ok := src.GetAdminNodeState(tctx)
		if !ok {
			return // gagal-tertutup: tanpa status tepercaya, tanpa frame lokal
		}
		// Bayangan tepi-PRELIM (S1, hanya-catat): hasil re-evaluasi FINAL untuk
		// episode yang catatan PRELIM-nya would-dispatch. Murni di atas state
		// yang sama — nol I/O tambahan, nol sink, lihat prelim_shadow.go.
		b.prelimShadow.observeLocalEval(state, s)
		// Peringatan pra-wujud UJI (S4): satu outcome tepat-sekali — salinan
		// upgrade FINAL ATAU all-clear; disiplin penarikan anti-clear-baru di
		// observeTerminal, bukan di sini. Lihat prelim_warning.go.
		b.prelimWarning.observeFinalEval(state, s)
		msg, ok := TrustedLocalFrameFor(state, s)
		if !ok {
			return
		}
		// Keep acknowledgment + localAlarmed + fast WS broadcast atomic relative
		// to terminal/confirmed reconciliation for this event. Release the lock
		// BEFORE the 20km DB + HTTP FCM fanout so CONFIRMED cannot stall 15s.
		release := b.lockLocalDispatch(s.EventID)
		if b.adminEdgeAck != nil && !b.adminEdgeAck.MarkAdminEdgeFired(s.EventID, s.Revision) {
			release()
			return // duplicate/stale edge; event moved on or already acknowledged
		}
		// D-040: catat SEBELUM dispatch. Begitu event dinyatakan layak (di atas)
		// ia PASTI membangunkan audiens lokal, jadi transisi terminalnya berutang
		// all-clear walau pencarian token di bawah menemukan nol. Idempotent:
		// tepi-FINAL (D-037) dan transisi dapat sama-sama memancarkan untuk event
		// yang sama.
		b.localAlarmed.Store(s.EventID, struct{}{})
		fctx, fcancel := context.WithTimeout(context.Background(), localFanoutTimeout)
		defer fcancel()
		if asyncSink, ok := sink.(asyncTrustedLocalSink); ok {
			decidedAt := time.Now().UnixMilli()
			wsCount := asyncSink.BroadcastTrustedLocalWS(msg)
			release()
			asyncSink.FanoutTrustedLocalFCM(fctx, msg, wsCount, decidedAt)
			return
		}
		defer release()
		sink.DispatchTrustedLocalEventFrame(fctx, msg)
	}()
}

// claimAdminPrelimEdge mengonsumsi flag tepat-sekali Tracker hanya setelah
// gate warning yang sebenarnya (shadowPrelimVerdict) lolos. Ineligible
// observation tidak mengakui apa pun, sehingga PRELIM berikutnya masih dapat
// dicoba. Tanpa acknowledger (uji/replay lama), perilaku emisi tetap berjalan.
func (b *Bridge) claimAdminPrelimEdge(state AdminNodeState, s Snapshot) bool {
	would, _ := shadowPrelimVerdict(state, s)
	if !would {
		return true
	}
	if b.prelimEdgeAck == nil {
		return true
	}
	return b.prelimEdgeAck.MarkAdminPrelimEdgeFired(s.EventID, s.Revision)
}

// emitTrustedPrelim mengevaluasi kelayakan advisory tepi-PRELIM Admin untuk
// satu Snapshot dan mendispatch pembaruan bukti bila layak (keputusan D-043).
// Aditif penuh dan gagal-aman seperti emitTrustedLocal: evaluasi berjalan di
// goroutine sendiri dengan timeout sendiri (S1 — basis data lambat hanya
// menunda advisory, tidak pernah peringatan), dan ketiadaan hook atau
// ketidaklayakan tidak menyentuh I/O sama sekali.
//
// INVARIAN KESELAMATAN: jalur ini HANYA membangun EARTHQUAKE_ADVISORY lewat
// FrameFor (WS saja, push=false) dan TIDAK PERNAH menyentuh trusted_local,
// localAlarmed, maupun sink alarm. Alarm membutuhkan EARTHQUAKE_ALERT yang
// hanya dibangun jalur CONFIRMED dan jalur tepi-FINAL — keduanya tidak
// tersentuh di sini. Tanpa alarm lokal sebelumnya, D-040 juga tidak berutang
// apa pun (reconcileTrustedLocalAllClear tidak dipanggil dan tidak perlu).
func (b *Bridge) emitTrustedPrelim(ctx context.Context, s Snapshot) {
	if s.To != StateUnconfirmed {
		return
	}
	src := b.adminSource
	if src == nil {
		return
	}
	go func() {
		tctx, cancel := context.WithTimeout(context.Background(), adminNodeLoadTimeout)
		defer cancel()
		state, ok := src.GetAdminNodeState(tctx)
		if !ok {
			return // gagal-tertutup: tanpa status tepercaya, tanpa advisory
		}
		// Bayangan tepi-PRELIM (S1, hanya-catat): evaluasi BAYANGAN alarm di
		// tepi PRELIM pada state yang SAMA — nol I/O tambahan, nol sink,
		// TIDAK mengubah evaluasi advisory di bawah. Lihat prelim_shadow.go.
		// Logging tetap dilakukan saat gate menolak (mis. unverified).
		b.prelimShadow.observePrelim(state, s)
		if d := EvaluateAdminNodePrelim(state, s); !d.Eligible {
			// Existing D-043 warning behavior for a late PRELIM whose
			// contribution has already advanced to FINAL: the advisory edge is
			// not eligible, but the warning gate may still be. Do not
			// acknowledge or dispatch the advisory.
			if would, _ := shadowPrelimVerdict(state, s); would {
				b.prelimWarning.observePrelim(state, s)
			}
			return
		}
		msg, push, ok := FrameFor(s)
		if !ok || push || msg.Type != dispatch.TypeAdvisory {
			// Sabuk-pengaman struktural: tepi-PRELIM tidak boleh mendorong
			// (push) dan tidak boleh menjadi apa pun selain advisory, apa
			// pun yang terjadi pada FrameFor di masa depan.
			return
		}
		if b.sink == nil {
			return
		}
		// Acknowledge only after the outgoing advisory frame and sink are
		// validated. A failed acknowledgment must not consume the PRELIM edge.
		if !b.claimAdminPrelimEdge(state, s) {
			return
		}
		// Peringatan pra-wujud UJI (S4, pemilik menyetujui): pengangkatan hanya
		// ketika gate bayangan layak; topik uji drill + is_test; Android dan
		// jalur FINAL sama sekali tidak sentuh. Lihat prelim_warning.go.
		b.prelimWarning.observePrelim(state, s)
		b.sink.DispatchEventFrame(tctx, msg, push)
	}()
}

// emitPrelimCreated menilai pengangkatan pra-wujud S4 pada snapshot
// UNCONFIRMED yang lahir dari masukan PRELIM Admin sendiri — TANPA lega
// advisory: EmitTransition sudah menerbitkan advisory transisi itu, dan
// advisory D-043 milik tepi non-transisi saja (dedup perilakunya terjaga).
// Bayangan S1 tetap dicatat pada state yang sama — LoadOrStore menjamin
// satu catatan per event_id meski tepi dan jalur pembuatan sama-sama
// sampai. Gagal-tertutup: tanpa status tepercaya, tanpa pengangkatan; dan
// TIDAK PERNAH menyentuh trusted_local maupun sink alarm apa pun.
func (b *Bridge) emitPrelimCreated(ctx context.Context, s Snapshot) {
	if s.To != StateUnconfirmed {
		return
	}
	src := b.adminSource
	if src == nil {
		return
	}
	go func() {
		tctx, cancel := context.WithTimeout(context.Background(), adminNodeLoadTimeout)
		defer cancel()
		state, ok := src.GetAdminNodeState(tctx)
		if !ok {
			return // gagal-tertutup: tanpa status tepercaya, tanpa pengangkatan
		}
		// Gate fase milik jalur pembuatan (doc 12 §E2: snapshot PRELIM-created
		// / PRELIM-updated): kontribusinya WAJIB kaki PRELIM. Snapshot lahir
		// dari FINAL tidak termasuk lingkup S4 — evaluator bersama tidak
		// diveto di sini agar semantik tepi tidak berubah.
		c := adminContribution(state.StationID, s.Evidence.Contributors)
		if c == nil || c.Phase != PhasePrelim {
			return
		}
		// This path only observes the UNCONFIRMED creation transition; its
		// advisory is dispatched by EmitTransition. Validate that corresponding
		// dispatch precondition before acknowledging, and check the result.
		if b.sink == nil {
			return
		}
		msg, push, ok := FrameFor(s)
		if !ok || push || msg.Type != dispatch.TypeAdvisory {
			return
		}
		// This path only observes the UNCONFIRMED creation transition; its
		// normal advisory is dispatched by EmitTransition. The PRELIM edge is
		// consumed only when the warning path itself is active and about to
		// dispatch; otherwise leave it retryable.
		if would, _ := shadowPrelimVerdict(state, s); would &&
			b.prelimWarning != nil && b.prelimWarning.enabled() {
			if !b.claimAdminPrelimEdge(state, s) {
				return
			}
		}
		// Bayangan S1 (hanya-catat): dengan jalur pembuatan hari ini, inilah
		// titik PERTAMA yang tercatat untuk KAPANYA event. Lihat prelim_shadow.go.
		b.prelimShadow.observePrelim(state, s)
		// Pengangkatan pra-wujud (S4, pemilik menyetujui): gate bayangan yang
		// sama (lantai AdminNodeMinPGAGal 30 gal D-046, verified, designated, heartbeat); tepat-sekali
		// per event_id dijaga map pending penadahan. Lihat prelim_warning.go.
		b.prelimWarning.observePrelim(state, s)
	}()
}

// reconcileTrustedLocalAllClear menutup asimetri all-clear (D-040): sebuah event
// yang telah memancarkan alarm lokal trusted_local (membangunkan audiens 20 km
// saat UNCONFIRMED) tetapi tidak pernah CONFIRMED tidak menerima all-clear dari
// jalur normal, karena FrameFor hanya mendorong RESOLVED/CANCELLED saat
// EverConfirmed (§8.1). Pada transisi terminal event semacam itu, satu frame
// EVENT_RESOLVED bertanda trusted_local dikirim lewat jalur token-only 20 km yang
// sama dengan alarmnya.
//
// CONFIRMED tidak berutang all-clear lokal terpisah: jalur normal mendorong
// RESOLVED/CANCELLED-nya ke AlertRadiusKm (200 km) yang mencakup audiens 20 km,
// jadi jejaknya cukup dilupakan. Aditif dan gagal-aman: tanpa alarm lokal
// sebelumnya, LoadAndDelete mengembalikan false dan fungsi tidak berbuat apa pun.
func (b *Bridge) reconcileTrustedLocalAllClear(ctx context.Context, s Snapshot) {
	// Serialize with any in-flight trusted-local dispatch for this event. The
	// normal CONFIRMED/terminal frame already passed the same gate, so a late
	// UNCONFIRMED local frame cannot be followed by this all-clear.
	release := b.lockLocalDispatch(s.EventID)
	defer release()
	switch s.To {
	case StateConfirmed:
		b.localAlarmed.Delete(s.EventID)
	case StateResolved, StateCancelled:
		if _, owed := b.localAlarmed.LoadAndDelete(s.EventID); !owed {
			return
		}
		if s.EverConfirmed {
			return // ditutup jalur normal (200 km mencakup 20 km); tanpa utang lokal
		}
		sink := b.adminSink
		if sink == nil {
			return
		}
		msg := trustedLocalAllClearFrame(s)
		// Async dengan deadline sendiri seperti emitTrustedLocal (S1): pencarian
		// token 20 km yang lambat menunda all-clear lokal, tidak pernah emisi
		// normal maupun pemanggil.
		go func() {
			tctx, cancel := context.WithTimeout(context.Background(), localFanoutTimeout)
			defer cancel()
			sink.DispatchTrustedLocalEventFrame(tctx, msg)
		}()
	}
}

// trustedLocalAllClearFrame membangun frame penarikan untuk jalur lokal: tipe
// EVENT_RESOLVED (all-clear yang sudah dipahami setiap klien terpasang, D11),
// trusted_local=true agar klien dapat mengkorelasikannya dengan alarm lokal yang
// ia terima, dan korelasi event_id/revisi/timestamp dari snapshot terminal.
func trustedLocalAllClearFrame(s Snapshot) *dispatch.AlertMessage {
	return &dispatch.AlertMessage{
		Type:                 dispatch.TypeResolved,
		EventID:              s.EventID,
		MMI:                  s.MMIScale,
		IntensityLabel:       s.IntensityLabel,
		PGAGal:               s.PeakPGA,
		CentroidLat:          s.CentroidLat,
		CentroidLon:          s.CentroidLon,
		LocationName:         s.LocationName,
		Timestamp:            s.DecidedAt,
		NodeCount:            s.NodeCount,
		EventState:           string(s.To),
		EventRevision:        s.Revision,
		OriginTS:             s.OriginTS,
		OriginTSSource:       s.OriginTSSource,
		IndependentCellCount: s.IndependentCells,
		TrustedLocal:         true,
	}
}
