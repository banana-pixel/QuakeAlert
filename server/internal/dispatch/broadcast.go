// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package dispatch

import (
	"context"
	"strconv"
	"sync"
	"sync/atomic"

	"github.com/banana-pixel/quakealert/server/internal/store"
)

// UpdatesTopic adalah topic FCM legacy untuk siaran nasional (dipertahankan
// demi kompatibilitas klien beta.14 dan sebelumnya).
// UpdatesTopicID dan UpdatesTopicEN adalah topic per-bahasa sejak beta.15.
const (
	UpdatesTopic   = "updates_all"
	UpdatesTopicID = "updates_id"
	UpdatesTopicEN = "updates_en"
)

// BuildBroadcastData membentuk map data-only untuk siaran admin dalam bahasa
// default ('id').
func BuildBroadcastData(b *BroadcastMessage) map[string]string {
	return BuildBroadcastDataForLang(b, "id")
}

// BuildBroadcastDataForLang membentuk map data-only untuk siaran admin sesuai
// bahasa sasaran ('en' memakai TitleEN/BodyEN dengan fallback ke Title/Body).
func BuildBroadcastDataForLang(b *BroadcastMessage, lang string) map[string]string {
	title, body := b.Title, b.Body
	if lang == "en" {
		if b.TitleEN != "" {
			title = b.TitleEN
		}
		if b.BodyEN != "" {
			body = b.BodyEN
		}
	}
	return map[string]string{
		"type":         b.Type,
		"broadcast_id": b.BroadcastID,
		"title":        title,
		"body":         body,
		"region_code":  b.RegionCode,
		"timestamp":    strconv.FormatInt(b.Timestamp, 10),
	}
}

// DispatchBroadcast menyiarkan pengumuman operator yang SUDAH tersimpan ke dua
// kanal: klien WebSocket yang sedang terbuka, dan FCM untuk yang tidak.
//
// Prioritas NORMAL, bukan HIGH: HIGH ada untuk membangunkan perangkat dari Doze
// demi keselamatan hidup, dan memakainya untuk pengumuman adalah cara tercepat
// melatih pengguna — dan Android — memperlakukan kiriman aplikasi ini sebagai
// hal yang bisa diabaikan. Pengumuman yang tiba beberapa menit lebih lambat
// tidak merugikan siapa pun.
func (d *Dispatcher) DispatchBroadcast(msg *BroadcastMessage) {
	msg.Type = TypeBroadcast
	d.hub.BroadcastAdmin(msg)
	d.dispatchBroadcastFCM(msg)
}

// dispatchBroadcastFCM mengirim siaran lewat FCM, asinkron seperti jalur alert.
//
// Satu perbedaan yang disengaja dari dispatchFCM: siaran REGIONAL tidak pernah
// jatuh ke topic nasional. Bila tidak ada satu pun token di wilayah itu, siaran
// berhenti di WebSocket dan basis data. Fallback ke topic pada jalur gempa dapat
// dibenarkan karena membangunkan orang yang tidak perlu dibangunkan masih lebih
// baik daripada melewatkan yang perlu; pada pengumuman wilayah, mengirimkannya
// ke seluruh negeri hanya salah.
func (d *Dispatcher) dispatchBroadcastFCM(msg *BroadcastMessage) {
	if d.fcm == nil {
		return
	}
	regional := msg.RegionCode != ""

	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), fcmTimeout)
		defer cancel()

		if !regional {
			dataID := BuildBroadcastDataForLang(msg, "id")
			dataEN := BuildBroadcastDataForLang(msg, "en")
			topics := []struct {
				topic string
				data  map[string]string
			}{
				{UpdatesTopicID, dataID},
				{UpdatesTopicEN, dataEN},
				{UpdatesTopic, dataID}, // kompatibilitas klien beta.14
			}
			for _, t := range topics {
				if err := d.fcm.Send(ctx, &FCMMessage{
					Topic:    t.topic,
					Data:     t.data,
					Priority: "NORMAL",
				}); err != nil {
					d.log.Error("gagal kirim FCM siaran nasional", "err", err,
						"broadcast_id", msg.BroadcastID, "topic", t.topic)
				}
			}
			return
		}

		if localeFinder, ok := d.saver.(regionTokenLocaleFinder); ok {
			rts := d.regionTokensWithLocale(ctx, localeFinder, msg.RegionCode)
			if len(rts) == 0 {
				d.log.Info("siaran regional tanpa token FCM; hanya lewat ws dan basis data",
					"broadcast_id", msg.BroadcastID, "region", msg.RegionCode)
				return
			}
			d.sendBroadcastToRegionTokens(ctx, rts, msg)
			return
		}

		tokens := d.regionTokens(ctx, msg.RegionCode)
		if len(tokens) == 0 {
			d.log.Info("siaran regional tanpa token FCM; hanya lewat ws dan basis data",
				"broadcast_id", msg.BroadcastID, "region", msg.RegionCode)
			return
		}
		d.sendBroadcastToTokens(ctx, tokens, BuildBroadcastDataForLang(msg, "id"), msg)
	}()
}

type regionTokenLocaleFinder interface {
	FCMTokensInRegionWithLocale(ctx context.Context, regionCode string) ([]store.RegionToken, error)
}

func (d *Dispatcher) regionTokensWithLocale(
	ctx context.Context,
	finder regionTokenLocaleFinder,
	regionCode string,
) []store.RegionToken {
	rts, err := finder.FCMTokensInRegionWithLocale(ctx, regionCode)
	if err != nil {
		d.log.Error("gagal cari token FCM per wilayah", "err", err, "region", regionCode)
		return nil
	}
	return rts
}

func (d *Dispatcher) sendBroadcastToRegionTokens(
	ctx context.Context,
	rts []store.RegionToken,
	msg *BroadcastMessage,
) {
	dataID := BuildBroadcastDataForLang(msg, "id")
	dataEN := BuildBroadcastDataForLang(msg, "en")
	var idTokens, enTokens []string
	for _, rt := range rts {
		if rt.Locale == "en" {
			enTokens = append(enTokens, rt.Token)
		} else {
			idTokens = append(idTokens, rt.Token)
		}
	}
	if len(idTokens) > 0 {
		d.sendBroadcastToTokens(ctx, idTokens, dataID, msg)
	}
	if len(enTokens) > 0 {
		d.sendBroadcastToTokens(ctx, enTokens, dataEN, msg)
	}
}

// regionTokens mengembalikan token pada satu region_code, atau nil bila store
// tidak mendukung pencarian itu / query gagal.
func (d *Dispatcher) regionTokens(ctx context.Context, regionCode string) []string {
	finder, ok := d.saver.(regionTokenFinder)
	if !ok {
		return nil
	}
	return d.lookupTokens(func() ([]string, error) {
		return finder.FCMTokensInRegion(ctx, regionCode)
	}, "gagal cari token FCM per wilayah", "region", regionCode)
}

// sendBroadcastToTokens mengirim satu message per token dengan paralelisme yang
// sama dengan jalur alert. Kegagalan per token hanya dicatat: satu token mati
// tidak boleh menghentikan pengiriman ke perangkat lain pada siaran yang sama.
func (d *Dispatcher) sendBroadcastToTokens(
	ctx context.Context,
	tokens []string,
	data map[string]string,
	msg *BroadcastMessage,
) {
	sem := make(chan struct{}, maxFCMConcurrency)
	var wg sync.WaitGroup
	var failed atomic.Int64

	for _, token := range tokens {
		if ctx.Err() != nil {
			break
		}
		wg.Add(1)
		sem <- struct{}{}
		go func(token string) {
			defer wg.Done()
			defer func() { <-sem }()
			rctx, rcancel := context.WithTimeout(ctx, fcmPerReqTimeout)
			err := d.fcm.Send(rctx, &FCMMessage{
				Token:    token,
				Data:     data,
				Priority: "NORMAL",
			})
			rcancel()
			if err != nil {
				failed.Add(1)
				// Token tidak ikut dicatat: itu identifier perangkat.
				d.log.Warn("gagal kirim FCM siaran ke token", "err", err,
					"broadcast_id", msg.BroadcastID)
			}
		}(token)
	}
	wg.Wait()

	d.log.Info("siaran regional terkirim via FCM",
		"broadcast_id", msg.BroadcastID, "region", msg.RegionCode,
		"tokens", len(tokens), "gagal", failed.Load())
}
