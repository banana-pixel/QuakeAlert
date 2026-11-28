// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"context"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/banana-pixel/quakealert/server/internal/store"
)

type deadlineCaptureRepo struct {
	fakeRepo
	hasDeadline bool
	remaining   time.Duration
}

func (d *deadlineCaptureRepo) ListEvents(ctx context.Context, limit, offset int, filter *store.EventFilter) ([]store.Event, error) {
	if dl, ok := ctx.Deadline(); ok {
		d.hasDeadline = true
		d.remaining = time.Until(dl)
	}
	return d.fakeRepo.ListEvents(ctx, limit, offset, filter)
}

func TestRequestTimeoutMiddleware_AppliesDeadlineToRESTAndSkipsWSAndHealthz(t *testing.T) {
	repo := &deadlineCaptureRepo{}
	srv := NewServer(repo, fakeDecryptCipher{}, NewMemoryRateLimiter(),
		MQTTPublic{Broker: "b", Port: 8883, TLS: true},
		AuthConfig{JWTSecret: []byte(testSecret), TokenTTL: testTokenTTL},
		testLogger())
	srv.SetIOTimeout(1500 * time.Millisecond)

	wsHasDeadline := false
	h := srv.Router(func(w http.ResponseWriter, r *http.Request) {
		_, wsHasDeadline = r.Context().Deadline()
		w.WriteHeader(http.StatusSwitchingProtocols)
	}, testLogger())

	rec := do(h, httptest.NewRequest(http.MethodGet, "/api/v1/events", nil))
	if rec.Code != http.StatusOK {
		t.Fatalf("GET /api/v1/events status = %d, mau 200", rec.Code)
	}
	if !repo.hasDeadline {
		t.Fatal("handler REST tidak menerima context deadline dari RequestTimeoutMiddleware")
	}
	if repo.remaining <= 0 || repo.remaining > 1500*time.Millisecond {
		t.Fatalf("sisa deadline = %v, mau dalam (0, 1.5s]", repo.remaining)
	}

	wsReq := authedRequest(http.MethodGet, "/ws", "", testSecret, "u-ws")
	wsReq.Header.Set("Upgrade", "websocket")
	wsRec := do(h, wsReq)
	if wsRec.Code != http.StatusSwitchingProtocols {
		t.Fatalf("GET /ws status = %d, mau 101", wsRec.Code)
	}
	if wsHasDeadline {
		t.Fatal("GET /ws tidak boleh diberi request timeout deadline")
	}

	healthzHasTimeoutDeadline := false
	mw := RequestTimeoutMiddleware(1500 * time.Millisecond)(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, healthzHasTimeoutDeadline = r.Context().Deadline()
		w.WriteHeader(http.StatusOK)
	}))
	mw.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodGet, "/healthz", nil))
	if healthzHasTimeoutDeadline {
		t.Fatal("/healthz harus dikecualikan dari RequestTimeoutMiddleware")
	}
}
