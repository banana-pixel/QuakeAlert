// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"bytes"
	"context"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
	"unicode"
)

func TestRequestTimeoutMiddleware_NotBypassedByUpgradeHeader(t *testing.T) {
	var hasDeadline bool
	h := RequestTimeoutMiddleware(500 * time.Millisecond)(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, hasDeadline = r.Context().Deadline()
		w.WriteHeader(http.StatusOK)
	}))

	req := httptest.NewRequest(http.MethodGet, "/api/v1/events", nil)
	req.Header.Set("Upgrade", "websocket")
	rr := httptest.NewRecorder()
	h.ServeHTTP(rr, req)

	if !hasDeadline {
		t.Fatal("expected context deadline on non-/ws route even with Upgrade: websocket header")
	}
}

func TestHandleListEvents_RejectsNaNAndInf(t *testing.T) {
	repo := &fakeRepo{}
	srv := NewServer(repo, fakeDecryptCipher{}, NewMemoryRateLimiter(),
		MQTTPublic{Broker: "b", Port: 8883, TLS: true},
		AuthConfig{JWTSecret: []byte(testSecret), TokenTTL: testTokenTTL},
		testLogger())

	for _, qs := range []string{
		"min_pga=NaN",
		"min_pga=+Inf",
		"range_km=50&latitude=NaN&longitude=107.6",
		"range_km=50&latitude=-6.9&longitude=Inf",
	} {
		req := httptest.NewRequest(http.MethodGet, "/api/v1/events?"+qs, nil)
		rr := httptest.NewRecorder()
		srv.HandleListEvents(rr, req)
		if rr.Code != http.StatusBadRequest {
			t.Errorf("%s: status = %d, want 400", qs, rr.Code)
		}
	}
}

func TestDecodeOptionalBody_HandlesUnknownContentLength(t *testing.T) {
	srv := NewServer(&fakeRepo{}, fakeDecryptCipher{}, NewMemoryRateLimiter(),
		MQTTPublic{Broker: "b", Port: 8883, TLS: true},
		AuthConfig{JWTSecret: []byte(testSecret), TokenTTL: testTokenTTL},
		testLogger())

	// Chunked / HTTP/2 JSON body with ContentLength == -1
	req := httptest.NewRequest(http.MethodPost, "/api/v1/admin/nodes/NODE-0A1B2C3D/verify",
		bytes.NewBufferString(`{"verified":false}`))
	req.ContentLength = -1
	rr := httptest.NewRecorder()

	var body verifyNodeRequest
	if !srv.decodeOptionalBody(rr, req, &body) {
		t.Fatalf("decodeOptionalBody failed: status=%d body=%s", rr.Code, rr.Body.String())
	}
	if body.Verified == nil || *body.Verified {
		t.Fatalf("verified = %v, want false", body.Verified)
	}

	// Empty body with ContentLength == -1 stays nil (default true at handler)
	req2 := httptest.NewRequest(http.MethodPost, "/api/v1/admin/nodes/NODE-0A1B2C3D/verify", strings.NewReader(""))
	req2.ContentLength = -1
	rr2 := httptest.NewRecorder()
	var body2 verifyNodeRequest
	if !srv.decodeOptionalBody(rr2, req2, &body2) {
		t.Fatalf("decodeOptionalBody empty failed: status=%d", rr2.Code)
	}
	if body2.Verified != nil {
		t.Fatalf("empty body verified = %v, want nil", *body2.Verified)
	}
}

func TestSanitizeChatBody_StripsCfAndCapsCombiningMarks(t *testing.T) {
	raw := "\u202e\u200bhalo" + strings.Repeat("\u0300", 10) + " dunia"
	got := sanitizeChatBody(raw)
	for _, r := range got {
		if unicode.Is(unicode.Cf, r) {
			t.Fatalf("found unicode.Cf rune %U in sanitized chat body", r)
		}
	}
	mnCount := 0
	for _, r := range got {
		if unicode.Is(unicode.Mn, r) {
			mnCount++
		}
	}
	if mnCount > 2 {
		t.Fatalf("combining mark count = %d, want <= 2", mnCount)
	}
	if !strings.Contains(got, "halo") || !strings.Contains(got, "dunia") {
		t.Fatalf("sanitized body lost text: %q", got)
	}
}

func TestMemoryRateLimiter_HardCapsMapSize(t *testing.T) {
	lim := NewMemoryRateLimiter()
	ctx := context.Background()
	for i := 0; i < maxMemoryLimiterKeys+2500; i++ {
		_, _ = lim.Allow(ctx, fmt.Sprintf("ip-%d", i), time.Hour)
	}
	lim.mu.Lock()
	n := len(lim.expires)
	lim.mu.Unlock()
	if n > maxMemoryLimiterKeys {
		t.Fatalf("limiter map grew to %d > %d", n, maxMemoryLimiterKeys)
	}
}
