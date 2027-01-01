// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package dispatch

import (
	"context"
	"time"

	"github.com/banana-pixel/quakealert/server/internal/ledger"
)

// DispatchEventFrame adalah jalur emisi Fase 3: SATU frame yang sudah selesai
// diputuskan oleh event.Tracker, dikirim ke kanal klien apa adanya.
//
// Perbedaannya dari Dispatch bukan kosmetik. Dispatch memutuskan sendiri (status
// -> tipe), mempersistensi event secara SINKRON untuk mendapatkan event_id, dan
// memasang timer resolusinya sendiri. Ketiganya pindah ke Tracker pada Fase 3:
// identitas dibuat di Go sebelum penulisan mana pun (§4.1), persistensi mengikuti
// emisi dan boleh gagal (§9.5), dan resolusi dimiliki satu sweeper (§5.4). Yang
// tersisa untuk dispatcher adalah pengiriman — dan itulah seluruh isi fungsi ini.
//
// push memisahkan kanal, bukan tipe: UNCONFIRMED disiarkan lewat WebSocket dan
// TIDAK mendorong FCM (D10), sedangkan RESOLVED/CANCELLED mendorong hanya bila
// event-nya pernah CONFIRMED (§8.1). Keputusan itu dibuat pemanggil dari
// snapshot; di sini ia hanya dijalankan.
func (d *Dispatcher) DispatchEventFrame(ctx context.Context, msg *AlertMessage, push bool) {
	if msg == nil {
		return
	}
	if msg.Type == TypeAdvisory {
		push = false
	}

	// Masa berlaku yang dinyatakan pengirim (D-018): frame Fase 3 dibangun
	// Tracker tanpa mengetahui resolve-after dispatcher, jadi transport
	// mengisinya bila pemanggil belum menyatakan. Nilai yang sudah
	// dinyatakan eksplisit tidak pernah ditimpa — pengirim yang tahu
	// (misalnya drill dengan janji 20 detiknya) menang atas default.
	if msg.ValidityMs == 0 {
		msg.ValidityMs = d.resolveAfter.Milliseconds()
	}

	// 1. WebSocket lebih dulu, selalu, untuk setiap transisi. Non-blocking.
	wsCount := d.hub.Broadcast(msg)

	// 2. FCM hanya bila transisi ini berhak atasnya.
	if push {
		d.dispatchFCM(msg, wsCount)
		return
	}

	// Tanpa FCM, baris alert_emissions tetap ditulis: §8.5 mengharuskan setiap
	// frame yang MUNGKIN diterima klien dapat direkonstruksi, dan sebuah frame
	// WebSocket-saja adalah frame yang diterima klien.
	//
	// fcmConfigured mengikuti apakah FCM ADA, bukan apakah ia dipakai. Dengan
	// begitu "dikonfigurasi tetapi sengaja tidak mengirim" tercatat sebagai
	// fcm_attempted = 0 — nol yang teramati, sama seperti guard satu-node —
	// sementara instalasi tanpa kredensial tetap NULL.
	d.recordEmission(msg, ledger.AudienceNone, time.Now().UnixMilli(), delivery{
		wsClients: wsCount, fcmConfigured: d.fcm != nil,
	})
}

// TrustedLocalRadiusKm adalah radius peringatan lokal Admin Node (D-036
// PROPOSED): token dalam 20 km dari centroid menerima frame trusted_local.
// Konstanta sendiri, bukan parameter, dengan alasan yang sama seperti
// AlertRadiusKm — dan NILAINYA berbeda dengan sengaja: peringatan otoritas
// satu-node tidak boleh menjangkau sejauh peringatan terkonfirmasi jaringan.
const TrustedLocalRadiusKm = 20

// DispatchTrustedLocalEventFrame adalah jalur emisi peringatan lokal Admin
// Node: SATU frame EARTHQUAKE_ALERT bertanda trusted_local, disiarkan ke
// WebSocket seperti setiap frame, lalu dikirim FCM hanya ke token dalam
// TrustedLocalRadiusKm.
//
// Berbeda dari dispatchFCM dalam tepat dua hal, dan keduanya disengaja:
//   - radius token 20 km (bukan AlertRadiusKm), dan
//   - TANPA fallback GeoTopic dalam keadaan apa pun — termasuk severe,
//     termasuk guard-nonaktif, termasuk tanpa token. Tanpa token berarti
//     AudienceNone (nol yang teramati bila FCM dikonfigurasi).
//
// singleNodeGeoTopicGuard TIDAK disentuh: jalur ini tidak pernah menyentuh
// GeoTopic, jadi guard tetap berlaku penuh pada jalur normal. Fungsi ini
// sinkron (lookup + kirim + catat); pemanggil (Bridge Admin Node) yang
// menjalankannya di luar jalur publikasi.
func (d *Dispatcher) DispatchTrustedLocalEventFrame(ctx context.Context, msg *AlertMessage) {
	if msg == nil {
		return
	}
	if msg.ValidityMs == 0 {
		msg.ValidityMs = d.resolveAfter.Milliseconds()
	}
	// Audit outcome D-019 untuk emisi lokal (D-037): event_id + outcome saja.
	// Tanpa koordinat, jarak, atau data turunan lokasi — mengikuti bentuk
	// RaiseOutcomeLog di klien. Satu baris per pemanggilan: pemanggil
	// (transisi maupun tepi-FINAL) menjamin at-most-once per kejadian.
	d.log.Info("trusted-local emitted", "event_id", msg.EventID, "outcome", "ADMIN_ELIGIBLE")
	// decidedAt sinkron seperti dispatchFCM: waktu keputusan, bukan waktu
	// pengiriman.
	decidedAt := time.Now().UnixMilli()

	// WebSocket lebih dulu, seperti setiap frame: klien foreground menerima
	// peringatan lokal lewat kanal yang sama dengan peringatan lain.
	wsCount := d.BroadcastTrustedLocalWS(msg)
	d.FanoutTrustedLocalFCM(ctx, msg, wsCount, decidedAt)
}

// BroadcastTrustedLocalWS menyiarkan frame trusted-local ke WebSocket secara
// non-blocking tanpa melakukan I/O DB atau HTTP FCM. Dipisahkan agar Bridge
// dapat melepas lock per-event sebelum fanout FCM 20 km berjalan.
func (d *Dispatcher) BroadcastTrustedLocalWS(msg *AlertMessage) int {
	if msg == nil {
		return 0
	}
	if msg.ValidityMs == 0 {
		msg.ValidityMs = d.resolveAfter.Milliseconds()
	}
	return d.hub.Broadcast(msg)
}

// FanoutTrustedLocalFCM mencari token dalam TrustedLocalRadiusKm dan mengirim
// FCM secara sinkron (dijalankan pemanggil di luar lock per-event).
func (d *Dispatcher) FanoutTrustedLocalFCM(ctx context.Context, msg *AlertMessage, wsCount int, decidedAt int64) {
	if msg == nil {
		return
	}
	if d.fcm == nil {
		d.recordEmission(msg, ledger.AudienceNone, decidedAt, delivery{wsClients: wsCount})
		return
	}
	data := BuildAlertData(msg)
	tokens := d.trustedLocalTokens(ctx, msg)
	if len(tokens) == 0 {
		d.log.Info("peringatan lokal tanpa audiens: tanpa token dalam 20 km, FCM tidak dikirim",
			"event_id", msg.EventID, "type", msg.Type, "nodes", msg.NodeCount)
		d.recordEmission(msg, ledger.AudienceNone, decidedAt, delivery{
			wsClients: wsCount, fcmConfigured: true,
		})
		return
	}
	attempted, succeeded := d.sendToTokens(ctx, tokens, data, msg, TrustedLocalRadiusKm)
	d.recordEmission(msg, ledger.AudienceTokensRadiusLocal, decidedAt, delivery{
		wsClients: wsCount, fcmAttempted: attempted, fcmSucceeded: succeeded,
		fcmConfigured: true,
	})
}

// DispatchPrelimEarlyWarningFrame adalah jalur emisi PRODUKSI peringatan
// pra-wujud Admin Node (D-044): satu frame non-uji disiarkan ke WebSocket,
// lalu dikirim FCM hanya ke token dalam TrustedLocalRadiusKm. TIDAK PERNAH
// GeoTopic/nasional, dalam keadaan apa pun — guard satu-node tidak disentuh
// dan tidak dapat dilewati dari sini.
//
// Pagar struktural (fail-closed di setiap awal):
//   - is_test=true ditolak: build rilis menjatuhkannya, jadi frame uji tidak
//     boleh menyentuh audiens produksi.
//   - trusted_local=true ditolak: jalur ini memakai semantik peringatan biasa
//     (D-044); alarm otoritas D-036 memiliki pengirimnya sendiri.
//   - validity_ms <= 0 ditolak: DPE-6 belum disetujui; tidak ada validity
//     bawaan yang boleh menyala diam-diam.
//   - TypeAlert hanya untuk event_state UNCONFIRMED — jalur pra-wujud tidak
//     pernah mengumumkan CONFIRMED.
func (d *Dispatcher) DispatchPrelimEarlyWarningFrame(ctx context.Context, msg *AlertMessage) {
	if msg == nil {
		return
	}
	if msg.IsTest || msg.TrustedLocal || msg.ValidityMs <= 0 {
		d.log.Warn("prelim early warning ditolak: penanda/validity tidak sah",
			"event_id", msg.EventID, "is_test", msg.IsTest,
			"trusted_local", msg.TrustedLocal, "validity_ms", msg.ValidityMs)
		return
	}
	switch msg.Type {
	case TypeAlert:
		if msg.EventState != "UNCONFIRMED" {
			d.log.Warn("prelim early warning ditolak: state pengangkatan bukan UNCONFIRMED",
				"event_id", msg.EventID, "event_state", msg.EventState)
			return
		}
	case TypeResolved:
		// Penarikan mengikuti frame pengangkatan pada revision yang sama.
	default:
		d.log.Warn("prelim early warning ditolak: tipe frame tidak dikenal",
			"event_id", msg.EventID, "type", msg.Type)
		return
	}

	// Audit outcome pola D-019: event_id + outcome saja, tanpa koordinat.
	d.log.Info("prelim early warning emitted",
		"event_id", msg.EventID, "type", msg.Type, "outcome", "ADMIN_PRELIM_ELIGIBLE")
	decidedAt := time.Now().UnixMilli()

	// WebSocket lebih dulu, seperti setiap frame: klien foreground menerima
	// peringatan lewat kanal yang sama. Catatan: hub bersifat global, jadi
	// gerbang jarak klien tetap milik perangkat (D-044 mencatat selisih
	// radius WS 200 km vs audiens FCM 20 km).
	wsCount := d.hub.Broadcast(msg)

	if d.fcm == nil {
		d.recordEmission(msg, ledger.AudienceNone, decidedAt, delivery{wsClients: wsCount})
		return
	}
	data := BuildAlertData(msg)
	tokens := d.trustedLocalTokens(ctx, msg)
	if len(tokens) == 0 {
		d.log.Info("prelim early warning tanpa audiens: tanpa token dalam 20 km, FCM tidak dikirim",
			"event_id", msg.EventID, "type", msg.Type, "nodes", msg.NodeCount)
		d.recordEmission(msg, ledger.AudienceNone, decidedAt, delivery{
			wsClients: wsCount, fcmConfigured: true,
		})
		return
	}
	attempted, succeeded := d.sendToTokens(ctx, tokens, data, msg, TrustedLocalRadiusKm)
	d.recordEmission(msg, ledger.AudienceTokensRadiusLocal, decidedAt, delivery{
		wsClients: wsCount, fcmAttempted: attempted, fcmSucceeded: succeeded,
		fcmConfigured: true,
	})
}

// trustedLocalTokens mengembalikan token dalam TrustedLocalRadiusKm dari
// centroid, atau nil bila store tidak mendukung pencarian / query gagal.
// Kegagalan di sini bukan kegagalan dispatch: pemanggil mencatat AudienceNone
// — TIDAK ADA fallback topik pada jalur ini, itulah seluruh maksudnya.
func (d *Dispatcher) trustedLocalTokens(ctx context.Context, msg *AlertMessage) []string {
	finder, ok := d.saver.(tokenFinder)
	if !ok {
		return nil
	}
	return d.lookupTokens(func() ([]string, error) {
		return finder.FCMTokensWithin(ctx, msg.CentroidLat, msg.CentroidLon, TrustedLocalRadiusKm)
	}, "gagal cari token FCM lokal", "event_id", msg.EventID)
}
