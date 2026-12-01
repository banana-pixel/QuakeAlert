// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"regexp"
	"strconv"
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

// maxRequestBodyBytes membatasi ukuran body JSON pada seluruh endpoint yang
// mem-decode request. Mencegah memory-exhaustion dari body tak terbatas.
const maxRequestBodyBytes = 1 << 20 // 1 MB

// defaultRequestIOTimeout adalah batas timeout per-request HTTP untuk query
// database/store (ADR-0002 §3: <= 2 detik).
const defaultRequestIOTimeout = 2 * time.Second

// defaultTokenTTL adalah masa hidup token anonim bila tidak dikonfigurasi.
// Panjang (30 hari) karena identitas anonim tidak punya alur refresh: klien
// memanggil /auth/anonymous sekali lalu menyimpan token secara lokal.
const defaultTokenTTL = 30 * 24 * time.Hour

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

// maxFCMTokenLen mengikuti user_profiles.fcm_token VARCHAR(255): ditolak di
// handler agar klien mendapat 400 yang jelas, bukan 500 dari Postgres.
const maxFCMTokenLen = 255

// maxLocationNameLen mengikuti VARCHAR(150) pada iot_nodes.location_name dan
// user_profiles.location_name (migrasi 000002).
const maxLocationNameLen = 150

// regionInvalidateKm adalah jarak perpindahan yang membuat region_code lama
// tidak lagi dipertahankan ketika permintaan tidak membawa country_iso/admin_area.
// 25 km: jauh di luar drift GPS dan perjalanan harian di dalam satu provinsi,
// tetapi masih di dalam provinsi terkecil — jadi ambang ini tidak mengeluarkan
// siapa pun dari ruang chat wilayahnya sendiri, dan tidak menahan siapa pun di
// ruang chat wilayah yang sudah ia tinggalkan.
const regionInvalidateKm = 25.0

// stationIDPattern mencerminkan ProvisionRequest.station_id pada
// contracts/openapi/openapi.yaml (^NODE-[0-9A-F]{8}$).
var stationIDPattern = regexp.MustCompile(`^NODE-[0-9A-F]{8}$`)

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

// minCharRun adalah panjang deret karakter identik yang sudah pasti bukan nama.
const minCharRun = 5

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

// Repo adalah subset method store yang dibutuhkan API. Interface memudahkan
// pengujian dengan fake store (tanpa Postgres nyata).
type Repo interface {
	CreateNode(ctx context.Context, n *store.NewNode) error
	ListSensorsWithin(ctx context.Context, lat, lon float64, rangeKm int) ([]store.SensorStatus, error)
	GetUserLocation(ctx context.Context, userID string) (*store.UserLocation, error)
	UpdatePseudonym(ctx context.Context, userID, pseudonym string) (time.Time, error)
	CreateUserProfile(ctx context.Context, userID, pseudonym string) (time.Time, error)
	UpdateUserLocation(ctx context.Context, userID string, lat, lon float64, locationName string) (store.LocationUpdate, error)
	UpdateUserFCMToken(ctx context.Context, userID, token string) (time.Time, error)
	UpdateUserLocale(ctx context.Context, userID, locale string) error
	GetUserLocale(ctx context.Context, userID string) (string, error)
	ListEvents(ctx context.Context, limit, offset int, filter *store.EventFilter) ([]store.Event, error)
	SetUserRegion(ctx context.Context, userID, regionCode string) error
	GetUserChatIdentity(ctx context.Context, userID string) (*store.UserChatIdentity, error)
	ListChatChannels(ctx context.Context, userID string) ([]store.ChatChannel, error)
	EnsureChatChannel(ctx context.Context, channelID, kind, displayName string) (string, error)
	ListChatMessages(ctx context.Context, channelID string, limit int, before *time.Time) ([]store.ChatMessage, error)
	LastChatMessageBySender(ctx context.Context, senderID string) (*store.ChatMessage, error)
	InsertChatMessage(ctx context.Context, channelID, senderID, pseudonym, locationTag, body, clientMessageID string) (*store.ChatMessage, error)
	InsertBroadcast(ctx context.Context, title, body, titleEN, bodyEN, regionCode string) (*store.Broadcast, error)
	ListBroadcastsForUser(ctx context.Context, userID string, limit int) ([]store.Broadcast, error)
	ListUnverifiedNodes(ctx context.Context) ([]store.PendingNode, error)
	SetNodeVerified(ctx context.Context, stationID string, verified bool) (bool, error)
	// Designasi Admin Node (migrasi 000010, D-036 PROPOSED): menunjuk hanya
	// berhasil untuk node terverifikasi dan maksimum satu pemegang aktif.
	DesignateAdminNode(ctx context.Context, stationID string) error
	RevokeAdminNode(ctx context.Context, stationID string) (bool, error)
	GetAdminNodeStationID(ctx context.Context) (string, error)
	DeleteUnverifiedNode(ctx context.Context, stationID string) (bool, error)
	GetNodeSecret(ctx context.Context, stationID string) (*store.NodeSecret, error)
	DeleteChatMessage(ctx context.Context, messageID string) (bool, error)
	SetUserChatMute(ctx context.Context, userID string, mutedUntil *time.Time) (bool, error)
	Ping(ctx context.Context) error
}

// SecretEncryptor mengenkripsi provisioning secret menjadi (ciphertext, nonce)
// AES-256-GCM sebelum disimpan (implementasi: crypto.Cipher).
type SecretEncryptor interface {
	Encrypt(plaintext []byte) (ciphertext, nonce []byte, err error)
	// Decrypt membuka kembali secret tersimpan. Dipakai dua jalur yang sama
	// sifatnya: verifikasi HMAC trigger (internal/ingest) dan pembuktian
	// capability pada POST /nodes/revoke — keduanya membandingkan secret mentah
	// dan keduanya butuh perbandingan constant-time.
	Decrypt(ciphertext, nonce []byte) ([]byte, error)
}

// MQTTPublic adalah konfigurasi broker publik yang dikembalikan saat provisioning.
type MQTTPublic struct {
	Broker string
	Port   int
	TLS    bool
}

// AuthConfig memusatkan parameter token anonim: secret HS256 yang dipakai BAIK
// untuk menerbitkan (HandleAnonymousAuth) MAUPUN memverifikasi (middleware),
// plus masa hidup token. Disimpan di Server agar tidak ada dua sumber kebenaran
// untuk secret yang sama.
type AuthConfig struct {
	JWTSecret []byte
	TokenTTL  time.Duration
}

// Server memegang dependency handler REST.
type Server struct {
	repo    Repo
	cipher  SecretEncryptor
	limiter RateLimiter
	mqtt    MQTTPublic
	auth    AuthConfig
	log     *slog.Logger
	// chat menyiarkan pesan yang sudah tersimpan; nil berarti chat berjalan
	// tanpa pembaruan realtime (lihat SetChatFanout).
	chat ChatFanout
	// broadcasts menyiarkan pengumuman operator; nil berarti siaran hanya
	// tersimpan dan terbaca lewat REST (lihat SetBroadcastFanout).
	broadcasts BroadcastFanout
	// adminKey kosong berarti rute /api/v1/admin/* tidak didaftarkan sama sekali
	// (lihat SetAdminAPIKey).
	adminKey []byte
	// testAlerts menyiarkan peringatan latihan; nil berarti endpoint drill
	// menjawab 503 alih-alih menerima yang tidak akan terkirim (lihat
	// SetTestAlertFanout).
	testAlerts TestAlertFanout
	// pseudonymTokens membaca token FCM satu profil dari pseudonimnya untuk
	// drill bertarget (target_pseudonym). nil berarti drill bertarget tidak
	// tersedia: permintaan yang membawa target menjawab 503 — endpoint drill
	// biasa tetap berjalan seperti biasa (lihat SetPseudonymTokenFinder).
	pseudonymTokens PseudonymTokenFinder
	// mqttHealth menjawab "apakah koneksi ke broker hidup" untuk /healthz.
	// nil berarti belum dipasang: field mqtt dilaporkan "unknown" dan tidak
	// ikut menentukan status (lihat SetMQTTHealthCheck).
	mqttHealth func() bool
	// evidence mencabut bukti sebuah node dari event yang masih terbuka saat
	// operator menarik verifikasinya; nil berarti tidak ada pelacak event yang
	// berjalan (lihat SetEvidenceInvalidator).
	evidence EvidenceInvalidator

	// trackerStats menyediakan counter Tracker untuk endpoint observability.
	// nil berarti EVENT_TRACKER_ENABLED=false; endpoint mengembalikan 503.
	trackerStats TrackerStatsSource

	// prelimBench adalah jembatan bench pra-wujud uji (S4 Tambahan, Opsi B
	// — lihat prelim_bench.go). nil berarti mode uji tidak terpasang
	// (PRELIM_TEST_WARNING off / bridge tanpa penadahan): endpoint menjawab
	// 503 dan tidak pernah mengirim apa pun (lihat SetPrelimTestBench).
	prelimBench PrelimTestBenchFunc

	chatIPBurst *chatBurstLimiter
	authIPBurst *chatBurstLimiter

	ioTimeout time.Duration

	appVersion AppVersionConfig
}

// NewServer membuat Server API. TokenTTL yang kosong diisi defaultTokenTTL.
func NewServer(repo Repo, cipher SecretEncryptor, limiter RateLimiter, mqtt MQTTPublic, auth AuthConfig, log *slog.Logger) *Server {
	if auth.TokenTTL <= 0 {
		auth.TokenTTL = defaultTokenTTL
	}
	return &Server{
		repo:        repo,
		cipher:      cipher,
		limiter:     limiter,
		mqtt:        mqtt,
		auth:        auth,
		log:         log,
		chatIPBurst: newChatBurstLimiter(chatIPBurstMax, chatIPBurstWindow),
		authIPBurst: newChatBurstLimiter(authIPBurstMax, authIPBurstWindow),
		ioTimeout:   defaultRequestIOTimeout,
	}
}

// SetIOTimeout mengatur batas timeout request HTTP untuk query store (SRV-004).
// Nilai <= 0 diabaikan agar batas aman bawaan tetap berlaku.
func (s *Server) SetIOTimeout(d time.Duration) {
	if d > 0 {
		s.ioTimeout = d
	}
}

// EvidenceInvalidator mencabut seluruh bukti satu node dari event yang masih
// terbuka (§7.5). Implementasi: *event.Tracker.
//
// Interface, dan bukan tipe konkret, dengan alasan yang sama seperti ChatFanout:
// paket api tidak mengimpor paket keputusan mana pun, dan main yang
// menjembatani. Konsekuensinya paket ini juga tidak menyebut kosakata alasan
// transisi — reason kosong berarti EVIDENCE_INVALIDATED, yang memang arti
// pencabutan verifikasi.
type EvidenceInvalidator interface {
	InvalidateContributor(ctx context.Context, nodeID, reason string)
}

// SetEvidenceInvalidator memasang jalur pencabutan bukti. Opsional: tanpa itu,
// menarik verifikasi sebuah node tetap menolak trigger BERIKUTNYA (predikat
// verified di internal/ingest), hanya tidak menyentuh event yang sedang
// berlangsung — perilaku Fase 2, dan itulah yang terjadi saat
// EVENT_TRACKER_ENABLED mati.
func (s *Server) SetEvidenceInvalidator(inv EvidenceInvalidator) {
	s.evidence = inv
}

// SetMQTTHealthCheck memasang probe kesehatan broker untuk /healthz. Setter,
// bukan parameter NewServer, karena klien MQTT dibangun setelah Server di
// cmd/quakealert. Tanpa setter terpasang, field mqtt dilaporkan "unknown".
func (s *Server) SetMQTTHealthCheck(fn func() bool) {
	s.mqttHealth = fn
}

// --- Helpers ---

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

type apiError struct {
	Code    string `json:"code"`
	Message string `json:"message"`
}

func writeError(w http.ResponseWriter, status int, code, msg string) {
	writeJSON(w, status, apiError{Code: code, Message: msg})
}

// clientIP mengambil alamat IP klien dari r.RemoteAddr. Dengan chi
// middleware.RealIP (dipakai di Router), nilai ini sudah berasal dari
// X-Forwarded-For saat berada di belakang reverse proxy.
func clientIP(r *http.Request) string {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		return r.RemoteAddr
	}
	return host
}

// maxBody membatasi body request menjadi maxRequestBodyBytes. Panggil sebelum
// json.Decoder; body yang melebihi limit memicu error decode yang dipetakan ke
// 413 RequestEntityTooLarge.
func maxBody(w http.ResponseWriter, r *http.Request) {
	r.Body = http.MaxBytesReader(w, r.Body, maxRequestBodyBytes)
}

// decodeBody mem-decode body JSON berukuran max 1MB ke v dan memetakan error ke
// respons 400/413 yang sesuai. Mengembalikan false bila respons sudah ditulis.
func (s *Server) decodeBody(w http.ResponseWriter, r *http.Request, v any) bool {
	maxBody(w, r)
	dec := json.NewDecoder(r.Body)
	dec.DisallowUnknownFields()
	if err := dec.Decode(v); err != nil {
		var maxErr *http.MaxBytesError
		if errors.As(err, &maxErr) {
			writeError(w, http.StatusRequestEntityTooLarge, "INVALID_ARGUMENT", "body melebihi batas 1MB")
			return false
		}
		writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "body JSON tidak valid")
		return false
	}
	// Tolak trailing data setelah SATU nilai JSON (mis. "{}JUNK", dua objek
	// bertumpuk, atau koma-menyimpang). dec.Token() hanya mengembalikan io.EOF
	// bila memang tidak ada lagi token valid.
	if _, err := dec.Token(); err != io.EOF {
		writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "body JSON tidak valid")
		return false
	}
	return true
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
	if strings.TrimSpace(req.SensorModel) == "" {
		writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "sensor_model & location_name wajib")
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

	writeJSON(w, http.StatusCreated, provisionResponse{
		StationID:          stationID,
		ProvisioningSecret: secret,
		MQTTBroker:         s.mqtt.Broker,
		MQTTPort:           s.mqtt.Port,
		MQTTTLS:            s.mqtt.TLS,
	})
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
		if perr != nil || pga < 0 || pga > maxEventsMinPGAGal {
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
		if lerr != nil || lat < -90 || lat > 90 {
			return nil, errors.New("latitude di luar rentang -90..90")
		}
		lon, lerr := strconv.ParseFloat(lonStr, 64)
		if lerr != nil || lon < -180 || lon > 180 {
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

// --- Generators ---

const hexAlphabet = "0123456789ABCDEF"

// randomUserID menghasilkan UUID v4 (RFC 4122) dari crypto/rand tanpa dependency
// eksternal. Formatnya cocok dengan kolom user_profiles.user_id bertipe UUID.
func randomUserID() (string, error) {
	var b [16]byte
	if _, err := rand.Read(b[:]); err != nil {
		return "", err
	}
	b[6] = (b[6] & 0x0f) | 0x40 // versi 4
	b[8] = (b[8] & 0x3f) | 0x80 // varian RFC 4122
	return fmt.Sprintf("%x-%x-%x-%x-%x", b[0:4], b[4:6], b[6:8], b[8:10], b[10:16]), nil
}

func randomStationID() (string, error) {
	b := make([]byte, 4)
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	return fmt.Sprintf("NODE-%02X%02X%02X%02X", b[0], b[1], b[2], b[3]), nil
}

func randomSecret() (string, error) {
	b := make([]byte, provisionSecretBytes)
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	out := make([]byte, len(b)*2)
	for i, v := range b {
		out[i*2] = hexAlphabet[v>>4]
		out[i*2+1] = hexAlphabet[v&0x0f]
	}
	return "sec_" + string(out), nil
}

// randomPseudonym menghasilkan pseudonim 8-hex (4 byte = 32 bit entropy).
// Ruang 2^32 menekan tabrakan nama antar-profil anonim jauh di bawah ambang
// (birthday collision praktis tidak terjadi hingga ~65k profil).
func randomPseudonym() (string, error) {
	b := make([]byte, 4)
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	return fmt.Sprintf("Quakezen-%02X%02X%02X%02X", b[0], b[1], b[2], b[3]), nil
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
