// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestAuthMiddlewares(t *testing.T) {
	secret := []byte(testSecret)
	validTok := mintHS256(jwtClaims{
		Sub: "user-42",
		Iat: time.Now().Unix(),
		Exp: time.Now().Add(time.Hour).Unix(),
	}, secret)
	expiredTok := mintHS256(jwtClaims{
		Sub: "user-42",
		Iat: time.Now().Add(-2 * time.Hour).Unix(),
		Exp: time.Now().Add(-time.Hour).Unix(),
	}, secret)

	cases := []struct {
		name           string
		authHeader     string
		wantAuthStatus int
		wantAuthMsg    string
		wantOptStatus  int
		wantOptMsg     string
		wantSub        string
	}{
		{
			name:           "missing header",
			authHeader:     "",
			wantAuthStatus: http.StatusUnauthorized,
			wantAuthMsg:    "header Authorization Bearer diperlukan",
			wantOptStatus:  http.StatusOK,
			wantSub:        "",
		},
		{
			name:           "wrong scheme",
			authHeader:     "Basic abc",
			wantAuthStatus: http.StatusUnauthorized,
			wantAuthMsg:    "header Authorization Bearer diperlukan",
			wantOptStatus:  http.StatusUnauthorized,
			wantOptMsg:     "header Authorization harus berskema Bearer",
		},
		{
			name:           "malformed jwt",
			authHeader:     "Bearer not-a-jwt",
			wantAuthStatus: http.StatusUnauthorized,
			wantAuthMsg:    "token tidak valid",
			wantOptStatus:  http.StatusUnauthorized,
			wantOptMsg:     "token tidak valid",
		},
		{
			name:           "expired jwt",
			authHeader:     "Bearer " + expiredTok,
			wantAuthStatus: http.StatusUnauthorized,
			wantAuthMsg:    "token tidak valid",
			wantOptStatus:  http.StatusUnauthorized,
			wantOptMsg:     "token tidak valid",
		},
		{
			name:           "valid jwt",
			authHeader:     "Bearer " + validTok,
			wantAuthStatus: http.StatusOK,
			wantOptStatus:  http.StatusOK,
			wantSub:        "user-42",
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			for _, opt := range []bool{false, true} {
				var gotSub string
				var gotOK bool
				next := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
					gotSub, gotOK = UserIDFromContext(r.Context())
					w.WriteHeader(http.StatusOK)
				})

				var mw func(http.Handler) http.Handler
				wantStatus := tc.wantAuthStatus
				wantMsg := tc.wantAuthMsg
				if opt {
					mw = OptionalAuthMiddleware(secret, testLogger())
					wantStatus = tc.wantOptStatus
					wantMsg = tc.wantOptMsg
				} else {
					mw = AuthMiddleware(secret, testLogger())
				}

				req := httptest.NewRequest(http.MethodGet, "/test", nil)
				if tc.authHeader != "" {
					req.Header.Set("Authorization", tc.authHeader)
				}
				rec := httptest.NewRecorder()
				mw(next).ServeHTTP(rec, req)

				if rec.Code != wantStatus {
					t.Fatalf("opt=%v status=%d, want %d: %s", opt, rec.Code, wantStatus, rec.Body.String())
				}
				if wantMsg != "" && !strings.Contains(rec.Body.String(), wantMsg) {
					t.Fatalf("opt=%v body=%q, want %q", opt, rec.Body.String(), wantMsg)
				}
				if wantStatus == http.StatusOK {
					if tc.wantSub == "" && gotOK {
						t.Fatalf("opt=%v expected no userID in context, got %q", opt, gotSub)
					}
					if tc.wantSub != "" && (!gotOK || gotSub != tc.wantSub) {
						t.Fatalf("opt=%v userID=(%q,%v), want (%q,true)", opt, gotSub, gotOK, tc.wantSub)
					}
				}
			}
		})
	}
}
