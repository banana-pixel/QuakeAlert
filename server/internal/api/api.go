// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"context"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"time"

	"github.com/banana-pixel/quakealert/server/internal/store"
)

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

// maxLocationNameLen mengikuti VARCHAR(150) pada iot_nodes.location_name dan
// user_profiles.location_name (migrasi 000002).
const maxLocationNameLen = 150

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

// MQTTCredentialProvisioner mengelola kredensial & ACL broker per-node
// (Mosquitto Dynamic Security) saat provisioning, revoke, dan verify.
type MQTTCredentialProvisioner interface {
	ProvisionNode(ctx context.Context, stationID, password string) error
	DisableNode(ctx context.Context, stationID string) error
	EnableNode(ctx context.Context, stationID string) error
	DeleteNode(ctx context.Context, stationID string) error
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
	// mqttProv mengelola kredensial & ACL broker per-node (opsional).
	mqttProv MQTTCredentialProvisioner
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

	chatIPBurst       *chatBurstLimiter
	authIPBurst       *chatBurstLimiter
	locationUserBurst *chatBurstLimiter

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
		chatIPBurst:       newChatBurstLimiter(chatIPBurstMax, chatIPBurstWindow),
		authIPBurst:       newChatBurstLimiter(authIPBurstMax, authIPBurstWindow),
		locationUserBurst: newChatBurstLimiter(10, time.Minute),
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

// SetMQTTProvisioner memasang pengelola kredensial broker per-node (DynSec).
func (s *Server) SetMQTTProvisioner(p MQTTCredentialProvisioner) {
	s.mqttProv = p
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

// decodeOptionalBody seperti decodeBody tetapi mengizinkan body kosong (io.EOF
// pada Decode pertama) sehingga request HTTP/2 atau chunked dengan ContentLength
// == -1 tetap terurai bila berisi JSON.
func (s *Server) decodeOptionalBody(w http.ResponseWriter, r *http.Request, v any) bool {
	maxBody(w, r)
	dec := json.NewDecoder(r.Body)
	dec.DisallowUnknownFields()
	if err := dec.Decode(v); err != nil {
		if errors.Is(err, io.EOF) {
			return true
		}
		var maxErr *http.MaxBytesError
		if errors.As(err, &maxErr) {
			writeError(w, http.StatusRequestEntityTooLarge, "INVALID_ARGUMENT", "body melebihi batas 1MB")
			return false
		}
		writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "body JSON tidak valid")
		return false
	}
	if _, err := dec.Token(); err != io.EOF {
		writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "body JSON tidak valid")
		return false
	}
	return true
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

// randomMQTTPassword menghasilkan password broker unik 48-hex (24 byte entropy).
func randomMQTTPassword() (string, error) {
	b := make([]byte, 24)
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	out := make([]byte, len(b)*2)
	for i, v := range b {
		out[i*2] = hexAlphabet[v>>4]
		out[i*2+1] = hexAlphabet[v&0x0f]
	}
	return string(out), nil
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
