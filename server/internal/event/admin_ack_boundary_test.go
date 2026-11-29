// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package event

import (
	"context"
	"runtime"
	"sync"
	"testing"
	"time"

	"github.com/banana-pixel/quakealert/server/internal/dispatch"
)

type ackSpy struct {
	mu          sync.Mutex
	prelimCalls int
	finalCalls  int
	prelimAllow bool
	finalAllow  bool
}

func (a *ackSpy) MarkAdminPrelimEdgeFired(string, int) bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.prelimCalls++
	return a.prelimAllow
}

func (a *ackSpy) MarkAdminEdgeFired(string, int) bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.finalCalls++
	return a.finalAllow
}

func (a *ackSpy) counts() (prelim, final int) {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.prelimCalls, a.finalCalls
}

func waitForAdminCalls(t *testing.T, src *fakeAdminSource, want int) {
	t.Helper()
	deadline := time.Now().Add(2 * time.Second)
	for src.callCount() < want {
		if time.Now().After(deadline) {
			t.Fatalf("admin source calls = %d, want %d", src.callCount(), want)
		}
		runtime.Gosched()
	}
}

func waitForPrelimAck(t *testing.T, ack *ackSpy, want int) {
	t.Helper()
	deadline := time.Now().Add(2 * time.Second)
	for {
		if prelim, _ := ack.counts(); prelim >= want {
			return
		}
		if time.Now().After(deadline) {
			prelim, _ := ack.counts()
			t.Fatalf("acknowledgment calls = %d, want %d", prelim, want)
		}
		runtime.Gosched()
	}
}

// A PRELIM edge must remain retryable when the normal frame sink is absent.
func TestPrelimAckBoundaryNilSinkDoesNotConsume(t *testing.T) {
	src := &fakeAdminSource{state: adminEligibleState(), ok: true}
	ack := &ackSpy{prelimAllow: true}
	b := NewBridge(nil)
	b.SetAdminNodeHook(src, &fakeLocalSink{})
	b.SetAdminPrelimEdgeAcknowledger(ack)

	b.emitTrustedPrelim(context.Background(), adminSnap(PhasePrelim, 100))
	waitForAdminCalls(t, src, 1)
	if prelim, _ := ack.counts(); prelim != 0 {
		t.Fatalf("acknowledgment calls = %d, want 0 with nil sink", prelim)
	}
}

// A frame that is not a valid UNCONFIRMED advisory must not acknowledge.
func TestPrelimAckBoundaryRejectedFrameDoesNotConsume(t *testing.T) {
	src := &fakeAdminSource{state: adminEligibleState(), ok: true}
	ack := &ackSpy{prelimAllow: true}
	b := NewBridge(&tapSink{})
	b.SetAdminNodeHook(src, &fakeLocalSink{})
	b.SetAdminPrelimEdgeAcknowledger(ack)

	b.emitTrustedPrelim(context.Background(), snapTo(StateDetected, false))
	if prelim, _ := ack.counts(); prelim != 0 {
		t.Fatalf("acknowledgment calls = %d, want 0 for non-advisory frame", prelim)
	}
}

// A failed acknowledgment must prevent the advisory dispatch.
func TestPrelimAckFailurePreventsDispatch(t *testing.T) {
	sink := &tapSink{}
	src := &fakeAdminSource{state: adminEligibleState(), ok: true}
	ack := &ackSpy{prelimAllow: false}
	b := NewBridge(sink)
	b.SetAdminNodeHook(src, &fakeLocalSink{})
	b.SetAdminPrelimEdgeAcknowledger(ack)

	b.emitTrustedPrelim(context.Background(), adminSnap(PhasePrelim, 100))
	waitForAdminCalls(t, src, 1)
	waitForPrelimAck(t, ack, 1)
	if prelim, _ := ack.counts(); prelim != 1 {
		t.Fatalf("acknowledgment calls = %d, want 1", prelim)
	}
	if got := sink.count(); got != 0 {
		t.Fatalf("advisory dispatched after failed acknowledgment: %d", got)
	}
}

// The creation path observes a transition whose normal advisory is dispatched
// elsewhere. It must not acknowledge when that corresponding dispatch is not
// possible, and it must honor a false acknowledgment.
func TestPrelimCreatedAckBoundary(t *testing.T) {
	t.Run("nil sink", func(t *testing.T) {
		src := &fakeAdminSource{state: adminEligibleState(), ok: true}
		ack := &ackSpy{prelimAllow: true}
		b := NewBridge(nil)
		b.SetAdminNodeHook(src, &fakeLocalSink{})
		b.SetAdminPrelimEdgeAcknowledger(ack)

		b.emitPrelimCreated(context.Background(), adminSnap(PhasePrelim, 100))
		waitForAdminCalls(t, src, 1)
		if prelim, _ := ack.counts(); prelim != 0 {
			t.Fatalf("acknowledgment calls = %d, want 0 with nil sink", prelim)
		}
	})

	t.Run("acknowledgment false", func(t *testing.T) {
		sink := &tapSink{}
		ps := &fakePrelimSink{}
		src := &fakeAdminSource{state: adminEligibleState(), ok: true}
		ack := &ackSpy{prelimAllow: false}
		b := NewBridge(sink)
		b.SetAdminNodeHook(src, &fakeLocalSink{})
		b.SetPrelimWarningSink(ps)
		b.SetAdminPrelimEdgeAcknowledger(ack)

		b.emitPrelimCreated(context.Background(), adminSnap(PhasePrelim, 100))
		waitForAdminCalls(t, src, 1)
		waitForPrelimAck(t, ack, 1)
		if prelim, _ := ack.counts(); prelim != 1 {
			t.Fatalf("acknowledgment calls = %d, want 1", prelim)
		}
		if got := ps.count(); got != 0 {
			t.Fatalf("warning dispatched after failed creation acknowledgment: %d", got)
		}
		if got := sink.count(); got != 0 {
			t.Fatalf("normal frame unexpectedly dispatched by creation observer: %d", got)
		}
	})
}

// FINAL acknowledgment must reject a stale revision and a second acknowledgment.
func TestFinalAckBoundaryStaleAndDuplicate(t *testing.T) {
	h := newHarness(t)
	h.node(adminTestStation, -6.87, 107.54)
	h.ingest(v2admin(adminTestStation, 90, onsetBase, PhasePrelim, 700))
	e := h.only()

	if h.trk.MarkAdminEdgeFired(e.ID, e.Revision+1) {
		t.Fatal("stale FINAL revision was acknowledged")
	}
	if !h.trk.MarkAdminEdgeFired(e.ID, e.Revision) {
		t.Fatal("current FINAL revision was not acknowledged")
	}
	if h.trk.MarkAdminEdgeFired(e.ID, e.Revision) {
		t.Fatal("already-acknowledged FINAL edge was acknowledged twice")
	}
}

// blockingLocalSink blocks the first local dispatch for an event, so a terminal
// transition can be interleaved deterministically.
type blockingLocalSink struct {
	mu      sync.Mutex
	frames  []*dispatch.AlertMessage
	started chan struct{}
	release chan struct{}
	once    sync.Once
}

func newBlockingLocalSink() *blockingLocalSink {
	return &blockingLocalSink{
		started: make(chan struct{}),
		release: make(chan struct{}),
	}
}

func (s *blockingLocalSink) DispatchTrustedLocalEventFrame(_ context.Context, msg *dispatch.AlertMessage) {
	s.mu.Lock()
	s.frames = append(s.frames, msg)
	s.mu.Unlock()
	s.once.Do(func() {
		close(s.started)
		<-s.release
	})
}

func (s *blockingLocalSink) snapshot() []*dispatch.AlertMessage {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]*dispatch.AlertMessage(nil), s.frames...)
}

// normalSignalSink signals when the normal terminal frame is dispatched.
type normalSignalSink struct {
	resolved chan struct{}
	once     sync.Once
}

func (s *normalSignalSink) DispatchEventFrame(_ context.Context, msg *dispatch.AlertMessage, _ bool) {
	if msg.Type == dispatch.TypeResolved {
		s.once.Do(func() { close(s.resolved) })
	}
}

func lockedEventState(h *harness) State {
	h.trk.mu.Lock()
	defer h.trk.mu.Unlock()
	for _, e := range h.trk.events {
		return e.State
	}
	return ""
}

// Terminal transition must not overtake the in-flight Admin FINAL local alert.
func TestAdminFinalTerminalCannotOvertakeLocalDispatch(t *testing.T) {
	h := newHarness(t)
	h.node(adminTestStation, -6.87, 107.54)
	normal := &normalSignalSink{resolved: make(chan struct{})}
	local := newBlockingLocalSink()
	b := NewBridge(normal)
	b.SetAdminNodeHook(&fakeAdminSource{state: adminEligibleState(), ok: true}, local)
	b.SetAdminEdgeAcknowledger(h.trk)
	h.trk.SetEmitter(b)

	h.ingest(v2admin(adminTestStation, 90, onsetBase, PhasePrelim, 700))
	h.ingest(v2admin(adminTestStation, 150, onsetBase, PhaseFinal, 701))
	<-local.started

	sweepDone := make(chan struct{})
	go func() {
		h.clock.advance(100 * time.Second)
		h.trk.sweep(context.Background())
		close(sweepDone)
	}()

	// Wait until the tracker has transitioned to RESOLVED; the terminal frame
	// must still be waiting on the per-event local gate.
	deadline := time.Now().Add(2 * time.Second)
	for lockedEventState(h) != StateResolved {
		if time.Now().After(deadline) {
			t.Fatal("event did not reach RESOLVED")
		}
		runtime.Gosched()
	}
	select {
	case <-normal.resolved:
		t.Fatal("normal terminal frame overtook in-flight local alert")
	default:
	}

	close(local.release)
	select {
	case <-normal.resolved:
	case <-time.After(2 * time.Second):
		t.Fatal("normal terminal frame was not dispatched after local release")
	}
	select {
	case <-sweepDone:
	case <-time.After(2 * time.Second):
		t.Fatal("sweep did not complete")
	}

	frames := local.snapshot()
	if len(frames) < 2 {
		deadline = time.Now().Add(2 * time.Second)
		for len(frames) < 2 && time.Now().Before(deadline) {
			runtime.Gosched()
			frames = local.snapshot()
		}
	}
	if len(frames) < 2 {
		t.Fatalf("local frames = %d, want alert and all-clear", len(frames))
	}
	if frames[0].Type != dispatch.TypeAlert || frames[1].Type != dispatch.TypeResolved {
		t.Fatalf("local frame order = [%s, %s], want [ALERT, RESOLVED]",
			frames[0].Type, frames[1].Type)
	}
}
