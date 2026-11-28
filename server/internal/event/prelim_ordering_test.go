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

// blockingPrelimSink blocks the first PRELIM raise for one selected event ID,
// allowing tests to hold an accepted raise in-flight without sleeps. Later
// frames (the withdrawal, or another event's raise) pass through.
type blockingPrelimSink struct {
	blockEvent string

	mu         sync.Mutex
	frames     []*dispatch.AlertMessage
	blocked    bool
	started    chan struct{}
	release    chan struct{}
	secondCh   chan struct{}
	secondOnce sync.Once
}

func newBlockingPrelimSink(blockEvent string) *blockingPrelimSink {
	return &blockingPrelimSink{
		blockEvent: blockEvent,
		started:    make(chan struct{}),
		release:    make(chan struct{}),
		secondCh:   make(chan struct{}),
	}
}

func (s *blockingPrelimSink) BroadcastProvisionalTestFrame(_ context.Context, msg *dispatch.AlertMessage) {
	blockThis := false
	s.mu.Lock()
	if len(s.frames) > 0 {
		s.secondOnce.Do(func() { close(s.secondCh) })
	}
	s.frames = append(s.frames, msg)
	if msg.EventID == s.blockEvent && !s.blocked {
		s.blocked = true
		blockThis = true
	}
	s.mu.Unlock()

	if blockThis {
		close(s.started)
		<-s.release
	}
}

func (s *blockingPrelimSink) snapshot() []*dispatch.AlertMessage {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]*dispatch.AlertMessage(nil), s.frames...)
}

func newOrderingWarning(sink PrelimTestWarningSink) *prelimWarning {
	return &prelimWarning{
		sink:       sink,
		validityMs: 60_000,
		pending:    map[string]*prelimPending{},
	}
}

func waitForPendingGone(t *testing.T, pw *prelimWarning, eventID string) {
	t.Helper()
	deadline := time.Now().Add(2 * time.Second)
	for {
		pw.mu.Lock()
		_, exists := pw.pending[eventID]
		pw.mu.Unlock()
		if !exists {
			return
		}
		if time.Now().After(deadline) {
			t.Fatalf("pending %s masih ada; terminal tidak mencapai spend", eventID)
		}
		runtime.Gosched()
	}
}

// A terminal outcome must not be sent while an accepted raise is still in its
// send call. The blocking sink holds the raise; terminal tries to spend first.
func TestPrelimOrderingRaiseBeforeTerminalWithdraw(t *testing.T) {
	const eventID = "ORDERING-RAISE-THEN-TERMINAL"
	sink := newBlockingPrelimSink(eventID)
	pw := newOrderingWarning(sink)
	raise := adminSnap(PhasePrelim, 100)
	raise.EventID = eventID

	raiseDone := make(chan struct{})
	go func() {
		pw.observePrelim(adminEligibleState(), raise)
		close(raiseDone)
	}()
	<-sink.started

	terminalStarted := make(chan struct{})
	terminalDone := make(chan struct{})
	terminal := snapTo(StateResolved, false)
	terminal.EventID = eventID
	go func() {
		close(terminalStarted)
		pw.observeTerminal(terminal)
		close(terminalDone)
	}()
	<-terminalStarted

	// Wait until terminal has removed the pending entry and is either waiting
	// on the raise's ready channel or has already attempted to send.
	waitForPendingGone(t, pw, eventID)
	select {
	case <-sink.secondCh:
		t.Fatal("terminal/withdraw was sent before the in-flight raise was released")
	default:
	}

	close(sink.release)
	select {
	case <-raiseDone:
	case <-time.After(2 * time.Second):
		t.Fatal("raise did not complete")
	}
	select {
	case <-sink.secondCh:
	case <-time.After(2 * time.Second):
		t.Fatal("withdrawal was not started after raise completed")
	}
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if frames := sink.snapshot(); len(frames) == 2 {
			if frames[0].Type != dispatch.TypeAlert || frames[1].Type != dispatch.TypeResolved {
				t.Fatalf("frame order = [%s, %s], want [ALERT, RESOLVED]", frames[0].Type, frames[1].Type)
			}
			return
		}
		runtime.Gosched()
	}
	t.Fatalf("frames = %d, want raise + withdraw", len(sink.snapshot()))
}

// A raise blocked on one event must not serialize an unrelated event's raise.
func TestPrelimOrderingUnrelatedEventNotSerialized(t *testing.T) {
	const blockedID = "ORDERING-BLOCKED-A"
	const freeID = "ORDERING-FREE-B"
	sink := newBlockingPrelimSink(blockedID)
	pw := newOrderingWarning(sink)

	a := adminSnap(PhasePrelim, 100)
	a.EventID = blockedID
	b := adminSnap(PhasePrelim, 100)
	b.EventID = freeID

	raiseA := make(chan struct{})
	go func() {
		pw.observePrelim(adminEligibleState(), a)
		close(raiseA)
	}()
	<-sink.started

	raiseB := make(chan struct{})
	go func() {
		pw.observePrelim(adminEligibleState(), b)
		close(raiseB)
	}()
	select {
	case <-raiseB:
	case <-time.After(2 * time.Second):
		t.Fatal("unrelated event was blocked by the in-flight raise")
	}

	// Clean up B while A is still blocked; this also proves the global warning
	// mutex is not held during the blocking send.
	terminalB := snapTo(StateResolved, false)
	terminalB.EventID = freeID
	pw.observeTerminal(terminalB)
	close(sink.release)
	select {
	case <-raiseA:
	case <-time.After(2 * time.Second):
		t.Fatal("blocked raise did not complete after release")
	}

	terminalA := snapTo(StateResolved, false)
	terminalA.EventID = blockedID
	pw.observeTerminal(terminalA)
}
