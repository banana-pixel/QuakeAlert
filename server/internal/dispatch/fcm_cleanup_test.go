// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package dispatch

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"sync"
	"testing"
	"time"

	"github.com/banana-pixel/quakealert/server/internal/store"
)

type cleanupFakeFCM struct {
	mu   sync.Mutex
	errs map[string]error
}

func (f *cleanupFakeFCM) Send(_ context.Context, msg *FCMMessage) error {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.errs[msg.Token]
}

type cleanupFakeSaver struct {
	mu      sync.Mutex
	cleared []string
	clearFn func(token string) error
}

func (s *cleanupFakeSaver) SaveEvent(_ context.Context, _ *store.EarthquakeEvent) (string, error) {
	return "evt-1", nil
}

func (s *cleanupFakeSaver) ResolveEvent(_ context.Context, _ string) error {
	return nil
}

func (s *cleanupFakeSaver) ClearFCMToken(_ context.Context, token string) error {
	if s.clearFn != nil {
		if err := s.clearFn(token); err != nil {
			return err
		}
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	s.cleared = append(s.cleared, token)
	return nil
}

func (s *cleanupFakeSaver) clearedSnapshot() []string {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make([]string, len(s.cleared))
	copy(out, s.cleared)
	return out
}

func TestSendToTokens_CleansUpUnregisteredOnly(t *testing.T) {
	saver := &cleanupFakeSaver{}
	fcm := &cleanupFakeFCM{
		errs: map[string]error{
			"tok-ok":         nil,
			"tok-dead":       fmt.Errorf("%w (status 404): UNREGISTERED", ErrFCMTokenUnregistered),
			"tok-transient":  errors.New("fcm status 500: internal error"),
			"tok-dead-str":   errors.New(`fcm status 404: {"errorCode":"UNREGISTERED"}`),
		},
	}
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	d := NewDispatcher(saver, NewHub(log, nil), fcm, 0, log)

	attempted, succeeded := d.sendToTokens(
		context.Background(),
		[]string{"tok-ok", "tok-dead", "tok-transient", "tok-dead-str"},
		map[string]string{"type": TypeAlert},
		&AlertMessage{EventID: "evt-cleanup", Type: TypeAlert},
		20,
	)
	if attempted != 4 || succeeded != 1 {
		t.Fatalf("attempted=%d succeeded=%d, want 4/1", attempted, succeeded)
	}

	deadline := time.Now().Add(500 * time.Millisecond)
	for time.Now().Before(deadline) {
		if len(saver.clearedSnapshot()) >= 2 {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}

	got := saver.clearedSnapshot()
	if len(got) != 2 {
		t.Fatalf("cleared tokens = %v, want 2 unregistered tokens", got)
	}
	seen := map[string]bool{}
	for _, tok := range got {
		seen[tok] = true
	}
	if !seen["tok-dead"] || !seen["tok-dead-str"] {
		t.Fatalf("unexpected cleared set: %v", got)
	}
	if seen["tok-ok"] || seen["tok-transient"] {
		t.Fatalf("non-unregistered token was cleared: %v", got)
	}
}

func TestSendToTokens_CleanupFailureDoesNotBlockOtherTokens(t *testing.T) {
	saver := &cleanupFakeSaver{
		clearFn: func(string) error {
			return errors.New("db unavailable")
		},
	}
	fcm := &cleanupFakeFCM{
		errs: map[string]error{
			"tok-dead": fmt.Errorf("%w (status 404): UNREGISTERED", ErrFCMTokenUnregistered),
			"tok-ok":   nil,
		},
	}
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	d := NewDispatcher(saver, NewHub(log, nil), fcm, 0, log)

	attempted, succeeded := d.sendToTokens(
		context.Background(),
		[]string{"tok-dead", "tok-ok"},
		map[string]string{"type": TypeAlert},
		&AlertMessage{EventID: "evt-cleanup-err", Type: TypeAlert},
		20,
	)
	if attempted != 2 || succeeded != 1 {
		t.Fatalf("attempted=%d succeeded=%d, want 2/1", attempted, succeeded)
	}
	time.Sleep(50 * time.Millisecond)
	if got := saver.clearedSnapshot(); len(got) != 0 {
		t.Fatalf("expected 0 cleared on error, got %v", got)
	}
}
