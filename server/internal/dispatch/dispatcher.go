// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package dispatch

import (
	"context"
	"log/slog"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/banana-pixel/quakealert/server/internal/consensus"
	"github.com/banana-pixel/quakealert/server/internal/ledger"
	"github.com/banana-pixel/quakealert/server/internal/store"
)

// Tipe payload FCM/WS sesuai kontrak (contracts/fcm/alert_payload.json).
const (
	TypeAlert    = "EARTHQUAKE_ALERT"    // >= 3 node CONFIRMED
	TypeAdvisory = "EARTHQUAKE_ADVISORY" // 1-2 node
	TypeResolved = "EVENT_RESOLVED"      // all-clear (state machine SYSTEM_SPEC)
	// TypeBroadcast adalah pengumuman operator: bukan hasil konsensus, tidak
	// pernah berbunyi seperti sirene, dan dirender klien pada kanal notifikasi
	// ber-importance rendah miliknya sendiri.
	TypeBroadcast = "ADMIN_BROADCAST"
)

// GeoTopic default untuk broadcast FCM (topik geo global; segmentasi lebih
// halus dapat ditambahkan kemudian).
const GeoTopic = "geo_alert_all"

// fcmTimeout membatasi durasi satu pengiriman FCM HTTP v1 (topic/resolve).
// fcmFanoutTimeout memberi budget lebih panjang untuk fan-out ribuan token.
// fcmPerReqTimeout membatasi satu panggilan token agar satu soket lambat
// tidak menahan worker fan-out terlalu lama.
const (
	fcmTimeout       = 10 * time.Second
	fcmFanoutTimeout = 45 * time.Second
	fcmPerReqTimeout = 5 * time.Second
)

// defaultResolveAfter adalah waktu COOLDOWN_RUNNING -> RESOLVED bila tidak
// dikonfigurasi (SYSTEM_SPEC: 90 detik).
const defaultResolveAfter = 90 * time.Second

// eventSaver mengabstraksi persistensi event agar dispatcher dapat diuji.
type eventSaver interface {
	SaveEvent(ctx context.Context, e *store.EarthquakeEvent) (string, error)
	ResolveEvent(ctx context.Context, eventID string) error
}

// tokenFinder mengabstraksi pencarian token FCM bertarget. rangeKm adalah radius
// peringatan itu sendiri (AlertRadiusKm) — store tidak lagi menyempitkannya per
// user. Interface terpisah dari eventSaver dan dideteksi lewat type assertion
// agar penyedia lama (dan fake pada test) tetap kompatibel: yang tidak
// mengimplementasikannya jatuh ke broadcast topic.
type tokenFinder interface {
	FCMTokensWithin(ctx context.Context, lat, lon float64, rangeKm int) ([]string, error)
}

// tokenCleaner menghapus token FCM mati (UNREGISTERED) secara opsional via type assertion.
type tokenCleaner interface {
	ClearFCMToken(ctx context.Context, token string) error
}

// regionTokenFinder mengabstraksi pencarian token FCM per wilayah administratif
// (siaran admin). Terpisah dari tokenFinder dan dideteksi lewat type assertion
// dengan alasan yang sama: penyedia yang tidak mengimplementasikannya jatuh ke
// broadcast topic alih-alih gagal.
type regionTokenFinder interface {
	FCMTokensInRegion(ctx context.Context, regionCode string) ([]string, error)
}

// AlertRadiusKm adalah radius peringatan TETAP: 200 km dari centroid.
//
// Tetap, dan bukan pilihan pengguna, karena praktik EEW menempatkan keputusan
// ini pada sistem: seseorang yang memilih 50 km untuk mengurangi notifikasi
// telah membuat keputusan keselamatan yang tidak ia sadari sedang dibuat, dan
// satu-satunya yang tahu ia salah adalah orang itu sendiri — setelah gempanya.
// 200 km mencakup jarak kerusakan gempa merusak di wilayah Indonesia sekaligus
// tetap sempit untuk tidak melatih pengguna mengabaikan sirene.
//
// Nilai yang SAMA dipakai gate Haversine di klien (domain/SafetyPolicy.kt) agar
// server dan perangkat tidak pernah berbeda pendapat tentang siapa yang
// dibangunkan.
const AlertRadiusKm = 200

// maxFCMConcurrency membatasi request FCM paralel per event. HTTP v1 tidak
// punya endpoint batch, jadi satu event berarti satu request per token; batas
// ini menjaga fan-out tidak menghabiskan koneksi keluar.
const maxFCMConcurrency = 64

// emissionWriter menerima satu baris keputusan dispatch. Implementasi:
// *ledger.Writer. Interface, dan bukan tipe konkret, dengan alasan yang sama
// seperti eventSaver: dispatcher tidak boleh punya cara untuk menulis ke basis
// data secara sinkron.
type emissionWriter interface {
	RecordEmission(e *ledger.Emission)
}

// Dispatcher menyatukan output Consensus Engine ke tiga kanal: persistensi
// PostGIS (hanya CONFIRMED), WebSocket Hub, dan FCM. Dirancang non-blocking
// pada jalur life-safety: kegagalan satu kanal tidak menghentikan kanal lain.
//
// FCM dikirim ASYNC di goroutine terpisah (timeout fcmTimeout). WebSocket
// broadcast sendiri sudah non-blocking (send buffer per klien). Satu-satunya IO
// sinkron di hot path adalah SaveEvent (wajib untuk mendapatkan event_id yang
// stabil sebelum broadcast).
type Dispatcher struct {
	saver        eventSaver
	hub          *Hub
	fcm          FCMSender
	log          *slog.Logger
	resolveAfter time.Duration

	// ledger mencatat KEPUTUSAN dispatch (bukan hasil pengiriman). Nil =
	// dinonaktifkan. Penulisannya asinkron dan berbatas; tidak ada jalur di file
	// ini yang menunggunya.
	ledger emissionWriter

	// singleNodeGeoTopicGuard mencegah kluster satu-node memilih topik nasional.
	// Default aktif; lihat guardBlocksGeoTopic.
	singleNodeGeoTopicGuard bool

	// prelimTestTargetToken mematok mode BERTARGET penadahan pra-wujud UJI
	// (S4 Tambahan — lihat provisional.go): di-set SEKALI di boot dari lookup
	// pseudonim (store.FcmTokenByPseudonym) SEBELUM satu pun lalu lintas;
	// kosong = mode topik (perilaku S4 asli). Hanya menyimpan token FCM —
	// tidak pernah dilog, tidak pernah masuk frame, tidak pernah ke hub.
	prelimTestTargetToken string

	mu     sync.Mutex
	active map[string]*AlertMessage // event_id yang menunggu resolusi (dedup timer)
}

// NewDispatcher membuat dispatcher. fcm boleh nil (mis. saat kredensial FCM
// belum dikonfigurasi di pengembangan) — WS tetap berjalan. resolveAfter <= 0
// memakai defaultResolveAfter (90s).
func NewDispatcher(saver eventSaver, hub *Hub, fcm FCMSender, resolveAfter time.Duration, log *slog.Logger) *Dispatcher {
	if resolveAfter <= 0 {
		resolveAfter = defaultResolveAfter
	}
	return &Dispatcher{
		saver:                   saver,
		hub:                     hub,
		fcm:                     fcm,
		log:                     log,
		resolveAfter:            resolveAfter,
		active:                  make(map[string]*AlertMessage),
		singleNodeGeoTopicGuard: true,
	}
}

// SetLedger memasang penulis alert_emissions (pola Set* yang sama dengan
// apiSrv.Set*). Nil menonaktifkan pencatatan.
func (d *Dispatcher) SetLedger(w emissionWriter) { d.ledger = w }

// SetSingleNodeGeoTopicGuard mengaktifkan/menonaktifkan guard satu-node.
// Default AKTIF; dapat dimatikan lewat SINGLE_NODE_GEO_TOPIC_GUARD=false untuk
// pengujian lapangan pada instalasi yang benar-benar hanya punya satu node.
func (d *Dispatcher) SetSingleNodeGeoTopicGuard(enabled bool) {
	d.singleNodeGeoTopicGuard = enabled
}

// SetPrelimTestTargetToken memasang mode BERTARGET penadahan pra-wujud UJI
// (S4 Tambahan — otorisasi pemilik; efek penuh di provisional.go): token
// dipatok SEKALI di boot, diperoleh dari lookup pseudonim (cmd/quakealert
// memakai store.FcmTokenByPseudonym), SEBELUM lalu lintas hidup.
//
// Token kosong ditolak (fail-closed: salah konfigurasi tidak boleh diam-diam
// mengubah mode). Token hanya dipeluk field ini; tidak pernah dilog, tidak
// pernah masuk frame apa pun, dan tidak pernah disiarkan via hub.
func (d *Dispatcher) SetPrelimTestTargetToken(token string) {
	if d == nil || strings.TrimSpace(token) == "" {
		return
	}
	d.prelimTestTargetToken = token
}

// Dispatch adalah consensus.EventSink: dipanggil engine untuk setiap event yang
// lolos cooldown. CONFIRMED -> persist + WS + FCM (priority HIGH). ADVISORY ->
// WS + FCM advisory (silent yellow banner), tanpa persistensi.
func (d *Dispatcher) Dispatch(ctx context.Context, ev *consensus.Event) {
	msg := &AlertMessage{
		MMI:            ev.MMIScale,
		IntensityLabel: ev.IntensityLabel,
		PGAGal:         ev.MaxPGA,
		CentroidLat:    ev.Centroid.Lat,
		CentroidLon:    ev.Centroid.Lon,
		LocationName:   ev.LocationName,
		Timestamp:      ev.CreatedAtMs,
		NodeCount:      ev.NodeCount,
		// Masa berlaku yang dinyatakan pengirim (D-018): resolve-after yang
		// berlaku untuk jalur ini, bukan salinan angka kedua. Klien
		// menghormati pengirim alih-alih menebak dari jendelanya sendiri.
		ValidityMs: d.resolveAfter.Milliseconds(),
	}

	switch ev.Status {
	case consensus.StatusConfirmed:
		msg.Type = TypeAlert
		// Persist event; event_id dari DB dipakai pada payload agar klien dapat
		// deduplikasi & korelasi. Cooldown di engine menjamin SATU persistensi
		// per gempa -> event_id stabil untuk seluruh siklus alert -> resolved.
		if d.saver != nil {
			id, err := d.saver.SaveEvent(ctx, &store.EarthquakeEvent{
				Status:         "HAPPENING",
				CentroidLat:    ev.Centroid.Lat,
				CentroidLon:    ev.Centroid.Lon,
				LocationName:   ev.LocationName,
				MMIScale:       ev.MMIScale,
				IntensityLabel: ev.IntensityLabel,
				MaxPGA:         ev.MaxPGA,
				TriggeredNodes: ev.NodeCount,
				StartedAtMs:    ev.CreatedAtMs,
			})
			if err != nil {
				d.log.Error("gagal simpan event", "err", err)
			} else {
				msg.EventID = id
				d.trackResolution(id, msg)
			}
		}
	case consensus.StatusAdvisory:
		msg.Type = TypeAdvisory
	default:
		d.log.Warn("status event tak dikenal, diabaikan", "status", ev.Status)
		return
	}

	// 1. WebSocket broadcast (foreground clients) — non-blocking (send buffer).
	wsCount := d.hub.Broadcast(msg)

	// 2. FCM (background delivery). ASYNC agar jalur konsensus tak pernah
	//    diblokir lambatnya Google API. Priority HIGH untuk life-safety.
	d.dispatchFCM(msg, wsCount)

	d.log.Info("event didispatch",
		"status", ev.Status, "mmi", ev.MMIScale, "pga_gal", ev.MaxPGA,
		"nodes", ev.NodeCount, "event_id", msg.EventID, "location", msg.LocationName)
}

// dispatchFCM mengirim FCM secara asinkron di goroutine terpisah dengan timeout
// fcmTimeout (10s). Tidak pernah memblokir jalur konsensus / broadcast.
//
// Tiga jalur yang saling eksklusif, dipilih dalam urutan ini:
//  1. Event parah (IsSevere) -> GeoTopic, TANPA filter jarak. Ini satu-satunya
//     kejadian di mana bangun-nasional adalah jawaban yang benar.
//  2. Token dalam AlertRadiusKm dari centroid.
//  3. GeoTopic sebagai fallback bila tidak ada satu pun token yang cocok.
//
// Eksklusif karena topic tidak bisa dikecualikan per pelanggan — mengirim topic
// bersamaan dengan token bertarget akan membangunkan seluruh perangkat nasional
// pada setiap gempa kecil, persis yang penargetan ini hilangkan.
func (d *Dispatcher) dispatchFCM(msg *AlertMessage, wsCount int) {
	// decidedAt diambil SINKRON: ini waktu keputusan, bukan waktu pengiriman.
	// Membacanya di dalam goroutine akan mencatat kapan FCM kebetulan
	// terjadwal, yang bukan hal yang sedang diukur.
	decidedAt := time.Now().UnixMilli()

	if d.fcm == nil {
		// FCM tidak dikonfigurasi: hitungan FCM tetap NULL (lihat delivery),
		// sedangkan jangkauan WebSocket tetap teramati dan tetap dicatat.
		d.recordEmission(msg, ledger.AudienceNone, decidedAt, delivery{wsClients: wsCount})
		return
	}
	data := BuildAlertData(msg)
	severe := IsSevere(msg.MMI, msg.PGAGal)
	guarded := d.guardBlocksGeoTopic(msg)
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), fcmFanoutTimeout)
		defer cancel()

		if severe && !guarded {
			// Override intensitas: jarak tidak diperiksa sama sekali. Klien pun
			// tidak akan menahannya — SafetyPolicy menerapkan aturan yang sama
			// sebelum sirene, jadi keduanya sepakat tanpa perlu flag di payload.
			d.log.Warn("event parah: FCM disiarkan tanpa filter jarak",
				"event_id", msg.EventID, "mmi", msg.MMI, "pga_gal", msg.PGAGal)
			err := d.fcm.Send(ctx, &FCMMessage{
				Topic:    GeoTopic,
				Data:     data,
				Priority: "HIGH",
			})
			if err != nil {
				d.log.Error("gagal kirim FCM topic (severe)", "err", err, "event_id", msg.EventID)
			}
			d.recordEmission(msg, ledger.AudienceGeoTopicAll, decidedAt, topicDelivery(wsCount, err))
			return
		}

		if tokens := d.nearbyTokens(ctx, msg); len(tokens) > 0 {
			attempted, succeeded := d.sendToTokens(ctx, tokens, data, msg, AlertRadiusKm)
			d.recordEmission(msg, ledger.AudienceTokensRadius, decidedAt, delivery{
				wsClients: wsCount, fcmAttempted: attempted, fcmSucceeded: succeeded,
				fcmConfigured: true,
			})
			return
		}

		// Guard satu-node: fallback topik nasional TIDAK diambil. Satu sensor
		// tidak dapat dibedakan dari satu sensor yang rusak, dan tidak ada
		// perangkat dalam radius yang perlu dibangunkan, jadi jawaban yang benar
		// adalah tidak mengirim apa pun — bukan membangunkan seluruh negeri.
		if guarded {
			d.log.Warn("guard satu-node: FCM tidak dikirim (tanpa token dalam radius, topik nasional ditahan)",
				"event_id", msg.EventID, "type", msg.Type, "nodes", msg.NodeCount,
				"mmi", msg.MMI, "pga_gal", msg.PGAGal, "severe", severe)
			// fcm_attempted = 0 dan BUKAN NULL: FCM dikonfigurasi, keputusannya
			// memang tidak mengirim apa pun. Nol yang teramati.
			d.recordEmission(msg, ledger.AudienceNone, decidedAt, delivery{
				wsClients: wsCount, fcmConfigured: true,
			})
			return
		}
		// Fallback, bukan tambahan: topic tidak bisa dikecualikan per pelanggan,
		// jadi mengirimnya bersamaan dengan token bertarget akan membangunkan
		// seluruh perangkat nasional lagi — persis yang penargetan ini hilangkan.
		// Dipakai hanya bila tidak ada satu pun token dalam radius (belum ada
		// user yang menyinkronkan posisi, atau store tidak mendukung pencarian).
		err := d.fcm.Send(ctx, &FCMMessage{
			Topic:    GeoTopic,
			Data:     data,
			Priority: "HIGH",
		})
		if err != nil {
			d.log.Error("gagal kirim FCM topic", "err", err, "event_id", msg.EventID, "type", msg.Type)
		}
		d.recordEmission(msg, ledger.AudienceGeoTopicAll, decidedAt, topicDelivery(wsCount, err))
	}()
}

// guardBlocksGeoTopic melaporkan apakah pesan ini dilarang memilih GeoTopic.
//
// Sebuah kluster dengan SATU node penyumbang tidak boleh membangunkan seluruh
// negeri, pada jalur severe maupun sebagai fallback tanpa token. Satu sensor
// yang berteriak keras tidak dapat dibedakan dari satu sensor yang rusak,
// terjatuh, atau tertabrak — dan justru bacaan besar itulah yang paling mungkin
// merupakan kegagalan perangkat, bukan gempa. Bila jalur bertarget tidak
// menghasilkan satu token pun, hasil yang benar adalah TANPA FCM
// (audience = NONE), bukan siaran nasional.
//
// Guard dipasang di sini, di dalam dispatchFCM, dan bukan pada masing-masing
// pemanggilan Send: dengan begitu ia mencakup KEDUA titik GeoTopic sekaligus
// kedua pemanggil (Dispatch dan resolve), dan tidak ada cabang baru yang dapat
// melewatinya. DispatchBroadcast dan DispatchTestAlert tidak melewati fungsi ini
// dan memang tidak seharusnya: keduanya tindakan operator ke UpdatesTopic, bukan
// hasil konsensus.
func (d *Dispatcher) guardBlocksGeoTopic(msg *AlertMessage) bool {
	return d.singleNodeGeoTopicGuard && msg.NodeCount <= 1
}

// delivery membawa hasil pengiriman yang TERAMATI untuk satu emisi (migrasi
// 000007).
//
// wsClients selalu teramati: Hub.Broadcast selesai sebelum dispatchFCM dipanggil,
// jadi angkanya sudah final pada setiap jalur.
//
// fcmConfigured membedakan dua hal yang tidak boleh tercatat sama. FCM yang
// dikonfigurasi tetapi tidak mengirim apa pun (guard satu-node) adalah
// fcm_attempted = 0 — nol yang teramati. FCM yang tidak dikonfigurasi sama sekali
// tidak menghasilkan observasi apa pun tentang pengiriman FCM, jadi kolomnya
// NULL. Menulis 0 di sana akan membuat instalasi tanpa kredensial FCM terlihat
// seperti instalasi yang mencoba dan tidak mengirim.
type delivery struct {
	wsClients     int
	fcmAttempted  int
	fcmSucceeded  int
	fcmConfigured bool
}

// topicDelivery membentuk hasil untuk kedua jalur GeoTopic: satu request, jadi
// attempted selalu 1 dan succeeded 1 hanya bila Send tidak mengembalikan error.
func topicDelivery(wsClients int, err error) delivery {
	out := delivery{wsClients: wsClients, fcmAttempted: 1, fcmConfigured: true}
	if err == nil {
		out.fcmSucceeded = 1
	}
	return out
}

// recordEmission mengantre satu baris alert_emissions. Dipanggil SETELAH
// keputusan audience benar-benar dieksekusi, sehingga nilai yang tercatat adalah
// yang benar-benar dipublikasikan — bukan yang direncanakan.
//
// Hasil pengiriman ikut dicatat pada INSERT yang SAMA, bukan lewat UPDATE
// menyusul. Setiap pemanggil di file ini sudah berada sesudah pengirimannya
// selesai — pada jalur FCM, di dalam goroutine setelah Send kembali — sehingga
// hasilnya memang sudah ada saat baris dibuat, dan tidak ada satu pun IO
// tambahan yang bertambah di depan jalur peringatan. Sebuah UPDATE menyusul
// justru akan salah di sini: antrean ledger berbatas dan membuang yang tertua,
// jadi INSERT-nya dapat hilang sementara UPDATE-nya cocok dengan nol baris tanpa
// ada yang tahu.
//
// deliveryAt distempel di sini, bukan di pemanggil, dan itu bukan sama dengan
// decidedAt: decidedAt adalah waktu KEPUTUSAN (diambil sinkron di dispatchFCM),
// deliveryAt adalah saat pengirimannya selesai teramati. Selisih keduanya adalah
// satu-satunya ukuran latensi pengiriman yang dimiliki ledger.
func (d *Dispatcher) recordEmission(msg *AlertMessage, audience string, decidedAt int64, out delivery) {
	if d.ledger == nil {
		return
	}

	e := &ledger.Emission{
		AlertType:   msg.Type,
		Status:      emissionStatus(msg),
		NodeCount:   msg.NodeCount,
		CentroidLat: &msg.CentroidLat,
		CentroidLon: &msg.CentroidLon,
		IsSevere:    IsSevere(msg.MMI, msg.PGAGal),
		Audience:    audience,
		DecidedAt:   decidedAt,
		AlgoVer:     ledger.AlgoVer,
	}
	// event_id NULL bukan data yang hilang: ADVISORY hari ini tidak
	// dipersistensi sama sekali, jadi ia tidak punya identitas event untuk
	// dirujuk.
	if msg.EventID != "" {
		id := msg.EventID
		e.EventID = &id
	}
	if msg.MMI != "" {
		mmi := msg.MMI
		e.MMI = &mmi
	}
	// State yang DIUMUMKAN frame ini (§8.5, migrasi 000008). Kosong pada jalur
	// Fase 2 dan karenanya NULL: di sana sebuah frame memang tidak mengumumkan
	// state apa pun, dan menulis sesuatu di situ akan mengarang kepastian.
	if msg.EventState != "" {
		st := msg.EventState
		rev := msg.EventRevision
		e.EventState = &st
		e.EventRevision = &rev
	}
	pga := msg.PGAGal
	e.PGAGal = &pga

	wsClients := out.wsClients
	deliveryAt := time.Now().UnixMilli()
	e.WSClientCount = &wsClients
	e.DeliveryAt = &deliveryAt
	if out.fcmConfigured {
		attempted, succeeded := out.fcmAttempted, out.fcmSucceeded
		e.FCMAttempted = &attempted
		e.FCMSucceeded = &succeeded
	}

	d.ledger.RecordEmission(e)
}

// emissionStatus memetakan frame yang benar-benar diemisikan ke status ledger.
//
// `alert_type` saja tidak cukup sejak frame Fase 3 membawa `event_state`:
// trusted-local dan production-PRELIM sama-sama memakai EARTHQUAKE_ALERT walau
// mengumumkan UNCONFIRMED. Mencatatnya sebagai CONFIRMED membuat ledger
// mengklaim konfirmasi yang tidak pernah dikirim ke siapa pun. Status yang
// tersedia tetap kosakata lama — ADVISORY adalah status non-confirmed yang sudah
// dipakai untuk EARTHQUAKE_ADVISORY — sehingga tidak ada nilai baru, migrasi,
// atau perubahan kontrak.
//
// String kosong adalah jalur Fase 2: frame itu memang tidak mengumumkan state,
// dan alert_type-nya tetap berarti CONFIRMED seperti sebelumnya. EVENT_RESOLVED
// juga tetap CONFIRMED untuk kompatibilitas: state terminal dibedakan oleh
// event_state (RESOLVED/CANCELLED), bukan oleh status.
func emissionStatus(msg *AlertMessage) string {
	switch msg.Type {
	case TypeAdvisory:
		return string(consensus.StatusAdvisory)
	case TypeAlert:
		// Hanya klaim CONFIRMED eksplisit yang boleh menjadi CONFIRMED. Missing
		// state tetap kompatibel dengan Fase 2; UNCONFIRMED dan state lain yang
		// tidak menyatakan konfirmasi tidak boleh dipromosikan oleh alert_type.
		if msg.EventState == "" || msg.EventState == string(consensus.StatusConfirmed) {
			return string(consensus.StatusConfirmed)
		}
		return string(consensus.StatusAdvisory)
	default:
		// EVENT_RESOLVED dan tipe lama lain: perilaku lama dipertahankan.
		return string(consensus.StatusConfirmed)
	}
}

// lookupTokens menjalankan query token FCM dan mencatat error bila gagal.
func (d *Dispatcher) lookupTokens(
	lookup func() ([]string, error),
	logMsg string,
	logAttrs ...any,
) []string {
	tokens, err := lookup()
	if err != nil {
		attrs := make([]any, 0, len(logAttrs)+2)
		attrs = append(attrs, "err", err)
		attrs = append(attrs, logAttrs...)
		d.log.Error(logMsg, attrs...)
		return nil
	}
	return tokens
}

// nearbyTokens mengembalikan token dalam AlertRadiusKm dari centroid, atau
// nil bila store tidak mendukung pencarian itu / query gagal. Kegagalan di sini
// bukan kegagalan dispatch: pemanggil tetap melanjutkan ke topic broadcast.
func (d *Dispatcher) nearbyTokens(ctx context.Context, msg *AlertMessage) []string {
	finder, ok := d.saver.(tokenFinder)
	if !ok {
		return nil
	}
	return d.lookupTokens(func() ([]string, error) {
		return finder.FCMTokensWithin(ctx, msg.CentroidLat, msg.CentroidLon, AlertRadiusKm)
	}, "gagal cari token FCM terdekat", "event_id", msg.EventID)
}

// sendToTokens mengirim satu message per token dengan paralelisme terbatas dan
// mengembalikan (jumlah dicoba, jumlah berhasil).
// Kegagalan per token hanya dicatat: satu token mati (UNREGISTERED) tidak boleh
// menghentikan pengiriman ke perangkat lain pada event yang sama.
// radiusKm hanya untuk baris log — query-nya sudah dibatasi pemanggil — supaya
// emisi lokal 20 km tidak pernah tercatat seolah beradius normal.
func (d *Dispatcher) sendToTokens(ctx context.Context, tokens []string, data map[string]string, msg *AlertMessage, radiusKm int) (attempted, succeeded int) {
	sem := make(chan struct{}, maxFCMConcurrency)
	cleanupSem := make(chan struct{}, 4)
	var wg sync.WaitGroup
	var attemptedCount atomic.Int64
	var failed atomic.Int64

	for _, token := range tokens {
		if ctx.Err() != nil {
			break
		}
		wg.Add(1)
		sem <- struct{}{}
		attemptedCount.Add(1)
		go func(token string) {
			defer wg.Done()
			defer func() { <-sem }()
			rctx, rcancel := context.WithTimeout(ctx, fcmPerReqTimeout)
			err := d.fcm.Send(rctx, &FCMMessage{
				Token:    token,
				Data:     data,
				Priority: "HIGH",
			})
			rcancel()
			if err != nil {
				failed.Add(1)
				// Token tidak ikut dicatat: itu identifier perangkat.
				d.log.Warn("gagal kirim FCM ke token", "err", err, "event_id", msg.EventID)
				if IsFCMTokenUnregistered(err) {
					if cleaner, ok := d.saver.(tokenCleaner); ok {
						select {
						case cleanupSem <- struct{}{}:
							go func(tok string) {
								defer func() { <-cleanupSem }()
								cctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
								defer cancel()
								if cerr := cleaner.ClearFCMToken(cctx, tok); cerr != nil {
									d.log.Warn("gagal hapus token FCM unregistered", "err", cerr)
								} else {
									d.log.Info("token FCM unregistered dibersihkan", "event_id", msg.EventID)
								}
							}(token)
						default:
						}
					}
				}
			}
		}(token)
	}
	wg.Wait()

	att := int(attemptedCount.Load())
	d.log.Info("FCM bertarget terkirim",
		"event_id", msg.EventID, "type", msg.Type,
		"tokens", len(tokens), "attempted", att, "gagal", failed.Load(), "radius_km", radiusKm)

	return att, att - int(failed.Load())
}

// trackResolution memulai state machine resolusi untuk event CONFIRMED yang baru
// dipersistensi: setelah resolveAfter (90s) -> update DB RESOLVED + broadcast
// EVENT_RESOLVED dengan event_id yang SAMA (all-clear). Dedup via map active agar
// timer ganda tidak pernah dibuat.
func (d *Dispatcher) trackResolution(eventID string, orig *AlertMessage) {
	d.mu.Lock()
	if _, ok := d.active[eventID]; ok {
		d.mu.Unlock()
		return
	}
	d.active[eventID] = orig
	d.mu.Unlock()

	go func() {
		timer := time.NewTimer(d.resolveAfter)
		defer timer.Stop()
		<-timer.C
		d.resolve(eventID, orig)
	}()
}

// resolve menandai event selesai (all-clear): update status di DB lalu broadcast
// EVENT_RESOLVED (WS + FCM) memakai event_id yang sama dengan alert awal.
func (d *Dispatcher) resolve(eventID string, orig *AlertMessage) {
	ctx, cancel := context.WithTimeout(context.Background(), fcmTimeout)
	defer cancel()

	if d.saver != nil {
		if err := d.saver.ResolveEvent(ctx, eventID); err != nil {
			d.log.Warn("gagal menandai event RESOLVED di DB", "event_id", eventID, "err", err)
		}
	}

	msg := &AlertMessage{
		Type:           TypeResolved,
		EventID:        eventID,
		MMI:            orig.MMI,
		IntensityLabel: orig.IntensityLabel,
		PGAGal:         orig.PGAGal,
		CentroidLat:    orig.CentroidLat,
		CentroidLon:    orig.CentroidLon,
		LocationName:   orig.LocationName,
		Timestamp:      time.Now().UnixMilli(),
		NodeCount:      orig.NodeCount,
		// All-clear juga membawa masa berlaku (D-018): seragam dengan frame
		// alert. Jalur stand-down klien tidak digerbangi usia (memberi tahu
		// bahwa sesuatu berakhir tidak pernah berbahaya), jadi nilai ini
		// informatif di sini, bukan penentu.
		ValidityMs: d.resolveAfter.Milliseconds(),
	}

	// Broadcast tetap berjalan walau update DB gagal (idempoten; klien hanya
	// butuh event_id untuk mematikan status siaga).
	wsCount := d.hub.Broadcast(msg)
	d.dispatchFCM(msg, wsCount)

	d.mu.Lock()
	delete(d.active, eventID)
	d.mu.Unlock()

	d.log.Info("event resolved (all-clear) didispatch", "event_id", eventID)
}
