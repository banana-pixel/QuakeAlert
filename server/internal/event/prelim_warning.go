// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package event

import (
	"context"
	"log/slog"
	"sync"
	"time"

	"github.com/banana-pixel/quakealert/server/internal/dispatch"
)

// --- Peringatan PRA-WUJUD (PRELIM) mode UJI — penadah emisi TEPAT-SEKALI ---
//
// Otorisasi pemilik (S4, kondisi pemilik): tidak ada pengguna publik, jadi
// path kode produksi boleh disentuh, dengan pagar-pagar ini permanen:
//
//   - Topik SATU-SATUNYA yang boleh dipakai adalah test_alerts
//     (testalert.go — di sana penjelasan drillnya); build rilis tidak pernah
//     berlangganan topik itu (PushRegistrar debug-only) dan mapper klien
//     menjatuhkan frame is_test pada build rilis (dua pagar independen).
//     Android TIDAK diubah — frame ini menunggangi jalur alarm drill yang
//     sudah ada.
//   - Gerbang kelayakan: shadowPrelimVerdict APA ADANYA (evaluator FINAL
//     asli; satu-satunya relaksasi veto ADMIN_NOT_FINAL kaki PRELIM; lantai
//     AdminNodeMinPGAGal (D-046), verified, designated, heartbeat, UNCONFIRMED tetap).
//   - Validity DPE-6 placeholder 90 s (basis "DPE-6-PLACEHOLDER-90S") —
//     eksplisit hanya uji, diganti angka ukur setelah data produksi ada.
//
// Jalur PRODUKSI (D-044, lihat docs/DECISIONS.md) memakai state penadahan yang
// SAMA (tepat-sekali/spend-once/timer di bawah), dengan tiga perbedaan yang
// seluruhnya disengaja dan saling-mengecualikan dengan mode uji:
//
//   - Sink: DispatchPrelimEarlyWarningFrame — WebSocket + token 20 km saja,
//     TIDAK PERNAH GeoTopic/nasional, TIDAK PERNAH is_test, TIDAK PERNAH
//     trusted_local (semantik alarm otoritas D-036 tidak diperluas).
//   - Validity: WAJIB dari konfigurasi eksplisit (DPE-6 masih BLOCKED; tidak
//     ada angka baku yang boleh menyala diam-diam). Konfigurasi tak sah =
//     jalur produksi MATI (fail-closed).
//   - Gerbang fase: hanya kontribusi berfase PRELIM; PRELIM yang menempel
//     setelah FINAL kontributor yang sama tidak pernah menjadi pengangkatan
//     produksi (perilaku uji D-043 lama tidak diubah).
//
// Kedisiplinan penarikan (kondisi pemilik: TIDAK BOLEH men-clear peringatan
// yang lebih baru):
//
//   - SATU outcome per episode (XOR): salinan upgrade FINAL ATAU all-clear,
//     tidak pernah keduanya; tertangani spend-once di bawah mutex.
//   - CONFIRMED pada transisi → BISU: alarm nyata yang lebih baru sedang
//     hidup atau akan diangkat jalur normal; mengirim all-clear di sini = meniup
//     peringatan yang lebih baru. Timer pendamping ikut dibatalkan.
//   - Timer placeholder hanyalah penarik terakhir: ia menangis bila TIDAK ada
//     outcome (upgrade/withdrawal/terminal) sebelum masa berlaku. Ia di-Stop
//     setiap kali persaingan outcome apa pun dimenangkan, sehingga penarikan ganda
//     tidak pernah diemisikan.
//   - Restart proses: peta pending hilang → tidak ada penarikan yang pernah
//     dikirim (perangkat memegang peringatan sampai frame nyata berikutnya
//     atau pengguna). TIDAK ADA re-raise: tepi-PRELIM yang re-fire setelah
//     restart membawa revision yang sama → dedup perangkat (AlertDedup,
//     type+event_id, revision-gated) menanggulkannya.
const (
	// prelimTestWarningValidityMs adalah masa berlaku PLACEHOLDER (DPE-6,
	// basis "DPE-6-PLACEHOLDER-90S") yang dinyatakan pada SETIAP frame
	// peringatan pra-wujud uji. Bukan pengukuran.
	prelimTestWarningValidityMs = 90_000

	// prelimWarningSendTimeout membungkus pengiriman penadah (topik uji atau
	// fanout token 20 km produksi) dengan deadline sendiri.
	prelimWarningSendTimeout = 15 * time.Second
)

// PrelimTestWarningSink adalah satu-satunya jalan keluar peringatan uji
// pra-wujud: pola drill (testalert.go) — broadcast hub + FCM topik
// test_alerts SAJA. Tidak ada fallback GeoTopic, tanpa target token, tanpa
// baris ledger. Implementasi produksi: *dispatch.Dispatcher.
type PrelimTestWarningSink interface {
	BroadcastProvisionalTestFrame(ctx context.Context, msg *dispatch.AlertMessage)
}

// PrelimEarlyWarningSink adalah satu-satunya jalan keluar PRODUKSI peringatan
// pra-wujud (D-044): frame non-uji, token-only 20 km, tanpa fallback GeoTopic
// dalam keadaan apa pun. Implementasi: *dispatch.Dispatcher.
//
// Sink ini TERPISAH dari PrelimTestWarningSink supaya jalur produksi tidak
// dapat lahir dari kesalahan pemasangan mode uji, dan sebaliknya: pemasangan
// keduanya ditolak (satu episode = satu pengangkatan, satu audiens).
type PrelimEarlyWarningSink interface {
	DispatchPrelimEarlyWarningFrame(ctx context.Context, msg *dispatch.AlertMessage)
}

// prelimWarning adalah state penadah per peringatan pra-wujud. Nilai nol
// (tidak pernah diatur) = tidak aktif sama sekali.
type prelimWarning struct {
	sink PrelimTestWarningSink
	log  *slog.Logger

	// prodSink adalah jalur produksi (D-044). Saling-mengecualikan dengan
	// sink uji: keduanya terpasang berarti notifikasi ganda ke audiens yang
	// mungkin beririsan, jadi pemasangan kedua ditolak (lihat emit.go).
	prodSink       PrelimEarlyWarningSink
	prodValidityMs int64

	// validityMs menentukan masa berlaku timer penarik terakhir. Default
	// DPE-6 placeholder; disuntik di uji agar timer tidak harus 90 s.
	validityMs int64

	// targetPseudonym (S4 Tambahan): pseudonim target mode BERTARGET.
	// Kosong = mode topik (perilaku S4 asli). Pseudonim aman untuk log
	// audit; token ASLI tidak pernah berada di event pkg sama sekali — ia
	// dipatok di Dispatcher (lihat SetPrelimTestTargetToken).
	targetPseudonym string

	mu      sync.Mutex
	pending map[string]*prelimPending // event_id -> pengangkatan yang masih menunggu outcome
	settled map[string]struct{}       // event_id yang sudah masuk FINAL/CONFIRMED/terminal
}

// raiseValidity adalah masa berlaku efektif untuk pengangkatan berikutnya.
// Jalur produksi WAJIB memakai nilai konfigurasi eksplisit; jalur uji boleh
// terdegradasi ke placeholder DPE-6, bukan "tanpa validity".
func (pw *prelimWarning) raiseValidity() int64 {
	if pw.prodSink != nil {
		return pw.prodValidityMs
	}
	if pw.validityMs > 0 {
		return pw.validityMs
	}
	return prelimTestWarningValidityMs
}

// prelimPending menyimpan SATU pengangkatan yang belum berakhir: frame dasar
// untuk membangun frame penarikan, revision yang diangkat, dan handle timer.
//
// ready ditutup setelah pengiriman frame PENGANGKATAN selesai (atau gagal
// dikirim). Sebuah outcome yang menang sebelum pengangkatan selesai menunggu
// channel ini sebelum mengirim penarikan, sehingga urutan di perangkat selalu
// raise-lalu-withdraw. Channel hanya menyinkronkan event ini; event lain tidak
// ikut tertahan.
type prelimPending struct {
	frame    *dispatch.AlertMessage // frame PENGANGKATAN dasar (uji ATAU produksi)
	revision int
	timer    *time.Timer
	ready    chan struct{}
}

// enabled menyetujui penadah aktif; receiver nil = tidak aktif (pola nil-safe
// yang sama dengan hook Admin Node). Salah satu jalur cukup — keduanya tidak
// pernah terpasang bersamaan.
func (pw *prelimWarning) enabled() bool {
	return pw != nil && (pw.sink != nil || pw.prodSink != nil)
}

// logger memakai logger bawaan bila tidak disuntik (di produksi handler JSON
// stdout dari cmd/quakealert/main.go).
func (pw *prelimWarning) logger() *slog.Logger {
	if pw != nil && pw.log != nil {
		return pw.log
	}
	return slog.Default()
}

// prelimTestWarningAttrs menyusun label SETIAP baris penadah uji mode topik —
// topik uji saja, bukan jalur produksi.
func prelimTestWarningAttrs() []any {
	return []any{"test_warning", true, "topic", "test_alerts"}
}

// warnAttrs memilih label mode penadahan: pseudonim target (BERTARGET,
// S4 Tambahan) atau topik uji (S4 asli). Keduanya saling-mengecualikan;
// token ASLI tidak pernah nongkol di label apa pun.
func (pw *prelimWarning) warnAttrs() []any {
	if pw != nil && pw.targetPseudonym != "" {
		return []any{"test_warning", true, "target_pseudonym", pw.targetPseudonym}
	}
	if pw != nil && pw.prodSink != nil {
		return []any{"prelim_early_warning", true, "path", "production_tokens_20km"}
	}
	return prelimTestWarningAttrs()
}

// kind memilih prefiks log yang jujur tentang jalur mana yang berbicara.
func (pw *prelimWarning) kind() string {
	if pw != nil && pw.prodSink != nil {
		return "prelim early warning"
	}
	return "prelim test warning"
}

// validityAttrs melaporkan masa berlaku yang BENAR-BENAR dipakai pengangkatan
// berikutnya. Jalur produksi tidak pernah mengaku memakai placeholder DPE-6 dan
// jalur uji tidak pernah mengaku memakai nilai yang disetujui.
func (pw *prelimWarning) validityAttrs() []any {
	if pw != nil && pw.prodSink != nil {
		return []any{"validity_ms", pw.prodValidityMs, "validity_basis", "CONFIGURED-PRODUCTION"}
	}
	return []any{"validity_ms", pw.raiseValidity(), "validity_basis", "DPE-6-PLACEHOLDER-90S"}
}

func prelimFrameBase(s Snapshot) dispatch.AlertMessage {
	return dispatch.AlertMessage{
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
	}
}

// prelimTestFrame membangun frame peringatan pra-wujud: bentuk persis
// TrustedLocalFrameFor KECUALI TrustedLocal tetap false (bukan peringatan
// otoritas D-036 — gerbang radiusnya berbeda di perangkat) plus is_test=true
// dan validity placeholder.
func prelimTestFrame(s Snapshot) *dispatch.AlertMessage {
	msg := prelimFrameBase(s)
	msg.IsTest = true
	msg.ValidityMs = prelimTestWarningValidityMs
	return &msg
}

// prelimProductionFrame membangun frame peringatan pra-wujud PRODUKSI (D-044):
// bentuk yang sama dengan frame uji KECUALI is_test=false (build rilis tidak
// menjatuhkannya), trusted_local=false (semantik alarm otoritas D-036 TIDAK
// diperluas — klien memakai jalur peringatan biasa), dan validity dari
// konfigurasi eksplisit yang sudah disetujui (DPE-6).
func prelimProductionFrame(s Snapshot, validityMs int64) *dispatch.AlertMessage {
	msg := prelimFrameBase(s)
	// IsTest dan TrustedLocal sengaja nol (false) — lihat komentar di atas.
	msg.ValidityMs = validityMs
	return &msg
}

// prelimWithdrawFrame membangun frame PENARIKAN dari frame dasar pengangkatan
// (uji maupun produksi): EventState selalu dari vocab enum kontrak FCM
// {"UNCONFIRMED","CONFIRMED","RESOLVED","CANCELLED"} — penarikan tanpa outcome
// nyata memakai "CANCELLED" (kontrak FCM: "termasuk penarikan
// (event_state=CANCELLED)"); terminal nyata membawa nilai terminalnya sendiri.
// Revision memakai revision PENGANGKATAN, sehingga salinan penarikan yang
// terduplikasi sampai ke perangkat tidak pernah menjadi "berita" lebih baru.
func prelimWithdrawFrame(base *dispatch.AlertMessage, state string) *dispatch.AlertMessage {
	out := *base
	out.Type = dispatch.TypeResolved
	out.EventState = state
	out.Timestamp = time.Now().UnixMilli()
	return &out
}

// raiseFrameFor membangun frame pengangkatan UNTUK JALUR YANG TERPASANG. Jalur
// produksi menambahkan gerbang fase D-044: hanya kontribusi berfase PRELIM yang
// boleh diangkat — PRELIM yang menempel setelah FINAL kontributor yang sama
// tidak pernah menjadi pengangkatan produksi. Jalur uji mempertahankan perilaku
// D-043 yang sudah ada (tanpa gerbang tambahan).
func (pw *prelimWarning) raiseFrameFor(state AdminNodeState, s Snapshot) (*dispatch.AlertMessage, bool) {
	if pw.prodSink != nil {
		if pw.prodValidityMs <= 0 {
			return nil, false // fail-closed: tanpa validity disetujui, tanpa frame
		}
		c := adminContribution(state.StationID, s.Evidence.Contributors)
		if c == nil || c.Phase != PhasePrelim {
			return nil, false
		}
		return prelimProductionFrame(s, pw.prodValidityMs), true
	}
	if pw.sink != nil {
		return prelimTestFrame(s), true
	}
	return nil, false
}

// send menyalurkan frame ke penadah dengan deadline sendiri — pengiriman yang
// gagal tidak pernah melumpuhkan penarik pukul. Rute ditentukan oleh penanda
// frame: frame is_test hanya boleh menyentuh topik uji, frame produksi hanya
// boleh menyentuh jalur token 20 km.
func (pw *prelimWarning) send(msg *dispatch.AlertMessage) {
	if msg == nil {
		return
	}
	tctx, cancel := context.WithTimeout(context.Background(), prelimWarningSendTimeout)
	defer cancel()
	if msg.IsTest {
		if pw.sink != nil {
			pw.sink.BroadcastProvisionalTestFrame(tctx, msg)
		}
		return
	}
	if pw.prodSink != nil {
		pw.prodSink.DispatchPrelimEarlyWarningFrame(tctx, msg)
	}
}

// observePrelim menilai pengangkatan pada tepi PRELIM (dipanggil dari
// emitTrustedPrelim dan — untuk snapshot UNCONFIRMED hasil PRELIM Admin
// sendiri — emitPrelimCreated SETELAH status operator dimuat — nol I/O
// tambahan). Tepat-sekali per event: tepi berulang tidak menggandakan
// pengangkatan. Tanpa designate: kebisingan NO_ADMIN_DESIGNATED per event
// negara tidak bernilai riset, sama seperti kebijakan bayangan.
//
// Kembalian (would, reason) dibutuhkan bench pra-wujud (prelim_bench.go) untuk
// melaporkan hasil gate; pemanggil emisi normal mengabaikannya.
func (pw *prelimWarning) observePrelim(state AdminNodeState, s Snapshot) (bool, string) {
	if !pw.enabled() || !state.Designated {
		return false, ""
	}
	would, reason := shadowPrelimVerdict(state, s)
	if !would {
		pw.logger().Info(pw.kind()+": tidak diangkat",
			append(pw.warnAttrs(), "event_id", s.EventID, "reason", reason)...)
		return false, reason
	}
	frame, ok := pw.raiseFrameFor(state, s)
	if !ok {
		pw.logger().Info(pw.kind()+": tidak diangkat (gerbang jalur aktif)",
			append(pw.warnAttrs(), "event_id", s.EventID, "reason", ReasonAdminNodeNotPrelim)...)
		return false, ReasonAdminNodeNotPrelim
	}
	pw.mu.Lock()
	if _, done := pw.settled[s.EventID]; done {
		pw.mu.Unlock()
		return false, "EVENT_ALREADY_SETTLED"
	}
	if _, exists := pw.pending[s.EventID]; exists {
		pw.mu.Unlock()
		return true, reason // tepat-sekali: episode ini sudah diangkat
	}
	entry := &prelimPending{
		frame:    frame,
		revision: s.Revision,
		ready:    make(chan struct{}),
	}
	pw.pending[s.EventID] = entry
	entry.timer = time.AfterFunc(time.Duration(pw.raiseValidity())*time.Millisecond, func() {
		pw.expire(s.EventID)
	})
	pw.mu.Unlock()
	// Tutup ready apa pun hasil send (termasuk deadline/timeout), sehingga
	// outcome yang menunggu tidak pernah terkunci selamanya.
	func() {
		defer close(entry.ready)
		pw.send(frame)
	}()
	attrs := append(pw.warnAttrs(),
		"event_id", s.EventID, "revision", s.Revision, "reason", reason)
	attrs = append(attrs, pw.validityAttrs()...)
	pw.logger().Info(pw.kind()+": diangkat", attrs...)
	return true, reason
}

// observeFinalEval menilai outcome kaki FINAL (dipanggil dari emitTrustedLocal
// pada kontribusi FINAL; snapshot kaki PRELIM pasti return duluan). XOR
// satu-outcome: yang pertama masuk menang, yang kedua no-op.
func (pw *prelimWarning) observeFinalEval(state AdminNodeState, s Snapshot) {
	if !pw.enabled() {
		return
	}
	c := adminContribution(state.StationID, s.Evidence.Contributors)
	if c == nil {
		// Admin Node revoked/changed mid-episode: withdraw any pending PRELIM.
		if entry, ok := pw.spend(s.EventID); ok {
			pw.waitRaise(entry)
			withdrawn := prelimWithdrawFrame(entry.frame, "CANCELLED")
			pw.send(withdrawn)
		}
		return
	}
	if c.Phase != PhaseFinal {
		return
	}
	entry, ok := pw.spend(s.EventID)
	if !ok {
		return // tidak ada pengangkatan menunggu / episode tidak pernah diangkat
	}
	// Goroutine ini milik episode yang sama; tunggu raise agar upgrade/penarikan
	// tidak mengalahkan pengangkatan yang sedang dikirim.
	pw.waitRaise(entry)
	d := EvaluateAdminNodeEligibility(state, s)
	if d.Eligible {
		if !entry.frame.IsTest {
			// Jalur PRODUKSI tidak mengirim salinan upgrade: alarm
			// trusted_local yang sebenarnya (20 km, frame berikutnya dari
			// emitTrustedLocal) sudah menaikkan peringatan ini ke otoritas
			// FINAL pada revision yang lebih tinggi. Mengirim salinan
			// pra-wujud kedua hanya menggandakan sirene.
			pw.logger().Info("prelim early warning: diserap FINAL layak (alarm trusted_local nyata menyusul)",
				append(pw.warnAttrs(), "event_id", s.EventID, "reason", d.Reason,
					"revision", s.Revision)...)
			return
		}
		// UPGRADE (absorbsi): salinan frame FINAL ke audiens uji dengan
		// revision FINAL — dedup perangkat menganggap ini "berita" (revision
		// lebih tinggi) sehingga notifikasi pengangkatan menegaskan FINAL.
		upgraded := prelimTestFrame(s)
		pw.send(upgraded)
		pw.logger().Info("prelim test warning: upgrade FINAL",
			append(pw.warnAttrs(), "event_id", s.EventID, "reason", d.Reason,
				"revision", s.Revision)...)
		return
	}
	// WITHDRAWAL: relaksasi tidak lagi berlaku — all-clear ke audiens jalur
	// aktif (uji atau produksi).
	withdrawn := prelimWithdrawFrame(entry.frame, "CANCELLED")
	pw.send(withdrawn)
	pw.logger().Info(pw.kind()+": ditarik pada re-evaluasi FINAL",
		append(pw.warnAttrs(), "event_id", s.EventID, "reason", d.Reason,
			"event_state", "CANCELLED", "revision", entry.revision)...)
}

// observeTerminal menilai hasil terminal (dipanggil dari EmitTransition pada
// CONFIRMED/RESOLVED/CANCELLED). DISIPLIN ANTI-CLEAR-BARU: CONFIRMED BISU —
// alarm nyata yang lebih baru sedang hidup; terminal RESOLVED/CANCELLED
// membawa event_state nyata sebagai justifikasi penarikan.
func (pw *prelimWarning) observeTerminal(s Snapshot) {
	if !pw.enabled() {
		return
	}
	switch s.To {
	case StateConfirmed:
		pw.markSettled(s.EventID)
		if entry, ok := pw.spend(s.EventID); ok {
			pw.logger().Info(pw.kind()+": absorb CONFIRMED (BISU, tanpa frame dari kami)",
				append(pw.warnAttrs(), "event_id", s.EventID,
					"event_state", string(s.To), "revision", entry.revision)...)
		}
	case StateResolved, StateCancelled:
		pw.markSettled(s.EventID)
		if entry, ok := pw.spend(s.EventID); ok {
			// Jangan menahan pipeline event: tunggu raise di goroutine episode
			// ini, lalu kirim penarikan. Urutan tetap raise-lalu-withdraw.
			go func() {
				pw.waitRaise(entry)
				withdrawn := prelimWithdrawFrame(entry.frame, string(s.To))
				pw.send(withdrawn)
				pw.logger().Info(pw.kind()+": penarikan akhir event",
					append(pw.warnAttrs(), "event_id", s.EventID,
						"event_state", string(s.To), "revision", entry.revision)...)
			}()
		}
	}
}

// expire adalah penarik terakhir bila tidak ada outcome; event_state
// "CANCELLED" (vocab kontrak untuk penarikan). spend-once mencegah kolisi
// dengan outcome nyata: hanya satu pihak yang boleh mengirim.
func (pw *prelimWarning) expire(eventID string) {
	entry, ok := pw.spend(eventID)
	if !ok {
		return // outcome nyata sudah menang / episode tidak pernah diangkat
	}
	// Timer goroutine milik episode ini; tunggu raise agar urutan tetap benar
	// dan entry.frame tidak diakses bersamaan dengan BroadcastProvisionalTestFrame.
	pw.waitRaise(entry)
	withdrawn := prelimWithdrawFrame(entry.frame, "CANCELLED")
	pw.send(withdrawn)
	attrs := append(pw.warnAttrs(), "event_id", eventID, "event_state", "CANCELLED",
		"revision", entry.revision)
	attrs = append(attrs, pw.validityAttrs()...)
	pw.logger().Info(pw.kind()+": kedaluwarsa", attrs...)
}

// spend menghabiskan SATU pengangkatan yang menunggu tepat-sekali di bawah
// mutex, membatalkan timer-nya, dan mengembalikan entrinya; ok=false berarti
// tidak ada yang perlu dihabiskan (belum diangkat / sudah dipakai).
//
// Ia TIDAK menunggu `entry.ready`. Pemanggil yang mengirim penarikan harus
// menunggu channel itu dulu; pemanggil yang tidak mengirim frame dapat langsung
// kembali sehingga event lain tidak ikut tertahan.
func (pw *prelimWarning) markSettled(eventID string) {
	pw.mu.Lock()
	if pw.settled == nil {
		pw.settled = make(map[string]struct{})
	}
	if len(pw.settled) >= 1024 {
		pw.settled = make(map[string]struct{})
	}
	pw.settled[eventID] = struct{}{}
	pw.mu.Unlock()
}

func (pw *prelimWarning) spend(eventID string) (*prelimPending, bool) {
	pw.mu.Lock()
	entry, ok := pw.pending[eventID]
	if !ok {
		pw.mu.Unlock()
		return nil, false
	}
	delete(pw.pending, eventID)
	timer := entry.timer
	pw.mu.Unlock()
	if timer != nil {
		timer.Stop()
	}
	return entry, true
}

// waitRaise menunggu pengiriman pengangkatan selesai. Ini hanya boleh dipakai
// di goroutine milik episode yang sama; tidak pernah memegang mutex global.
func (pw *prelimWarning) waitRaise(entry *prelimPending) {
	if entry != nil && entry.ready != nil {
		<-entry.ready
	}
}
