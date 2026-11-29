// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package event

import (
	"context"
	"io"
	"log/slog"
	"sync"
	"testing"
	"time"

	"github.com/banana-pixel/quakealert/server/internal/store"
)

// An ineligible Admin FINAL must not permanently consume the FINAL edge.
func TestAdminFinalEdge_IneligibleFirstDoesNotConsume(t *testing.T) {
	r := eligibleEdgeRig(t)
	r.h.node("NODE-B", -6.87, 107.55)
	r.h.ingest(v2("NODE-B", 60, edgeOnset, PhasePrelim, 700))
	r.h.ingest(v2admin(adminTestStation, 10, edgeOnset, PhasePrelim, 701))
	r.h.ingest(v2admin(adminTestStation, AdminNodeMinPGAGal-1, edgeOnset, PhaseFinal, 702))
	time.Sleep(60 * time.Millisecond)
	if r.h.only().adminEdgeFired {
		t.Fatal("ineligible Admin FINAL consumed adminEdgeFired")
	}
	if got := r.local.count(); got != 0 {
		t.Fatalf("ineligible Admin FINAL emitted %d local frames", got)
	}

	r.h.ingest(v2admin(adminTestStation, 150, edgeOnset, PhaseFinal, 703))
	waitForLocal(t, r.local, 1)
	time.Sleep(50 * time.Millisecond)
	if got := r.local.count(); got != 1 {
		t.Fatalf("eligible retry local frames = %d, want 1", got)
	}
	if !r.h.only().adminEdgeFired {
		t.Fatal("eligible Admin FINAL retry did not acknowledge the edge")
	}
}

// Regular FINAL evidence must not consume the dedicated Admin FINAL edge.
func TestAdminFinalEdge_RegularFinalCannotConsume(t *testing.T) {
	r := eligibleEdgeRig(t)
	r.h.node("NODE-B", -6.87, 107.55)

	// Regular creates the event; Admin adds a PRELIM contribution while the
	// event is still UNCONFIRMED.
	r.h.ingest(v2("NODE-B", 60, edgeOnset, PhasePrelim, 700))
	r.h.ingest(v2admin(adminTestStation, 90, edgeOnset, PhasePrelim, 701))

	// Regular FINAL must be ordinary evidence only. It must not set the Admin
	// FINAL edge or emit a trusted-local frame.
	r.h.ingest(v2("NODE-B", 150, edgeOnset, PhaseFinal, 702))
	time.Sleep(50 * time.Millisecond)
	if r.h.only().adminEdgeFired {
		t.Fatal("Regular FINAL consumed adminEdgeFired")
	}
	if got := r.local.count(); got != 0 {
		t.Fatalf("Regular FINAL emitted %d local frames, want 0", got)
	}

	// Admin FINAL still owns the edge and emits exactly one local alarm.
	r.h.ingest(v2admin(adminTestStation, 150, edgeOnset, PhaseFinal, 703))
	waitForLocal(t, r.local, 1)
	time.Sleep(50 * time.Millisecond)
	if got := r.local.count(); got != 1 {
		t.Fatalf("local frames = %d, want exactly 1", got)
	}
	if !r.h.only().adminEdgeFired {
		t.Fatal("Admin FINAL did not set adminEdgeFired")
	}
}

// An Admin PRELIM below the warning floor must not consume the once-per-event
// opportunity; a later eligible PRELIM must still raise exactly one warning.
func TestAdminPrelimEdge_IneligibleFirstDoesNotConsume(t *testing.T) {
	r := newWarnRig(t)
	r.h.node("NODE-B", -6.87, 107.55)

	r.h.ingest(v2("NODE-B", 60, edgeOnset, PhasePrelim, 700))
	waitLockedAdvisory(t, r.sink, 1)

	// Ineligible Admin PRELIM: D-043 advisory is allowed, but the warning gate
	// is below the 60 gal floor. It must not set adminPrelimEdgeFired.
	r.h.ingest(v2admin(adminTestStation, 10, edgeOnset, PhasePrelim, 701))
	waitLockedAdvisory(t, r.sink, 2)
	if r.h.only().adminPrelimEdgeFired {
		t.Fatal("ineligible Admin PRELIM consumed adminPrelimEdgeFired")
	}
	if got := r.ps.count(); got != 0 {
		t.Fatalf("ineligible Admin PRELIM raised %d warnings, want 0", got)
	}

	// Later eligible update on the same event must trigger PRELIM.
	r.h.ingest(v2admin(adminTestStation, 100, edgeOnset, PhasePrelim, 702))
	waitForPrelim(t, r.ps, 1)
	waitLockedAdvisory(t, r.sink, 3)
	if !r.h.only().adminPrelimEdgeFired {
		t.Fatal("eligible Admin PRELIM did not acknowledge the edge")
	}

	// A third eligible update is exactly-once: no second warning.
	r.h.ingest(v2admin(adminTestStation, 110, edgeOnset, PhasePrelim, 703))
	time.Sleep(120 * time.Millisecond)
	if got := r.ps.count(); got != 1 {
		t.Fatalf("eligible Admin PRELIM emitted %d warnings, want 1", got)
	}
}

// CONFIRMED must never generate an UNCONFIRMED PRELIM edge or warning.
func TestAdminPrelimEdge_ConfirmedEventCannotRaiseUnconfirmed(t *testing.T) {
	h := newHarness(t)
	h.node("NODE-A", -6.87, 107.54)
	h.node("NODE-B", -6.87, 107.55)
	h.nodeAt("NODE-C", -6.87, 107.54, 8, 90)
	for _, n := range []string{"NODE-A", "NODE-B", "NODE-C"} {
		h.ingest(v2(n, 60, edgeOnset, PhasePrelim, 700))
	}
	if h.only().State != StateConfirmed {
		t.Fatalf("state = %s, want CONFIRMED", h.only().State)
	}
	if h.trk.MarkAdminPrelimEdgeFired(h.only().ID, h.only().Revision) {
		t.Fatal("CONFIRMED event accepted an UNCONFIRMED PRELIM edge acknowledgment")
	}
}

// Concurrent Admin FINAL observations must not duplicate or lose the edge.
func TestAdminEdge_ConcurrentAdminAndRegularFinals(t *testing.T) {
	loc := &syncLoc{nodes: map[string]store.NodeLocation{
		adminTestStation: {StationID: adminTestStation, Lat: -6.87, Lon: 107.54, LocationName: "uji"},
		"NODE-B":         {StationID: "NODE-B", Lat: -6.87, Lon: 107.55, LocationName: "uji"},
	}}
	sink := &tapSink{}
	local := &fakeLocalSink{}
	trk := NewTracker(loc, defaultOptions(), slog.New(slog.NewTextHandler(io.Discard, nil)))
	b := NewBridge(sink)
	b.SetAdminNodeHook(&fakeAdminSource{state: adminEligibleState(), ok: true}, local)
	b.SetAdminEdgeAcknowledger(trk)
	trk.SetEmitter(b)

	ingest := func(in Input) { trk.Ingest(context.Background(), in) }
	ingest(v2admin(adminTestStation, 90, edgeOnset, PhasePrelim, 700))
	ingest(v2("NODE-B", 90, edgeOnset, PhasePrelim, 701))

	const n = 8
	var wg sync.WaitGroup
	for i := 0; i < n; i++ {
		wg.Add(2)
		go func() {
			defer wg.Done()
			ingest(v2admin(adminTestStation, 150, edgeOnset, PhaseFinal, 702))
		}()
		go func() {
			defer wg.Done()
			ingest(v2("NODE-B", 150, edgeOnset, PhaseFinal, 703))
		}()
	}
	wg.Wait()
	waitForLocal(t, local, 1)
	time.Sleep(50 * time.Millisecond)
	if got := local.count(); got != 1 {
		t.Fatalf("local frames = %d, want exactly 1", got)
	}
}

// Existing Regular Node confirmation behavior must remain untouched.
func TestAdminEdge_RegularClassificationUnchanged(t *testing.T) {
	h := newHarness(t)
	h.threeNodeCluster()
	for i, n := range []string{"N1", "N2", "N3"} {
		h.ingest(v2(n, MinPGAGal+10, onsetBase+int64(i)*1000, PhasePrelim, 1))
	}
	if h.only().State != StateConfirmed {
		t.Fatalf("regular three-node classification = %s, want CONFIRMED", h.only().State)
	}
	if got := len(h.emit.frames); got != 2 {
		t.Fatalf("regular transition frames = %d, want UNCONFIRMED then CONFIRMED", got)
	}
}

// Guard: the acknowledgment must not set a flag on a stale event revision.
func TestAdminPrelimEdge_AckRejectsStaleRevision(t *testing.T) {
	h := newHarness(t)
	h.node("NODE-A", -6.87, 107.54)
	h.ingest(v2admin("NODE-A", 90, onsetBase, PhasePrelim, 700))
	e := h.only()
	if h.trk.MarkAdminPrelimEdgeFired(e.ID, e.Revision+1) {
		t.Fatal("stale revision was acknowledged")
	}
}
