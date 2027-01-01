// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"errors"
	"math"
	"net/http"
	"strconv"
	"time"

	"github.com/banana-pixel/quakealert/server/internal/store"
)

// Batas paginasi & radius GET /api/v1/events (cermin kontrak OpenAPI).
const (
	defaultEventsLimit = store.DefaultEventsLimit
	maxEventsLimit     = store.MaxEventsLimit
	maxEventsRangeKm   = 2000
	// maxEventsMinPGAGal membatasi ambang intensitas pada rentang yang mungkin
	// dihasilkan sensor MEMS permukaan; di atas itu kueri pasti kosong dan lebih
	// jujur ditolak daripada dijawab dengan daftar hampa.
	maxEventsMinPGAGal = 2000.0
	// maxEventsOffset membatasi kedalaman paginasi agar offset liar tidak
	// memicu scan O(offset) berulang pada indeks started_at DESC.
	maxEventsOffset = 50_000
)

// --- List events handler ---

type eventDTO struct {
	EventID        string   `json:"event_id"`
	Status         string   `json:"status"`
	PGA            float64  `json:"pga"` // gal (satuan kanonik)
	MMI            string   `json:"mmi"`
	IntensityLabel string   `json:"intensity_label"`
	Latitude       float64  `json:"latitude"`  // centroid, BUKAN episenter
	Longitude      float64  `json:"longitude"` // centroid, BUKAN episenter
	DepthKm        *float64 `json:"depth_km"`  // selalu null (lihat kontrak OpenAPI)
	LocationName   string   `json:"location_name"`
	TriggeredNodes int      `json:"triggered_nodes_count"`
	CreatedAt      string   `json:"created_at"`            // RFC3339 UTC, dari started_at
	ResolvedAt     *string  `json:"resolved_at,omitempty"` // absen selama HAPPENING

	// Lima field siklus hidup Fase 3 (§10.2). omitempty, dan itu bukan kosmetik:
	// baris pra-Fase-3 tidak punya nilainya, dan mengirim "" atau 0 akan terbaca
	// klien sebagai state bernama atau sebagai revisi nol. Absen berarti "server
	// tidak mencatatnya", yang tepat.
	//
	// triggered_nodes_count TETAP >= 3 di umpan ini: visibilitas publik
	// (§11.4) hanya melepas event yang pernah CONFIRMED, jadi event_state di sini
	// tidak pernah UNCONFIRMED walau enumnya menyebutnya.
	EventState           string `json:"event_state,omitempty"`
	Revision             int    `json:"event_revision,omitempty"`
	OriginTS             int64  `json:"origin_ts,omitempty"`
	OriginTSSource       string `json:"origin_ts_source,omitempty"`
	IndependentCellCount int    `json:"independent_cell_count,omitempty"`
}

type eventsResponse struct {
	Limit   int        `json:"limit"`
	Offset  int        `json:"offset"`
	Count   int        `json:"count"`
	RangeKm *int       `json:"range_km"` // null bila filter spasial tidak aktif
	Events  []eventDTO `json:"events"`
}

// HandleListEvents mengembalikan riwayat event terkonfirmasi (created_at DESC).
// Auth opsional (OptionalAuthMiddleware): tanpa token endpoint tetap melayani,
// dan bila token valid dikirim tanpa koordinat eksplisit, lokasi tersimpan user
// dipakai sebagai acuan filter radius.
func (s *Server) HandleListEvents(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()

	limit := defaultEventsLimit
	if v := q.Get("limit"); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil || n < 1 || n > maxEventsLimit {
			writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "limit harus 1..100")
			return
		}
		limit = n
	}

	offset := 0
	if v := q.Get("offset"); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil || n < 0 || n > maxEventsOffset {
			writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "offset harus 0..50000")
			return
		}
		offset = n
	}

	filter, err := s.eventFilterFrom(r)
	if err != nil {
		writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", err.Error())
		return
	}

	events, err := s.repo.ListEvents(r.Context(), limit, offset, filter)
	if err != nil {
		s.log.Error("gagal list events", "err", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal memuat event")
		return
	}

	out := make([]eventDTO, 0, len(events))
	for _, e := range events {
		dto := eventDTO{
			EventID:        e.EventID,
			Status:         e.Status,
			PGA:            e.MaxPGA,
			MMI:            e.MMIScale,
			IntensityLabel: e.IntensityLabel,
			Latitude:       e.Lat,
			Longitude:      e.Lon,
			LocationName:   e.LocationName,
			TriggeredNodes: e.TriggeredNodes,
			CreatedAt:      e.StartedAt.UTC().Format(time.RFC3339),

			EventState:           e.EventState,
			Revision:             e.Revision,
			OriginTS:             e.OriginTS,
			OriginTSSource:       e.OriginTSSource,
			IndependentCellCount: e.IndependentCellCount,
		}
		if e.ResolvedAt != nil {
			resolved := e.ResolvedAt.UTC().Format(time.RFC3339)
			dto.ResolvedAt = &resolved
		}
		out = append(out, dto)
	}

	resp := eventsResponse{Limit: limit, Offset: offset, Count: len(out), Events: out}
	// Hanya filter spasial yang dicerminkan di envelope: min_pga/since/until tidak
	// punya field balasan, dan mengirim range_km untuk filter non-spasial akan
	// terbaca klien sebagai radius 0 km.
	if filter.HasSpatial() {
		rangeKm := filter.RangeKm
		resp.RangeKm = &rangeKm
	}
	writeJSON(w, http.StatusOK, resp)
}

// eventFilterFrom membangun filter dari query string: radius spasial, ambang
// intensitas (min_pga), dan rentang waktu (since/until). Mengembalikan (nil, nil)
// bila tidak ada satu pun kriteria yang dikirim.
//
// Ketiga kelompok kriteria diurai berurutan dan digabung ke satu filter; error
// pertama langsung dikembalikan sehingga handler menjawab 400 sekali, bukan
// menerapkan sebagian filter dan diam-diam mengabaikan sisanya.
func (s *Server) eventFilterFrom(r *http.Request) (*store.EventFilter, error) {
	q := r.URL.Query()

	filter, err := s.spatialFilterFrom(r)
	if err != nil {
		return nil, err
	}
	if filter == nil {
		filter = &store.EventFilter{}
	}

	if v := q.Get("min_pga"); v != "" {
		pga, perr := strconv.ParseFloat(v, 64)
		if perr != nil || math.IsNaN(pga) || math.IsInf(pga, 0) || pga < 0 || pga > maxEventsMinPGAGal {
			return nil, errors.New("min_pga harus 0..2000 (gal)")
		}
		filter.MinPGA = &pga
	}

	// Waktu diurai RFC3339 (sesuai kontrak OpenAPI format: date-time) lalu
	// dinormalkan ke UTC supaya perbandingan started_at tidak bergantung pada
	// offset zona yang dikirim klien.
	since, err := parseEventTime(q.Get("since"), "since")
	if err != nil {
		return nil, err
	}
	until, err := parseEventTime(q.Get("until"), "until")
	if err != nil {
		return nil, err
	}
	// Rentang terbalik ditolak, bukan dikosongkan: jawaban nol hasil di sini
	// hampir pasti salah paham klien, dan 400 memberitahunya.
	if since != nil && until != nil && since.After(*until) {
		return nil, errors.New("since harus lebih awal dari until")
	}
	filter.Since, filter.Until = since, until

	if !filter.HasCriteria() {
		return nil, nil
	}
	return filter, nil
}

// parseEventTime mengurai satu batas waktu RFC3339. String kosong berarti batas
// tidak dipasang (nil), bukan waktu nol.
func parseEventTime(raw, field string) (*time.Time, error) {
	if raw == "" {
		return nil, nil
	}
	t, err := time.Parse(time.RFC3339, raw)
	if err != nil {
		return nil, errors.New(field + " harus waktu RFC3339, mis. 2026-08-01T00:00:00Z")
	}
	utc := t.UTC()
	return &utc, nil
}

// spatialFilterFrom membangun bagian radius dari query string. Mengembalikan
// (nil, nil) bila range_km tidak dikirim.
//
// Acuan koordinat: latitude+longitude eksplisit bila ada; jika tidak, lokasi
// tersimpan user yang terautentikasi. Tanpa keduanya, range_km tidak dapat
// diartikan dan request ditolak 400 alih-alih diam-diam mengabaikan filter —
// mengembalikan event seluruh negeri kepada klien yang meminta radius 50 km
// adalah kegagalan senyap yang berbahaya.
func (s *Server) spatialFilterFrom(r *http.Request) (*store.EventFilter, error) {
	q := r.URL.Query()
	rawRange := q.Get("range_km")
	latStr, lonStr := q.Get("latitude"), q.Get("longitude")

	if rawRange == "" {
		if latStr != "" || lonStr != "" {
			return nil, errors.New("latitude/longitude hanya berlaku bersama range_km")
		}
		return nil, nil
	}

	rangeKm, err := strconv.Atoi(rawRange)
	if err != nil || rangeKm < 1 || rangeKm > maxEventsRangeKm {
		return nil, errors.New("range_km harus 1..2000")
	}

	if (latStr == "") != (lonStr == "") {
		return nil, errors.New("latitude & longitude harus dikirim bersamaan")
	}
	if latStr != "" {
		lat, lerr := strconv.ParseFloat(latStr, 64)
		if lerr != nil || math.IsNaN(lat) || math.IsInf(lat, 0) || lat < -90 || lat > 90 {
			return nil, errors.New("latitude di luar rentang -90..90")
		}
		lon, lerr := strconv.ParseFloat(lonStr, 64)
		if lerr != nil || math.IsNaN(lon) || math.IsInf(lon, 0) || lon < -180 || lon > 180 {
			return nil, errors.New("longitude di luar rentang -180..180")
		}
		return &store.EventFilter{Lat: lat, Lon: lon, RangeKm: rangeKm}, nil
	}

	// Fallback: lokasi tersimpan user (hanya tersedia bila request terautentikasi).
	userID, ok := UserIDFromContext(r.Context())
	if !ok {
		return nil, errors.New("range_km butuh latitude & longitude (atau token dengan lokasi tersimpan)")
	}
	loc, err := s.repo.GetUserLocation(r.Context(), userID)
	if err != nil || loc == nil || !loc.HasLocation {
		return nil, errors.New("range_km butuh latitude & longitude: lokasi user belum tersimpan")
	}
	return &store.EventFilter{Lat: loc.Lat, Lon: loc.Lon, RangeKm: rangeKm}, nil
}
