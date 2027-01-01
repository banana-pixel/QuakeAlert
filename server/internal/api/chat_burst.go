// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"sync"
	"time"
)

// Rem burst per-IP untuk POST /api/v1/chat/messages (CHT-003).
// Karena identitas JWT anonim gratis dicetak, satu penyerang dapat memutar
// banyak akun dari satu IP dan melewati cooldown 2s per-user. Batas 10 pesan
// per 10 detik per IP tetap memberi ruang bagi beberapa pengguna wajar di balik
// NAT bersama, sambil menahan banjir lintas akun.
const (
	chatIPBurstMax    = 10
	chatIPBurstWindow = 10 * time.Second
)

type burstWindow struct {
	windowStart time.Time
	count       int
}

type chatBurstLimiter struct {
	mu      sync.Mutex
	max     int
	window  time.Duration
	entries map[string]burstWindow
}

func newChatBurstLimiter(max int, window time.Duration) *chatBurstLimiter {
	return &chatBurstLimiter{
		max:     max,
		window:  window,
		entries: make(map[string]burstWindow),
	}
}

func (b *chatBurstLimiter) Allow(key string, now time.Time) bool {
	if b == nil || b.max <= 0 || b.window <= 0 {
		return true
	}
	b.mu.Lock()
	defer b.mu.Unlock()

	cur, ok := b.entries[key]
	if !ok || !now.Before(cur.windowStart.Add(b.window)) {
		if !ok && len(b.entries) >= maxMemoryLimiterKeys {
			b.pruneLocked(now)
			if len(b.entries) >= maxMemoryLimiterKeys {
				evicted := 0
				for k := range b.entries {
					delete(b.entries, k)
					evicted++
					if evicted >= maxMemoryLimiterEvictBatch {
						break
					}
				}
			}
		}
		b.entries[key] = burstWindow{windowStart: now, count: 1}
		return true
	}
	if cur.count >= b.max {
		return false
	}
	cur.count++
	b.entries[key] = cur
	return true
}

func (b *chatBurstLimiter) pruneLocked(now time.Time) {
	for k, v := range b.entries {
		if !now.Before(v.windowStart.Add(b.window)) {
			delete(b.entries, k)
		}
	}
}
