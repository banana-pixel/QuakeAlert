// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import "net/http"

// AppVersionConfig memegang metadata rilis aplikasi Android yang disuntikkan
// saat boot dari environment variable. Zero-value berarti tidak dikonfigurasi
// (HandleAppVersion mengembalikan configured=false).
type AppVersionConfig struct {
	LatestVersionCode       int
	LatestVersionName       string
	MinSupportedVersionCode int
	DownloadURL             string
	ReleaseNotes            string
}

type appVersionResponse struct {
	Configured              bool   `json:"configured"`
	LatestVersionCode       int    `json:"latest_version_code"`
	LatestVersionName       string `json:"latest_version_name,omitempty"`
	MinSupportedVersionCode int    `json:"min_supported_version_code"`
	DownloadURL             string `json:"download_url,omitempty"`
	ReleaseNotes            string `json:"release_notes,omitempty"`
}

// SetAppVersion memasang metadata rilis aplikasi Android untuk endpoint publik
// GET /api/v1/app/version.
func (s *Server) SetAppVersion(cfg AppVersionConfig) {
	s.appVersion = cfg
}

// HandleAppVersion mengembalikan metadata versi aplikasi Android terbaru dari
// konfigurasi memori server (nol I/O basis data). Publik tanpa Bearer JWT.
func (s *Server) HandleAppVersion(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "public, max-age=300")
	if s.appVersion.LatestVersionCode <= 0 {
		writeJSON(w, http.StatusOK, appVersionResponse{
			Configured:              false,
			LatestVersionCode:       0,
			MinSupportedVersionCode: 0,
		})
		return
	}
	writeJSON(w, http.StatusOK, appVersionResponse{
		Configured:              true,
		LatestVersionCode:       s.appVersion.LatestVersionCode,
		LatestVersionName:       s.appVersion.LatestVersionName,
		MinSupportedVersionCode: s.appVersion.MinSupportedVersionCode,
		DownloadURL:             s.appVersion.DownloadURL,
		ReleaseNotes:            s.appVersion.ReleaseNotes,
	})
}
