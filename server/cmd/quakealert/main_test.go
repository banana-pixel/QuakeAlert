// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package main

import (
	"bytes"
	"context"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/banana-pixel/quakealert/server/internal/config"
	"github.com/banana-pixel/quakealert/server/internal/event"
)

// Skenario: klien native (OkHttp pada aplikasi Android) tidak mengirim header
// Origin. Sebelum perbaikan ini gorilla memanggil CheckOrigin pada setiap
// upgrade dan konfigurasi default (WS_ALLOWED_ORIGINS kosong) menolaknya dengan
// 403 — jalur alert realtime tidak pernah tersambung dari perangkat.
func TestWSOriginChecker(t *testing.T) {
	log := slog.New(slog.NewTextHandler(io.Discard, nil))

	cases := []struct {
		name    string
		allowed []string
		origin  string // "" = header tidak dikirim
		want    bool
	}{
		{"tanpa Origin & allowlist kosong (klien native)", nil, "", true},
		{"tanpa Origin & allowlist terisi", []string{"https://app.example"}, "", true},
		{"origin browser dalam allowlist", []string{"https://app.example"}, "https://app.example", true},
		{"origin browser di luar allowlist", []string{"https://app.example"}, "https://evil.example", false},
		{"origin browser & allowlist kosong", nil, "https://evil.example", false},
		{"wildcard mengizinkan origin apa pun", []string{"*"}, "https://any.example", true},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			r := httptest.NewRequest(http.MethodGet, "/ws", nil)
			if tc.origin != "" {
				r.Header.Set("Origin", tc.origin)
			}
			if got := wsOriginChecker(tc.allowed, log)(r); got != tc.want {
				t.Fatalf("checkOrigin = %v, ingin %v", got, tc.want)
			}
		})
	}
}

// eventOptions adalah satu-satunya tempat parameter korelasi berpindah dari
// config ke Tracker, dan salah-petakan di sini tidak dapat gagal build: setiap
// field bertipe angka atau durasi, jadi menukar dua di antaranya menghasilkan
// server yang berjalan dengan ambang yang salah tanpa satu pun keluhan. Uji ini
// memakai nilai yang SEMUANYA berbeda supaya penukaran apa pun terlihat.
func TestEventOptionsMapsEveryConfiguredThreshold(t *testing.T) {
	cfg := &config.Config{
		CorrelationWindow:         21 * time.Second,
		AttachRadiusKm:            51,
		IndependenceCellKm:        6,
		MinIndependentCells:       3,
		MaxEventDiameterKm:        121,
		EventResolveAfter:         91 * time.Second,
		EventSweepInterval:        6 * time.Second,
		EventTrackerMaxOpen:       257,
		TerminalRetention:         901 * time.Second,
		EventTrackerMaxTombstones: 513,
	}

	got := eventOptions(cfg)
	want := event.Options{
		CorrelationWindowMs: 21000,
		AttachRadiusKm:      51,
		IndependenceCellKm:  6,
		MinIndependentCells: 3,
		MaxEventDiameterKm:  121,
		ResolveAfterMs:      91000,
		SweepIntervalMs:     6000,
		MaxOpen:             257,
		TerminalRetentionMs: 901000,
		MaxTombstones:       513,
	}
	if got != want {
		t.Fatalf("eventOptions = %+v, mau %+v", got, want)
	}
}

func TestRunPeriodicPurge(t *testing.T) {
	var buf bytes.Buffer
	log := slog.New(slog.NewTextHandler(&buf, nil))

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	var calls atomic.Int32
	done := make(chan struct{})
	go func() {
		defer close(done)
		runPeriodicPurge(ctx, log, 15*time.Millisecond, "warn msg", "info msg", func(opCtx context.Context) (int64, error) {
			if _, ok := opCtx.Deadline(); !ok {
				t.Error("expected context deadline on purge opCtx")
			}
			n := calls.Add(1)
			switch n {
			case 1:
				return 0, errors.New("boom")
			case 2:
				return 0, nil
			default:
				cancel()
				return 3, nil
			}
		})
	}()

	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("runPeriodicPurge did not exit on context cancel")
	}

	if calls.Load() < 3 {
		t.Fatalf("calls = %d, want >= 3", calls.Load())
	}
	logs := buf.String()
	if !strings.Contains(logs, "warn msg") {
		t.Fatalf("expected warn log, got %q", logs)
	}
	if strings.Count(logs, "info msg") != 1 {
		t.Fatalf("expected info log once (only when deleted > 0), got %q", logs)
	}
}
