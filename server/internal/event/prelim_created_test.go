// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package event

import (
	"context"
	"testing"
	"time"

	"github.com/banana-pixel/quakealert/server/internal/dispatch"
)

// --- Pengangkatan pra-wujud S4 pada snapshot UNCONFIRMED hasil PRELIM Admin ---
//
// Uji di berkas ini menggerakkan Tracker PRODUKSI lewat harness yang sama
// dengan berkas-berkas admin lain (input deterministik, jam palsu, I/O palsu).
// Yang dibuktikan: masukan PRELIM Admin Node yang SENDIRI membuat event
// UNCONFIRMED (jalur pembuatan, maupun DETECTED yang naik kelas lewat
// ambang 16,6) menilai pengangkatan pra-wujud secara arsitektural —
// PRELIM-before-FINAL armada SATU node (doc 12 §A/§E2, otorisasi pemilik
// S4) — dengan lantai 60 gal utuh, tepat-sekali per event, advisory
// transisi tidak berlipat, dan NOL bocor ke jalur alarm FINAL.

// warnRig memasang Bridge lengkap (advisory + trusted_local + penadahan
// pra-wujud) ke harness: satu-lengkapnya rig untuk jalur pengangkatan.
type warnRig struct {
	sink  *lockedSink
	local *fakeLocalSink
	ps    *fakePrelimSink
	h     *harness
}

func newWarnRig(t *testing.T) *warnRig {
	t.Helper()
	h := newHarness(t)
	ps := &fakePrelimSink{}
	local := &fakeLocalSink{}
	b := NewBridge(&lockedSink{})
	b.SetAdminNodeHook(&fakeAdminSource{state: adminEligibleState(), ok: true}, local)
	b.SetPrelimWarningSink(ps)
	b.SetAdminPrelimEdgeAcknowledger(h.trk)
	b.SetAdminEdgeAcknowledger(h.trk)
	h.trk.SetEmitter(b)
	h.node(adminTestStation, -6.87, 107.54)
	return &warnRig{sink: b.sink.(*lockedSink), local: local, ps: ps, h: h}
}

func (r *warnRig) waitWarn(t *testing.T, want int) {
	t.Helper()
	waitForPrelim(t, r.ps, want)
}

// lockedAdvisories mengembalikan semua advisory pada sink emisi normal
// beserta push masing-masing (urutan emisi).
func lockedAdvisories(ls *lockedSink) (advs []*dispatch.AlertMessage, pushs []bool) {
	msgs, ps := ls.snapshot()
	for i, m := range msgs {
		if m.Type == dispatch.TypeAdvisory {
			advs = append(advs, m)
			pushs = append(pushs, ps[i])
		}
	}
	return advs, pushs
}

// waitLockedAdvisory menunggu advisory ke-n (emisi transisi sinkron, tetapi
// pengangkatan async — polling tetap unggul untuk kesederhanaan seragam).
func waitLockedAdvisory(t *testing.T, ls *lockedSink, want int) {
	t.Helper()
	deadline := time.Now().Add(2 * time.Second)
	for {
		got, pushs := lockedAdvisories(ls)
		if len(got) >= want {
			for _, p := range pushs {
				if p {
					t.Fatal("advisory ikut push (harus push=false selamanya)")
				}
			}
			return
		}
		if time.Now().After(deadline) {
			t.Fatal("advisory tidak mencapai target")
		}
		time.Sleep(5 * time.Millisecond)
	}
}

// --- 1+2+3: pengangkatan tepat-sekali saat pembuatan; advisory tidak berlipat --

func TestPrelimWarningRaisesOnCreatedTransition(t *testing.T) {
	r := newWarnRig(t)

	// PRELIM 90 gal milik satu-satunya node: MENCIPTAKAN event dan
	// transisinya ke UNCONFIRMED. Inilah kasus armada satu node yang dulu
	// selalu bungkam.
	r.h.ingest(v2admin(adminTestStation, 90, onsetBase, PhasePrelim, 700))
	r.waitWarn(t, 1)

	frame := r.ps.at(0)
	if frame.Type != dispatch.TypeAlert || !frame.IsTest {
		t.Fatalf("frame pengangkatan salah: type=%q is_test=%v", frame.Type, frame.IsTest)
	}
	if frame.TrustedLocal {
		t.Fatal("trusted_local bocor ke peringatan pra-wujud")
	}
	if frame.ValidityMs != 90_000 {
		t.Fatalf("validity = %d, mau placeholder 90000 (DPE-6)", frame.ValidityMs)
	}
	if frame.EventState != string(StateUnconfirmed) || frame.EventRevision != 1 {
		t.Fatalf("metadata siklus hidup salah: state=%q rev=%d", frame.EventState, frame.EventRevision)
	}

	// Advisory transisi TEPAT SATU, push=false — jalur baru tidak menggandakannya.
	waitLockedAdvisory(t, r.sink, 1)

	// Replay obs_seq sama (QoS retry): menempel, bukan pembuatan — NOL frame baru.
	r.h.ingest(v2admin(adminTestStation, 90, onsetBase, PhasePrelim, 700))
	time.Sleep(120 * time.Millisecond)
	if got := r.ps.count(); got != 1 {
		t.Fatalf("pengangkatan ganda dari replay: %d", got)
	}
	if got, _ := lockedAdvisories(r.sink); len(got) != 1 {
		t.Fatalf("advisory berlipat dari replay: %d", len(got))
	}

	// PRELIM berulang obs_seq berbeda dalam jendela korelasi: menempel (bukan
	// pembelah), wasPrelim=true — NOL frame apa pun.
	r.h.ingest(v2admin(adminTestStation, 95, onsetBase+3000, PhasePrelim, 701))
	time.Sleep(120 * time.Millisecond)
	if got := r.ps.count(); got != 1 {
		t.Fatalf("pengangkatan ganda dari PRELIM ke-2: %d", got)
	}
	if got, _ := lockedAdvisories(r.sink); len(got) != 1 {
		t.Fatalf("advisory berlipat dari PRELIM ke-2: %d", len(got))
	}
	if got := r.local.count(); got != 0 {
		t.Fatalf("frame lokal bocor: %d", got)
	}

	// Tepi-PRELIM D-043 tidak memancarkan advisory tambahan setelah pembuatan:
	// transisi sudah membawa advisory, dan acknowledgment Bridge mengonsumsi
	// hak tepat-sekali setelah gate warning lolos.
	ev := r.h.only()
	if !ev.adminPrelimEdgeFired {
		t.Fatal("tepi D-043 belum diakui setelah pengangkatan pembuatan yang eligible")
	}
}

// --- 4: lantai AdminNodeMinPGAGal TIDAK direlaksasi pada jalur pembuatan ---

func TestPrelimWarningFloorHeldOnCreatedTransition(t *testing.T) {
	r := newWarnRig(t)

	// PRELIM di bawah AdminNodeMinPGAGal: event tetap menjadi publik (UNCONFIRMED, advisory),
	// tetapi pengangkatan menolak lantainya.
	r.h.ingest(v2admin(adminTestStation, AdminNodeMinPGAGal-0.01, onsetBase, PhasePrelim, 700))
	waitLockedAdvisory(t, r.sink, 1)
	time.Sleep(120 * time.Millisecond)

	if got := r.ps.count(); got != 0 {
		t.Fatalf("lantai ikut direlaksasi oleh jalur pembuatan: %d frame", got)
	}
	if got, _ := lockedAdvisories(r.sink); len(got) != 1 {
		t.Fatalf("advisory transisi berubah: %d", len(got))
	}
	if got := r.local.count(); got != 0 {
		t.Fatalf("frame lokal bocor: %d", got)
	}
}

// --- 5: di bawah ambang 16,6 tetap hening; naik-kelas PRELIM tetap menilai -------

func TestPrelimCreatedDetectedSilentThenLiftRaises(t *testing.T) {
	r := newWarnRig(t)

	// PRELIM 10 gal: di bawah ambang publik — DETECTED di memori saja,
	// tanpa frame apa pun.
	r.h.ingest(v2admin(adminTestStation, 10, onsetBase, PhasePrelim, 700))
	time.Sleep(120 * time.Millisecond)
	if got, _ := lockedAdvisories(r.sink); len(got) != 0 {
		t.Fatalf("DETECTED bocor ke advisory: %d", len(got))
	}
	if got := r.ps.count(); got != 0 {
		t.Fatalf("DETECTED bocor ke pengangkatan: %d", got)
	}

	// PRELIM kedua (obs_seq baru, dalam jendela korelasi) dengan puncak yang
	// naik melintasi 16,6: event naik kelas DETECTED→UNCONFIRMED dari
	// kontribusi PRELIM itu sendiri — snapshot "PRELIM-updated" doc 12 §E2 —
	// dan justru DI SINI pengangkatan dinilai, tepat-sekali.
	r.h.ingest(v2admin(adminTestStation, 90, onsetBase+5000, PhasePrelim, 701))
	r.waitWarn(t, 1)
	waitLockedAdvisory(t, r.sink, 1)
	if got := r.local.count(); got != 0 {
		t.Fatalf("frame lokal bocor: %d", got)
	}
}

// --- 6: membuka dengan FINAL; PRELIM lampat hanya lewat tepi pratiek lamanya ----

func TestPrelimCreatedAfterFinalKeepsSpendOnce(t *testing.T) {
	r := newWarnRig(t)

	// FINAL pembuka: event tercipta UNCONFIRMED oleh FINAL → alarm REAL
	// trusted_local (D-036), advisory transisi satu, NOL pengangkatan
	// (jalur pembuatan menolak kontribusi berfase FINAL).
	r.h.ingest(v2admin(adminTestStation, 150, onsetBase, PhaseFinal, 700))
	waitForLocal(t, r.local, 1)
	waitLockedAdvisory(t, r.sink, 1)
	time.Sleep(120 * time.Millisecond)
	if got := r.ps.count(); got != 0 {
		t.Fatalf("FINAL mengangkat pra-wujud: %d", got)
	}

	// PRELIM telat menempel (bukan transisi): TEPi D-043 pratiek lamanya
	// berjalan persis seperti semula — pengangkatan dari jalur tepi
	// (perilaku sedia produksi, tidak diubah perbaikan ini); advisory tepi
	// biasanya tidak terbit karena fase kontributor menempel di FINAL
	// (veto EvaluateAdminNodePrelim sedia) — kedua jalur tidak disentuh.
	r.h.ingest(v2admin(adminTestStation, 90, onsetBase+3000, PhasePrelim, 701))
	time.Sleep(150 * time.Millisecond)
	if got := r.ps.count(); got != 1 {
		t.Fatalf("pengangkatan tepi pratiek: %d", got)
	}
	if got, pushs := lockedAdvisories(r.sink); len(got) != 1 || len(pushs) != 1 {
		t.Fatalf("advisory = %d (mau 1: transisi pembuka saja)", len(got))
	}

	// PRELIM kedua: wasPrelim mematikan tepi — tepat-sekali terjaga, NOL
	// frame apa pun, alarm lokal tetap miliknya.
	r.h.ingest(v2admin(adminTestStation, 95, onsetBase+5000, PhasePrelim, 702))
	time.Sleep(150 * time.Millisecond)
	if got := r.ps.count(); got != 1 {
		t.Fatalf("spend-once dilanggar: %d", got)
	}
	if got, _ := lockedAdvisories(r.sink); len(got) != 1 {
		t.Fatalf("advisory berubah dari PRELIM kedua: %d", len(got))
	}
	if got := r.local.count(); got != 1 {
		t.Fatalf("alarm lokal D-036 berubah: %d", got)
	}
}

// --- 7+8: FINAL setelah pengangkatan = upgrade; timer kedaluwarsa utuh ----------

func TestPrelimCreatedUpgradeOnFinalUnchanged(t *testing.T) {
	r := newWarnRig(t)

	r.h.ingest(v2admin(adminTestStation, 90, onsetBase, PhasePrelim, 700))
	r.waitWarn(t, 1)
	waitLockedAdvisory(t, r.sink, 1)

	// FINAL yang layak: alarm nyata tetap jalan (trusted_local 20 km), dan
	// outcome penyadapan = UPGRADE (salinan FINAL is_test, revision tidak
	// bumbu — tidak pernah menabrak dedup perangkat).
	r.h.ingest(v2admin(adminTestStation, 150, onsetBase, PhaseFinal, 700))
	waitForLocal(t, r.local, 1)
	r.waitWarn(t, 2)
	upgraded := r.ps.at(1)
	if upgraded.Type != dispatch.TypeAlert || !upgraded.IsTest {
		t.Fatalf("salinan upgrade salah: type=%q is_test=%v", upgraded.Type, upgraded.IsTest)
	}
	if upgraded.EventID != r.ps.at(0).EventID {
		t.Fatal("upgrade tidak berkorelasi event_id pengangkatan")
	}
	for _, f := range []*dispatch.AlertMessage{r.ps.at(0), upgraded} {
		if f.Type == dispatch.TypeResolved {
			t.Fatal("penarikan ikut terkirim bersama upgrade (XOR dilanggar)")
		}
	}
	if got := r.local.first(); got == nil || !got.TrustedLocal {
		t.Fatalf("dispatch lokal asli berubah: %+v", got)
	}

	// TIDAK ada penarik telat: timer mati karena upgrade menang spend.
	time.Sleep(150 * time.Millisecond)
	if got := r.ps.count(); got != 2 {
		t.Fatalf("frame liar setelah upgrade: %d", got)
	}
}

func TestPrelimCreatedExpiryWithdrawsExactlyOnce(t *testing.T) {
	r := newWarnRig(t)
	// validity disuntik SETELAH pemasangan: timer penarik terakhir (DPE-6)
	// dipendekkan — sungguh-sungguh hanya diuji jendela penarikan.
	if b, ok := r.h.trk.emit.(*Bridge); !ok || b.prelimWarning == nil {
		t.Fatal("Bridge tidak terpasang dengan penadahan")
	} else {
		b.prelimWarning.validityMs = 40
	}

	r.h.ingest(v2admin(adminTestStation, 90, onsetBase, PhasePrelim, 700))
	r.waitWarn(t, 1)
	waitLockedAdvisory(t, r.sink, 1)
	r.waitWarn(t, 2) // kedaluwarsa menangis jadi penarikan

	w := r.ps.at(1)
	if w.Type != dispatch.TypeResolved || w.EventState != "CANCELLED" || !w.IsTest {
		t.Fatalf("penarikan kedaluwarsa salah: type=%q state=%q is_test=%v", w.Type, w.EventState, w.IsTest)
	}
	time.Sleep(150 * time.Millisecond)
	if got := r.ps.count(); got != 2 {
		t.Fatalf("penarikan ganda dari timer: %d", got)
	}
}

// --- 9: pembelah episode tetap utuh — event hasil pembelah menangis sendiri ----

func TestPrelimCreatedSplitEpisodeRaisesOwnSpend(t *testing.T) {
	r := newWarnRig(t)

	// Episode 1: pengangkatan sendiri.
	r.h.ingest(v2admin(adminTestStation, 90, onsetBase, PhasePrelim, 700))
	r.waitWarn(t, 1)

	// Episode 2: onset >20 s dari onset TERCATAT (first-bound-wins) —
	// isSecondEpisodeLocked membelah jadi event baru; event BARU menangis
	// sekali untuk dirinya.
	r.h.clock.advance(25 * time.Second)
	r.h.ingest(v2admin(adminTestStation, 95, onsetBase+25_000, PhasePrelim, 701))
	r.waitWarn(t, 2)

	first, second := r.ps.at(0), r.ps.at(1)
	if first.EventID == second.EventID {
		t.Fatal("pembelah episode tidak menghasilkan event baru")
	}
	if second.EventRevision != 1 {
		t.Fatalf("revision event baru salah: %d", second.EventRevision)
	}

	// Replay episode kedua: pendek tepat-sekali episode-nya.
	r.h.ingest(v2admin(adminTestStation, 95, onsetBase+25_000, PhasePrelim, 701))
	time.Sleep(120 * time.Millisecond)
	if got := r.ps.count(); got != 2 {
		t.Fatalf("spend lintas episode bocor: %d", got)
	}
}

// --- 10: mata-mata emitter tanpa kapabilitas: snapshot pembuatan dibiarkan tuli —

func TestPrelimCreatedUnknownEmitterDeaf(t *testing.T) {
	h := newHarness(t)
	spy := &prelimSpyEmitter{}
	h.trk.SetEmitter(spy)
	h.node(adminTestStation, -6.87, 107.54)

	h.ingest(v2admin(adminTestStation, 90, onsetBase, PhasePrelim, 700))

	if got := len(spy.transitions); got != 1 {
		t.Fatalf("transisi = %d, mau 1", got)
	}
	if got := len(spy.prelimEdges); got != 0 {
		t.Fatalf("tepi D-043 = %d, mau 0 (pembuatan bukan tepi)", got)
	}
	if got := len(spy.finalEdges); got != 0 {
		t.Fatalf("tepi FINAL = %d, mau 0", got)
	}
}

// --- Gate bayangan pada jalur pembuatan: fase dan kepemilikan tetap dinilai ----

func TestPrelimCreatedGateHoldsPhaseAndOwnership(t *testing.T) {
	rec := &tapSink{}
	local := &fakeLocalSink{}
	b := NewBridge(rec)
	b.SetAdminNodeHook(&fakeAdminSource{state: adminEligibleState(), ok: true}, local)
	ps := &fakePrelimSink{}
	b.SetPrelimWarningSink(ps)

	// Kontribusi berfase FINAL dijalur pembuatan: gate bayangan menolak
	// fase FINAL (veto direlaksasi HANYA untuk kaki PRELIM) — NOL pengangkatan.
	b.EmitAdminPrelimCreated(context.Background(), adminSnap(PhaseFinal, 150))
	time.Sleep(120 * time.Millisecond)
	if got := ps.count(); got != 0 {
		t.Fatalf("gate fase FINAL bocor di jalur pembuatan: %d", got)
	}
	if got := local.count(); got != 0 {
		t.Fatalf("frame lokal bocor di jalur pembuatan: %d", got)
	}

	// Kontribusi milik node lain: NO_ADMIN_CONTRIBUTION — NOL pengangkatan.
	other := adminSnap(PhasePrelim, 150)
	other.Evidence.Contributors[0].NodeID = "NODE-0A1B2C3D"
	b.EmitAdminPrelimCreated(context.Background(), other)
	time.Sleep(120 * time.Millisecond)
	if got := ps.count(); got != 0 {
		t.Fatalf("kontribusi non-admin mengangkat: %d", got)
	}

	// Kontribusi PRELIM milik admin sendiri: SATU pengangkatan, NOL advisory
	// (jalur pembuatan TIDAK PERNAH menerbitkan advisory — dipesannya justru
	// membuktikan tidak ada duplikasi D-043 dari sini).
	if rec.count() != 0 {
		t.Fatalf("jalur pembuatan menerbitkan frame emisi normal: %d", rec.count())
	}
	b.EmitAdminPrelimCreated(context.Background(), adminSnap(PhasePrelim, 150))
	waitForPrelim(t, ps, 1)
	time.Sleep(50 * time.Millisecond)
	if got := rec.count(); got != 0 {
		t.Fatalf("advisory D-043 ikut dari jalur pembuatan: %d", got)
	}
	if got := local.count(); got != 0 {
		t.Fatalf("frame lokal bocor: %d", got)
	}
}
