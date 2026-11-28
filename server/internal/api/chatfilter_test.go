// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"strings"
	"testing"
	"time"
)

func TestContainsBlockedWord(t *testing.T) {
	clean := []string{
		"gempa di mana?",
		"tolong, butuh bantuan di sini",
		"Scunthorpe adalah kota di Inggris",
		"menggoblokkan lawan tidak baik",
		"bjir gempa gede di Pondok Haji",
		"tolong orang tua buta di lantai 2",
		"assalamualaikum semua aman?",
		"lagi makan pempek pas kerasa guncangan",
		"M5.4 di -6.9175, 107.6191 terasa 10 detik",
		"",
	}
	for _, body := range clean {
		if containsBlockedWord(body) {
			t.Errorf("bersih diblokir: %q", body)
		}
	}

	dirty := []string{
		"dasar TOLOL!",
		"Anjing, kencang sekali",
		"...goblok...",
		"kamu fuck banget",
		"what the SHIT is this",
		// Variasi pengelakan (CHT-001):
		"dasar 4nj1ng!",
		"g0bl0k banget",
		"a\u200bn\u200bj\u200bi\u200bn\u200bg",
		"áñjíng",
		"anjiiiing",
		"g0bl000k",
		"fuuuuck",
		"a.n.j.i.n.g",
		"a n j i n g",
		"f-u-c-k",
		"g_o_b_l_o_k",
		"dasar b4j1ng4n",
		"dasar bangke lu",
	}
	for _, body := range dirty {
		if !containsBlockedWord(body) {
			t.Errorf("kotor lolos: %q", body)
		}
	}
}

func TestContainsDisallowedLink(t *testing.T) {
	clean := []string{
		"M5.4 di -6.9175, 107.6191",
		"gempa 6.9 SR kerasa banget...",
		"aman di Bandung. Tolong cek keluarga",
		"127.0.0.1 atau versi 1.2.3",
	}
	for _, body := range clean {
		if containsDisallowedLink(body) {
			t.Errorf("teks wajar ditandai tautan: %q", body)
		}
	}

	links := []string{
		"cek https://spam.example/promo sekarang",
		"buka http://phish.test",
		"klik bit.ly/abc123",
		"gabung t.me/spamgrup",
		"kunjungi www.judionline.com",
		"menang hadiah promo.xyz gratis",
	}
	for _, body := range links {
		if !containsDisallowedLink(body) {
			t.Errorf("tautan lolos: %q", body)
		}
	}
}

func TestHasExcessiveCharSpam(t *testing.T) {
	if hasExcessiveCharSpam("tolonggg!!!") {
		t.Error("penekanan darurat singkat seharusnya diizinkan")
	}
	if !hasExcessiveCharSpam(strings.Repeat("a", maxIdenticalCharRun)) {
		t.Error("spam karakter berulang seharusnya ditolak")
	}
}

func TestIsDuplicateSpam(t *testing.T) {
	now := time.Now()
	if !isDuplicateSpam("halo", "halo", now.Add(-time.Minute), now) {
		t.Error("sama dalam jendela harus spam")
	}
	if !isDuplicateSpam("halo\u200b   semua", "halo semua", now.Add(-time.Minute), now) {
		t.Error("duplikat dengan zero-width dan spasi ganda harus tetap tertangkap")
	}
	if isDuplicateSpam("halo", "halo", now.Add(-10*time.Minute), now) {
		t.Error("sama di luar jendela bukan spam")
	}
	if isDuplicateSpam("halo", "halo?", now.Add(-time.Minute), now) {
		t.Error("beda isi bukan spam")
	}
	if isDuplicateSpam("HALO", "halo", now.Add(-time.Minute), now) {
		t.Error("beda kapitalisasi bukan spam (penekanan, bukan banjir)")
	}
}
