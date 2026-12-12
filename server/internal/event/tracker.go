// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

// Tracker adalah otoritas siklus hidup event: satu mutex, satu map event
// terlacak, satu indeks sel/ember. Ia tidak pernah melakukan I/O di bawah kunci —
// disiplin yang sama yang membuat consensus.Engine tahan `-race`, dipertahankan
// karena alasannya tidak berubah.
package event

import (
	"context"
	"log/slog"
	"sync"
	"time"

	"github.com/banana-pixel/quakealert/server/internal/store"
)

// nodeSource adalah satu-satunya hal yang dibutuhkan Tracker dari basis data pada
// jalur masuk: koordinat node. Interface sempit, mengikuti pola ingest.nodeSource
// dan ledger.ledgerStore, supaya Tracker dapat diuji tanpa Postgres.
type nodeSource interface {
	GetNodeLocation(ctx context.Context, stationID string) (*store.NodeLocation, error)
}

// emitter menerima satu transisi state dan mengubahnya menjadi frame klien.
// Pemetaan snapshot -> dispatch.AlertMessage hidup di emit.go; di sini yang
// dibutuhkan hanya bahwa transisi keluar dari Tracker setelah kunci dilepas.
type emitter interface {
	EmitTransition(ctx context.Context, s Snapshot)
}

// Options adalah parameter korelasi yang berlaku, disalin dari config sekali saat
// konstruksi. Disalin dan bukan dibaca ulang: sebuah ambang yang berubah di tengah
// hidup sebuah event akan membuat keputusan yang tidak dapat dijelaskan oleh satu
// pun nilai konfigurasi.
type Options struct {
	CorrelationWindowMs int64
	AttachRadiusKm      float64
	IndependenceCellKm  float64
	MinIndependentCells int
	MaxEventDiameterKm  float64
	ResolveAfterMs      int64
	SweepIntervalMs     int64
	MaxOpen             int
	TerminalRetentionMs int64
	MaxTombstones       int
}

// indexKey adalah kunci indeks kandidat: sel lookup event ditambah ember onset-nya.
// Keduanya integer, tidak pernah string (§6.3).
type indexKey struct {
	cell   cellKey
	bucket int64
}

// Tracker melacak setiap event terbuka dan setiap event terminal yang masih dalam
// masa retensi tombstone (§6.8).
type Tracker struct {
	loc  nodeSource
	emit emitter
	log  *slog.Logger
	opt  Options

	// persist menerima satuan upsert+state-log. Nil = tidak dipersistensi, yang
	// sah dan tidak mengubah satu pun keputusan: kewenangan ada di memori dan
	// basis data adalah pengikut (§9.5).
	persist persister

	// now dan newID disuntikkan supaya seluruh perilaku Tracker deterministik di
	// bawah jam palsu; §18.2 bergantung padanya.
	now   func() time.Time
	newID func() string

	mu     sync.Mutex
	events map[string]*Event
	index  map[indexKey]map[string]*Event

	counters counters

	// latency memegang sampel latensi tahap server (P4-M3′, D-011). Dilindungi
	// t.mu bersama counters — bukan kunci kedua. Lihat latency.go.
	latency latency

	// nearConfirmed mencatat setiap event yang pernah mencapai >= minCells
	// kontributor independen. Tidak dihapus saat event terminal atau dievakuasi:
	// tujuannya rekonstruksi pasca-kejadian. Lihat nearconfirmed.go.
	nearConfirmed map[string]*NearConfirmedEntry

	// nearPending memegang entri near-confirmed yang BERUBAH di bawah kunci dan
	// belum diantrekan. Ia ada karena kedua sifat ini harus berlaku sekaligus:
	// perubahan hanya dapat dilihat di bawah kunci, dan pengantrean hanya boleh
	// terjadi di luarnya. Dilindungi t.mu bersama counters — bukan kunci kedua.
	nearPending []NearConfirmedEntry

	// localPending memegang snapshot tepi-FINAL Admin Node (D-037) yang
	// terdeteksi di bawah kunci dan belum diserahkan ke emitter. Pola yang
	// sama persis dengan nearPending di atas, untuk alasan yang sama:
	// pendeteksian tepi hanya sah di bawah kunci (keadaan kontributor),
	// sedangkan evaluasi kelayakan membaca store dan karenanya hanya boleh
	// terjadi di luarnya. Snapshot di sini BUKAN transisi: state, revision,
	// dan event_state_log tidak tersentuh oleh keberadaannya. Dilindungi
	// t.mu — bukan kunci kedua.
	localPending []Snapshot

	// prelimPending memegang snapshot tepi-PRELIM Admin Node (keputusan
	// D-043) dengan pola yang sama persis dengan localPending di atas:
	// pendeteksian di bawah kunci, evaluasi kelayakan (store) di luarnya,
	// dan snapshot BUKAN transisi — tanpa state, revisi, maupun baris log.
	prelimPending []Snapshot

	// prelimCreatedPending memegang snapshot transisi UNCONFIRMED yang
	// LAHIR dari masukan PRELIM Admin Node sendiri (penadahan pra-wujud
	// S4 — otorisasi pemilik; lihat prelim_warning.go). Berbeda dari
	// prelimPending: snapshot ini ADALAH transisi (advisory pembaruannya
	// sudah diterbitkan jalur EmitTransition — FlushTransition), jadi
	// penerimanya menilai pengangkatan + bayangan S1 SAJA dan TIDAK
	// PERNAH menerbitkan advisory D-043 lagi. Ditetapkan di bawah t.mu;
	// drain di publish di luarnya. Lantai 60 gal dan kesegaran heartbeat
	// tetap dinilai di luara lock oleh gate bayangan.
	prelimCreatedPending []Snapshot

	// nearCoverage adalah fakta pembacaan durable saat boot (B1). Dilindungi
	// t.mu; ditulis sekali oleh LoadNearConfirmed dan dibaca setiap laporan.
	nearCoverage NearConfirmedCoverage

	// nearPersist mengantre catatan near-confirmation durable. Nil = tidak
	// dipersistensi, yang sah dan tidak mengubah satu pun keputusan.
	nearPersist nearPersister

	// startedAtMs adalah awal jendela yang DIJAMIN proses ini sendiri. Sebelum
	// P4-M2′ tidak ada satu pun penanda seperti ini di seluruh server, dan
	// ketiadaannya itulah yang membuat "sejak proses dimulai" tidak dapat
	// dinyatakan sebagai angka. Ditulis sekali di NewTracker, tidak pernah
	// bermutasi, jadi ia tidak memerlukan kunci.
	startedAtMs int64
}

// NewTracker membuat Tracker. opt dianggap sudah divalidasi oleh config; nilai yang
// tidak masuk akal hanya diberi lantai di sini agar Tracker tetap aman dipakai
// dalam uji yang membangun Options-nya sendiri.
func NewTracker(loc nodeSource, opt Options, log *slog.Logger) *Tracker {
	if opt.CorrelationWindowMs <= 0 {
		opt.CorrelationWindowMs = 20000
	}
	if opt.IndependenceCellKm <= 0 {
		opt.IndependenceCellKm = 5
	}
	if opt.MinIndependentCells < 1 {
		opt.MinIndependentCells = 1
	}
	if opt.MaxOpen < 1 {
		opt.MaxOpen = 256
	}
	if opt.MaxTombstones < 1 {
		opt.MaxTombstones = 512
	}
	t := &Tracker{
		loc:           loc,
		log:           log,
		opt:           opt,
		now:           time.Now,
		newID:         newEventID,
		events:        make(map[string]*Event),
		index:         make(map[indexKey]map[string]*Event),
		counters:      newCounters(),
		nearConfirmed: make(map[string]*NearConfirmedEntry),
	}
	t.startedAtMs = t.now().UnixMilli()
	return t
}

// SetEmitter memasang tujuan emisi. Dipisahkan dari konstruktor karena dispatcher
// dan Tracker dibangun pada titik yang berbeda di main.go, dan Tracker tanpa
// emitter tetap sah: ia melacak, tetapi tidak ada yang mendengar.
func (t *Tracker) SetEmitter(e emitter) { t.emit = e }

// SetLedger memasang antrean persistensi (pola Set* yang sama dengan
// Dispatcher.SetLedger). Nil menonaktifkan penulisan durable.
//
// Catatan near-confirmation durable (P4-M2′) menempuh antrean yang SAMA, dan
// dideteksi lewat type assertion alih-alih lewat metode kedua pada persister:
// sebuah antrean yang tidak mengenalnya tetap sah sebagai persister, dan
// Tracker-nya tetap melacak — hanya jawabannya yang kembali hidup sepanjang satu
// proses saja.
func (t *Tracker) SetLedger(p persister) {
	t.persist = p
	if np, ok := p.(nearPersister); ok {
		t.nearPersist = np
	}
}

// Ingest adalah jalur masuk satu observasi terverifikasi.
//
// Bentuknya mengikuti §6.2 tepat: pencarian lokasi di LUAR kunci, seluruh
// keputusan di DALAM kunci tanpa satu pun I/O, emisi di luar kunci lagi.
//
// Trigger yang datang lewat verifier sudah membawa koordinat otoritatif dari
// baris iot_nodes yang sama dengan secret (LocationKnown=true), jadi tidak ada
// query lokasi kedua di sini. Pemanggil non-trigger tetap memakai fallback
// GetNodeLocation seperti sebelumnya.
func (t *Tracker) Ingest(ctx context.Context, in Input) {
	if in.NodeID == "" {
		return
	}

	if !in.LocationKnown {
		// Gagal tertutup, seperti consensus.Engine hari ini: node tanpa koordinat
		// tidak dapat menyumbang ke geometri apa pun, jadi ia bukan observasi yang
		// dapat dipakai — bukan observasi yang dipaksa masuk dengan lokasi nol.
		nl, err := t.loc.GetNodeLocation(ctx, in.NodeID)
		if err != nil {
			t.log.Warn("event: lokasi node tak ditemukan, observasi diabaikan",
				"node_id", in.NodeID, "err", err)
			return
		}
		in.Lat, in.Lon, in.LocationName = nl.Lat, nl.Lon, nl.LocationName
	}

	t.mu.Lock()
	transitions := t.ingestLocked(in)
	t.mu.Unlock()

	t.publish(ctx, transitions)
}

// publish mengirimkan transisi ke luar Tracker: EMISI lebih dulu, persistensi
// sesudahnya. Selalu di luar kunci, dan selalu dalam urutan itu.
//
// Urutannya adalah keseluruhan §9.5 dan bukan selera. Draf sebelumnya memanggil
// UpsertEvent secara sinkron dan MENGGULUNG BALIK transisinya bila penulisan itu
// gagal, yang artinya sebuah gangguan basis data MENEKAN peringatan gempa. Itu
// membalik satu-satunya kontrak yang Fase 1 tuliskan hitam di atas putih
// (internal/ledger: "pencatatan boleh gagal, jalur peringatan tidak") dan
// kegagalannya jauh lebih berbahaya: baris audit yang hilang ditemukan nanti oleh
// sebuah query, peringatan yang hilang ditemukan oleh sebuah gempa.
func (t *Tracker) publish(ctx context.Context, ts []Snapshot) {
	// Kuras antrean tepi-FINAL (D-037) lebih dulu, di bawah kunci singkat
	// tanpa I/O — pola yang sama dengan flushNearConfirmed di bawah.
	t.mu.Lock()
	local := t.localPending
	t.localPending = nil
	prelim := t.prelimPending
	t.prelimPending = nil
	prelimCreated := t.prelimCreatedPending
	t.prelimCreatedPending = nil
	t.mu.Unlock()

	// Tepi-FINAL Admin Node (D-037): snapshot non-transisi diserahkan HANYA
	// kepada emitter yang menyatakannya sanggup (type assertion, pola yang
	// sama dengan nearPersister di SetLedger) — recorder replay, harness
	// biasa, dan probe latensi tidak tersentuh karena mereka tidak
	// mengimplementasikannya. Berdiri SEBELUM early-return ts-kosong di
	// bawah: tepi justru lahir tepat saat tidak ada transisi, dan
	// melewatkannya di sini berarti membuangnya diam-diam. Loop emisi normal
	// di bawah tidak berubah; penyerahan tepi di sini async (goroutine di
	// Bridge) sehingga tidak ada urutan emisi yang dijanjikan dengannya.
	if t.emit != nil {
		if edge, ok := t.emit.(adminEdgeEmitter); ok {
			for _, s := range local {
				edge.EmitAdminEdge(ctx, s)
			}
		}
		// Tepi-PRELIM Admin (keputusan D-043): diserahkan HANYA kepada
		// emitter yang menyatakannya sanggup (type assertion terpisah —
		// pola yang sama dengan tepi-FINAL). Recorder replay, harness
		// biasa, dan probe latensi tidak mengimplementasikannya sehingga
		// tetap tuli terhadap tepi ini, sama seperti terhadap tepi-FINAL.
		if edge, ok := t.emit.(adminPrelimEdgeEmitter); ok {
			for _, s := range prelim {
				edge.EmitAdminPrelimEdge(ctx, s)
			}
		}
		// Snapshot pra-wujud S4 pada snapshot UNCONFIRMED hasil PRELIM:
		// interface terpisah dengan pola type assertion yang sama supaya
		// recorder replay, harness biasa, dan probe latensi tetap tuli
		// terhadapnya. Tidak ada urutan yang dijanjikan dengan kedua tepi
		// di atas (semuanya async di Bridge).
		if created, ok := t.emit.(adminPrelimCreatedEmitter); ok {
			for _, s := range prelimCreated {
				created.EmitAdminPrelimCreated(ctx, s)
			}
		}
	}

	// Pembilasan catatan near-confirmation (P4-M2′) menutup fungsi ini, dan
	// itulah sebabnya jalur kosong TIDAK lagi kembali lebih awal di sini: sebuah
	// persilangan ambang boleh terjadi tanpa satu pun transisi (UNCONFIRMED ->
	// UNCONFIRMED ilegal, §5.2), jadi ts kosong adalah kasus NYATA yang tetap
	// memiliki sesuatu untuk dicatat. Kembali lebih awal akan membuat justru
	// persilangan sunyi — yang paling umum pada fleet kecil — menjadi satu-satunya
	// yang tidak pernah durable.
	if len(ts) == 0 {
		t.flushNearConfirmed()
		return
	}

	if t.emit != nil {
		for _, s := range ts {
			t.emit.EmitTransition(ctx, s)
		}
	}

	// Pengukuran latensi P4-M3′ (D-011) DI SINI, setelah emisi, sebelum
	// persistensi. Posisinya adalah keseluruhan alasannya:
	//
	//   - SETELAH emisi, jadi tidak ada satu pun jam yang dibaca, kunci yang
	//     diambil, atau cabang yang dievaluasi sebelum frame keluar. Sebuah
	//     peringatan tidak boleh menunggu instrumentasinya sendiri (S1).
	//   - emit_at karena itu berarti "saat frame sudah diserahkan ke sink", yang
	//     memang batas tahap yang diukur. Ia BUKAN waktu tiba di perangkat: tidak
	//     ada tahap sisi klien di angka ini.
	//   - Kegagalan tidak mungkin di sini — tidak ada I/O — dan tetap begitu:
	//     apa pun yang ditambahkan ke blok ini nanti harus tetap tidak dapat
	//     mengembalikan galat, karena tidak ada pemanggil yang dapat
	//     menanganinya tanpa mempengaruhi jalur peringatan.
	t.observeLatency(ts)

	// Persistensi menyusul, per transisi, satu satuan masing-masing. Tidak ada
	// satu pun jalur di sini yang dapat mengembalikan galat ke pemanggil: satuan
	// yang dibuang atau gagal hanya menjadi counter (§15.5).
	if t.persist != nil {
		for _, s := range ts {
			t.persist.RecordEventUnit(t.unitFor(s))
		}
	}

	// Catatan near-confirmation TERAKHIR, setelah emisi dan setelah satuan
	// event-nya. Urutannya mengikuti alasan yang sama seperti seluruh §9.5:
	// pencatatan tidak boleh berada di depan apa pun yang dilihat pengguna. Ia
	// juga di luar cabang t.persist == nil, karena antreannya dideteksi terpisah
	// (lihat SetLedger) dan salah satu dari keduanya boleh ada tanpa yang lain.
	t.flushNearConfirmed()
}

// flushNearConfirmed mengantrekan setiap entri near-confirmed yang berubah sejak
// pembilasan terakhir. WAJIB dipanggil di LUAR t.mu.
//
// Slice-nya DITUKAR di bawah kunci lalu dipakai di luarnya: mengantre di bawah
// kunci akan berarti Tracker memegang mutex-nya sementara goroutine drain
// mungkin memblokir, dan itu tepat hal yang membuat banner paket ini ada.
func (t *Tracker) flushNearConfirmed() {
	t.mu.Lock()
	pending := t.nearPending
	t.nearPending = nil
	t.mu.Unlock()

	t.persistNearConfirmed(pending)
}

// observeLatency mencatat kedua tahap latensi server untuk sekumpulan transisi
// yang BARU SAJA diemisikan.
//
// Satu pengambilan kunci untuk seluruh batch, dan satu pembacaan jam untuk
// seluruh batch: transisi-transisi ini diemisikan dalam satu loop tanpa I/O di
// antaranya, jadi memberi masing-masing emit_at sendiri akan mengukur biaya loop
// alih-alih biaya jalurnya.
//
// OriginTS == 0 dilewati. Nol bukan "onset pada epoch"; ia berarti event ini tidak
// punya jangkar onset yang dapat dipertanggungjawabkan (baris pra-Fase-3 yang
// direkonsiliasi, misalnya), dan latensi terhadap jangkar yang tidak ada bukan
// nol — ia tidak terdefinisi.
//
// KEDUA tahap tidak memakai himpunan transisi yang sama, dan itu disengaja:
//
//   - onset->decided HANYA untuk transisi ke UNCONFIRMED dan CONFIRMED. Tahap ini
//     menjawab "berapa lama sejak tanah bergerak sampai sistem memutuskan sesuatu
//     yang dikirim ke orang", dan hanya kedua state itu yang melakukannya.
//     RESOLVED dan CANCELLED dibuang karena waktunya BUKAN latensi yang diukur:
//     sweep menaikkannya ResolveAfterMs setelah bukti terakhir, secara konfigurasi
//     (§9.4). Memasukkannya akan membuat p95 melaporkan timer resolve — puluhan
//     detik, sesuai desain — sebagai latensi deteksi, yaitu satu angka buruk yang
//     tidak menggambarkan apa pun yang rusak.
//   - decided->emit untuk SETIAP transisi. Tahap ini biaya jalur penyerahan frame,
//     dan biaya itu tidak bergantung pada state tujuan.
func (t *Tracker) observeLatency(ts []Snapshot) {
	emitAt := t.now().UnixMilli()

	t.mu.Lock()
	defer t.mu.Unlock()

	for _, s := range ts {
		if s.OriginTS > 0 && isDetectionDecision(s.To) {
			t.latency.observeOnsetToDecided(s.OriginTSSource, s.DecidedAt-s.OriginTS)
		}
		t.latency.observeDecidedToEmit(emitAt - s.DecidedAt)
	}
}

// isDetectionDecision benar untuk state yang keputusannya digerakkan BUKTI, jadi
// jarak dari onset ke keputusan itu adalah latensi sistem. State terminal
// digerakkan waktu, bukan bukti — lihat catatan di observeLatency.
func isDetectionDecision(to State) bool {
	return to == StateUnconfirmed || to == StateConfirmed
}

func (t *Tracker) markEdgeFired(eventID string, revision int, flagOf func(*Event) *bool) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	e, ok := t.events[eventID]
	if !ok || e.State != StateUnconfirmed || e.Revision != revision {
		return false
	}
	flag := flagOf(e)
	if *flag {
		return false
	}
	*flag = true
	return true
}

// MarkAdminEdgeFired mengakuikan satu tepi-FINAL Admin yang telah lolos gate
// trusted-local. Sama seperti PRELIM, kandidat tidak mengonsumsi flag sebelum
// kelayakan; FINAL pertama yang ineligible tidak mematikan FINAL berikutnya.
func (t *Tracker) MarkAdminEdgeFired(eventID string, revision int) bool {
	return t.markEdgeFired(eventID, revision, func(e *Event) *bool { return &e.adminEdgeFired })
}

// MarkAdminPrelimEdgeFired mengakuikan satu tepi-PRELIM Admin yang telah lolos
// gate warning. Bridge memanggilnya setelah kelayakan dinilai, sehingga
// observasi pertama yang tidak layak tidak menghabiskan kesempatan episode.
//
// Pengakuan hanya berlaku bila event masih ada, masih UNCONFIRMED, dan masih
// berada pada revision snapshot yang dinilai. Bila event sudah CONFIRMED,
// terminal, direkonsiliasi, atau sudah maju revision, callback menjawab false
// dan Bridge tidak menerbitkan advisory stale.
func (t *Tracker) MarkAdminPrelimEdgeFired(eventID string, revision int) bool {
	return t.markEdgeFired(eventID, revision, func(e *Event) *bool { return &e.adminPrelimEdgeFired })
}

// Keempat callback ledger.EventPersistObserver. Counter-nya dimiliki Tracker
// karena §15.5 mendaftarkannya bersama counter event lain, sedangkan
// kegagalannya terjadi di goroutine drain — jadi ia dilaporkan kembali ke sini
// alih-alih dihitung di dua tempat yang dapat saling menyimpang.
func (t *Tracker) EventPersistDropped() { t.bumpCounter(func(c *counters) { c.persistDropped++ }) }
func (t *Tracker) EventUpsertFailed()   { t.bumpCounter(func(c *counters) { c.upsertFailures++ }) }
func (t *Tracker) EventStateLogSkipped() {
	t.bumpCounter(func(c *counters) { c.stateLogSkipped++ })
}
func (t *Tracker) EventStateLogFailed() {
	t.bumpCounter(func(c *counters) { c.stateLogFailures++ })
}

// Kedua callback P4-M2′. Terpisah dari keempat di atas dengan alasan yang sama
// seperti counter-nya terpisah: kehilangan baris earthquake_events dan kehilangan
// jawaban forensik adalah dua kerugian berbeda, dan satu counter untuk keduanya
// akan menyembunyikan yang mana yang sedang terjadi.
func (t *Tracker) EventNearConfirmedDropped() {
	t.bumpCounter(func(c *counters) { c.nearConfirmedDropped++ })
}
func (t *Tracker) EventNearConfirmedUpsertFailed() {
	t.bumpCounter(func(c *counters) { c.nearConfirmedUpsertFailures++ })
}

// bumpCounter menaikkan satu counter di bawah kunci Tracker. Kunci yang SAMA,
// bukan kunci kedua maupun atomics: setiap kenaikan counter lain sudah terjadi di
// bawahnya, dan dua mekanisme perlindungan untuk satu struct adalah dua tempat
// yang dapat saling menyimpang.
func (t *Tracker) bumpCounter(f func(*counters)) {
	t.mu.Lock()
	f(&t.counters)
	t.mu.Unlock()
}
