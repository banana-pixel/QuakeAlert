// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

// Package config memuat konfigurasi runtime dari environment variable.
// Tanpa dependency eksternal (12-factor): semua via os.Getenv dengan default aman.
package config

import (
	"fmt"
	"math"
	"net/url"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Config adalah konfigurasi tervalidasi untuk server QuakeAlert.
type Config struct {
	// Postgres
	DatabaseURL string

	// MQTT
	MQTTBroker   string // mis. "tls://broker.quakealert.web.id:8883" atau "tcp://localhost:1883" (dev)
	MQTTUser     string
	MQTTPassword string
	MQTTClientID string

	// Crypto: kunci master AES-256-GCM (32 byte) untuk decrypt secret_key_enc node.
	// Disediakan sebagai hex 64-char via env; TIDAK pernah di-log.
	MasterKey [32]byte

	// Konsensus
	ConsensusWindow time.Duration

	// CooldownDuration: jeda minimum antar-emisi event gempa (dedup event_id)
	// sekaligus waktu menuju EVENT_RESOLVED (state machine SYSTEM_SPEC:
	// CONFIRMED -> COOLDOWN_RUNNING(90s) -> RESOLVED).
	CooldownDuration time.Duration

	// Timeout IO (Aturan Server #3: <= 2s)
	IOTimeout time.Duration

	// HTTP
	HTTPAddr string

	// WebSocket: daftar origin yang diizinkan (comma-separated di env).
	// Kosong = tolak semua lintas-origin (aman secara default). "*" = izinkan semua.
	WSAllowedOrigins []string

	// PrelimTestWarning mengaktifkan peringatan pra-wujud UJI (otorisasi
	// pemilik S4; seluruh pagar di event/prelim_warning.go): PRELIM di atas
	// lantai 60 gal diberitakan hanya ke topik uji drill + is_test — build
	// rilis tidak pernah berlangganan topik itu dan menjatuhkan frame
	// is_test (dua pagar independen). "test" menyala; ketiadaan/nilai lain
	// = off dan jalur FINAL produksi tetap apa adanya.
	PrelimTestWarning bool

	// PrelimTestTargetPseudonym (S4 Tambahan — otorisasi pemilik): pseudonim
	// profil anonim pemilik perangkat uji. Terisi hanya bila PRELIM_TEST_WARNING
	// = "test" dan PRELIM_TEST_TARGET_PSEUDONYM memenuhi syarat panjang: saat
	// itu seluruh frame penadahan pra-wujud menuju EKSKLUSIF satu token hasil
	// lookup pseudonim (store.FcmTokenByPseudonym, dilakukan SEKALI di boot
	// oleh cmd/quakealert) — tanpa fallback topik/broadcast. Lookup gagal =
	// penadahan tidak pernah dipasang (fail-closed). Token asli tidak pernah
	// dilog maupun masuk konfigurasi.
	PrelimTestTargetPseudonym string

	// PrelimEarlyWarningBroadcast mengaktifkan jalur PRODUKSI peringatan
	// pra-wujud Admin Node (D-044; lihat event/prelim_warning.go dan
	// dispatch.DispatchPrelimEarlyWarningFrame). Default OFF. Menyala hanya
	// bila PRELIM_EARLY_WARNING_BROADCAST="enabled" DAN validity eksplisit
	// diisi; keduanya wajib — DPE-6 masih BLOCKED, jadi tidak ada angka baku
	// yang boleh menyala diam-diam. Jalur ini saling-mengecualikan dengan
	// PRELIM_TEST_WARNING (satu episode, satu audiens).
	PrelimEarlyWarningBroadcast bool

	// PrelimEarlyWarningValidity adalah validity_ms yang DISETUJUI untuk
	// frame pra-wujud produksi. Nol = belum disetujui (fail-closed). Nilai
	// parser hanya menyalin apa yang eksplisit; ia tidak pernah mengarang
	// durasi dari placeholder uji 90 s.
	PrelimEarlyWarningValidity time.Duration

	// FCM (opsional): project ID + path file service account JSON.
	// Bila keduanya kosong, delivery background dinonaktifkan (hanya WebSocket).
	FCMProjectID       string
	FCMCredentialsFile string

	// REST API: secret JWT (HS256) untuk auth anonymous. Wajib di-set.
	JWTSecret []byte

	// JWTTokenTTL adalah masa hidup token anonim yang diterbitkan
	// POST /api/v1/auth/anonymous. Panjang secara default karena identitas
	// anonim tidak punya alur refresh.
	JWTTokenTTL time.Duration

	// Redis: dipakai rate-limiter reroll pseudonym (SET NX EX 60s).
	RedisURL string

	// AdminAPIKey adalah secret untuk endpoint operator (POST
	// /api/v1/admin/broadcasts). KOSONG = endpoint admin tidak didaftarkan sama
	// sekali, bukan didaftarkan tanpa proteksi: sebuah instalasi yang lupa
	// mengisinya harus kehilangan fiturnya, bukan kehilangan pagarnya.
	//
	// Bukan JWT dan bukan user_profiles.is_admin: pengirimnya adalah skrip shell
	// di host terpercaya, jadi secret tidak pernah ikut dalam APK dan pencabutan
	// hanya berarti mengganti env lalu restart.
	AdminAPIKey string

	// MQTT public config yang dikembalikan saat provisioning node (bukan koneksi
	// server → broker, melainkan yang dipakai firmware untuk konek).
	MQTTPublicBroker  string
	MQTTPublicPort    int
	MQTTPublicTLS     bool
	MQTTDynSecEnabled bool

	// HeartbeatRequireSignature mewajibkan tanda tangan HMAC pada setiap
	// heartbeat sensor. Default false agar node legacy di lapangan tetap online
	// sampai seluruh armada selesai upgrade ke DynSec + firmware 7.2.x.
	HeartbeatRequireSignature bool

	// ObservationLedgerEnabled menyalakan pencatatan sensor_observations dan
	// alert_emissions. Default AKTIF: tanpa ledger, satu-satunya jejak masukan
	// sensor adalah log yang akan dirotasi. Mematikannya menghilangkan
	// pencatatan, dan HANYA pencatatan — tidak ada satu pun keputusan
	// peringatan yang berubah karenanya.
	ObservationLedgerEnabled bool

	// ObservationLedgerQueueSize adalah kapasitas antrean tulis ledger. Saat
	// penuh, baris TERTUA dibuang dan counter drop naik; antrean TIDAK pernah
	// memblokir produsennya, karena produsennya adalah jalur peringatan.
	ObservationLedgerQueueSize int

	// --- Fase 3: pelacakan siklus hidup event (§11.5) ---

	// EventTrackerEnabled memilih jalur deteksi di main.go: false =
	// consensus.Engine (perilaku Fase 2, byte-identik), true = event.Tracker.
	// Default FALSE untuk deploy pertama; jalur lama tetap dapat dieksekusi
	// selama tepat satu rilis (§11.3) sebelum Engine dihapus.
	EventTrackerEnabled bool

	// CorrelationWindow adalah W pada §6.3: dua observasi boleh menempel pada satu
	// event bila |onset - origin_ts| <= W. Menggantikan CONSENSUS_WINDOW_MS, yang
	// tetap dibaca sebagai fallback selama satu rilis — sebuah .env basi yang masih
	// menyebut nama lama harus MEWARISI nilainya secara terlihat, bukan diam-diam
	// memakai default baru yang lebih besar.
	CorrelationWindow time.Duration

	// AttachRadiusKm adalah jarak maksimum node ke sentroid event agar observasinya
	// menempel (dahulu ClusterRadiusKm).
	//
	// Batas atasnya DIVALIDASI (lihat validateEventTracker): bound bujur yang
	// membuat pencarian kandidat lengkap secara global hanya berlaku selama radius
	// tidak melebihi seperempat lingkar bumi. Batasnya matematis, bukan geografis:
	// tidak ada pita lintang yang disyaratkan.
	AttachRadiusKm float64

	// IndependenceCellKm adalah sisi sel independensi geografis (§7.3). Ikut masuk
	// ke algo_ver setiap baris keputusan, karena mengubahnya mengubah arti
	// "independent_cell_count" pada baris-baris lampau.
	IndependenceCellKm float64

	// MinIndependentCells adalah jumlah sel independen minimum untuk CONFIRMED
	// (§7.3): tiga sensor di satu meja bukan tiga bukti.
	MinIndependentCells int

	// MaxEventDiameterKm membatasi rentang geografis satu event (§6.4).
	MaxEventDiameterKm float64

	// EventResolveAfter adalah lama tanpa bukti baru sebelum event menjadi RESOLVED
	// (dahulu COOLDOWN_MS, nilai sama, nama yang jujur).
	EventResolveAfter time.Duration

	// EventSweepInterval adalah periode tick sweeper (§5.4).
	EventSweepInterval time.Duration

	// EventTrackerMaxOpen membatasi peta event terbuka (§15.4). Di batas, event
	// TERTUA dipaksa resolve — tidak pernah dibuang diam-diam.
	EventTrackerMaxOpen int

	// TerminalRetention adalah masa hidup tombstone (§6.8): selama ini, bukti yang
	// datang terlambat untuk event yang sudah terminal DISERAP, bukan menjadi event
	// kedua untuk gempa yang sama. Cocok dengan RECENT_WINDOW_MS di Android.
	TerminalRetention time.Duration

	// EventTrackerMaxTombstones membatasi jumlah tombstone, terpisah dari batas
	// event terbuka (§15.4).
	EventTrackerMaxTombstones int

	// Warnings adalah pesan yang WAJIB dilog pemanggil setelah logger siap.
	// Ada karena config tidak punya logger sendiri, sementara fallback nama env
	// yang usang harus terlihat oleh operator — fallback senyap adalah cara
	// termudah menjalankan produksi dengan jendela korelasi yang salah.
	Warnings []string

	// SingleNodeGeoTopicGuard melarang kluster satu-node memilih topik FCM
	// nasional. Default AKTIF. Matikan hanya untuk instalasi uji yang memang
	// hanya punya satu sensor dan menerima konsekuensinya.
	//
	// ALGO_VER SENGAJA TIDAK ADA DI SINI: versi algoritma harus mengikuti biner
	// yang membuat keputusan, jadi ia konstanta compile-time (ledger.AlgoVer).
	// Sebagai env var, operator dapat memberi label salah pada keputusan lampau.
	SingleNodeGeoTopicGuard bool

	// Metadata rilis Android (opsional, untuk GET /api/v1/app/version).
	// Default 0/kosong = fitur tidak aktif (configured: false). Bila
	// AppLatestVersionCode > 0, nama versi dan tautan unduhan HTTPS wajib diisi.
	AppLatestVersionCode       int
	AppLatestVersionName       string
	AppMinSupportedVersionCode int
	AppDownloadURL             string
	AppReleaseNotes            string
}

// minAdminKeyLen adalah panjang minimum ADMIN_API_KEY. 32 byte acak (mis.
// `openssl rand -hex 32`) berada di luar jangkauan brute force lewat HTTP.
const minAdminKeyLen = 32

// Load membaca & memvalidasi konfigurasi dari environment.
func Load() (*Config, error) {
	parseWarnings = nil
	cfg := &Config{
		DatabaseURL:      getEnv("DATABASE_URL", "postgres://quakealert:devpassword@localhost:5432/quakealert?sslmode=disable"),
		MQTTBroker:       getEnv("MQTT_BROKER", "tcp://localhost:1883"),
		MQTTUser:         getEnv("MQTT_USER", ""),
		MQTTPassword:     getEnv("MQTT_PASSWORD", ""),
		MQTTClientID:     getEnv("MQTT_CLIENT_ID", "quakealert-server"),
		HTTPAddr:         getEnv("HTTP_ADDR", ":8080"),
		ConsensusWindow:  time.Duration(getEnvInt("CONSENSUS_WINDOW_MS", 8000)) * time.Millisecond,
		CooldownDuration: time.Duration(getEnvInt("COOLDOWN_MS", 90000)) * time.Millisecond,
		IOTimeout:        time.Duration(getEnvInt("IO_TIMEOUT_MS", 2000)) * time.Millisecond,

		FCMProjectID:       getEnv("FCM_PROJECT_ID", ""),
		FCMCredentialsFile: getEnv("FCM_CREDENTIALS_FILE", ""),

		RedisURL:          getEnv("REDIS_URL", "redis://localhost:6379/0"),
		MQTTPublicBroker:  getEnv("MQTT_PUBLIC_BROKER", "broker.quakealert.web.id"),
		MQTTPublicPort:    getEnvInt("MQTT_PUBLIC_PORT", 8883),
		MQTTPublicTLS:     getEnvBool("MQTT_PUBLIC_TLS", true),
		MQTTDynSecEnabled: getEnvBool("MQTT_DYNSEC_ENABLED", false),

		AdminAPIKey: getEnv("ADMIN_API_KEY", ""),

		ObservationLedgerEnabled:   getEnvBool("OBSERVATION_LEDGER_ENABLED", true),
		ObservationLedgerQueueSize: getEnvInt("OBSERVATION_LEDGER_QUEUE_SIZE", 1024),
		SingleNodeGeoTopicGuard:    getEnvBool("SINGLE_NODE_GEO_TOPIC_GUARD", true),
		HeartbeatRequireSignature:  getEnvBool("HEARTBEAT_REQUIRE_SIGNATURE", false),

		JWTTokenTTL: time.Duration(getEnvInt("JWT_TTL_HOURS", 720)) * time.Hour,

		EventTrackerEnabled:       getEnvBool("EVENT_TRACKER_ENABLED", false),
		AttachRadiusKm:            getEnvFloat("ATTACH_RADIUS_KM", 50),
		IndependenceCellKm:        getEnvFloat("INDEPENDENCE_CELL_KM", 5),
		MinIndependentCells:       getEnvInt("MIN_INDEPENDENT_CELLS", 2),
		MaxEventDiameterKm:        getEnvFloat("MAX_EVENT_DIAMETER_KM", 120),
		EventResolveAfter:         time.Duration(getEnvInt("EVENT_RESOLVE_AFTER_MS", 90000)) * time.Millisecond,
		EventSweepInterval:        time.Duration(getEnvInt("EVENT_SWEEP_INTERVAL_MS", 5000)) * time.Millisecond,
		EventTrackerMaxOpen:       getEnvInt("EVENT_TRACKER_MAX_OPEN", 256),
		TerminalRetention:         time.Duration(getEnvInt("TERMINAL_RETENTION_MS", 900000)) * time.Millisecond,
		EventTrackerMaxTombstones: getEnvInt("EVENT_TRACKER_MAX_TOMBSTONES", 512),

		AppLatestVersionCode:       getEnvInt("APP_LATEST_VERSION_CODE", 0),
		AppLatestVersionName:       strings.TrimSpace(getEnv("APP_LATEST_VERSION_NAME", "")),
		AppMinSupportedVersionCode: getEnvInt("APP_MIN_SUPPORTED_VERSION_CODE", 0),
		AppDownloadURL:             strings.TrimSpace(getEnv("APP_DOWNLOAD_URL", "")),
		AppReleaseNotes:            strings.TrimSpace(getEnv("APP_RELEASE_NOTES", "")),
	}

	cfg.CorrelationWindow, cfg.Warnings = loadCorrelationWindow()
	cfg.Warnings = append(cfg.Warnings, parseWarnings...)
	parseWarnings = nil

	if origins := os.Getenv("WS_ALLOWED_ORIGINS"); origins != "" {
		for _, o := range strings.Split(origins, ",") {
			if trimmed := strings.TrimSpace(o); trimmed != "" {
				cfg.WSAllowedOrigins = append(cfg.WSAllowedOrigins, trimmed)
			}
		}
	}

	// Peringatan pra-wujud UJI (S4): hanya lewat PRELIM_TEST_WARNING. Default
	// OFF — "test" menyala; ketiadaan/nilai lain = off dan perilaku produksi
	// FINAL tidak berubah.
	cfg.PrelimTestWarning = strings.TrimSpace(os.Getenv("PRELIM_TEST_WARNING")) == "test"

	// S4 Tambahan (otorisasi pemilik): mode BERTARGET penadahan pra-wujud.
	// PRELIM_TEST_TARGET_PSEUDONYM hanya berartu BILA mode "test" menyala:
	// nilainya adalah pseudonim profil anonim pemilik perangkat uji; seluruh
	// frame penadahan (pengangkatan, upgrade FINAL, penarikan, kedaluwarsa)
	// dikirim EKSKLUSIF ke SATU token hasil lookup pseudonim di boot — TANPA
	// fallback topik. Lookup gagal = penadahan mati (fail-closed). Di luar
	// mode test / pseudonim >64 karakter / kosong → diabaikan dengan peringatan
	// parse (nilai lain tidak menyala apa pun).
	if ps := strings.TrimSpace(os.Getenv("PRELIM_TEST_TARGET_PSEUDONYM")); ps != "" {
		switch {
		case !cfg.PrelimTestWarning:
			cfg.Warnings = append(cfg.Warnings, "PRELIM_TEST_TARGET_PSEUDONYM diabaikan: PRELIM_TEST_WARNING bukan \"test\"")
		case len(ps) > 64:
			cfg.Warnings = append(cfg.Warnings, "PRELIM_TEST_TARGET_PSEUDONYM diabaikan: >64 karakter")
		default:
			cfg.PrelimTestTargetPseudonym = ps
		}
	}

	// Peringatan pra-wujud PRODUKSI (D-044): default OFF dan fail-closed.
	// Validity WAJIB eksplisit (DPE-6 masih BLOCKED); nilai tak sah mematikan
	// jalur, bukan menggantinya dengan placeholder uji. Mode uji dan produksi
	// saling-mengecualikan agar satu episode tidak pernah punya dua audiens.
	cfg.PrelimEarlyWarningBroadcast = strings.TrimSpace(os.Getenv("PRELIM_EARLY_WARNING_BROADCAST")) == "enabled"
	if raw := strings.TrimSpace(os.Getenv("PRELIM_EARLY_WARNING_VALIDITY_MS")); raw != "" {
		ms, perr := strconv.ParseInt(raw, 10, 64)
		validity := time.Duration(ms) * time.Millisecond
		switch {
		case perr != nil || ms <= 0 || ms > 300_000:
			cfg.Warnings = append(cfg.Warnings,
				"PRELIM_EARLY_WARNING_VALIDITY_MS tidak sah: jalur produksi pra-wujud MATI (fail-closed)")
		case !cfg.PrelimEarlyWarningBroadcast:
			cfg.Warnings = append(cfg.Warnings,
				"PRELIM_EARLY_WARNING_VALIDITY_MS diabaikan: PRELIM_EARLY_WARNING_BROADCAST bukan \"enabled\"")
		default:
			cfg.PrelimEarlyWarningValidity = validity
		}
	}
	if cfg.PrelimEarlyWarningBroadcast && cfg.PrelimEarlyWarningValidity <= 0 {
		cfg.Warnings = append(cfg.Warnings,
			"PRELIM_EARLY_WARNING_BROADCAST tanpa PRELIM_EARLY_WARNING_VALIDITY_MS yang sah: jalur produksi MATI (DPE-6 belum disetujui)")
		cfg.PrelimEarlyWarningBroadcast = false
	}
	if cfg.PrelimEarlyWarningBroadcast && cfg.PrelimTestWarning {
		cfg.Warnings = append(cfg.Warnings,
			"PRELIM_EARLY_WARNING_BROADCAST + PRELIM_TEST_WARNING tidak boleh bersamaan: keduanya MATI (hindari notifikasi ganda)")
		cfg.PrelimEarlyWarningBroadcast = false
		cfg.PrelimEarlyWarningValidity = 0
		cfg.PrelimTestWarning = false
		cfg.PrelimTestTargetPseudonym = ""
	}

	// Master key wajib untuk verifikasi HMAC (decrypt secret node).
	keyHex := os.Getenv("MASTER_KEY_HEX")
	if keyHex == "" {
		return nil, fmt.Errorf("MASTER_KEY_HEX wajib di-set (hex 64-char untuk AES-256 key)")
	}
	key, err := decodeKey(keyHex)
	if err != nil {
		return nil, fmt.Errorf("MASTER_KEY_HEX tidak valid: %w", err)
	}
	cfg.MasterKey = key

	// JWT secret wajib untuk auth REST/WS (HS256). Minimal 32 byte agar aman.
	jwtSecret := os.Getenv("JWT_SECRET")
	if len(jwtSecret) < 32 {
		return nil, fmt.Errorf("JWT_SECRET wajib di-set (minimal 32 byte untuk HS256), dapat %d byte", len(jwtSecret))
	}
	cfg.JWTSecret = []byte(jwtSecret)

	// Kunci admin opsional, tetapi bila diisi harus benar-benar sebuah secret:
	// kunci pendek yang lolos di sini akan menjadi satu-satunya hal yang
	// memisahkan penyerang dari mengirim notifikasi ke seluruh pengguna.
	if cfg.AdminAPIKey != "" && len(cfg.AdminAPIKey) < minAdminKeyLen {
		return nil, fmt.Errorf("ADMIN_API_KEY minimal %d byte, dapat %d", minAdminKeyLen, len(cfg.AdminAPIKey))
	}

	if cfg.JWTTokenTTL <= 0 {
		return nil, fmt.Errorf("JWT_TTL_HOURS harus > 0, dapat %s", cfg.JWTTokenTTL)
	}

	if cfg.IOTimeout <= 0 || cfg.IOTimeout > 2*time.Second {
		return nil, fmt.Errorf("IO_TIMEOUT_MS harus > 0 dan <= 2000 (Aturan Server #3), dapat %s", cfg.IOTimeout)
	}
	if cfg.ConsensusWindow <= 0 {
		return nil, fmt.Errorf("CONSENSUS_WINDOW_MS harus > 0, dapat %s", cfg.ConsensusWindow)
	}
	if (cfg.FCMProjectID == "") != (cfg.FCMCredentialsFile == "") {
		return nil, fmt.Errorf("FCM_PROJECT_ID dan FCM_CREDENTIALS_FILE harus diisi keduanya atau dikosongkan keduanya")
	}

	if cfg.CooldownDuration <= 0 {
		return nil, fmt.Errorf("COOLDOWN_MS harus > 0, dapat %s", cfg.CooldownDuration)
	}

	if err := cfg.validateEventTracker(); err != nil {
		return nil, err
	}

	if err := cfg.validateAppVersion(); err != nil {
		return nil, err
	}

	return cfg, nil
}

// defaultCorrelationWindowMs adalah W baku Fase 3 (§6.3). Lebih besar dari
// CONSENSUS_WINDOW_MS Fase 2 (8000) karena ia mengukur jarak ke origin_ts, bukan
// lebar satu jendela publish.
const defaultCorrelationWindowMs = 20000

// loadCorrelationWindow menerapkan aturan fallback satu-rilis: CORRELATION_WINDOW_MS
// menang; bila ia tidak ada tetapi CONSENSUS_WINDOW_MS ada, nilai lama DIPAKAI dan
// sebuah peringatan dikembalikan. Yang dihindari di sini adalah kegagalan senyap:
// sebuah .env yang belum diperbarui akan menyempitkan jendela korelasi menjadi
// kurang dari separuhnya, dan tidak ada satu pun log yang menyebutkannya.
func loadCorrelationWindow() (time.Duration, []string) {
	if v := os.Getenv("CORRELATION_WINDOW_MS"); v != "" {
		if n, err := strconv.Atoi(v); err == nil {
			return time.Duration(n) * time.Millisecond, nil
		}
		parseWarnings = append(parseWarnings, fmt.Sprintf(
			"CORRELATION_WINDOW_MS=%q tidak terurai, jatuh ke rantai fallback (nama lama lalu default) — periksa typo di environment", v))
	}
	if v := os.Getenv("CONSENSUS_WINDOW_MS"); v != "" {
		if n, err := strconv.Atoi(v); err == nil {
			return time.Duration(n) * time.Millisecond, []string{fmt.Sprintf(
				"CONSENSUS_WINDOW_MS=%d dipakai sebagai CORRELATION_WINDOW_MS (nama lama, "+
					"didukung satu rilis); setel CORRELATION_WINDOW_MS secara eksplisit", n)}
		}
	}
	return defaultCorrelationWindowMs * time.Millisecond, nil
}

// maxAcceptedTriggerAge MENCERMINKAN ingest.MaxTriggerAge. Disalin alih-alih
// diimpor supaya paket config tetap tidak bergantung pada apa pun di dalam
// server (dan lewat ingest, pada klien MQTT); config_test.go menjaga agar
// keduanya tidak menyimpang.
const maxAcceptedTriggerAge = 5 * time.Minute

// maxAttachRadiusKm MENCERMINKAN event.MaxAttachRadiusKm, disalin dengan alasan
// yang sama seperti maxAcceptedTriggerAge: paket config tidak boleh bergantung
// pada apa pun di dalam server. event/cell_test.go menjaga agar keduanya tidak
// menyimpang.
//
// Nilainya seperempat lingkar bumi, pi*R/2 dengan R = 6371 km. Ia adalah titik
// tempat bound rentang bujur asin(sin(r/R)/cos φ) berhenti menjadi batas ATAS:
// di atasnya sin(r/R) mengecil lagi, sehingga rumus yang sama diam-diam
// MEREMEHKAN rentangnya — dan rentang yang diremehkan adalah kandidat yang
// terlewat, yakni dua event untuk satu gempa.
const maxAttachRadiusKm = 10007.543398010286

// validateEventTracker menolak konfigurasi tracker yang tidak masuk akal SAAT BOOT.
// Divalidasi tanpa melihat EventTrackerEnabled: sebuah nilai salah yang menunggu
// flag dinyalakan adalah nilai salah yang akan ditemukan pada saat terburuk.
func (c *Config) validateEventTracker() error {
	switch {
	case c.CorrelationWindow <= 0:
		return fmt.Errorf("CORRELATION_WINDOW_MS harus > 0, dapat %s", c.CorrelationWindow)
	case c.AttachRadiusKm <= 0:
		return fmt.Errorf("ATTACH_RADIUS_KM harus > 0, dapat %g", c.AttachRadiusKm)
	case c.AttachRadiusKm > maxAttachRadiusKm:
		// INVARIAN CAKUPAN (I-COV): pencarian kandidat wajib memuat setiap event
		// yang sentroidnya dalam ATTACH_RADIUS_KM. Lebar pencariannya diturunkan dari
		// radius ini lewat asin(sin(r/R)/cos φ), yang hanya sebuah batas atas selama
		// r <= pi*R/2. Radius yang lebih besar dari itu tidak sekadar aneh secara
		// fisik — ia membuat indeks melewatkan kandidat tanpa satu pun galat.
		return fmt.Errorf("ATTACH_RADIUS_KM harus <= %.0f km (seperempat lingkar bumi, "+
			"batas keberlakuan bound pencarian kandidat), dapat %g", maxAttachRadiusKm, c.AttachRadiusKm)
	case c.MaxEventDiameterKm > 0 && c.AttachRadiusKm > c.MaxEventDiameterKm:
		// Radius menempel yang lebih besar dari diameter maksimum event adalah
		// konfigurasi yang saling membatalkan: setiap observasi yang menempel lewat
		// radius akan ditolak oleh penjaga diameter, sehingga ATTACH_RADIUS_KM
		// berhenti berarti apa pun dan bukti berpencar menjadi event terpisah.
		return fmt.Errorf("ATTACH_RADIUS_KM (%g) harus <= MAX_EVENT_DIAMETER_KM (%g)",
			c.AttachRadiusKm, c.MaxEventDiameterKm)
	case c.IndependenceCellKm <= 0:
		return fmt.Errorf("INDEPENDENCE_CELL_KM harus > 0, dapat %g", c.IndependenceCellKm)
	case c.MinIndependentCells < 1:
		return fmt.Errorf("MIN_INDEPENDENT_CELLS harus >= 1, dapat %d", c.MinIndependentCells)
	case c.MaxEventDiameterKm <= 0:
		return fmt.Errorf("MAX_EVENT_DIAMETER_KM harus > 0, dapat %g", c.MaxEventDiameterKm)
	case c.EventResolveAfter <= 0:
		return fmt.Errorf("EVENT_RESOLVE_AFTER_MS harus > 0, dapat %s", c.EventResolveAfter)
	case c.EventSweepInterval <= 0:
		return fmt.Errorf("EVENT_SWEEP_INTERVAL_MS harus > 0, dapat %s", c.EventSweepInterval)
	case c.EventSweepInterval > c.EventResolveAfter:
		// Sweeper yang lebih lambat dari tenggat resolusi menunda RESOLVED tanpa
		// batas atas yang berarti: tenggatnya menjadi periode sweep, bukan nilai
		// yang disetel operator.
		return fmt.Errorf("EVENT_SWEEP_INTERVAL_MS (%s) harus <= EVENT_RESOLVE_AFTER_MS (%s)",
			c.EventSweepInterval, c.EventResolveAfter)
	case c.EventTrackerMaxOpen < 1:
		return fmt.Errorf("EVENT_TRACKER_MAX_OPEN harus >= 1, dapat %d", c.EventTrackerMaxOpen)
	case c.EventTrackerMaxTombstones < 1:
		return fmt.Errorf("EVENT_TRACKER_MAX_TOMBSTONES harus >= 1, dapat %d", c.EventTrackerMaxTombstones)
	case c.TerminalRetention < maxAcceptedTriggerAge:
		// Inti D28: tombstone harus hidup setidaknya selama usia trigger yang masih
		// diterima verifier. Retensi yang lebih pendek berarti sebuah trigger yang
		// sah namun terlambat dapat lolos verifikasi SETELAH tombstone-nya hilang,
		// lalu membuat event kedua — peringatan publik kedua untuk satu gempa, yang
		// justru dicegah oleh tombstone.
		return fmt.Errorf("TERMINAL_RETENTION_MS (%s) harus >= usia trigger maksimum yang diterima (%s)",
			c.TerminalRetention, maxAcceptedTriggerAge)
	}
	return nil
}

// validateAppVersion memastikan metadata rilis Android fail-closed saat boot:
// angka negatif atau URL non-HTTPS ditolak alih-alih mengirim tautan rusak
// ke klien.
func (c *Config) validateAppVersion() error {
	if c.AppLatestVersionCode < 0 {
		return fmt.Errorf("APP_LATEST_VERSION_CODE harus >= 0, dapat %d", c.AppLatestVersionCode)
	}
	if c.AppMinSupportedVersionCode < 0 {
		return fmt.Errorf("APP_MIN_SUPPORTED_VERSION_CODE harus >= 0, dapat %d", c.AppMinSupportedVersionCode)
	}
	if c.AppDownloadURL != "" {
		u, err := url.Parse(c.AppDownloadURL)
		if err != nil || u.Scheme != "https" || u.Host == "" {
			return fmt.Errorf("APP_DOWNLOAD_URL harus berupa URL https yang sah, dapat %q", c.AppDownloadURL)
		}
	}
	if c.AppLatestVersionCode == 0 {
		if c.AppMinSupportedVersionCode > 0 {
			return fmt.Errorf("APP_MIN_SUPPORTED_VERSION_CODE (%d) membutuhkan APP_LATEST_VERSION_CODE > 0",
				c.AppMinSupportedVersionCode)
		}
		return nil
	}
	if c.AppLatestVersionName == "" {
		return fmt.Errorf("APP_LATEST_VERSION_NAME wajib diisi saat APP_LATEST_VERSION_CODE > 0")
	}
	if c.AppDownloadURL == "" {
		return fmt.Errorf("APP_DOWNLOAD_URL wajib diisi saat APP_LATEST_VERSION_CODE > 0")
	}
	if c.AppMinSupportedVersionCode > c.AppLatestVersionCode {
		return fmt.Errorf("APP_MIN_SUPPORTED_VERSION_CODE (%d) harus <= APP_LATEST_VERSION_CODE (%d)",
			c.AppMinSupportedVersionCode, c.AppLatestVersionCode)
	}
	return nil
}

func decodeKey(hexStr string) ([32]byte, error) {
	var out [32]byte
	if len(hexStr) != 64 {
		return out, fmt.Errorf("panjang harus 64 hex char (32 byte), dapat %d", len(hexStr))
	}
	for i := 0; i < 32; i++ {
		b, err := strconv.ParseUint(hexStr[i*2:i*2+2], 16, 8)
		if err != nil {
			return out, err
		}
		out[i] = byte(b)
	}
	return out, nil
}

// parseWarnings menampung nama env yang terisi tetapi tidak terurai, agar
// Load() dapat melaporkannya lewat Config.Warnings alih-alih memakai default
// secara diam-diam. Di-reset di awal setiap Load; Load hanya dipanggil sekali
// saat boot, jadi tidak ada state lintas-panggil yang perlu dijaga.
var (
	parseWarningsMu sync.Mutex
	parseWarnings   []string
)

func warnUnparsable(key, raw string, def any) {
	parseWarningsMu.Lock()
	parseWarnings = append(parseWarnings, fmt.Sprintf(
		"%s=%q tidak terurai, memakai default %v — periksa typo di environment", key, raw, def))
	parseWarningsMu.Unlock()
}

func getEnv(key, def string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return def
}

func getEnvInt(key string, def int) int {
	if v := os.Getenv(key); v != "" {
		if n, err := strconv.Atoi(v); err == nil {
			return n
		}
		warnUnparsable(key, v, def)
	}
	return def
}

func getEnvFloat(key string, def float64) float64 {
	if v := os.Getenv(key); v != "" {
		if f, err := strconv.ParseFloat(v, 64); err == nil && !math.IsNaN(f) && !math.IsInf(f, 0) {
			return f
		}
		warnUnparsable(key, v, def)
	}
	return def
}

func getEnvBool(key string, def bool) bool {
	if v := os.Getenv(key); v != "" {
		if b, err := strconv.ParseBool(v); err == nil {
			return b
		}
		warnUnparsable(key, v, def)
	}
	return def
}
