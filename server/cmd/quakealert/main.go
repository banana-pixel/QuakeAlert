// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

// Command quakealert adalah entrypoint server backend QuakeAlert.
// Bertanggung jawab: bootstrap config, pool pgx, cipher AES-GCM, client MQTT
// (TLS di produksi), subscriber ingest, dan graceful shutdown (SIGTERM/SIGINT).
package main

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/banana-pixel/quakealert/server/internal/api"
	"github.com/banana-pixel/quakealert/server/internal/config"
	"github.com/banana-pixel/quakealert/server/internal/consensus"
	"github.com/banana-pixel/quakealert/server/internal/crypto"
	"github.com/banana-pixel/quakealert/server/internal/dispatch"
	"github.com/banana-pixel/quakealert/server/internal/event"
	"github.com/banana-pixel/quakealert/server/internal/ingest"
	"github.com/banana-pixel/quakealert/server/internal/ledger"
	"github.com/banana-pixel/quakealert/server/internal/store"
)

func main() {
	log := slog.New(slog.NewJSONHandler(os.Stdout, &slog.HandlerOptions{Level: slog.LevelInfo}))
	slog.SetDefault(log)

	if err := run(log); err != nil {
		log.Error("fatal", "err", err)
		os.Exit(1)
	}
}

func run(log *slog.Logger) error {
	cfg, err := config.Load()
	if err != nil {
		return err
	}
	// Peringatan konfigurasi dicatat DI SINI dan tidak di paket config: config
	// tidak punya logger, dan sebuah fallback nama env yang usang yang tidak
	// pernah tercetak adalah cara termudah menjalankan produksi dengan jendela
	// korelasi yang salah.
	for _, w := range cfg.Warnings {
		log.Warn("config: " + w)
	}

	// Context bootstrap dengan timeout IO untuk koneksi awal.
	bootCtx, cancel := context.WithTimeout(context.Background(), cfg.IOTimeout*3)
	defer cancel()

	st, err := store.New(bootCtx, cfg.DatabaseURL)
	if err != nil {
		return err
	}
	defer st.Close()
	log.Info("terhubung ke postgres")

	cipher, err := crypto.New(cfg.MasterKey)
	if err != nil {
		return err
	}

	// --- Observation ledger (migrasi 000006) ---
	// Dikonstruksi SEBELUM verifier dan dispatcher karena keduanya memegangnya.
	// Satu goroutine drain; produsennya (jalur verifikasi trigger dan jalur
	// keputusan dispatch) hanya mengantre dan tidak pernah menunggu.
	//
	// Nonaktif = pointer nil, bukan writer kosong: metode *ledger.Writer aman
	// pada penerima nil, jadi penonaktifan tidak memerlukan cabang if di
	// pemanggil mana pun.
	var ledgerWriter *ledger.Writer
	var ledgerCtx context.Context
	if cfg.ObservationLedgerEnabled {
		ledgerWriter = ledger.NewWriter(st, cfg.ObservationLedgerQueueSize, log)

		// Context terpisah dari bootCtx (yang punya timeout) dan dibatalkan lewat
		// defer, mengikuti pola purgeChatLoop / purgeAbandonedPendingLoop.
		var stopLedger context.CancelFunc
		ledgerCtx, stopLedger = context.WithCancel(context.Background())
		defer stopLedger()

		// Stop() menunggu sisa antrean ditulis. Dijalankan lewat defer agar
		// baris yang sudah diantre pada milidetik terakhir tetap sampai ke DB —
		// pool pgx baru ditutup setelahnya (defer st.Close() terdaftar lebih awal,
		// jadi berjalan lebih akhir).
		defer ledgerWriter.Stop()

		log.Info("observation ledger aktif", "queue_size", cfg.ObservationLedgerQueueSize)
	} else {
		log.Warn("observation ledger NONAKTIF — tidak ada rekaman masukan sensor maupun keputusan dispatch")
	}

	verifier := ingest.NewVerifier(st, cipher, log)
	if ledgerWriter != nil {
		// Dipasang hanya bila benar-benar ada. Menyimpan pointer nil ke dalam
		// interface akan membuat pemeriksaan `!= nil` di pemanggil bernilai true
		// dan tiap trigger membangun baris yang kemudian dibuang.
		verifier.WithLedger(ledgerWriter)
	}

	// --- Dispatch tier: WebSocket Hub + FCM (opsional) ---
	hub := dispatch.NewHub(log, wsOriginChecker(cfg.WSAllowedOrigins, log))

	var fcm dispatch.FCMSender
	if cfg.FCMProjectID != "" && cfg.FCMCredentialsFile != "" {
		saJSON, rerr := os.ReadFile(cfg.FCMCredentialsFile)
		if rerr != nil {
			return rerr
		}
		fcm, err = dispatch.NewHTTPV1Sender(bootCtx, cfg.FCMProjectID, saJSON, log)
		if err != nil {
			return err
		}
		log.Info("FCM sender aktif", "project_id", cfg.FCMProjectID)
	} else {
		log.Warn("FCM tidak dikonfigurasi — delivery background nonaktif (hanya WebSocket)")
	}

	dispatcher := dispatch.NewDispatcher(st, hub, fcm, cfg.CooldownDuration, log)
	if ledgerWriter != nil {
		dispatcher.SetLedger(ledgerWriter)
	}
	dispatcher.SetSingleNodeGeoTopicGuard(cfg.SingleNodeGeoTopicGuard)
	if !cfg.SingleNodeGeoTopicGuard {
		log.Warn("guard satu-node NONAKTIF — kluster satu sensor dapat menyiarkan ke topik FCM nasional")
	}

	// --- Event tier: korelasi + siklus hidup (§11.2) ---
	// Dua jalur, dipilih EVENT_TRACKER_ENABLED, dan tepat satu yang hidup dalam
	// satu proses. Jalur lama SENGAJA masih dapat dieksekusi selama tepat satu
	// rilis (§11.3, §17): rollback Fase 3 harus berupa satu variabel environment
	// dan sebuah restart, bukan sebuah redeploy.
	var handler func(context.Context, *ingest.Trigger)

	// tracker hidup di luar cabang HANYA supaya rute admin dapat memasangnya
	// sebagai pencabut bukti setelah apiSrv dibangun (§11.4). Nil pada jalur
	// Fase 2, dan setter di sana memang tidak dipanggil.
	var tracker *event.Tracker

	// Bridge dibangun hanya di jalur Fase 3; apiSrv.SetPrelimTestBench di
	// bawah membaca variabel ini (nil di jalur consensus = endpoint bench
	// tidak pernah tersangkut).
	var bridge *event.Bridge

	if cfg.EventTrackerEnabled {
		tracker = event.NewTracker(st, eventOptions(cfg), log)

		// Emitter dipasang lewat setter, bukan konstruktor: dispatcher dan tracker
		// dibangun pada titik yang berbeda, dan Bridge-lah yang menerjemahkan
		// transisi menjadi frame (§8.3) supaya arah impornya tetap event ->
		// dispatch saja.
		//
		// Kait Admin Node (D-036 PROPOSED) dipasang bersama emitter: sumber
		// status operator dari store + sink dispatch lokal. Tanpa designate
		// aktif kait ini tidak menghasilkan apa pun (gagal-tertutup di
		// sumber), dan emisi normal di atas tidak berubah karenanya.
		bridge = event.NewBridge(dispatcher)
		bridge.SetAdminNodeHook(adminNodeSource(st, log), dispatcher)
		bridge.SetAdminPrelimEdgeAcknowledger(tracker)
		bridge.SetAdminEdgeAcknowledger(tracker)
		// Peringatan pra-wujud UJI (S4, otorisasi pemilik): hanya tersambang
		// bila PRELIM_TEST_WARNING=test. Tetap terputus (nil) secara default — jalur
		// FINAL produksi tetap apa adanya (lihat event/prelim_warning.go).
		if cfg.PrelimTestWarning {
			if cfg.PrelimTestTargetPseudonym != "" {
				// S4 Tambahan — mode BERTARGET: seluruh frame penadahan
				// (pengangkatan, upgrade FINAL, penarikan, kedaluwarsa)
				// menuju EKSKLUSIF satu token milik pseudonim ini. Lookup
				// SEKALI di boot; token dipatok di dispatcher dan tidak
				// pernah dilog. Lookup gagal = TIDAK ADA sink yang dipasang
				// dan TIDAK ADA fallback ke topik (fail-closed, kondisi
				// pemilik: penadahan tidak boleh menerka jalur kirim).
				lkCtx, lkCancel := context.WithTimeout(context.Background(), cfg.IOTimeout)
				tok, terr := st.FcmTokenByPseudonym(lkCtx, cfg.PrelimTestTargetPseudonym)
				lkCancel()
				switch {
				case terr == nil:
					bridge.SetPrelimWarningSink(dispatcher)
					bridge.SetPrelimWarningTarget(cfg.PrelimTestTargetPseudonym)
					dispatcher.SetPrelimTestTargetToken(tok)
					log.Warn("prelim test warning AKTIF (hanya-uji; bertarget perangkat tunggal; validity placeholder DPE-6 90s)",
						"target_pseudonym", cfg.PrelimTestTargetPseudonym)
				case errors.Is(terr, store.ErrUserNotFound):
					log.Error("prelim test warning MATI (fail-closed): pseudonim target tidak dikenal atau belum membawa token FCM",
						"target_pseudonym", cfg.PrelimTestTargetPseudonym)
				default:
					log.Error("prelim test warning MATI (fail-closed): lookup token gagal", "err", terr)
				}
			} else {
				bridge.SetPrelimWarningSink(dispatcher)
				log.Warn("prelim test warning AKTIF (hanya-uji; topik test_alerts; validity placeholder DPE-6 90s)")
			}
		}
		// Peringatan pra-wujud PRODUKSI (D-044): hanya tersambung bila flag
		// menyala DAN validity eksplisit sudah disetujui (config fail-closed
		// mematikan kombinasi tak sah). Default OFF; pemasangan ditolak bila
		// jalur uji sudah aktif.
		if cfg.PrelimEarlyWarningBroadcast {
			bridge.SetPrelimWarningProdSink(dispatcher, cfg.PrelimEarlyWarningValidity.Milliseconds())
			log.Warn("prelim early warning PRODUKSI AKTIF (token 20 km; non-uji; non-trusted_local; D-044)",
				"validity_ms", cfg.PrelimEarlyWarningValidity.Milliseconds())
		}
		tracker.SetEmitter(bridge)

		if ledgerWriter != nil {
			// Persistensi event menempuh antrean prioritas tinggi: asinkron,
			// berbatas, terpisah dari banjir observasi. SetEventObserver
			// dipanggil SEBELUM go ledgerWriter.Run agar bebas race (§9.5).
			tracker.SetLedger(ledgerWriter)
			ledgerWriter.SetEventObserver(tracker)
		}

		if ledgerWriter != nil {
			go ledgerWriter.Run(ledgerCtx)
		}

		trackerCtx, stopTracker := context.WithCancel(context.Background())
		defer stopTracker()
		go tracker.Run(trackerCtx)

		// §15.3 — rekonsiliasi restart. Timeout sendiri (bukan bootCtx, yang juga
		// dipakai koneksi awal) karena ia membaca setiap event terbuka plus
		// koordinat setiap kontributornya.
		recCtx, recCancel := context.WithTimeout(context.Background(), cfg.IOTimeout*3)
		if rerr := tracker.Reconcile(recCtx); rerr != nil {
			log.Warn("event: rekonsiliasi awal gagal", "err", rerr)
			// §15.3 langkah 5: kegagalan dicatat, tidak fatal, dan sapuan lama
			// tetap menjadi jaring yang sudah ada — tanpa itu baris HAPPENING yang
			// gagal dibaca akan menggantung selamanya. Hanya di cabang ini: sapuan
			// itu memakai started_at, jadi menjalankannya setelah rekonsiliasi yang
			// BERHASIL akan menandai RESOLVED justru event yang baru saja diangkat
			// kembali sebagai masih hidup.
			resolveStaleEventsAtStartup(st, cfg, log)
		}
		fleetCtx, fleetCancel := context.WithTimeout(context.Background(), cfg.IOTimeout*3)
		tracker.CheckFleetIndependence(fleetCtx) // §7.3 pemeriksaan-diri saat boot
		fleetCancel()
		recCancel()

		// Handler trigger yang lolos verifikasi -> masukkan ke tracker event.
		// Trigger TIDAK lagi dipotong menjadi tiga field: onset, fase dan obs_seq
		// adalah yang menyetir korelasi (§6.1).
		handler = func(ctx context.Context, t *ingest.Trigger) {
			tracker.Ingest(ctx, event.ObservationFrom(t))
		}

		log.Info("event tracker aktif (Fase 3)",
			"correlation_window", cfg.CorrelationWindow,
			"attach_radius_km", cfg.AttachRadiusKm,
			"independence_cell_km", cfg.IndependenceCellKm,
			"min_independent_cells", cfg.MinIndependentCells,
			"resolve_after", cfg.EventResolveAfter,
			"sweep_interval", cfg.EventSweepInterval)
	} else {
		// --- Consensus tier: spatial engine (jalur Fase 2) ---
		// Cooldown = jeda antar-emisi + waktu menuju EVENT_RESOLVED (state machine).
		engine := consensus.NewEngine(cfg.ConsensusWindow, cfg.CooldownDuration, st, dispatcher.Dispatch, log)

		// Rekonsiliasi startup: event HAPPENING yang lebih tua dari cooldown
		// ditandai RESOLVED. State machine resolusi dispatcher hanya in-memory —
		// tanpa ini, event yang sedang berlangsung saat proses restart akan
		// selamanya menggantung sebagai HAPPENING (tanpa EVENT_RESOLVED).
		resolveStaleEventsAtStartup(st, cfg, log)

		// Handler trigger yang lolos verifikasi -> masukkan ke consensus engine.
		handler = func(ctx context.Context, t *ingest.Trigger) {
			engine.Ingest(ctx, t.NodeID, t.PGA, t.TS)
		}

		log.Info("event tracker NONAKTIF — memakai consensus engine Fase 2 (EVENT_TRACKER_ENABLED=false)")
		if ledgerWriter != nil {
			go ledgerWriter.Run(ledgerCtx)
		}
	}

	// Handler heartbeat -> perbarui telemetri liveness node (RSSI, latency,
	// last_heartbeat) yang dibaca endpoint /sensors.
	hbValidator := ingest.NewHeartbeatValidator(log).
		WithSecretAuth(st, cipher).
		WithRequireSignature(cfg.HeartbeatRequireSignature)
	hbHandler := func(ctx context.Context, h *ingest.Heartbeat, latencyMs *int) {
		known, uerr := st.UpdateHeartbeat(ctx, h.ID, h.RSSI, latencyMs)
		if uerr != nil {
			log.Error("gagal update heartbeat", "station_id", h.ID, "err", uerr)
			return
		}
		if !known {
			log.Warn("heartbeat dari node tak dikenal", "station_id", h.ID)
		}
	}

	client, err := newMQTTClient(cfg, log)
	if err != nil {
		return err
	}

	sub := ingest.NewSubscriber(client, verifier, handler, log, cfg.IOTimeout).
		WithHeartbeat(hbValidator, hbHandler)
	if err := sub.Start(); err != nil {
		return err
	}

	// --- REST API tier: rate limiter (Redis bila tersedia, fallback memory) ---
	var limiter api.RateLimiter
	if cfg.RedisURL != "" {
		rl, rerr := api.NewRedisRateLimiter(cfg.RedisURL)
		if rerr != nil {
			return rerr
		}
		pingCtx, pingCancel := context.WithTimeout(context.Background(), cfg.IOTimeout*3)
		perr := rl.Ping(pingCtx)
		pingCancel()
		if perr != nil {
			log.Warn("Redis tidak tersedia — fallback rate limiter in-memory", "err", perr)
			_ = rl.Close()
			limiter = api.NewMemoryRateLimiter()
		} else {
			defer rl.Close()
			limiter = rl
			log.Info("rate limiter Redis aktif")
		}
	} else {
		limiter = api.NewMemoryRateLimiter()
	}

	apiSrv := api.NewServer(st, cipher, limiter, api.MQTTPublic{
		Broker: cfg.MQTTPublicBroker,
		Port:   cfg.MQTTPublicPort,
		TLS:    cfg.MQTTPublicTLS,
	}, api.AuthConfig{
		JWTSecret: cfg.JWTSecret,
		TokenTTL:  cfg.JWTTokenTTL,
	}, log)
	apiSrv.SetIOTimeout(cfg.IOTimeout)

	// --- Chat: jembatan antara api dan dispatch ---
	// api dan dispatch tidak saling impor, dan itu disengaja. main yang
	// menjembatani: sebuah adapter mengubah api.ChatEvent menjadi
	// dispatch.ChatMessage, dan sebuah resolver menjawab keanggotaan kanal
	// sebuah koneksi WS tanpa dispatch perlu tahu soal auth atau basis data.
	apiSrv.SetChatFanout(chatFanout{hub: hub})

	// --- Siaran operator: jembatan yang sama, arah yang sama ---
	// Kunci dipasang di sini, bukan dibaca Router: Router hanya melihat ada atau
	// tidaknya kunci, sehingga instalasi tanpa ADMIN_API_KEY tidak punya rute
	// admin untuk ditembus sama sekali.
	apiSrv.SetAdminAPIKey(cfg.AdminAPIKey)
	if tracker != nil {
		// §7.5/§11.4: rute unverify operator mencabut bukti node dari setiap event
		// terbuka. Satu-satunya pemanggil InvalidateContributor di Fase 3 — tidak
		// ada pemanggil otomatis, dengan sengaja.
		apiSrv.SetEvidenceInvalidator(tracker)
		// Phase 3.x observability: counter query dan near-confirmed log tanpa grep.
		apiSrv.SetTrackerStats(trackerStatsAdapter{tracker})
	}
	apiSrv.SetBroadcastFanout(broadcastFanout{dispatcher: dispatcher})
	apiSrv.SetTestAlertFanout(testAlertFanout{dispatcher: dispatcher})
	// Drill bertarget (target_pseudonym): pembaca token read-only untuk
	// pencarian pseudonim. Token hanya berpindah store→FCM — tidak pernah
	// masuk log (handler hanya melog pseudonim, dan respons memakai
	// pseudonim, bukan token).
	apiSrv.SetPseudonymTokenFinder(st)
	// Bench pra-wujud uji (S4 Tambahan, Opsi B): endpoint menawarkan SATU
	// tepi-PRELIM sintetis lewat Bridge — penadahan yang sultan, gate Admin
	// Node asli (fail-closed), tanpa baris event DB/ledger maupun WS advisory.
	// Sengaja sekadar cukup dipasang bila mode uji menyala; di mode OFF setter
	// tidak pernah dipanggil → endpoint menjawab 503 (nol kirim).
	if cfg.PrelimTestWarning && bridge != nil {
		apiSrv.SetPrelimTestBench(func(ctx context.Context, in api.PrelimTestBenchInput) (string, string) {
			outcome, reason := bridge.PrelimTestBench(ctx, event.PrelimTestInput{
				EventID:      in.EventID,
				PGAGal:       in.PGAGal,
				CentroidLat:  in.CentroidLat,
				CentroidLon:  in.CentroidLon,
				LocationName: in.LocationName,
				Timestamp:    in.Timestamp,
			})
			return outcome, reason
		})
	}
	var mqttProv api.MQTTCredentialProvisioner
	apiSrv.SetMQTTHealthCheck(func() bool { return client.IsConnected() })
	if cfg.MQTTDynSecEnabled {
		if dt, ok := client.(ingest.DynSecTransport); ok {
			dynsec := ingest.NewDynSecClient(dt, log)
			if err := dynsec.Start(); err != nil {
				log.Error("gagal start dynsec client; kredensial mqtt per-node nonaktif", "err", err)
			} else {
				mqttProv = dynsec
				apiSrv.SetMQTTProvisioner(dynsec)
				log.Info("mqtt dynamic security provisioner aktif")
			}
		} else {
			log.Warn("klien mqtt tidak mendukung Publish; dynsec nonaktif")
		}
	}
	apiSrv.SetAppVersion(api.AppVersionConfig{
		LatestVersionCode:       cfg.AppLatestVersionCode,
		LatestVersionName:       cfg.AppLatestVersionName,
		MinSupportedVersionCode: cfg.AppMinSupportedVersionCode,
		DownloadURL:             cfg.AppDownloadURL,
		ReleaseNotes:            cfg.AppReleaseNotes,
	})
	var (
		wsChanMu    sync.Mutex
		wsChanCache = make(map[string]struct {
			ids []string
			exp time.Time
		})
	)
	const wsChanCacheTTL = 15 * time.Second
	const wsChanCacheMax = 10_000

	hub.SetUserResolver(func(r *http.Request) string {
		uid, _ := api.UserIDFromContext(r.Context())
		return uid
	})
	hub.SetChannelResolver(func(r *http.Request) []string {
		userID, ok := api.UserIDFromContext(r.Context())
		if !ok {
			return nil
		}
		now := time.Now()
		wsChanMu.Lock()
		if entry, hit := wsChanCache[userID]; hit && now.Before(entry.exp) {
			wsChanMu.Unlock()
			return entry.ids
		}
		wsChanMu.Unlock()

		channels, err := st.ListChatChannels(r.Context(), userID)
		if err != nil {
			log.Warn("gagal membaca kanal chat untuk klien ws", "err", err)
			// Kanal global tetap diberikan: kegagalan katalog tidak boleh
			// membuat satu-satunya ruang yang selalu ada ikut hilang.
			return []string{store.GlobalChannelID}
		}
		ids := make([]string, 0, len(channels))
		for _, c := range channels {
			ids = append(ids, c.ChannelID)
		}

		wsChanMu.Lock()
		if len(wsChanCache) >= wsChanCacheMax {
			for k, v := range wsChanCache {
				if !now.Before(v.exp) {
					delete(wsChanCache, k)
				}
			}
		}
		if len(wsChanCache) < wsChanCacheMax {
			wsChanCache[userID] = struct {
				ids []string
				exp time.Time
			}{ids: ids, exp: now.Add(wsChanCacheTTL)}
		}
		wsChanMu.Unlock()
		return ids
	})
	// Retensi chat: goroutine terjadwal, bukan pg_cron — ekstensi itu belum tentu
	// ada di host produksi, dan retensi yang bergantung pada ekstensi opsional
	// adalah retensi yang diam-diam tidak berjalan. Dibatalkan saat shutdown.
	chatCtx, stopChatPurge := context.WithCancel(context.Background())
	defer stopChatPurge()
	go purgeChatLoop(chatCtx, st, log)

	// Jaring pembersihan node pending terlantar: alasan keberadaannya sama dengan
	// purge chat di atas — retensi tidak boleh bergantung ekstensi opsional — dan
	// goroutine yang sama polanya: sweep awal + ticker + cancel saat shutdown.
	pendingCtx, stopPendingSweep := context.WithCancel(context.Background())
	defer stopPendingSweep()
	go purgeAbandonedPendingLoop(pendingCtx, st, mqttProv, log)

	// --- HTTP server (WebSocket WSS via reverse proxy TLS di produksi) ---
	// Router chi: /api/v1/auth/anonymous publik, /api/v1/events auth opsional,
	// sisanya + /ws wajib Bearer JWT (HS256).
	handlerHTTP := apiSrv.Router(hub.ServeWS, log)
	httpSrv := &http.Server{
		Addr:              cfg.HTTPAddr,
		Handler:           handlerHTTP,
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       10 * time.Second,
		WriteTimeout:      15 * time.Second,
		IdleTimeout:       60 * time.Second,
	}
	// Catatan WebSocket: gorilla/websocket menghapus deadline HTTP setelah
	// hijack (server.go:254 netConn.SetDeadline(time.Time{})), jadi timeout di
	// atas tidak memutus koneksi WS yang idle; liveness WS ditangani ping/pong.

	// Jalankan HTTP server di goroutine. Bila ListenAndServe gagal SEBELUM
	// menerima sinyal shutdown (mis. port sudah terpakai), error langsung
	// dikembalikan agar proses mati cepat (fail-fast) alih-alih diam-diam
	// berjalan tanpa API.
	serveErr := make(chan error, 1)
	go func() {
		log.Info("http server listen", "addr", cfg.HTTPAddr)
		serveErr <- httpSrv.ListenAndServe()
	}()

	// --- Graceful shutdown (Aturan Server #4) ---
	stop := make(chan os.Signal, 1)
	signal.Notify(stop, syscall.SIGTERM, syscall.SIGINT)

	select {
	case err := <-serveErr:
		return fmt.Errorf("http server gagal start: %w", err)
	case <-stop:
	}
	log.Info("sinyal shutdown diterima, drain koneksi")

	// Putuskan MQTT dengan quiesce 250ms.
	client.Disconnect(250)

	// Tutup HTTP server (drain WS) dengan timeout.
	shutCtx, shutCancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer shutCancel()
	if err := httpSrv.Shutdown(shutCtx); err != nil {
		log.Warn("http shutdown error", "err", err)
	}

	// Pool pgx ditutup via defer st.Close().
	log.Info("shutdown selesai")
	return nil
}

// eventOptions menyalin parameter korelasi dari config ke event.Options.
//
// Ada di main dan bukan sebagai metode config.Config karena paket config
// SENGAJA tidak mengimpor apa pun dari dalam server (lihat maxAcceptedTriggerAge
// di config.go): sebuah metode yang mengembalikan event.Options akan membalik
// arah itu demi kenyamanan satu pemanggil. Nilainya disalin sekali saat boot —
// event.Options memang tidak dibaca ulang, supaya sebuah ambang tidak berubah di
// tengah hidup sebuah event.
func eventOptions(cfg *config.Config) event.Options {
	return event.Options{
		CorrelationWindowMs: cfg.CorrelationWindow.Milliseconds(),
		AttachRadiusKm:      cfg.AttachRadiusKm,
		IndependenceCellKm:  cfg.IndependenceCellKm,
		MinIndependentCells: cfg.MinIndependentCells,
		MaxEventDiameterKm:  cfg.MaxEventDiameterKm,
		ResolveAfterMs:      cfg.EventResolveAfter.Milliseconds(),
		SweepIntervalMs:     cfg.EventSweepInterval.Milliseconds(),
		MaxOpen:             cfg.EventTrackerMaxOpen,
		TerminalRetentionMs: cfg.TerminalRetention.Milliseconds(),
		MaxTombstones:       cfg.EventTrackerMaxTombstones,
	}
}

// adminNodeSource mengadaptasi baris designation store menjadi sumber status
// operator untuk kait peringatan lokal Admin Node (D-036 PROPOSED).
//
// Gagal-tertutup di dua lapis: basis data yang tak terbaca berarti tanpa
// status tepercaya, dan tanpa status tepercaya Bridge tidak mengemisikan
// frame lokal — keduanya dicatat sebagai Warn, bukan Fatal, karena jalur
// peringatan normal tidak bergantung pada kait ini. Tanpa state di memori:
// designation selalu dibaca dari kolom is_admin_node, sehingga restart server
// mempertahankannya tanpa logika pemuatan ulang.
func adminNodeSource(st *store.Store, log *slog.Logger) event.AdminNodeSource {
	return event.AdminNodeSourceFunc(func(ctx context.Context) (event.AdminNodeState, bool) {
		row, designated, err := st.GetAdminNodeStatus(ctx)
		if err != nil {
			log.Warn("admin node: baca designation gagal, peringatan lokal ditahan", "err", err)
			return event.AdminNodeState{}, false
		}
		if !designated {
			return event.AdminNodeState{}, false
		}
		return event.AdminNodeState{
			Designated:   true,
			StationID:    row.StationID,
			Verified:     row.Verified,
			HeartbeatAge: row.HeartbeatAge,
		}, true
	})
}

// resolveStaleEventsAtStartup menandai RESOLVED setiap baris HAPPENING yang mulai
// sebelum satu cooldown lalu.
//
// Diekstrak menjadi fungsi karena kini dipanggil dari dua tempat dengan dua peran
// yang berbeda: satu-satunya rekonsiliasi pada jalur Fase 2, dan JARING saat
// rekonsiliasi Fase 3 gagal membaca (§15.3 langkah 5). Kegagalannya dicatat dan
// tidak fatal di kedua peran: sebuah baris yang menggantung sebagai HAPPENING
// tidak sebanding dengan menolak menyalakan server.
func resolveStaleEventsAtStartup(st *store.Store, cfg *config.Config, log *slog.Logger) {
	ctx, cancel := context.WithTimeout(context.Background(), cfg.IOTimeout)
	defer cancel()

	n, err := st.ResolveStaleEvents(ctx, time.Now().Add(-cfg.CooldownDuration))
	if err != nil {
		log.Warn("gagal rekonsiliasi event stale saat startup", "err", err)
		return
	}
	if n > 0 {
		log.Info("event stale ditandai RESOLVED saat startup", "count", n)
	}
}

// newMQTTClient membuat client MQTT (gomqtt Apache-2.0; lihat
// internal/ingest/mqttclient.go untuk adaptor + supervisor reconnect).
// Untuk skema tls:///ssl:// mengaktifkan TLS dengan verifikasi CA sistem
// (ADR-0003: TLS everywhere, plaintext dilarang di produksi). Skema tcp://
// hanya untuk pengembangan lokal. Nilai opsi dipertahankan dari perilaku
// paho sebelumnya: CleanSession=false, KeepAlive 30s, timeout=IOTimeout,
// reconnect otomatis, log saat putus.
func newMQTTClient(cfg *config.Config, log *slog.Logger) (ingest.Client, error) {
	var tlsCfg *tls.Config
	if isTLS(cfg.MQTTBroker) {
		// Verifikasi CA sistem; JANGAN InsecureSkipVerify di produksi.
		tlsCfg = &tls.Config{MinVersion: tls.VersionTLS12}
	} else {
		log.Warn("MQTT tanpa TLS — hanya untuk pengembangan lokal (ADR-0003)", "broker", cfg.MQTTBroker)
	}

	client, err := ingest.Dial(ingest.DialConfig{
		BrokerURL:      cfg.MQTTBroker,
		ClientID:       cfg.MQTTClientID,
		Username:       cfg.MQTTUser,
		Password:       cfg.MQTTPassword,
		CleanSession:   false, // pertahankan langganan QoS 1 antar-reconnect
		KeepAlive:      30 * time.Second,
		ConnectTimeout: cfg.IOTimeout,
		TLSConfig:      tlsCfg,
		Logger:         log,
		OnDrop: func(err error) {
			log.Warn("koneksi mqtt terputus", "err", err)
		},
	})
	if err != nil {
		return nil, err
	}
	log.Info("terhubung ke broker mqtt", "broker", cfg.MQTTBroker)
	return client, nil
}

func isTLS(broker string) bool {
	b := strings.ToLower(broker)
	return strings.HasPrefix(b, "tls://") || strings.HasPrefix(b, "ssl://") || strings.HasPrefix(b, "mqtts://")
}

// wsOriginChecker membangun gorilla CheckOrigin dari allowlist konfigurasi.
//
// Hanya browser yang mengirim header Origin, dan hanya browser yang perlu
// dilindungi dari cross-site WebSocket hijacking — di sana kredensial ada di
// cookie yang dikirim otomatis. Klien native (OkHttp pada aplikasi Android)
// tidak mengirim Origin dan membawa Bearer token secara eksplisit, jadi upgrade
// tanpa Origin diizinkan; tanpa ini setiap handshake dari aplikasi ditolak 403
// selama WS_ALLOWED_ORIGINS belum diisi — jalur realtime life-safety mati pada
// konfigurasi default.
//
// Origin yang ADA tetap diperiksa terhadap allowlist. Allowlist kosong berarti
// "belum ada origin browser yang dipercaya", bukan "semua".
func wsOriginChecker(allowed []string, log *slog.Logger) func(*http.Request) bool {
	return func(r *http.Request) bool {
		origin := r.Header.Get("Origin")
		if origin == "" {
			return true
		}
		for _, o := range allowed {
			if o == origin || o == "*" {
				return true
			}
		}
		log.Warn("upgrade websocket ditolak", "origin", origin)
		return false
	}
}

// chatFanout mengadaptasi api.ChatFanout ke hub WebSocket. Ada di main karena
// api dan dispatch tidak saling impor; satu-satunya tempat keduanya bertemu.
type chatFanout struct{ hub *dispatch.Hub }

func (f chatFanout) BroadcastChat(e api.ChatEvent) {
	f.hub.BroadcastChat(&dispatch.ChatMessage{
		Type:            "CHAT_MESSAGE",
		MessageID:       e.MessageID,
		ChannelID:       e.ChannelID,
		SenderID:        e.SenderID,
		SenderPseudonym: e.SenderPseudonym,
		SenderLocation:  e.LocationTag,
		Message:         e.Body,
		IsAdmin:         e.IsAdmin,
		Timestamp:       e.CreatedAt.UnixMilli(),
	})
}

// broadcastFanout mengadaptasi api.BroadcastFanout ke dispatcher, yang
// mengurus WebSocket dan FCM sekaligus. Lewat dispatcher (bukan langsung ke
// hub) karena pengumuman harus sampai juga ke perangkat yang aplikasinya
// tertutup — di situlah hampir semua pembacanya berada.
type broadcastFanout struct{ dispatcher *dispatch.Dispatcher }

func (f broadcastFanout) BroadcastAdmin(b api.AdminBroadcast) {
	f.dispatcher.DispatchBroadcast(&dispatch.BroadcastMessage{
		BroadcastID: b.ID,
		Title:       b.Title,
		Body:        b.Body,
		TitleEN:     b.TitleEN,
		BodyEN:      b.BodyEN,
		RegionCode:  b.RegionCode,
		Timestamp:   b.CreatedAt.UnixMilli(),
	})
}

// testAlertFanout mengadaptasi api.TestAlertFanout ke dispatcher. Jalur yang
// berbeda dari broadcastFanout meski keduanya berakhir di dispatcher yang sama:
// drill memakai envelope alert (agar layar peringatan yang diuji adalah yang
// sesungguhnya) tetapi topic FCM sendiri, dan tidak menyentuh persistensi.
type testAlertFanout struct{ dispatcher *dispatch.Dispatcher }

func (f testAlertFanout) DispatchTestAlert(t api.TestAlert) {
	f.dispatcher.DispatchTestAlert(&dispatch.AlertMessage{
		Type:           dispatch.TypeAlert,
		EventID:        t.EventID,
		MMI:            t.MMI,
		IntensityLabel: t.IntensityLabel,
		PGAGal:         t.PGAGal,
		CentroidLat:    t.Latitude,
		CentroidLon:    t.Longitude,
		LocationName:   t.LocationName,
		Timestamp:      t.Timestamp.UnixMilli(),
		NodeCount:      t.NodeCount,
		// Drill bertarget (target_pseudonym): token mengalir ke FCM saja —
		// tag json:"-" pada field itu menjaganya tidak pernah terekspos di
		// frame WebSocket.
		TargetToken: t.TargetToken,
	})
}

// Retensi chat: 7 hari, diperiksa setiap jam.
const (
	chatRetention          = 7 * 24 * time.Hour
	chatPurgeInterval      = time.Hour
	periodicPurgeOpTimeout = 30 * time.Second
)

// runPeriodicPurge menjalankan pembersihan sekali di awal lalu setiap interval
// hingga ctx dibatalkan, dengan batas waktu per-tick periodicPurgeOpTimeout.
func runPeriodicPurge(
	ctx context.Context,
	log *slog.Logger,
	interval time.Duration,
	warnMsg, infoMsg string,
	purge func(context.Context) (int64, error),
) {
	run := func() {
		opCtx, cancel := context.WithTimeout(ctx, periodicPurgeOpTimeout)
		defer cancel()
		deleted, err := purge(opCtx)
		if err != nil {
			log.Warn(warnMsg, "err", err)
			return
		}
		if deleted > 0 {
			log.Info(infoMsg, "rows", deleted)
		}
	}

	run()
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			run()
		}
	}
}

// purgeChatLoop menghapus pesan chat yang melewati masa retensi.
//
// Berjalan sekali di awal lalu setiap chatPurgeInterval: sebuah proses yang baru
// dimulai setelah lama mati akan menemukan tumpukan pesan basi, dan menunggu satu
// jam untuk membersihkannya berarti menyajikan riwayat yang seharusnya sudah
// tidak ada.
func purgeChatLoop(ctx context.Context, st *store.Store, log *slog.Logger) {
	runPeriodicPurge(ctx, log, chatPurgeInterval,
		"gagal membersihkan pesan chat basi",
		"pesan chat basi dibersihkan",
		func(opCtx context.Context) (int64, error) {
			return st.PurgeChatMessages(opCtx, chatRetention)
		},
	)
}

// Retensi node pending yang ditinggalkan: 14 hari, diperiksa sekali sehari.
//
// Wizard mencetak baris iot_nodes di langkah LOCATION; sesi yang mati sebelum
// ESP32 terkonfigurasi (proses dibunuh, respons provisioning hilang di jalan,
// pengguna keluar tanpa sempat revoke) meninggalkan baris verified=FALSE yang
// tidak pernah berdenyut. Jalur client-driven (POST /nodes/revoke) tidak bisa
// menjangkau kasus itu — ponsel kehilangan capability-nya bersama prosesnya —
// jadi pembersihan behavioral inilah jaring pengamannya.
const (
	pendingNodeRetention     = 14 * 24 * time.Hour
	pendingNodeSweepInterval = 24 * time.Hour
)

// trackerStatsAdapter menerjemahkan *event.Tracker ke api.TrackerStatsSource
// tanpa membuat paket api mengimpor paket event (arah impor: main menjembatani).
type trackerStatsAdapter struct{ t *event.Tracker }

func (a trackerStatsAdapter) Stats() api.TrackerStatsJSON {
	s := a.t.Stats()
	return api.TrackerStatsJSON{
		Created:            s.Created,
		ForcedResolutions:  s.ForcedResolutions,
		ReonsetSplits:      s.ReonsetSplits,
		DiameterRejections: s.DiameterRejections,
		StaleAbsorbed:      s.StaleAbsorbed,
		TombstoneEvictions: s.TombstoneEvictions,
		Reconciled:         s.Reconciled,
		PersistDropped:     s.PersistDropped,
		UpsertFailures:     s.UpsertFailures,
		StateLogFailures:   s.StateLogFailures,
		StateLogSkipped:    s.StateLogSkipped,

		NearConfirmedDropped:        s.NearConfirmedDropped,
		NearConfirmedUpsertFailures: s.NearConfirmedUpsertFailures,

		TransitionToUnconfirmed: s.TransitionToUnconfirmed,
		TransitionToConfirmed:   s.TransitionToConfirmed,
		TransitionToResolved:    s.TransitionToResolved,
		TransitionToCancelled:   s.TransitionToCancelled,
		OpenGauge:               s.OpenGauge,
		TombstoneGauge:          s.TombstoneGauge,
		OnsetToDecidedSensor:    latencyJSON(s.OnsetToDecidedSensor),
		OnsetToDecidedPublish:   latencyJSON(s.OnsetToDecidedPublish),
		DecidedToEmit:           latencyJSON(s.DecidedToEmit),
	}
}

// latencyJSON menyalin satu ringkasan latensi melewati batas paket, mengikuti
// pola mirror yang sama dengan TrackerStatsJSON: paket api tidak mengimpor paket
// event, jadi main.go yang menjembatani.
func latencyJSON(l event.LatencyStats) api.LatencyStatsJSON {
	return api.LatencyStatsJSON{
		Observed: l.Observed,
		P50Ms:    l.P50Ms,
		P95Ms:    l.P95Ms,
	}
}

// NearConfirmedReport menyalin jawaban near-confirmed BESERTA selubung
// cakupannya (B1, P4-M2′). Selubung itu ikut menyeberang justru karena entri-nya
// bisa kosong: pada fleet satu-node kosong adalah jawaban yang benar (S2), dan
// hanya selubung ini yang membedakannya dari tidak adanya jawaban.
//
// Provenance (Source, UpdatedInProcess) dibawa apa adanya, tidak disimpulkan
// ulang di sini: sebuah entri yang dibaca dari tabel durable tidak boleh
// mengaku disaksikan oleh proses ini.
func (a trackerStatsAdapter) NearConfirmedReport() api.NearConfirmedReportJSON {
	rep := a.t.NearConfirmedReport()
	out := make([]api.NearConfirmedEntryJSON, len(rep.Entries))
	for i, e := range rep.Entries {
		out[i] = api.NearConfirmedEntryJSON{
			EventID:                e.EventID,
			FirstTwoIndependentAt:  e.FirstTwoIndependentAt,
			IndependentCountAtPeak: e.IndependentCountAtPeak,
			NodeCountAtPeak:        e.NodeCountAtPeak,
			ConfirmedAt:            e.ConfirmedAt,
			TerminalState:          e.TerminalState,
			TerminalAt:             e.TerminalAt,
			MinIndependentCells:    e.MinIndependentCells,
			AlgoVer:                e.AlgoVer,
			Source:                 e.Source,
			UpdatedInProcess:       e.UpdatedInProcess,
		}
	}
	c := rep.Coverage
	return api.NearConfirmedReportJSON{
		Entries: out,
		Coverage: api.NearConfirmedCoverageJSON{
			ProcessStartedAtMs:       c.ProcessStartedAtMs,
			AsOfMs:                   c.AsOfMs,
			DurableReadAttempted:     c.DurableReadAttempted,
			DurableReadOK:            c.DurableReadOK,
			DurableReadAtMs:          c.DurableReadAtMs,
			DurableRowsLoaded:        c.DurableRowsLoaded,
			DurableReadError:         c.DurableReadError,
			EntriesRecordedInProcess: c.EntriesRecordedInProcess,
			EntriesLoadedFromDurable: c.EntriesLoadedFromDurable,
			AlgoVer:                  c.AlgoVer,
			MinIndependentCells:      c.MinIndependentCells,
		},
	}
}

// Loop ini aman terhadap node sah: predikat penghapusan menuntut verified=FALSE
// DAN ketiadaan heartbeat (lihat PurgeAbandonedPendingNodes), sehingga instalasi
// nyata yang sedang menunggu konfirmasi operator tidak akan tersentuh berapa
// pun lamanya menunggu.
func purgeAbandonedPendingLoop(ctx context.Context, st *store.Store, mqttProv api.MQTTCredentialProvisioner, log *slog.Logger) {
	runPeriodicPurge(ctx, log, pendingNodeSweepInterval,
		"gagal membersihkan node pending terlantar",
		"node pending terlantar dibersihkan",
		func(opCtx context.Context) (int64, error) {
			ids, err := st.PurgeAbandonedPendingNodeIDs(opCtx, pendingNodeRetention)
			if err != nil {
				return 0, err
			}
			if mqttProv != nil {
				for _, id := range ids {
					if derr := mqttProv.DeleteNode(opCtx, id); derr != nil {
						log.Warn("gagal hapus kredensial mqtt node pending terlantar", "station_id", id, "err", derr)
					}
				}
			}
			return int64(len(ids)), nil
		},
	)
}
