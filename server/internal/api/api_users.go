// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"context"
	"errors"
	"net/http"
	"strings"
	"time"

	"github.com/banana-pixel/quakealert/server/internal/store"
)

// rerollWindow adalah cooldown reroll pseudonym (kontrak: 1x/60s per user).
const rerollWindow = 60 * time.Second

// authIPBurstMax/Window membatasi pembuatan profil anonim per-IP dengan
// burst allowance agar pengguna di balik CGNAT/Wi-Fi bersama tidak saling
// mengunci saat lonjakan trafik, sementara spam masif tetap tertahan.
const (
	authIPBurstMax    = 20
	authIPBurstWindow = 60 * time.Second
)

// maxFCMTokenLen mengikuti user_profiles.fcm_token VARCHAR(255): ditolak di
// handler agar klien mendapat 400 yang jelas, bukan 500 dari Postgres.
const maxFCMTokenLen = 255

// regionInvalidateKm adalah jarak perpindahan yang membuat region_code lama
// tidak lagi dipertahankan ketika permintaan tidak membawa country_iso/admin_area.
// 25 km: jauh di luar drift GPS dan perjalanan harian di dalam satu provinsi,
// tetapi masih di dalam provinsi terkecil — jadi ambang ini tidak mengeluarkan
// siapa pun dari ruang chat wilayahnya sendiri, dan tidak menahan siapa pun di
// ruang chat wilayah yang sudah ia tinggalkan.
const regionInvalidateKm = 25.0

// --- Reroll pseudonym handler ---

type rerollResponse struct {
	Pseudonym string `json:"pseudonym"`
	UpdatedAt string `json:"updated_at"` // RFC3339 UTC
}

// HandleRerollPseudonym mengganti pseudonym user (rate-limited 1x/60s).
func (s *Server) HandleRerollPseudonym(w http.ResponseWriter, r *http.Request) {
	userID, ok := UserIDFromContext(r.Context())
	if !ok {
		writeError(w, http.StatusUnauthorized, "UNAUTHENTICATED", "user tidak terautentikasi")
		return
	}

	allowed, err := s.limiter.Allow(r.Context(), "reroll:"+userID, rerollWindow)
	if err != nil {
		s.log.Error("rate limiter error", "err", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal memeriksa rate limit")
		return
	}
	if !allowed {
		writeError(w, http.StatusTooManyRequests, "RATE_LIMITED", "reroll hanya 1x per 60 detik")
		return
	}

	pseudonym, err := randomPseudonym()
	if err != nil {
		s.log.Error("gagal generate pseudonym", "err", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal membuat pseudonym")
		return
	}

	updatedAt, err := s.repo.UpdatePseudonym(r.Context(), userID, pseudonym)
	if errors.Is(err, store.ErrUserNotFound) {
		writeError(w, http.StatusUnauthorized, "UNAUTHENTICATED", "profil user tidak ditemukan")
		return
	}
	if err != nil {
		s.log.Error("gagal update pseudonym", "err", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal menyimpan pseudonym")
		return
	}

	writeJSON(w, http.StatusOK, rerollResponse{
		Pseudonym: pseudonym,
		UpdatedAt: updatedAt.UTC().Format(time.RFC3339),
	})
}

// --- Anonymous auth handler ---

type anonymousAuthResponse struct {
	Token     string `json:"token"`
	TokenType string `json:"token_type"`
	ExpiresAt string `json:"expires_at"` // RFC3339 UTC
	UserID    string `json:"user_id"`
	Pseudonym string `json:"pseudonym"`
	CreatedAt string `json:"created_at"` // RFC3339 UTC
}

// HandleAnonymousAuth membuat profil anonim baru (user_id UUID v4 + pseudonym)
// lalu menerbitkan JWT HS256 dengan klaim sub/iat/exp. Ini SATU-SATUNYA endpoint
// tanpa Bearer token — klien memanggilnya sekali saat first launch.
//
// user_id di-generate di sisi server (bukan mengandalkan DEFAULT uuid_generate_v4
// milik kolom) agar nilainya sudah tersedia sebelum INSERT dan dapat langsung
// dipakai sebagai klaim `sub` tanpa round-trip kedua.
func (s *Server) HandleAnonymousAuth(w http.ResponseWriter, r *http.Request) {
	// Anti-spam: batasi burst pembuatan profil anonim per-IP (ramah CGNAT).
	if !s.authIPBurst.Allow(clientIP(r), time.Now()) {
		writeError(w, http.StatusTooManyRequests, "RATE_LIMITED", "terlalu banyak pendaftaran, coba lagi nanti")
		return
	}

	userID, err := randomUserID()
	if err != nil {
		s.log.Error("gagal generate user_id", "err", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal membuat user_id")
		return
	}
	pseudonym, err := randomPseudonym()
	if err != nil {
		s.log.Error("gagal generate pseudonym", "err", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal membuat pseudonym")
		return
	}

	// Terbitkan token SEBELUM insert profil: bila mint gagal (salah-konfigurasi
	// secret/TTL), tidak ada profil yatim yang tertinggal; retry klien tidak
	// menumpuk user_profiles tanpa token.
	token, err := MintHS256(userID, s.auth.JWTSecret, s.auth.TokenTTL)
	if err != nil {
		s.log.Error("gagal menerbitkan token", "err", err, "user_id", userID)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal menerbitkan token")
		return
	}

	createdAt, err := s.repo.CreateUserProfile(r.Context(), userID, pseudonym)
	if err != nil {
		s.log.Error("gagal membuat profil anonim", "err", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal membuat profil")
		return
	}

	writeJSON(w, http.StatusCreated, anonymousAuthResponse{
		Token:     token,
		TokenType: "Bearer",
		ExpiresAt: time.Now().Add(s.auth.TokenTTL).UTC().Format(time.RFC3339),
		UserID:    userID,
		Pseudonym: pseudonym,
		CreatedAt: createdAt.UTC().Format(time.RFC3339),
	})
}

// --- Update location handler ---

// updateLocationRequest memakai pointer untuk latitude/longitude agar field yang
// ABSEN dapat dibedakan dari nilai 0 — (0, 0) adalah koordinat yang sah (Null
// Island), jadi zero-value JSON tidak boleh diperlakukan sebagai "tidak dikirim".
type updateLocationRequest struct {
	Latitude     *float64 `json:"latitude"`
	Longitude    *float64 `json:"longitude"`
	LocationName string   `json:"location_name"`
	// CountryISO & AdminArea berasal dari reverse-geocode yang sama yang mengisi
	// location_name, dan diturunkan server menjadi kunci kanal regional. Dikirim
	// bersama posisi, bukan lewat endpoint sendiri, karena region adalah fakta
	// tentang posisi itu — dua panggilan berarti dua sumber kebenaran yang bisa
	// tidak sinkron.
	CountryISO string `json:"country_iso"`
	AdminArea  string `json:"admin_area"`
}

type updateLocationResponse struct {
	UserID       string  `json:"user_id"`
	Latitude     float64 `json:"latitude"`
	Longitude    float64 `json:"longitude"`
	LocationName *string `json:"location_name"`
	// RegionCode adalah kanal chat regional yang berlaku setelah pembaruan ini,
	// atau null bila wilayahnya tidak dapat dinormalisasi. Dikembalikan agar
	// klien tidak perlu menebak kanal mana yang kini menjadi miliknya.
	RegionCode *string `json:"region_code"`
	UpdatedAt  string  `json:"updated_at"` // RFC3339 UTC
}

// HandleUpdateLocation menyimpan koordinat user ke last_location (PostGIS) yang
// menjadi basis filter radius /sensors dan penargetan alert
// (store.FCMTokensWithin).
//
// Tidak ada radius yang diterima dari klien: radius peringatan tetap 200 km
// (dispatch.AlertRadiusKm) dengan override intensitas untuk gempa parah. Ini
// keputusan sistem, bukan preferensi — seseorang yang memilih radius sempit
// untuk mengurangi notifikasi tidak akan tahu ia salah sampai gempanya datang.
func (s *Server) HandleUpdateLocation(w http.ResponseWriter, r *http.Request) {
	userID, ok := UserIDFromContext(r.Context())
	if !ok {
		writeError(w, http.StatusUnauthorized, "UNAUTHENTICATED", "user tidak terautentikasi")
		return
	}
	if !s.locationUserBurst.Allow(userID, time.Now()) {
		writeError(w, http.StatusTooManyRequests, "RATE_LIMITED", "terlalu sering memperbarui lokasi, coba lagi nanti")
		return
	}

	var req updateLocationRequest
	if !s.decodeBody(w, r, &req) {
		return
	}
	if req.Latitude == nil || req.Longitude == nil {
		writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "latitude & longitude wajib")
		return
	}
	if *req.Latitude < -90 || *req.Latitude > 90 {
		writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "latitude di luar rentang -90..90")
		return
	}
	if *req.Longitude < -180 || *req.Longitude > 180 {
		writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "longitude di luar rentang -180..180")
		return
	}
	if len(req.LocationName) > maxLocationNameLen {
		writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "location_name maksimal 150 karakter")
		return
	}
	update, err := s.repo.UpdateUserLocation(
		r.Context(), userID, *req.Latitude, *req.Longitude, req.LocationName)
	if errors.Is(err, store.ErrUserNotFound) {
		writeError(w, http.StatusUnauthorized, "UNAUTHENTICATED", "profil user tidak ditemukan")
		return
	}
	if err != nil {
		s.log.Error("gagal update lokasi user", "err", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal menyimpan lokasi")
		return
	}

	regionCode, regionKnown := s.syncChatRegion(r.Context(), userID, req, update.MovedKm)

	resp := updateLocationResponse{
		UserID:    userID,
		Latitude:  *req.Latitude,
		Longitude: *req.Longitude,
		UpdatedAt: update.UpdatedAt.UTC().Format(time.RFC3339),
	}
	// Hanya dilaporkan bila benar-benar tersimpan, dan null bila wilayahnya tidak
	// dapat dinormalisasi — klien yang melihat kunci kanal di sini berhak
	// menganggap kanal itu miliknya.
	if regionKnown && regionCode != "" {
		code := regionCode
		resp.RegionCode = &code
	}
	// Kosong dipersistensikan sebagai NULL (semantik PUT), jadi respons harus
	// mencerminkan null—bukan "" — agar klien melihat state yang benar-benar tersimpan.
	if req.LocationName != "" {
		name := req.LocationName
		resp.LocationName = &name
	}
	writeJSON(w, http.StatusOK, resp)
}

// syncChatRegion menurunkan kanal chat regional dari wilayah yang dikirim
// bersama posisi, dan mengembalikan kanal yang berlaku setelahnya.
//
// Bila klien tidak mengirim wilayah sama sekali, region yang sudah tersimpan
// DIBIARKAN, bukan dikosongkan: reverse-geocode yang gagal adalah kondisi
// jaringan sesaat, bukan bukti bahwa user pindah provinsi — dan mengeluarkan
// seseorang dari ruang chat wilayahnya tepat saat jaringannya buruk adalah
// hasil yang lebih buruk daripada keanggotaan yang tertinggal satu sinkronisasi.
// Sinkronisasi berikut yang berhasil memperbaikinya.
//
// Wilayah yang dikirim tetapi tidak dapat dinormalisasi adalah kasus sebaliknya:
// geocoder menjawab dengan sesuatu yang tidak bisa kita namai, jadi region
// memang dikosongkan.
//
// Nilai kedua adalah "region ini benar-benar diketahui" — false ketika
// penyimpanan atau pembacaannya gagal, sehingga respons tidak menjanjikan kanal
// yang belum tentu milik pemanggil.
func (s *Server) syncChatRegion(
	ctx context.Context, userID string, req updateLocationRequest, movedKm *float64,
) (string, bool) {
	if strings.TrimSpace(req.CountryISO) == "" && strings.TrimSpace(req.AdminArea) == "" {
		identity, err := s.repo.GetUserChatIdentity(ctx, userID)
		if err != nil {
			s.log.Warn("gagal membaca region chat user", "err", err)
			return "", false
		}
		// Dibiarkan hanya selama posisinya masih masuk akal untuk region itu.
		// Sekali user berpindah sejauh regionInvalidateKm tanpa membawa wilayah
		// baru, region lama bukan lagi "tertinggal satu sinkronisasi" — ia
		// menahan orang di ruang chat provinsi yang sudah ia tinggalkan, selama
		// umur profilnya, karena tidak ada jalur lain yang pernah menimpanya.
		if identity.RegionCode != "" && movedKm != nil && *movedKm > regionInvalidateKm {
			if err := s.repo.SetUserRegion(ctx, userID, ""); err != nil {
				s.log.Warn("gagal mengosongkan region chat user", "err", err)
				return "", false
			}
			s.log.Info("region chat dikosongkan karena posisi berpindah jauh tanpa wilayah",
				"user_id", userID, "moved_km", *movedKm)
			return "", true
		}
		return identity.RegionCode, true
	}
	regionCode := RegionCode(req.CountryISO, req.AdminArea)
	// Kegagalan di sini TIDAK menggagalkan permintaan: lokasi sudah tersimpan dan
	// itulah yang menopang penargetan alert — keanggotaan kanal chat tidak boleh
	// menjadi alasan sebuah sinkronisasi lokasi dilaporkan gagal.
	if err := s.repo.SetUserRegion(ctx, userID, regionCode); err != nil {
		s.log.Warn("gagal menyimpan region chat user", "err", err)
		return "", false
	}
	s.ensureRegionalChannelName(ctx, regionCode, req.AdminArea)
	return regionCode, true
}

// ensureRegionalChannelName mendaftarkan kanal regional beserta nama yang bisa
// dibaca manusia, pada satu-satunya momen nama itu ada: permintaan lokasi
// membawa admin1 mentah, sedangkan kunci kanal sudah di-slug dan tidak bisa
// dibalik.
//
// Tanpa ini baris katalog tidak pernah dibuat, dan ListChatChannels jatuh ke
// display_name = channel_id — sehingga header chat berbunyi "ID-jawa-tengah"
// alih-alih "Jawa Tengah".
//
// Penulis pertama yang menang (ON CONFLICT ... DO UPDATE channel_id = channel_id),
// jadi ejaan berbeda dari ponsel lain tidak bisa mengganti judul ruang yang sudah
// dilihat anggotanya. Kegagalan hanya dicatat: lokasi sudah tersimpan, dan judul
// kanal bukan alasan untuk menggagalkan sinkronisasi posisi.
func (s *Server) ensureRegionalChannelName(ctx context.Context, regionCode, admin1 string) {
	if regionCode == "" {
		return
	}
	displayName := RegionDisplayName(admin1)
	if displayName == "" {
		// Tidak ada nama yang layak: biarkan fallback kunci kanal bekerja, jangan
		// menyimpan baris permanen berjudul "ID-jawa-tengah" yang menang atas
		// ejaan benar dari klien berikutnya.
		return
	}
	if _, err := s.repo.EnsureChatChannel(
		ctx, regionCode, store.ChannelKindRegional, displayName,
	); err != nil {
		s.log.Warn("gagal mendaftarkan kanal regional", "channel_id", regionCode, "err", err)
	}
}

// --- Update FCM token handler ---

type updateFCMTokenRequest struct {
	FCMToken string `json:"fcm_token"`
}

type updateFCMTokenResponse struct {
	UpdatedAt string `json:"updated_at"` // RFC3339 UTC
}

// HandleUpdateFCMToken menyimpan registration token FCM perangkat agar alert
// tetap sampai saat aplikasi di background (life-safety: kanal kedua di samping WS).
func (s *Server) HandleUpdateFCMToken(w http.ResponseWriter, r *http.Request) {
	userID, ok := UserIDFromContext(r.Context())
	if !ok {
		writeError(w, http.StatusUnauthorized, "UNAUTHENTICATED", "user tidak terautentikasi")
		return
	}

	var req updateFCMTokenRequest
	if !s.decodeBody(w, r, &req) {
		return
	}
	if req.FCMToken == "" {
		writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "fcm_token wajib")
		return
	}
	if len(req.FCMToken) > maxFCMTokenLen {
		writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "fcm_token maksimal 255 karakter")
		return
	}

	updatedAt, err := s.repo.UpdateUserFCMToken(r.Context(), userID, req.FCMToken)
	if errors.Is(err, store.ErrUserNotFound) {
		writeError(w, http.StatusUnauthorized, "UNAUTHENTICATED", "profil user tidak ditemukan")
		return
	}
	if err != nil {
		s.log.Error("gagal update fcm token", "err", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal menyimpan fcm_token")
		return
	}

	writeJSON(w, http.StatusOK, updateFCMTokenResponse{
		UpdatedAt: updatedAt.UTC().Format(time.RFC3339),
	})
}

// --- Update locale handler ---

type updateLocaleRequest struct {
	Locale string `json:"locale"`
}

type updateLocaleResponse struct {
	Locale string `json:"locale"`
}

// normalizeLocale memetakan tag bahasa ('id', 'in', 'id-ID', 'en', 'en-US')
// menjadi salah satu kode yang didukung ('id' atau 'en'), atau "" bila tidak dikenal.
func normalizeLocale(raw string) string {
	tag := strings.ToLower(strings.TrimSpace(raw))
	if tag == "" {
		return ""
	}
	if i := strings.IndexAny(tag, "-_"); i >= 0 {
		tag = tag[:i]
	}
	switch tag {
	case "id", "in":
		return "id"
	case "en":
		return "en"
	default:
		return ""
	}
}

// parseAcceptLanguage membaca header Accept-Language dan mengembalikan kode
// bahasa pertama yang didukung ('id' atau 'en'), atau "" bila tidak ada.
func parseAcceptLanguage(header string) string {
	for _, part := range strings.Split(header, ",") {
		tag := strings.TrimSpace(strings.SplitN(part, ";", 2)[0])
		if loc := normalizeLocale(tag); loc != "" {
			return loc
		}
	}
	return ""
}

// HandleUpdateLocale menyimpan preferensi bahasa perangkat ('id' atau 'en')
// agar siaran dan riwayat pembaruan mengikuti bahasa aktif pengguna.
func (s *Server) HandleUpdateLocale(w http.ResponseWriter, r *http.Request) {
	userID, ok := UserIDFromContext(r.Context())
	if !ok {
		writeError(w, http.StatusUnauthorized, "UNAUTHENTICATED", "user tidak terautentikasi")
		return
	}

	var req updateLocaleRequest
	if !s.decodeBody(w, r, &req) {
		return
	}
	locale := normalizeLocale(req.Locale)
	if locale == "" {
		writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "locale harus 'id' atau 'en'")
		return
	}

	err := s.repo.UpdateUserLocale(r.Context(), userID, locale)
	if errors.Is(err, store.ErrUserNotFound) {
		writeError(w, http.StatusUnauthorized, "UNAUTHENTICATED", "profil user tidak ditemukan")
		return
	}
	if err != nil {
		s.log.Error("gagal update locale user", "err", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal menyimpan locale")
		return
	}

	writeJSON(w, http.StatusOK, updateLocaleResponse{Locale: locale})
}
