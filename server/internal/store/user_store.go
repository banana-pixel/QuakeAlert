// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package store

import (
	"context"
	"errors"
	"fmt"
	"strconv"
	"time"

	"github.com/jackc/pgx/v5"
)

// ErrUserNotFound dikembalikan bila user_id tidak ada di user_profiles.
var ErrUserNotFound = errors.New("user tidak ditemukan")

// UserLocation memuat lokasi terakhir user + radius coverage default.
// HasLocation=false bila last_location NULL (user belum pernah kirim lokasi).
type UserLocation struct {
	UserID      string
	Lat         float64
	Lon         float64
	HasLocation bool
}

// GetUserLocation mengambil last_location user. coverage_radius_km tidak dibaca:
// radius peringatan tetap (dispatch.AlertRadiusKm) dan filter "NEAR" pada
// events/sensors dikirim klien sebagai range_km, jadi tidak ada pembaca lagi.
func (s *Store) GetUserLocation(ctx context.Context, userID string) (*UserLocation, error) {
	const q = `
		SELECT ST_Y(last_location::geometry) AS lat,
		       ST_X(last_location::geometry) AS lon,
		       last_location IS NOT NULL AS has_loc
		FROM user_profiles
		WHERE user_id = $1`
	var (
		lat, lon *float64
		hasLoc   bool
	)
	err := s.pool.QueryRow(ctx, q, userID).Scan(&lat, &lon, &hasLoc)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, ErrUserNotFound
	}
	if err != nil {
		return nil, fmt.Errorf("scan user location: %w", err)
	}
	u := &UserLocation{UserID: userID, HasLocation: hasLoc}
	if hasLoc && lat != nil && lon != nil {
		u.Lat, u.Lon = *lat, *lon
	}
	return u, nil
}

// UpdatePseudonym menyetel pseudonym baru untuk user dan mengembalikan waktu
// last_active yang di-set NOW(). Mengembalikan ErrUserNotFound bila user absen.
func (s *Store) UpdatePseudonym(ctx context.Context, userID, pseudonym string) (time.Time, error) {
	const q = `
		UPDATE user_profiles
		SET pseudonym = $2, last_active = NOW()
		WHERE user_id = $1
		RETURNING last_active`
	var updatedAt time.Time
	err := s.pool.QueryRow(ctx, q, userID, pseudonym).Scan(&updatedAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return time.Time{}, ErrUserNotFound
	}
	if err != nil {
		return time.Time{}, fmt.Errorf("update pseudonym: %w", err)
	}
	return updatedAt, nil
}

// --- Android-facing repositories (auth anonim, lokasi, FCM, riwayat event) ---

// ErrUserAlreadyExists dikembalikan CreateUserProfile bila user_id sudah dipakai
// (tabrakan UUID v4 — praktis mustahil, tetapi tetap ditangani eksplisit alih-alih
// dibiarkan menjadi 500 yang membingungkan).
var ErrUserAlreadyExists = errors.New("user_id sudah terdaftar")

// CreateUserProfile menyisipkan profil anonim baru dan mengembalikan created_at
// yang di-set DB. userID harus UUID v4 yang di-generate caller agar dapat langsung
// dipakai sebagai klaim `sub` JWT tanpa round-trip kedua.
func (s *Store) CreateUserProfile(ctx context.Context, userID, pseudonym string) (time.Time, error) {
	const q = `
		INSERT INTO user_profiles (user_id, pseudonym)
		VALUES ($1, $2)
		RETURNING created_at`
	var createdAt time.Time
	if err := s.pool.QueryRow(ctx, q, userID, pseudonym).Scan(&createdAt); err != nil {
		if isUniqueViolation(err) {
			return time.Time{}, fmt.Errorf("%w: %s", ErrUserAlreadyExists, userID)
		}
		return time.Time{}, fmt.Errorf("insert user_profile: %w", err)
	}
	return createdAt, nil
}

// LocationUpdate adalah hasil UpdateUserLocation.
type LocationUpdate struct {
	// UpdatedAt adalah last_active yang baru di-set NOW().
	UpdatedAt time.Time

	// MovedKm adalah jarak dari posisi SEBELUMNYA ke posisi baru, nil bila user
	// belum pernah punya posisi. Dibaca dalam statement yang sama karena
	// nilainya hanya ada sesaat sebelum UPDATE menimpanya, dan pemanggil butuh
	// itu untuk memutuskan apakah region_code lama masih layak dipertahankan.
	MovedKm *float64
}

// UpdateUserLocation menyetel last_location (GEOGRAPHY(Point,4326)) user dari
// (lat, lon) — perhatikan ST_MakePoint memakai urutan (lon, lat) — beserta label
// lokasi opsional, lalu mengembalikan last_active yang di-set NOW() dan jarak
// perpindahannya.
//
// Semantik PUT (replace): locationName kosong disimpan sebagai NULL, jadi klien
// yang mengirim body tanpa location_name memang MENGOSONGKAN label lama.
//
// Kolom coverage_radius_km TIDAK disentuh: radius peringatan kini tetap dan
// ditentukan sistem (dispatch.AlertRadiusKm), bukan preferensi per user, jadi
// tidak ada nilai dari klien yang perlu disimpan di sini.
// Mengembalikan ErrUserNotFound bila user_id tidak ada.
func (s *Store) UpdateUserLocation(ctx context.Context, userID string, lat, lon float64, locationName string) (LocationUpdate, error) {
	// CTE prev membaca last_location pada snapshot SEBELUM UPDATE, jadi jaraknya
	// terhitung tanpa round trip kedua dan tanpa celah di antara dua statement.
	const q = `
		WITH prev AS (
		    SELECT user_id, last_location FROM user_profiles WHERE user_id = $1
		)
		UPDATE user_profiles p
		SET last_location = ST_SetSRID(ST_MakePoint($2, $3), 4326)::geography,
		    location_name = NULLIF($4, ''),
		    last_active   = NOW()
		FROM prev
		WHERE p.user_id = prev.user_id
		RETURNING p.last_active,
		          ST_Distance(
		              prev.last_location,
		              ST_SetSRID(ST_MakePoint($2, $3), 4326)::geography
		          ) / 1000.0`
	var out LocationUpdate
	err := s.pool.QueryRow(ctx, q, userID, lon, lat, locationName).
		Scan(&out.UpdatedAt, &out.MovedKm)
	if errors.Is(err, pgx.ErrNoRows) {
		return LocationUpdate{}, ErrUserNotFound
	}
	if err != nil {
		return LocationUpdate{}, fmt.Errorf("update user location: %w", err)
	}
	return out, nil
}

// UpdateUserFCMToken menyimpan registration token FCM perangkat user (dipakai
// dispatch untuk delivery background) dan mengembalikan last_active baru.
// Mengembalikan ErrUserNotFound bila user_id tidak ada.
func (s *Store) UpdateUserFCMToken(ctx context.Context, userID, token string) (time.Time, error) {
	const q = `
		UPDATE user_profiles
		SET fcm_token = $2, last_active = NOW()
		WHERE user_id = $1
		RETURNING last_active`
	var updatedAt time.Time
	err := s.pool.QueryRow(ctx, q, userID, token).Scan(&updatedAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return time.Time{}, ErrUserNotFound
	}
	if err != nil {
		return time.Time{}, fmt.Errorf("update fcm token: %w", err)
	}
	return updatedAt, nil
}

// UpdateUserLocale menyimpan preferensi bahasa terakhir perangkat ('id' atau 'en').
// Mengembalikan ErrUserNotFound bila user_id tidak ada.
func (s *Store) UpdateUserLocale(ctx context.Context, userID, locale string) error {
	const q = `
		UPDATE user_profiles
		SET locale = $2, last_active = NOW()
		WHERE user_id = $1`
	tag, err := s.pool.Exec(ctx, q, userID, locale)
	if err != nil {
		return fmt.Errorf("update user locale: %w", err)
	}
	if tag.RowsAffected() == 0 {
		return ErrUserNotFound
	}
	return nil
}

// GetUserLocale membaca preferensi bahasa user ('id' bila tidak ditemukan).
func (s *Store) GetUserLocale(ctx context.Context, userID string) (string, error) {
	const q = `SELECT COALESCE(locale, 'id') FROM user_profiles WHERE user_id = $1`
	var locale string
	err := s.pool.QueryRow(ctx, q, userID).Scan(&locale)
	if errors.Is(err, pgx.ErrNoRows) {
		return "id", nil
	}
	if err != nil {
		return "id", fmt.Errorf("get user locale: %w", err)
	}
	return locale, nil
}

// FcmTokenByPseudonym membaca registration token FCM satu profil anonim
// berdasarkan pseudonimnya — jalur drill bertarget (api.testalert target_pseudonym).
// Read-only penuh: tidak ada kolom yang disentuh, tidak ada last_active yang
// di-bump, satu-satunya dependensi adalah indeks PRIMARY KEY pseudonim.
//
// Mengembalikan ErrUserNotFound bila pseudonim tidak dikenal ATAU profilnya
// belum membawa token (keduanya sama-sama "tidak ada target yang bisa dikirimi").
// Token tidak pernah mengalir ke log maupun respons: pemanggil hanya boleh
// menyimpannya ke penerima FCM.
func (s *Store) FcmTokenByPseudonym(ctx context.Context, pseudonym string) (string, error) {
	const q = `
		SELECT fcm_token
		FROM user_profiles
		WHERE pseudonym = $1
		  AND fcm_token IS NOT NULL
		  AND fcm_token <> ''
		ORDER BY last_active DESC NULLS LAST
		LIMIT 1`
	var token string
	err := s.pool.QueryRow(ctx, q, pseudonym).Scan(&token)
	if errors.Is(err, pgx.ErrNoRows) {
		return "", ErrUserNotFound
	}
	if err != nil {
		return "", fmt.Errorf("lookup fcm token by pseudonym: %w", err)
	}
	return token, nil
}

// maxFCMTokensPerEvent membatasi jumlah token yang dikembalikan satu query
// dispatch. FCM HTTP v1 mengirim satu request per token, jadi batas ini menjaga
// fan-out satu gempa tetap terikat; sisanya tetap terjangkau lewat topic
// broadcast yang dipakai dispatch sebagai fallback.
const maxFCMTokensPerEvent = 50000

// fcmTokenMaxIdle membuang token instalasi mati: perangkat yang tidak pernah
// menyentuh API selama ini hampir pasti sudah uninstall, dan token-nya hanya
// menghasilkan UNREGISTERED dari FCM.
const fcmTokenMaxIdle = 60 // hari

// FCMTokensWithin mengembalikan registration token FCM milik user yang perlu
// dibangunkan oleh sebuah gempa di (lat, lon) — dasar delivery bertarget,
// menggantikan broadcast nasional ke satu topic.
//
// rangeKm adalah radius peringatan itu sendiri (dispatch.AlertRadiusKm, 200 km),
// bukan lagi sekadar batas atas prefilter: sejak radius menjadi tetap dan
// ditentukan sistem, tidak ada radius kedua per user yang perlu dijepit di sini.
// Satu-satunya predikat jarak adalah ST_DWithin, sehingga indeks GiST
// idx_users_spatial memangkas tabel sebelum jarak per-baris dihitung.
//
// Kejadian berintensitas tinggi TIDAK melewati fungsi ini sama sekali: dispatch
// menyiarkannya ke topic tanpa filter jarak (lihat dispatch.IsSevere).
//
// DISTINCT ON per token menjaga satu perangkat dikirimi sekali: satu perangkat
// dapat meninggalkan token yang sama pada beberapa baris user setelah "Reset
// Profile" mencetak identitas anonim baru. Urutan terdekat-dulu membuat
// pemotongan pada maxFCMTokensPerEvent membuang yang terjauh lebih dahulu.
func (s *Store) FCMTokensWithin(ctx context.Context, lat, lon float64, rangeKm int) ([]string, error) {
	const centroid = `ST_SetSRID(ST_MakePoint($2, $1), 4326)::geography`
	q := `
		SELECT fcm_token FROM (
			SELECT DISTINCT ON (fcm_token)
			       fcm_token,
			       last_location <-> ` + centroid + ` AS dist_m
			FROM user_profiles
			WHERE fcm_token IS NOT NULL
			  AND fcm_token <> ''
			  AND last_location IS NOT NULL
			  AND last_active > NOW() - make_interval(days => ` + strconv.Itoa(fcmTokenMaxIdle) + `)
			  AND ST_DWithin(last_location, ` + centroid + `, $3)
			ORDER BY fcm_token, dist_m
		) t
		ORDER BY dist_m
		LIMIT ` + strconv.Itoa(maxFCMTokensPerEvent)

	rows, err := s.pool.Query(ctx, q, lat, lon, float64(rangeKm)*1000.0)
	if err != nil {
		return nil, fmt.Errorf("query fcm tokens: %w", err)
	}
	defer rows.Close()

	var out []string
	for rows.Next() {
		var token string
		if err := rows.Scan(&token); err != nil {
			return nil, fmt.Errorf("scan fcm token: %w", err)
		}
		out = append(out, token)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("iterate fcm tokens: %w", err)
	}
	return out, nil
}

// ClearFCMToken mengosongkan fcm_token yang sudah tidak terdaftar (UNREGISTERED)
// agar tidak dikirim ulang pada event berikutnya.
func (s *Store) ClearFCMToken(ctx context.Context, token string) error {
	if token == "" {
		return nil
	}
	_, err := s.pool.Exec(ctx,
		`UPDATE user_profiles SET fcm_token = NULL WHERE fcm_token = $1`, token)
	if err != nil {
		return fmt.Errorf("clear fcm token: %w", err)
	}
	return nil
}
