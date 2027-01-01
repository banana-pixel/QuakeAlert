// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package event

import (
	"context"
	"sync"

	"github.com/banana-pixel/quakealert/server/internal/dispatch"
)

// frameSink adalah satu-satunya hal yang dibutuhkan paket ini dari dispatch:
// kirimkan frame ini, dorong FCM atau tidak. Implementasi: *dispatch.Dispatcher.
type frameSink interface {
	DispatchEventFrame(ctx context.Context, msg *dispatch.AlertMessage, push bool)
}

// Bridge adalah emitter yang menerjemahkan Snapshot menjadi frame klien (§8.3).
//
// Terpisah dari Tracker supaya Tracker tetap dapat diuji tanpa dispatch sama
// sekali, dan terpisah dari dispatch supaya dispatch tidak perlu tahu apa pun
// tentang state machine — arah impornya hanya satu, event -> dispatch.
type Bridge struct {
	sink frameSink
	// adminSource + adminSink adalah kait peringatan lokal Admin Node (D-036
	// PROPOSED), dipasang lewat SetAdminNodeHook. Nilai nol berarti
	// nonaktif: EmitTransition berperilaku persis seperti sebelum kait ada.
	adminSource AdminNodeSource
	adminSink   trustedLocalSink
	// localAlarmed adalah himpunan event_id yang telah memancarkan alarm lokal
	// trusted_local dan belum berpindah dari UNCONFIRMED: persis audiens 20 km
	// yang berutang all-clear bila event berakhir tanpa pernah CONFIRMED (D-040).
	// FrameFor hanya mendorong RESOLVED/CANCELLED saat EverConfirmed (§8.1),
	// jadi tanpa jejak ini audiens lokal ditinggal dengan alarm yang tak pernah
	// ditarik. Nilai kosong siap pakai; entri dibersihkan pada transisi terminal
	// maupun CONFIRMED (lihat reconcileTrustedLocalAllClear).
	localAlarmed sync.Map
	// prelimShadow adalah state BAYANGAN tepi-PRELIM (S1, hanya-catat — lihat
	// prelim_shadow.go): peta event_id would-dispatch plus logger opsional.
	// Nilai nol siap pakai; tidak menyentuh localAlarmed maupun sink mana pun.
	prelimShadow prelimShadow
	// prelimWarning adalah penadah peringatan pra-wujud (lihat
	// prelim_warning.go): mode UJI (topik drill + is_test, S4) dipasang lewat
	// SetPrelimWarningSink, atau jalur PRODUKSI (token 20 km, non-uji, D-044)
	// lewat SetPrelimWarningProdSink — saling-mengecualikan. Nilai nol berarti
	// tidak aktif sama sekali: seluruh hook nil-safe dan tidak menyentuh jalur
	// alarm FINAL.
	prelimWarning *prelimWarning
	// prelimEdgeAck mengakui tepi-PRELIM Admin yang benar-benar lolos gate
	// warning. Tanpa acknowledgment ini, Tracker tidak mengonsumsi flag
	// tepat-sekali; observasi Admin yang gagal gate tetap dapat dicoba lagi.
	prelimEdgeAck AdminPrelimEdgeAcknowledger
	// adminEdgeAck mengakui tepi-FINAL Admin setelah gate trusted-local lolos.
	adminEdgeAck AdminEdgeAcknowledger
	// localGateMu/localGates menyediakan satu mutex per event untuk urutan
	// trusted-local: acknowledgment + dispatch tidak boleh disalip terminal.
	localGateMu sync.Mutex
	localGates  map[string]*localDispatchGate
}

type localDispatchGate struct {
	mu   sync.Mutex
	refs int
}

// lockLocalDispatch mengunci urutan dispatch lokal satu event. Ref-counted
// supaya map tidak tumbuh permanen. Mutex hanya per-event; tidak pernah
// memegang t.mu Tracker maupun menahan event lain.
func (b *Bridge) lockLocalDispatch(eventID string) func() {
	b.localGateMu.Lock()
	if b.localGates == nil {
		b.localGates = make(map[string]*localDispatchGate)
	}
	g := b.localGates[eventID]
	if g == nil {
		g = &localDispatchGate{}
		b.localGates[eventID] = g
	}
	g.refs++
	b.localGateMu.Unlock()

	g.mu.Lock()
	return func() {
		g.mu.Unlock()
		b.localGateMu.Lock()
		g.refs--
		if g.refs == 0 {
			delete(b.localGates, eventID)
		}
		b.localGateMu.Unlock()
	}
}

// trustedLocalSink adalah satu-satunya yang dibutuhkan kait admin dari
// dispatch: kirimkan frame lokal ini lewat jalur token-only. Implementasi:
// *dispatch.Dispatcher.
type trustedLocalSink interface {
	DispatchTrustedLocalEventFrame(ctx context.Context, msg *dispatch.AlertMessage)
}

// asyncTrustedLocalSink memecah broadcast WS (sub-ms) dari fanout HTTP FCM 20 km
// supaya Bridge tidak menahan lockLocalDispatch selama 15 detik.
type asyncTrustedLocalSink interface {
	BroadcastTrustedLocalWS(msg *dispatch.AlertMessage) int
	FanoutTrustedLocalFCM(ctx context.Context, msg *dispatch.AlertMessage, wsCount int, decidedAt int64)
}

// adminEdgeEmitter adalah kapabilitas opsional emitter untuk snapshot
// non-transisi tepi-FINAL (D-037). Dideteksi lewat type assertion — pola yang
// sama dengan nearPersister di SetLedger — sehingga recorder replay, harness
// biasa, dan probe latensi tetap sah tanpa mengimplementasikannya, dan
// perilaku mereka tidak berubah sedikit pun.
type adminEdgeEmitter interface {
	EmitAdminEdge(ctx context.Context, s Snapshot)
}

// adminPrelimEdgeEmitter adalah kapabilitas opsional emitter untuk snapshot
// non-transisi tepi-PRELIM Admin (keputusan D-043): interface TERPISAH dari
// adminEdgeEmitter supaya perilaku tepi-FINAL tidak tersentuh — implementor
// lama tetap kompilasi dan tetap tuli terhadap tepi ini. Snapshot di sini
// tidak pernah menjadi baris log maupun revisi; ia hanya parsel bukti untuk
// evaluator advisory.
type adminPrelimEdgeEmitter interface {
	EmitAdminPrelimEdge(ctx context.Context, s Snapshot)
}

// adminPrelimCreatedEmitter adalah kapabilitas opsional emitter untuk
// snapshot transisi UNCONFIRMED yang LAHIR dari masukan PRELIM Admin Node
// sendiri (penadahan pra-wujud S4 — jalur PRELIM-before-FINAL armada satu
// node, lihat tracker.go dan prelim_warning.go): interface TERPISAH dengan
// pola type assertion yang sama dengan kedua tepi di atas supaya recorder
// replay, harness biasa, dan probe latensi tetap tuli.
type adminPrelimCreatedEmitter interface {
	EmitAdminPrelimCreated(ctx context.Context, s Snapshot)
}

// AdminPrelimEdgeAcknowledger mengakui satu tepi-PRELIM Admin setelah gate
// warning yang sebenarnya lolos. Implementasi produksi: *Tracker. Bridge
// memakainya agar observasi Admin yang ineligible tidak menghabiskan flag
// tepat-sekali di Tracker; pengakuan juga menolak snapshot yang event-nya
// sudah CONFIRMED/terminal atau sudah maju revision.
type AdminPrelimEdgeAcknowledger interface {
	MarkAdminPrelimEdgeFired(eventID string, revision int) bool
}

// AdminEdgeAcknowledger mengakui satu tepi-FINAL Admin setelah gate
// trusted-local lolos. Implementasi produksi: *Tracker.
type AdminEdgeAcknowledger interface {
	MarkAdminEdgeFired(eventID string, revision int) bool
}

// SetAdminNodeHook memasang jalur peringatan lokal: sumber status operator
// dan sink dispatch lokal. Dipisahkan dari konstruktor seperti SetEmitter —
// dispatcher dan sumber dibangun pada titik yang berbeda di main.go — dan
// keduanya harus dipasang bersama: setengah kait tidak pernah berguna.
func (b *Bridge) SetAdminNodeHook(src AdminNodeSource, sink trustedLocalSink) {
	if b == nil {
		return
	}
	b.adminSource = src
	b.adminSink = sink
}

// SetAdminPrelimEdgeAcknowledger memasang pengakuan tepi-PRELIM Admin dari
// Tracker. Tanpa acknowledgment, Bridge tetap dapat mengevaluasi/emit (mode
// uji lama), tetapi flag tepat-sekali Tracker tidak dikonsumsi.
func (b *Bridge) SetAdminPrelimEdgeAcknowledger(ack AdminPrelimEdgeAcknowledger) {
	if b == nil || ack == nil {
		return
	}
	b.prelimEdgeAck = ack
}

// SetAdminEdgeAcknowledger memasang pengakuan tepi-FINAL Admin dari Tracker.
func (b *Bridge) SetAdminEdgeAcknowledger(ack AdminEdgeAcknowledger) {
	if b == nil || ack == nil {
		return
	}
	b.adminEdgeAck = ack
}

// SetPrelimWarningSink memasang penadah peringatan pra-wujud mode UJI (S4 —
// otorisasi pemilik; lihat prelim_warning.go untuk pagar-pagar permanennya).
// Nilai nol tidak memasang apa pun: penadah tetap tidak aktif dan seluruh
// perilaku produksi FINAL tetap utuh.
func (b *Bridge) SetPrelimWarningSink(sink PrelimTestWarningSink) {
	if b == nil || sink == nil {
		return
	}
	if b.prelimWarning != nil && b.prelimWarning.prodSink != nil {
		return // jalur produksi sudah memiliki penadahan; jangan gandakan
	}
	b.prelimWarning = &prelimWarning{
		sink:       sink,
		validityMs: prelimTestWarningValidityMs,
		pending:    map[string]*prelimPending{},
	}
}

// SetPrelimWarningProdSink memasang jalur keluar PRODUKSI peringatan pra-wujud
// (D-044 — lihat prelim_warning.go dan docs/DECISIONS.md). validityMs WAJIB
// eksplisit dan > 0: DPE-6 masih BLOCKED, jadi tidak ada angka baku yang boleh
// menyala diam-diam; nilai tak sah = jalur produksi tidak terpasang
// (fail-closed). Pemasangan ditolak bila penadahan UJI sudah terpasang —
// satu episode hanya boleh memiliki satu audiens pra-wujud.
func (b *Bridge) SetPrelimWarningProdSink(sink PrelimEarlyWarningSink, validityMs int64) {
	if b == nil || sink == nil || validityMs <= 0 {
		return
	}
	if b.prelimWarning == nil {
		b.prelimWarning = &prelimWarning{
			prodSink:       sink,
			prodValidityMs: validityMs,
			pending:        map[string]*prelimPending{},
		}
		return
	}
	if b.prelimWarning.sink != nil {
		return // penadahan uji sudah memiliki jalur; jangan gandakan
	}
	b.prelimWarning.prodSink = sink
	b.prelimWarning.prodValidityMs = validityMs
}

// SetPrelimWarningTarget mengunci pseudonim TARGET mode BERTARGET penadah
// pra-wujud (S4 Tambahan — otorisasi pemilik). Harus dipanggil SETELAH
// SetPrelimWarningSink; tanpa sink terpasang ini adalah no-op. Pseudonim
// hanya untuk label log audit — token asli tidak pernah lewat event pkg
// (lihat dispatch.SetPrelimTestTargetToken).
func (b *Bridge) SetPrelimWarningTarget(pseudonym string) {
	if b == nil || pseudonym == "" || b.prelimWarning == nil {
		return
	}
	b.prelimWarning.targetPseudonym = pseudonym
}

// NewBridge membuat emitter di atas sink. sink nil menghasilkan Bridge yang
// membuang setiap frame; dipakai bila FCM maupun Hub belum terpasang.
func NewBridge(sink frameSink) *Bridge { return &Bridge{sink: sink} }

// EmitTransition memenuhi antarmuka emitter.
func (b *Bridge) EmitTransition(ctx context.Context, s Snapshot) {
	if b == nil || b.sink == nil {
		return
	}
	msg, push, ok := FrameFor(s)
	if !ok {
		return
	}
	// CONFIRMED and terminal frames must not overtake an in-flight
	// trusted-local dispatch for the same event. The mutex is per-event and is
	// not the Tracker mutex; unrelated events remain concurrent.
	switch s.To {
	case StateConfirmed, StateResolved, StateCancelled:
		release := b.lockLocalDispatch(s.EventID)
		b.sink.DispatchEventFrame(ctx, msg, push)
		release()
	default:
		b.sink.DispatchEventFrame(ctx, msg, push)
	}
	// Kait Admin Node (D-036): aditif setelah emisi normal — tidak mengubah
	// frame di atas, tidak menahannya, dan tidak membaca I/O apa pun secara
	// sinkron (lihat emitTrustedLocal di admin_node.go).
	b.emitTrustedLocal(ctx, s)
	// All-clear lokal (D-040): event yang membangunkan audiens 20 km lewat jalur
	// trusted_local berutang penarikan kepada audiens yang sama bila ia berakhir
	// tanpa pernah CONFIRMED — jalur normal di atas tidak mendorongnya (§8.1).
	// Aditif dan gagal-aman: tanpa alarm lokal sebelumnya ini tidak melakukan
	// apa pun (lihat reconcileTrustedLocalAllClear di admin_node.go).
	b.reconcileTrustedLocalAllClear(ctx, s)
	// Bayangan tepi-PRELIM (S1, hanya-catat): outcome DPE-4 bila event ini
	// punya catatan would-dispatch dan berpindah CONFIRMED/RESOLVED/CANCELLED.
	// Murni di atas state bayangan sendiri — lihat prelim_shadow.go.
	b.prelimShadow.observeTerminal(s)
	// Peringatan pra-wujud UJI (S4 — pemilik menyetujui; disciplin penarikan
	// anti-clear-baru: CONFIRMED BISU). Subset terbatas dari jalur ini — lihat
	// prelim_warning.go.
	b.prelimWarning.observeTerminal(s)
}

// EmitAdminEdge memenuhi adminEdgeEmitter: menyalurkan satu snapshot
// non-transisi tepi-FINAL (D-037) ke jalur evaluasi lokal yang sama persis
// dengan kait transisi — bukan pipa kedua. Snapshot di sini tidak pernah
// menjadi baris log maupun revisi; ia hanya parsel bukti untuk evaluator.
func (b *Bridge) EmitAdminEdge(ctx context.Context, s Snapshot) {
	if b == nil {
		return
	}
	b.emitTrustedLocal(ctx, s)
}

// EmitAdminPrelimEdge memenuhi adminPrelimEdgeEmitter: menyalurkan satu
// snapshot non-transisi tepi-PRELIM Admin (keputusan D-043) ke evaluator
// advisory — bukan pipa kedua, dan TIDAK PERNAH ke jalur alarm. Snapshot di
// sini tidak pernah menjadi baris log maupun revisi.
func (b *Bridge) EmitAdminPrelimEdge(ctx context.Context, s Snapshot) {
	if b == nil {
		return
	}
	b.emitTrustedPrelim(ctx, s)
}

// EmitAdminPrelimCreated memenuhi adminPrelimCreatedEmitter: menyalurkan
// snapshot transisi UNCONFIRMED yang LAHIR dari masukan PRELIM Admin Node
// sendiri (jalur pembuatan maupun naik-kelas dari DETECTED) ke evaluator
// pra-wujud S4. Snapshot ini memang transisi — advisory-nya sudah
// diterbitkan jalur EmitTransition sendiri — sehingga penerimanya TIDAK
// PERNAH mengulang advisory D-043; yang dinilai hanya pengangkatan
// pra-wujud + bayangan S1. Ia tidak pernah menambah baris log maupun
// revisi kedua.
func (b *Bridge) EmitAdminPrelimCreated(ctx context.Context, s Snapshot) {
	if b == nil {
		return
	}
	b.emitPrelimCreated(ctx, s)
}

// FrameFor memetakan satu transisi ke frame yang diumumkannya, mengikuti tabel
// §8.1 baris per baris. ok bernilai false berarti transisi ini tidak diumumkan
// sama sekali.
//
// Nilai type TIDAK bertambah (D11): UNCONFIRMED memakai EARTHQUAKE_ADVISORY yang
// sudah dipahami setiap klien terpasang, dan CANCELLED memakai EVENT_RESOLVED
// yang setiap klien terpasang sudah menangani sebagai all-clear. Klien yang belum
// diperbarui karenanya MEMBERSIHKAN alarmnya pada sebuah penarikan walau ia tidak
// dapat mengatakan MENGAPA — degradasi yang aman, dan alasan D11 berjalan seperti
// ini.
func FrameFor(s Snapshot) (msg *dispatch.AlertMessage, push, ok bool) {
	var alertType string
	switch s.To {
	case StateUnconfirmed:
		// WebSocket saja (D10). Pengguna latar TIDAK dibangunkan untuk dugaan
		// berkeyakinan rendah: kanal alarm FCM hanya membawa bukti multi-stasiun
		// yang terkonfirmasi dan penarikannya.
		alertType, push = dispatch.TypeAdvisory, false
	case StateConfirmed:
		alertType, push = dispatch.TypeAlert, true
	case StateResolved, StateCancelled:
		// All-clear diutangkan TEPAT kepada audiens yang menerima alarmnya. Sebuah
		// event yang tidak pernah CONFIRMED tidak pernah membangunkan siapa pun,
		// jadi tidak ada siapa pun untuk ditenangkan (§8.1).
		alertType, push = dispatch.TypeResolved, s.EverConfirmed
	default:
		// -> DETECTED tidak mengumumkan apa pun: ia di bawah lantai PGA dan bukan
		// klaim tentang apa pun. Dalam praktiknya transisi ini tidak pernah ada
		// (D -> D bukan transisi), dan cabang ini memastikan tidak ada jalan bagi
		// sebuah state di bawah lantai untuk sampai ke klien walau nanti ada.
		return nil, false, false
	}

	return &dispatch.AlertMessage{
		Type:           alertType,
		EventID:        s.EventID,
		MMI:            s.MMIScale,
		IntensityLabel: s.IntensityLabel,
		PGAGal:         s.PeakPGA,
		CentroidLat:    s.CentroidLat,
		CentroidLon:    s.CentroidLon,
		LocationName:   s.LocationName,
		// timestamp adalah waktu KEPUTUSAN, bukan waktu onset: ia yang dipakai
		// klien untuk menilai kebaruan sebuah frame, dan origin_ts dibawa
		// terpisah justru supaya keduanya tidak lagi dikonflasikan.
		Timestamp:            s.DecidedAt,
		NodeCount:            s.NodeCount,
		EventState:           string(s.To),
		EventRevision:        s.Revision,
		OriginTS:             s.OriginTS,
		OriginTSSource:       s.OriginTSSource,
		IndependentCellCount: s.IndependentCells,
	}, push, true
}
