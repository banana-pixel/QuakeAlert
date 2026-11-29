// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"testing"
)

func newAppVersionTestRouter(cfg AppVersionConfig) http.Handler {
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	srv := NewServer(&fakeRepo{}, &fakeDecryptCipher{}, NewMemoryRateLimiter(), MQTTPublic{}, AuthConfig{
		JWTSecret: []byte("0123456789abcdef0123456789abcdef"),
	}, log)
	srv.SetAppVersion(cfg)
	return srv.Router(func(w http.ResponseWriter, r *http.Request) {}, log)
}

func TestHandleAppVersion_Unconfigured(t *testing.T) {
	h := newAppVersionTestRouter(AppVersionConfig{})
	req := httptest.NewRequest(http.MethodGet, "/api/v1/app/version", nil)
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("status = %d, want 200", rec.Code)
	}
	if cc := rec.Header().Get("Cache-Control"); cc != "public, max-age=300" {
		t.Errorf("Cache-Control = %q, want public, max-age=300", cc)
	}

	var got appVersionResponse
	if err := json.NewDecoder(rec.Body).Decode(&got); err != nil {
		t.Fatalf("decode: %v", err)
	}
	if got.Configured || got.LatestVersionCode != 0 || got.MinSupportedVersionCode != 0 {
		t.Fatalf("unexpected unconfigured response: %+v", got)
	}
}

func TestHandleAppVersion_Configured(t *testing.T) {
	h := newAppVersionTestRouter(AppVersionConfig{
		LatestVersionCode:       6,
		LatestVersionName:       "0.9.0-beta.5",
		MinSupportedVersionCode: 5,
		DownloadURL:             "https://github.com/banana-pixel/QuakeAlert/releases/latest",
		ReleaseNotes:            "Perbaikan audio darurat.",
	})
	// Endpoint harus publik: tanpa Authorization header tetap 200 OK.
	req := httptest.NewRequest(http.MethodGet, "/api/v1/app/version", nil)
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("status = %d, want 200", rec.Code)
	}

	var got appVersionResponse
	if err := json.NewDecoder(rec.Body).Decode(&got); err != nil {
		t.Fatalf("decode: %v", err)
	}
	if !got.Configured ||
		got.LatestVersionCode != 6 ||
		got.LatestVersionName != "0.9.0-beta.5" ||
		got.MinSupportedVersionCode != 5 ||
		got.DownloadURL != "https://github.com/banana-pixel/QuakeAlert/releases/latest" ||
		got.ReleaseNotes != "Perbaikan audio darurat." {
		t.Fatalf("unexpected configured response: %+v", got)
	}
}
