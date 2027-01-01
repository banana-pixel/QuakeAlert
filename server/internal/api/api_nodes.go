// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"crypto/subtle"
	"errors"
	"fmt"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/banana-pixel/quakealert/server/internal/store"
)

// Dua cooldown provisioning. RateLimiter berkontrak cooldown (satu aksi per
// window), bukan penghitung, jadi angka "per jam" dijabarkan sebagai window:
//
//	provisionUserWindow 12 menit ≈ 5 provision/jam per JWT  (identitas anonim
//	    gratis dicetak, jadi kunci per-user saja tidak menghalangi siapa pun)
//	provisionIPWindow     3 menit = 20 provision/jam per IP   (satuan dev/test;
//	    satu operator sungguhan mem-provision beberapa node sekaligus tanpa
//	    tersandung, sebuah skrip penyalahguna tidak)
const (
	provisionUserWindow = 12 * time.Minute
	provisionIPWindow   = 3 * time.Minute
)

// provisionSecretBytes adalah panjang entropy provisioning_secret (32 byte).
const provisionSecretBytes = 32

// stationIDPattern mencerminkan ProvisionRequest.station_id pada
// contracts/openapi/openapi.yaml (^NODE-[0-9A-F]{8}$).
var stationIDPattern = regexp.MustCompile(`^NODE-[0-9A-F]{8}$`)

// minCharRun adalah panjang deret karakter identik yang sudah pasti bukan nama.
const minCharRun = 5

// hasCharRun melaporkan adanya 5+ karakter identik berurutan ("AAAAAAAA"):
// tidak ada nama tempat Indonesia yang memuatnya, sementara itu bentuk paling
// umum dari nilai uji/keyboard-mash yang lolos ke provisioning. Ditulis manual
// karena RE2 (regexp) tidak punya backreference.
func hasCharRun(s string, minRun int) bool {
	run := 0
	var prev rune
	for i, r := range s {
		if i > 0 && r == prev {
			run++
		} else {
			run = 1
		}
		if run >= minRun {
			return true
		}
		prev = r
	}
	return false
}

// nodeLocationName menormalkan dan memvalidasi iot_nodes.location_name.
//
// Field ini bukan metadata internal: internal/consensus/engine.go memberi nama
// epicentre sebuah event dari location_name node terdekat ke centroid, jadi apa
// pun yang diketik saat provisioning terbaca publik di dalam alert. Konvensi
// yang didokumentasikan di docs/CLIENT_SPEC.md: "Kecamatan, Kabupaten/Kota,
// Provinsi" — tempat yang bisa dicari pembaca di peta.
//
// Validasi ini hanya menyaring bentuk yang jelas bukan nama tempat; ia tidak
// bisa membuktikan sebuah string adalah lokasi node yang sebenarnya. Jawaban
// tahan lama untuk itu adalah gazetteer/tabel batas administratif berbasis
// centroid, dicatat sebagai keputusan di docs/CLIENT_SPEC.md.
func nodeLocationName(raw string) (string, error) {
	// strings.Fields sekaligus memangkas ujung dan meratakan spasi ganda,
	// tab dan newline menjadi satu spasi.
	name := strings.Join(strings.Fields(raw), " ")
	if name == "" {
		return "", errors.New("location_name wajib")
	}
	if len(name) > maxLocationNameLen {
		return "", fmt.Errorf("location_name maksimal %d karakter", maxLocationNameLen)
	}
	// Station id adalah identitas, bukan tempat: "Bandung NODE-AAAAAAAA" pernah
	// sampai ke kartu alert lewat jalur ini.
	if strings.Contains(strings.ToUpper(name), "NODE-") {
		return "", errors.New("location_name tidak boleh memuat station_id")
	}
	if hasCharRun(name, minCharRun) {
		return "", errors.New("location_name tampak bukan nama tempat")
	}
	return name, nil
}

// --- Provision handler ---

type provisionRequest struct {
	// StationID opsional: bila node sudah punya ID di NVS, ID itu dikirim agar
	// firmware & DB memakai identitas yang sama (topik MQTT sensor/<id>/...).
	StationID    string  `json:"station_id"`
	SensorModel  string  `json:"sensor_model"`
	LocationName string  `json:"location_name"`
	Latitude     float64 `json:"latitude"`
	Longitude    float64 `json:"longitude"`
}

type provisionResponse struct {
	StationID          string `json:"station_id"`
	ProvisioningSecret string `json:"provisioning_secret"`
	MQTTBroker         string `json:"mqtt_broker"`
	MQTTPort           int    `json:"mqtt_port"`
	MQTTTLS            bool   `json:"mqtt_tls"`
	MQTTUsername       string `json:"mqtt_username,omitempty"`
	MQTTPassword       string `json:"mqtt_password,omitempty"`
}

// HandleProvision membuat node baru + provisioning secret sekali-tampil.
// Secret disimpan terenkripsi AES-256-GCM (bukan hash) karena verifikasi HMAC
// butuh key mentah (ADR-0003).
func (s *Server) HandleProvision(w http.ResponseWriter, r *http.Request) {
	// Dua gerbang laju sebelum menyentuh kripto atau DB. Kunci user dan IP
	// diperiksa berurutan: identitas anonim murah, jadi IP-lah pagar utamanya,
	// dan kunci user yang sudah terpakai pada permintaan yang ditolak IP tidak
	// menguntungkan penyerang maupun merugikan operator sungguhan.
	userID, ok := UserIDFromContext(r.Context())
	if !ok {
		writeError(w, http.StatusUnauthorized, "UNAUTHENTICATED", "user tidak terautentikasi")
		return
	}

	var req provisionRequest
	if !s.decodeBody(w, r, &req) {
		return
	}
	req.SensorModel = strings.TrimSpace(req.SensorModel)
	if req.SensorModel == "" {
		writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "sensor_model & location_name wajib")
		return
	}
	if utf8.RuneCountInString(req.SensorModel) > 32 {
		writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "sensor_model maksimal 32 karakter")
		return
	}
	locationName, nameErr := nodeLocationName(req.LocationName)
	if nameErr != nil {
		writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", nameErr.Error())
		return
	}
	if req.Latitude < -90 || req.Latitude > 90 {
		writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "latitude di luar rentang -90..90")
		return
	}
	if req.Longitude < -180 || req.Longitude > 180 {
		writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "longitude di luar rentang -180..180")
		return
	}

	// station_id: pakai milik node bila valid, jika absen/kosong generate baru.
	stationID := req.StationID
	if stationID == "" {
		var gerr error
		stationID, gerr = randomStationID()
		if gerr != nil {
			s.log.Error("gagal generate station_id", "err", gerr)
			writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal membuat station_id")
			return
		}
	} else if !stationIDPattern.MatchString(stationID) {
		writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "station_id harus berpola NODE-XXXXXXXX (hex kapital)")
		return
	}

	allowed, err := s.limiter.Allow(r.Context(), "provision:user:"+userID, provisionUserWindow)
	if err != nil {
		s.log.Error("rate limiter error (provision user)", "err", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal memeriksa rate limit")
		return
	}
	if !allowed {
		writeError(w, http.StatusTooManyRequests, "RATE_LIMITED",
			"provisioning dibatasi 5x per jam per akun")
		return
	}
	allowed, err = s.limiter.Allow(r.Context(), "provision:ip:"+clientIP(r), provisionIPWindow)
	if err != nil {
		s.log.Error("rate limiter error (provision ip)", "err", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal memeriksa rate limit")
		return
	}
	if !allowed {
		writeError(w, http.StatusTooManyRequests, "RATE_LIMITED",
			"terlalu banyak provisioning dari jaringan ini, coba lagi nanti")
		return
	}

	secret, err := randomSecret()
	if err != nil {
		s.log.Error("gagal generate secret", "err", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal membuat secret")
		return
	}

	enc, nonce, err := s.cipher.Encrypt([]byte(secret))
	if err != nil {
		s.log.Error("gagal enkripsi secret", "err", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal menyimpan secret")
		return
	}

	if err := s.repo.CreateNode(r.Context(), &store.NewNode{
		StationID:    stationID,
		SensorModel:  req.SensorModel,
		LocationName: locationName,
		Lat:          req.Latitude,
		Lon:          req.Longitude,
		SecretEnc:    enc,
		SecretNonce:  nonce,
	}); err != nil {
		// station_id sudah dipakai adalah konflik klien, bukan kegagalan server:
		// node yang pernah di-provision harus memakai secret di NVS-nya. 409
		// memberi firmware sinyal yang dapat ditindaklanjuti (jangan retry),
		// sementara 500 akan memicu retry sia-sia pada loop provisioning.
		if errors.Is(err, store.ErrNodeAlreadyExists) {
			s.log.Warn("provisioning ditolak: station_id sudah ada", "station_id", stationID)
			writeError(w, http.StatusConflict, "STATION_ALREADY_EXISTS", "station_id sudah terdaftar")
			return
		}
		s.log.Error("gagal create node", "err", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal menyimpan node")
		return
	}

	resp := provisionResponse{
		StationID:          stationID,
		ProvisioningSecret: secret,
		MQTTBroker:         s.mqtt.Broker,
		MQTTPort:           s.mqtt.Port,
		MQTTTLS:            s.mqtt.TLS,
	}
	if s.mqttProv != nil {
		mqttPass, perr := randomMQTTPassword()
		if perr != nil {
			s.log.Error("gagal generate password mqtt per-node", "station_id", stationID, "err", perr)
		} else if perr := s.mqttProv.ProvisionNode(r.Context(), stationID, mqttPass); perr != nil {
			s.log.Error("gagal provision kredensial mqtt per-node", "station_id", stationID, "err", perr)
		} else {
			resp.MQTTUsername = stationID
			resp.MQTTPassword = mqttPass
		}
	}

	writeJSON(w, http.StatusCreated, resp)
}

// --- Revoke handler ---

// revokeWindow adalah cooldown pembatalan registrasi per user. Pembatalan bukan
// aksi yang layak ditekan berulang-ulang dari wizard, tetapi endpoint ini
// menerima secret mentah di body — pagar laju murah menutup jalur brute-force
// sebelum kripto sempat dijalankan.
const revokeWindow = 12 * time.Minute

type revokeRequest struct {
	StationID          string `json:"station_id"`
	ProvisioningSecret string `json:"provisioning_secret"`
}

type revokeResponse struct {
	StationID string `json:"station_id"`
	Deleted   bool   `json:"deleted"`
}

// HandleRevokeNode menghapus node yang belum terverifikasi, dibuktikan dengan
// secret provisioning mentahnya (capability-based: tidak ada kolom owner pada
// iot_nodes, jadi kepemilikan DIBUKTIKAN lewat pengetahuan, bukan identitas).
//
// Alur keputusan:
//
//  1. JWT auth + rate limit per user (pagar luar; secret tak pernah masuk log).
//  2. station_id divalidasi terhadap pola kontrak sebelum disentuh DB.
//  3. GetNodeSecret → tidak ada baris = sudah pernah dibatalkan / tidak pernah
//     ada → 200 {"deleted":false}: IDEMPOTEN, retry setelah sukses bukan error.
//  4. Secret tersimpan di-decrypt (AES-256-GCM) dan dibandingkan constant-time
//     dengan yang diklaim. Tidak cocok = 403 tanpa mengungkap apa pun tentang
//     node lain.
//  5. DeleteUnverifiedNode — predikat verified=FALSE ada DI DALAM SQL, jadi
//     balapan dengan verifikasi operator terserialisasi di lock baris Postgres:
//     tepat satu pemenang, dan node terverifikasi mustahil terhapus. 0 baris
//     berarti node menjadi terverifikasi di antara langkah 3-4 → 409.
//
// Secret tidak PERNAH dicatat: log hanya memuat station_id dan hasil. Body
// respons juga tidak memuatnya.
func (s *Server) HandleRevokeNode(w http.ResponseWriter, r *http.Request) {
	userID, ok := UserIDFromContext(r.Context())
	if !ok {
		writeError(w, http.StatusUnauthorized, "UNAUTHENTICATED", "user tidak terautentikasi")
		return
	}
	var req revokeRequest
	if !s.decodeBody(w, r, &req) {
		return
	}
	stationID := req.StationID
	if !stationIDPattern.MatchString(stationID) {
		// Salah bentuk adalah kesalahan panggilan, bukan rahasia yang bocor:
		// 404 seperti pada verify admin, tanpa menyentuh basis data.
		writeError(w, http.StatusNotFound, "NODE_NOT_FOUND",
			"station_id harus berpola NODE-XXXXXXXX (hex kapital)")
		return
	}
	allowed, err := s.limiter.Allow(r.Context(), "revoke:user:"+userID, revokeWindow)
	if err != nil {
		s.log.Error("rate limiter error (revoke)", "err", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal memeriksa rate limit")
		return
	}
	if !allowed {
		writeError(w, http.StatusTooManyRequests, "RATE_LIMITED",
			"pembatalan dibatasi, coba lagi nanti")
		return
	}

	node, err := s.repo.GetNodeSecret(r.Context(), stationID)
	if errors.Is(err, store.ErrNodeNotFound) {
		// Idempoten: membatalkan dua kali (retry jaringan, double-tap) harus
		// sama hasilnya dengan sekali. Klien memperlakukan deleted=false ini
		// sebagai sukses.
		s.log.Info("revoke: node tidak dikenal (idempoten)", "station_id", stationID)
		writeJSON(w, http.StatusOK, revokeResponse{StationID: stationID, Deleted: false})
		return
	}
	if err != nil {
		s.log.Error("gagal ambil node secret", "err", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal memuat node")
		return
	}
	if node.Verified {
		// Node yang sudah dipercaya operator keluar dari yurisdiksi pengguna:
		// penarikan kepercayaan adalah aksi admin (verify-node), bukan pembatalan.
		s.log.Warn("revoke ditolak: node sudah terverifikasi", "station_id", stationID)
		writeError(w, http.StatusConflict, "NODE_VERIFIED",
			"node sudah diverifikasi operator dan tidak dapat dibatalkan pengguna")
		return
	}

	stored, err := s.cipher.Decrypt(node.SecretEnc, node.SecretNonce)
	if err != nil {
		// Gagal dekripsi adalah kerusakan internal (key_version mismatch dsb.);
		// JANGAN jatuh ke perbandingan gagal-terbuka yang memicu 403.
		s.log.Error("gagal dekripsi secret node", "station_id", stationID, "err", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal memverifikasi secret")
		return
	}
	if subtle.ConstantTimeCompare(stored, []byte(req.ProvisioningSecret)) != 1 {
		// 403 generik, timing-safe: pesan tidak membedakan salah-id vs salah-secret.
		s.log.Warn("revoke ditolak: secret tidak cocok", "station_id", stationID)
		writeError(w, http.StatusForbidden, "SECRET_MISMATCH",
			"provisioning_secret tidak cocok untuk station_id ini")
		return
	}

	deleted, err := s.repo.DeleteUnverifiedNode(r.Context(), stationID)
	if err != nil {
		s.log.Error("gagal hapus node pending", "station_id", stationID, "err", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal menghapus node")
		return
	}
	if !deleted {
		// Secret benar, tapi baris lolos predikat verified=FALSE: operator
		// mengonfirmasi node di antara GetNodeSecret dan DELETE. Balapan
		// terserialisasi di SQL; sisi kita kalah dengan aman.
		s.log.Warn("revoke kalah balapan verifikasi", "station_id", stationID)
		writeError(w, http.StatusConflict, "NODE_VERIFIED",
			"node sudah diverifikasi operator dan tidak dapat dibatalkan pengguna")
		return
	}

	if err := s.limiter.Reset(r.Context(), "provision:user:"+userID); err != nil {
		s.log.Warn("gagal reset cooldown provision user", "err", err)
	}
	if err := s.limiter.Reset(r.Context(), "provision:ip:"+clientIP(r)); err != nil {
		s.log.Warn("gagal reset cooldown provision ip", "err", err)
	}
	if s.mqttProv != nil {
		if derr := s.mqttProv.DeleteNode(r.Context(), stationID); derr != nil {
			s.log.Warn("gagal hapus kredensial mqtt node", "station_id", stationID, "err", derr)
		}
	}

	s.log.Info("node pending dibatalkan", "station_id", stationID)
	writeJSON(w, http.StatusOK, revokeResponse{StationID: stationID, Deleted: true})
}

// --- Sensors handler ---

type stationDTO struct {
	StationID    string  `json:"station_id"`
	SensorModel  string  `json:"sensor_model"`
	LocationName string  `json:"location_name"`
	Latitude     float64 `json:"latitude"`
	Longitude    float64 `json:"longitude"`
	Status       string  `json:"status"`
	LastPing     string  `json:"last_ping"`
	RSSIdBm      int     `json:"rssi_dbm"`
	LatencyMs    int     `json:"latency_ms"`
	// Verified false → status "Pending" (migrasi 000005): node baru yang
	// belum dikonfirmasi operator. Ia tetap tampak di daftar, tetapi tidak
	// pernah dihitung aktif dan tidak pernah ikut konsensus.
	Verified bool `json:"verified"`
	// IsAdminNode (migrasi 000010, D-036 PROPOSED): lencana operator pada
	// daftar sensor Android. Selalu dikirim (false bila bukan admin) agar
	// klien lama yang mengabaikan field tak dikenal tetap memparse respons
	// yang sama; tidak mempengaruhi status maupun active_sensors_count.
	IsAdminNode bool `json:"is_admin_node"`
}

type sensorsResponse struct {
	RangeKm            int          `json:"range_km"`
	ActiveSensorsCount int          `json:"active_sensors_count"`
	Stations           []stationDTO `json:"stations"`
}

// onlineThresholdSec: node dianggap Offline bila >90s tanpa heartbeat.
const onlineThresholdSec = 90

// HandleListSensors mengembalikan sensor dalam radius range_km dari lokasi user.
func (s *Server) HandleListSensors(w http.ResponseWriter, r *http.Request) {
	userID, ok := UserIDFromContext(r.Context())
	if !ok {
		writeError(w, http.StatusUnauthorized, "UNAUTHENTICATED", "user tidak terautentikasi")
		return
	}

	rangeKm := 50
	if v := r.URL.Query().Get("range_km"); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil || n < 1 || n > 500 {
			writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "range_km harus 1..500")
			return
		}
		rangeKm = n
	}

	loc, err := s.repo.GetUserLocation(r.Context(), userID)
	if errors.Is(err, store.ErrUserNotFound) {
		writeError(w, http.StatusUnauthorized, "UNAUTHENTICATED", "profil user tidak ditemukan")
		return
	}
	if err != nil {
		s.log.Error("gagal ambil lokasi user", "err", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal memuat lokasi user")
		return
	}
	if !loc.HasLocation {
		// Belum ada lokasi → kembalikan daftar kosong (bukan error).
		writeJSON(w, http.StatusOK, sensorsResponse{RangeKm: rangeKm, Stations: []stationDTO{}})
		return
	}

	sensors, err := s.repo.ListSensorsWithin(r.Context(), loc.Lat, loc.Lon, rangeKm)
	if err != nil {
		s.log.Error("gagal list sensors", "err", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal memuat sensor")
		return
	}

	stations := make([]stationDTO, 0, len(sensors))
	active := 0
	for _, sc := range sensors {
		status := "Offline"
		if !sc.Verified {
			// Pending mengalahkan Online/Offline: kepercayaan adalah pertanyaan
			// sebelum kesehatan, dan active_sensors_count hanya menjumlah node
			// yang sudah dipercaya.
			status = "Pending"
		} else if sc.IsActive && sc.SecondsSincePing <= onlineThresholdSec {
			status = "Online"
			active++
		}
		stations = append(stations, stationDTO{
			StationID:    sc.StationID,
			SensorModel:  sc.SensorModel,
			LocationName: sc.LocationName,
			Latitude:     sc.Lat,
			Longitude:    sc.Lon,
			Status:       status,
			LastPing:     humanizeAgo(sc.SecondsSincePing),
			RSSIdBm:      sc.LastRSSI,
			LatencyMs:    sc.LastLatencyMs,
			Verified:     sc.Verified,
			IsAdminNode:  sc.IsAdminNode,
		})
	}

	writeJSON(w, http.StatusOK, sensorsResponse{
		RangeKm:            rangeKm,
		ActiveSensorsCount: active,
		Stations:           stations,
	})
}

// humanizeAgo mengubah detik menjadi label relatif ("33s ago", "5m ago").
func humanizeAgo(secs int64) string {
	switch {
	case secs < 0:
		return "just now"
	case secs < 60:
		return strconv.FormatInt(secs, 10) + "s ago"
	case secs < 3600:
		return strconv.FormatInt(secs/60, 10) + "m ago"
	default:
		return strconv.FormatInt(secs/3600, 10) + "h ago"
	}
}
