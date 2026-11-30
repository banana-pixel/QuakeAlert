// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package event

import (
	"context"
	"sync"
	"testing"
	"time"

	"github.com/banana-pixel/quakealert/server/internal/dispatch"
)

// --- Jalur PRODUKSI peringatan pra-wujud (D-044) -----------------------------
//
// Yang dibuktikan di sini: frame produksi tidak pernah bertanda uji/otoritas,
// hanya lahir dari kontribusi berfase PRELIM, memakai validity konfigurasi
// eksplisit, berbagi tepat-sekali/spend-once dengan siklus S4, dan bahwa jalur
// uji serta produksi saling-mengecualikan.

type fakeProdPrelimSink struct {
	mu     sync.Mutex
	frames []*dispatch.AlertMessage
}

func (f *fakeProdPrelimSink) DispatchPrelimEarlyWarningFrame(_ context.Context, msg *dispatch.AlertMessage) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.frames = append(f.frames, msg)
}

func (f *fakeProdPrelimSink) count() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return len(f.frames)
}

func (f *fakeProdPrelimSink) at(i int) *dispatch.AlertMessage {
	f.mu.Lock()
	defer f.mu.Unlock()
	if i < 0 || i >= len(f.frames) {
		return nil
	}
	return f.frames[i]
}

func waitForProd(t *testing.T, f *fakeProdPrelimSink, want int) {
	t.Helper()
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if f.count() >= want {
			return
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatalf("frame pra-wujud produksi = %d, mau >= %d", f.count(), want)
}

type prodWarnRig struct {
	sink  *lockedSink
	local *fakeLocalSink
	prod  *fakeProdPrelimSink
	src   *fakeAdminSource
	h     *harness
}

func newProdWarnRig(t *testing.T, validityMs int64) *prodWarnRig {
	t.Helper()
	h := newHarness(t)
	prod := &fakeProdPrelimSink{}
	local := &fakeLocalSink{}
	src := &fakeAdminSource{state: adminEligibleState(), ok: true}
	b := NewBridge(&lockedSink{})
	b.SetAdminNodeHook(src, local)
	b.SetPrelimWarningProdSink(prod, validityMs)
	b.SetAdminPrelimEdgeAcknowledger(h.trk)
	b.SetAdminEdgeAcknowledger(h.trk)
	h.trk.SetEmitter(b)
	h.node(adminTestStation, -6.87, 107.54)
	return &prodWarnRig{sink: b.sink.(*lockedSink), local: local, prod: prod, src: src, h: h}
}

func (r *prodWarnRig) setHeartbeatAge(age time.Duration) {
	r.src.mu.Lock()
	r.src.state.HeartbeatAge = age
	r.src.mu.Unlock()
}

// 1 + 3: PRELIM yang menciptakan UNCONFIRMED mengangkat frame produksi
// non-uji, non-trusted_local, validity konfigurasi; replay/tepi kedua tidak
// menggandakan.
func TestPrelimProdRaisesOnCreatedTransition(t *testing.T) {
	r := newProdWarnRig(t, 30_000)

	r.h.ingest(v2admin(adminTestStation, 90, onsetBase, PhasePrelim, 700))
	waitForProd(t, r.prod, 1)

	frame := r.prod.at(0)
	if frame.Type != dispatch.TypeAlert || frame.IsTest {
		t.Fatalf("frame pengangkatan salah: type=%q is_test=%v", frame.Type, frame.IsTest)
	}
	if frame.TrustedLocal {
		t.Fatal("trusted_local bocor ke jalur produksi (D-036 tidak boleh diperluas)")
	}
	if frame.ValidityMs != 30_000 {
		t.Fatalf("validity = %d, mau nilai konfigurasi 30000", frame.ValidityMs)
	}
	if frame.EventState != string(StateUnconfirmed) || frame.EventRevision != 1 {
		t.Fatalf("metadata siklus hidup salah: state=%q rev=%d", frame.EventState, frame.EventRevision)
	}

	// Advisory transisi tetap satu dan push=false (D-043 utuh).
	waitLockedAdvisory(t, r.sink, 1)

	// Replay obs_seq yang sama: bukan pembuatan — nol frame baru.
	r.h.ingest(v2admin(adminTestStation, 90, onsetBase, PhasePrelim, 700))
	time.Sleep(120 * time.Millisecond)
	if got := r.prod.count(); got != 1 {
		t.Fatalf("pengangkatan ganda dari replay: %d", got)
	}

	// PRELIM kedua: wasPrelim mematikan tepi — spend-once tetap satu.
	r.h.ingest(v2admin(adminTestStation, 95, onsetBase+3000, PhasePrelim, 701))
	time.Sleep(120 * time.Millisecond)
	if got := r.prod.count(); got != 1 {
		t.Fatalf("spend-once produksi dilanggar: %d", got)
	}
}

// 4: PRELIM di atas ambang klasifikasi tetapi di bawah lantai 60 gal tidak
// pernah mengangkat (frame produksi nol), sementara advisory D-043 tetap ada.
func TestPrelimProdBellowFloorSilent(t *testing.T) {
	r := newProdWarnRig(t, 30_000)

	r.h.ingest(v2admin(adminTestStation, AdminNodeMinPGAGal-0.01, onsetBase, PhasePrelim, 700))
	waitLockedAdvisory(t, r.sink, 1)
	time.Sleep(120 * time.Millisecond)
	if got := r.prod.count(); got != 0 {
		t.Fatalf("lantai 60 gal bocor di jalur produksi: %d", got)
	}
}

// 5: PRELIM di bawah ambang klasifikasi publik tetap bungkam total.
func TestPrelimProdBellowClassificationSilent(t *testing.T) {
	r := newProdWarnRig(t, 30_000)

	r.h.ingest(v2admin(adminTestStation, MinPGAGal-1, onsetBase, PhasePrelim, 700))
	time.Sleep(150 * time.Millisecond)
	if got := r.prod.count(); got != 0 {
		t.Fatalf("ambang klasifikasi bocor di jalur produksi: %d", got)
	}
	if got, _ := lockedAdvisories(r.sink); len(got) != 0 {
		t.Fatalf("event di bawah klasifikasi menerbitkan advisory: %d", len(got))
	}
}

// 6: PRELIM yang menempel setelah FINAL kontributor yang sama tidak pernah
// menjadi pengangkatan produksi (gerbang fase D-044). Perilaku jalur uji yang
// sudah ada tidak diuji ulang di sini — lihat TestPrelimCreatedAfterFinalKeepsSpendOnce.
func TestPrelimProdRefusesPrelimAfterFinal(t *testing.T) {
	r := newProdWarnRig(t, 30_000)

	// FINAL pembuka menciptakan event: jalur pembuatan menolak fase FINAL.
	r.h.ingest(v2admin(adminTestStation, 150, onsetBase, PhaseFinal, 700))
	waitForLocal(t, r.local, 1)
	time.Sleep(120 * time.Millisecond)
	if got := r.prod.count(); got != 0 {
		t.Fatalf("FINAL pembuka mengangkat pra-wujud produksi: %d", got)
	}

	// PRELIM telat menempel: fase kontributor menempel FINAL — gerbang fase
	// produksi menolak, alarm lokal tidak berubah.
	r.h.ingest(v2admin(adminTestStation, 90, onsetBase+3000, PhasePrelim, 701))
	time.Sleep(150 * time.Millisecond)
	if got := r.prod.count(); got != 0 {
		t.Fatalf("PRELIM setelah FINAL mengangkat produksi: %d", got)
	}
	if got := r.local.count(); got != 1 {
		t.Fatalf("alarm lokal D-036 berubah: %d", got)
	}
}

// 2: FINAL yang layak diserap BISU di jalur produksi — alarm trusted_local
// nyata menyusul pada 20 km yang sama; tidak ada frame pra-wujud kedua dan
// timer tidak menangis setelah spend.
func TestPrelimProdAbsorbsEligibleFinal(t *testing.T) {
	r := newProdWarnRig(t, 800)

	r.h.ingest(v2admin(adminTestStation, 90, onsetBase, PhasePrelim, 700))
	waitForProd(t, r.prod, 1)

	r.h.ingest(v2admin(adminTestStation, 150, onsetBase, PhaseFinal, 701))
	waitForLocal(t, r.local, 1)

	// Lewati validity: spend sudah mematikan timer, jadi tidak ada penarikan.
	time.Sleep(time.Second)
	if got := r.prod.count(); got != 1 {
		t.Fatalf("FINAL layak mengirim frame pra-wujud tambahan: %d", got)
	}
	if got := r.local.first(); got == nil || !got.TrustedLocal {
		t.Fatalf("alarm trusted_local nyata tidak berubah: %+v", got)
	}
}

// 9: FINAL yang tidak lagi layak menarik peringatan produksi dengan
// EVENT_RESOLVED/CANCELLED pada revision pengangkatan.
func TestPrelimProdWithdrawsOnIneligibleFinal(t *testing.T) {
	r := newProdWarnRig(t, time.Hour.Milliseconds())

	r.h.ingest(v2admin(adminTestStation, 90, onsetBase, PhasePrelim, 700))
	waitForProd(t, r.prod, 1)
	raised := r.prod.at(0)

	// FINAL tiba saat otoritas tidak lagi layak (heartbeat basi). PGA tetap
	// 150 agar penolakan berasal dari gerbang kelayakan, bukan lantai.
	r.setHeartbeatAge(AdminNodeHeartbeatMaxAge + time.Minute)
	r.h.ingest(v2admin(adminTestStation, 150, onsetBase, PhaseFinal, 701))
	waitForProd(t, r.prod, 2)

	w := r.prod.at(1)
	if w.Type != dispatch.TypeResolved || w.EventState != "CANCELLED" || w.EventRevision != raised.EventRevision {
		t.Fatalf("penarikan FINAL-tak-layak salah: type=%q state=%q rev=%d (angkat %d)",
			w.Type, w.EventState, w.EventRevision, raised.EventRevision)
	}
	if w.IsTest || w.TrustedLocal {
		t.Fatalf("penarikan produksi membawa penanda terlarang: is_test=%v trusted_local=%v", w.IsTest, w.TrustedLocal)
	}
	if got := r.local.count(); got != 0 {
		t.Fatalf("FINAL tak layak tetap mengangkat alarm lokal: %d", got)
	}

	// Outcome kedua tidak boleh menggandakan penarikan.
	time.Sleep(120 * time.Millisecond)
	if got := r.prod.count(); got != 2 {
		t.Fatalf("penarikan ganda: %d", got)
	}
}

// 9: terminal RESOLVED menarik peringatan produksi dengan state nyata.
func TestPrelimProdWithdrawsOnTerminal(t *testing.T) {
	r := newProdWarnRig(t, time.Hour.Milliseconds())

	r.h.ingest(v2admin(adminTestStation, 90, onsetBase, PhasePrelim, 700))
	waitForProd(t, r.prod, 1)
	raised := r.prod.at(0)

	r.h.clock.advance(time.Duration(defaultOptions().ResolveAfterMs+1) * time.Millisecond)
	r.h.trk.sweep(context.Background())
	waitForProd(t, r.prod, 2)

	w := r.prod.at(1)
	if w.Type != dispatch.TypeResolved || w.EventState != string(StateResolved) || w.EventRevision != raised.EventRevision {
		t.Fatalf("penarikan terminal salah: type=%q state=%q rev=%d", w.Type, w.EventState, w.EventRevision)
	}
}

// 9: kedaluwarsa validity produksi menarik tepat-sekali.
func TestPrelimProdExpiryWithdrawsExactlyOnce(t *testing.T) {
	r := newProdWarnRig(t, 40)

	r.h.ingest(v2admin(adminTestStation, 90, onsetBase, PhasePrelim, 700))
	waitForProd(t, r.prod, 2)

	w := r.prod.at(1)
	if w.Type != dispatch.TypeResolved || w.EventState != "CANCELLED" {
		t.Fatalf("penarikan kedaluwarsa salah: type=%q state=%q", w.Type, w.EventState)
	}
	time.Sleep(150 * time.Millisecond)
	if got := r.prod.count(); got != 2 {
		t.Fatalf("penarikan ganda dari timer produksi: %d", got)
	}
}

// 9: episode baru (event_id baru) mengangkat sendiri tanpa menyentuh episode
// sebelumnya.
func TestPrelimProdSplitEpisodeRaisesOwn(t *testing.T) {
	r := newProdWarnRig(t, time.Hour.Milliseconds())

	r.h.ingest(v2admin(adminTestStation, 90, onsetBase, PhasePrelim, 700))
	waitForProd(t, r.prod, 1)

	r.h.clock.advance(25 * time.Second)
	r.h.ingest(v2admin(adminTestStation, 95, onsetBase+25_000, PhasePrelim, 701))
	waitForProd(t, r.prod, 2)

	first, second := r.prod.at(0), r.prod.at(1)
	if first.EventID == second.EventID {
		t.Fatal("pembelah episode tidak menghasilkan event_id baru")
	}
	if second.EventRevision != 1 {
		t.Fatalf("revision episode baru salah: %d", second.EventRevision)
	}
}

// Sink uji dan sink produksi saling-mengecualikan; validity tak sah tidak
// pernah memasang jalur produksi (fail-closed).
func TestPrelimProdSinkExclusivityAndValidityGate(t *testing.T) {
	// Validity nol/tak sah: tidak ada jalur produksi yang terpasang.
	b := NewBridge(&lockedSink{})
	prod := &fakeProdPrelimSink{}
	b.SetPrelimWarningProdSink(prod, 0)
	b.SetPrelimWarningProdSink(nil, 1000)
	if b.prelimWarning != nil {
		t.Fatal("jalur produksi terpasang dengan validity tak sah")
	}

	// Produksi lebih dulu → pemasangan uji ditolak.
	b.SetPrelimWarningProdSink(prod, 30_000)
	testSink := &fakePrelimSink{}
	b.SetPrelimWarningSink(testSink)
	if b.prelimWarning.sink != nil {
		t.Fatal("sink uji menempel di samping jalur produksi")
	}
	b.SetAdminNodeHook(&fakeAdminSource{state: adminEligibleState(), ok: true}, &fakeLocalSink{})
	b.EmitAdminPrelimEdge(context.Background(), adminSnap(PhasePrelim, 100))
	waitForProd(t, prod, 1)
	if got := testSink.count(); got != 0 {
		t.Fatalf("frame uji terkirim dari jalur produksi: %d", got)
	}

	// Uji lebih dulu → pemasangan produksi ditolak.
	b2 := NewBridge(&lockedSink{})
	testSink2 := &fakePrelimSink{}
	b2.SetPrelimWarningSink(testSink2)
	prod2 := &fakeProdPrelimSink{}
	b2.SetPrelimWarningProdSink(prod2, 1000)
	if b2.prelimWarning.prodSink != nil {
		t.Fatal("sink produksi menempel di samping jalur uji")
	}
	b2.SetAdminNodeHook(&fakeAdminSource{state: adminEligibleState(), ok: true}, &fakeLocalSink{})
	b2.EmitAdminPrelimEdge(context.Background(), adminSnap(PhasePrelim, 100))
	waitForPrelim(t, testSink2, 1)
	time.Sleep(80 * time.Millisecond)
	if got := prod2.count(); got != 0 {
		t.Fatalf("frame produksi terkirim dari jalur uji: %d", got)
	}
}

func TestPrelimFrames_ShareAllCommonFields(t *testing.T) {
	s := Snapshot{
		EventID:          "evt-prelim-1",
		MMIScale:         "V",
		IntensityLabel:   "V",
		PeakPGA:          42.5,
		CentroidLat:      -6.91,
		CentroidLon:      107.61,
		LocationName:     "Bandung",
		DecidedAt:        1_781_913_558_000,
		NodeCount:        2,
		To:               StateUnconfirmed,
		Revision:         3,
		OriginTS:         1_781_913_550_000,
		OriginTSSource:   "first_onset",
		IndependentCells: 1,
	}

	tf := prelimTestFrame(s)
	pf := prelimProductionFrame(s, 65_000)

	if !tf.IsTest || tf.TrustedLocal || tf.ValidityMs != prelimTestWarningValidityMs {
		t.Fatalf("unexpected test frame flags/validity: %+v", tf)
	}
	if pf.IsTest || pf.TrustedLocal || pf.ValidityMs != 65_000 {
		t.Fatalf("unexpected prod frame flags/validity: %+v", pf)
	}

	tfCopy := *tf
	pfCopy := *pf
	tfCopy.IsTest = false
	tfCopy.ValidityMs = 0
	pfCopy.ValidityMs = 0
	if tfCopy != pfCopy {
		t.Fatalf("common fields diverged:\ntest: %+v\nprod: %+v", tfCopy, pfCopy)
	}
}
