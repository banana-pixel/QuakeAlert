// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"bufio"
	_ "embed"
	"regexp"
	"strings"
	"time"
	"unicode"

	"golang.org/x/text/unicode/norm"
)

// chatDuplicateWindow adalah jeda di mana pesan yang SAMA dari user yang SAMA
// ditolak sebagai spam. Beda dari chatSendWindow (2s, laju) — ini soal isi:
// menekan "kirim" dua kali atau menahan tombol enter. Lima menit cukup lama
// untuk menghentikan banjir, cukup singkat untuk tidak menghukum pengulangan
// yang sah (mis. menanyakan hal yang sama sejam kemudian).
const chatDuplicateWindow = 5 * time.Minute

// maxIdenticalCharRun adalah jumlah karakter identik berturut-turut maksimum
// yang diizinkan (membatasi spam seperti "aaaaaaaaaaaaaaa", sambil tetap
// membolehkan penekanan darurat seperti "tolonggg!!!").
const maxIdenticalCharRun = 15

//go:embed chat_badwords.txt
var rawBadwordsList string

var blockedWords map[string]struct{}

func init() {
	loaded := make(map[string]struct{})
	scanner := bufio.NewScanner(strings.NewReader(rawBadwordsList))
	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		loaded[strings.ToLower(line)] = struct{}{}
	}
	if err := scanner.Err(); err != nil {
		panic("gagal memuat chat_badwords.txt: " + err.Error())
	}
	if len(loaded) == 0 {
		panic("chat_badwords.txt kosong")
	}
	blockedWords = loaded
}

// chatAllowlist melindungi kata/nama wajar dalam percakapan darurat gempa
// (termasuk kasus klasik Scunthorpe dan afiks Indonesia) agar tidak pernah
// terkena filter saat normalisasi.
var chatAllowlist = map[string]struct{}{
	"scunthorpe":      {},
	"menggoblokkan":   {},
	"assalamualaikum": {},
	"pempek":          {},
	"cibinong":        {},
	"sukabumi":        {},
	"bandung":         {},
	"jakarta":         {},
	"bantuan":         {},
	"evakuasi":        {},
	"pemerintah":      {},
	"gempa":           {},
	"tsunami":         {},
}

// Pola tautan/URL yang dilarang di ruang darurat publik untuk menahan spam
// phising, judi, dan iklan tanpa salah menangkap angka desimal ("M5.4", "-6.9175")
// maupun elipsis ("...").
var disallowedLinkPattern = regexp.MustCompile(
	`(?i)(?:(?:https?|ftp|tg)://\S+|` +
		`\bwww\.[a-z0-9-]+(?:\.[a-z0-9-]+)+|` +
		`\bwa\.me/[a-z0-9_+.-]+|` +
		`\b(?:bit\.ly|t\.me|s\.id|linktr\.ee|tinyurl\.com)(?:/[^\s]*)?|` +
		`(?:^|[\s(])(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+` +
		`(?:com|net|org|id|co\.id|web\.id|xyz|site|top|online|info|ly|me|gg|tv|cc|io|app|link|click|shop|store|biz|vip)` +
		`(?:$|[\s),!?;:/?#]))`,
)

// sanitizeForModeration membuang karakter invisible/zero-width (unicode.Cf) dan
// kontrol, menerapkan normalisasi kompatibilitas NFKC (mengubah fullwidth/fancy
// Unicode menjadi ASCII), lalu menanggalkan diakritik (NFD + buang Mn).
func sanitizeForModeration(s string) string {
	var cleaned strings.Builder
	cleaned.Grow(len(s))
	for _, r := range s {
		if unicode.Is(unicode.Cf, r) {
			continue
		}
		if unicode.IsControl(r) {
			if r == '\n' || r == '\r' || r == '\t' {
				cleaned.WriteByte(' ')
			}
			continue
		}
		cleaned.WriteRune(r)
	}
	nfkc := norm.NFKC.String(cleaned.String())
	nfd := norm.NFD.String(nfkc)
	var out strings.Builder
	out.Grow(len(nfd))
	for _, r := range nfd {
		if unicode.Is(unicode.Mn, r) {
			continue
		}
		out.WriteRune(unicode.ToLower(r))
	}
	return out.String()
}

func mapLeetRune(r rune) rune {
	switch r {
	case '0':
		return 'o'
	case '1', '!':
		return 'i'
	case '3':
		return 'e'
	case '4', '@':
		return 'a'
	case '5', '$':
		return 's'
	case '7':
		return 't'
	default:
		return r
	}
}

// collapseRuns memadatkan huruf identik berulang sehingga maksimal maxRun kali
// (mis. maxRun=1 mengubah "anjiiiing" -> "anjing", "fuuuuck" -> "fuck").
func collapseRuns(s string, maxRun int) string {
	if s == "" || maxRun <= 0 {
		return s
	}
	var b strings.Builder
	b.Grow(len(s))
	var prev rune
	run := 0
	for i, r := range s {
		if i > 0 && r == prev {
			run++
		} else {
			run = 1
		}
		if run <= maxRun {
			b.WriteRune(r)
		}
		prev = r
	}
	return b.String()
}

func normalizeLeetLetters(token string) (string, bool) {
	hasLetterOrSymbol := false
	var b strings.Builder
	b.Grow(len(token))
	for _, r := range token {
		if unicode.IsLetter(r) || r == '@' || r == '$' || r == '!' {
			hasLetterOrSymbol = true
		}
		mapped := mapLeetRune(r)
		if unicode.IsLetter(mapped) {
			b.WriteRune(mapped)
		}
	}
	return b.String(), hasLetterOrSymbol
}

func isWordBlockedNormalized(normWord string) bool {
	if normWord == "" {
		return false
	}
	if _, safe := chatAllowlist[normWord]; safe {
		return false
	}
	if _, blocked := blockedWords[normWord]; blocked {
		return true
	}
	if c2 := collapseRuns(normWord, 2); c2 != normWord {
		if _, safe := chatAllowlist[c2]; !safe {
			if _, blocked := blockedWords[c2]; blocked {
				return true
			}
		}
	}
	if c1 := collapseRuns(normWord, 1); c1 != normWord {
		if _, safe := chatAllowlist[c1]; !safe {
			if _, blocked := blockedWords[c1]; blocked {
				return true
			}
		}
	}
	return false
}

// containsBlockedWord melaporkan apakah body memuat kata terlarang baik sebagai
// kata utuh maupun variasi penghindaran (zero-width, fancy Unicode, diakritik,
// leetspeak, pengulangan huruf, serta pemisahan spasi/tanda baca seperti "a.n.j.i.n.g").
func containsBlockedWord(body string) bool {
	clean := sanitizeForModeration(body)

	// View A: token huruf murni (melindungi Scunthorpe & imbuhan seperti "menggoblokkan").
	for _, w := range splitWords(clean) {
		if _, safe := chatAllowlist[w]; safe {
			continue
		}
		if _, blocked := blockedWords[w]; blocked {
			return true
		}
	}

	// View B: token alfanumerik + simbol leet (@, $, !), dibatasi spasi atau tanda baca.
	rawTokens := strings.FieldsFunc(clean, func(r rune) bool {
		return !unicode.IsLetter(r) && !unicode.IsDigit(r) && r != '@' && r != '$' && r != '!'
	})
	for _, tok := range rawTokens {
		for _, candidate := range []string{tok, strings.Trim(tok, "!")} {
			if candidate == "" {
				continue
			}
			if _, safe := chatAllowlist[candidate]; safe {
				continue
			}
			letters, hasContent := normalizeLeetLetters(candidate)
			if !hasContent {
				continue
			}
			if isWordBlockedNormalized(letters) {
				return true
			}
		}
	}

	// View C: gabungkan deretan >= 3 token satu-karakter yang dipisah spasi/titik/strip/dll
	// (mis. "a.n.j.i.n.g", "a n j i n g", "f-u-c-k").
	sepParts := strings.FieldsFunc(clean, func(r rune) bool {
		return unicode.IsSpace(r) || r == '.' || r == '-' || r == '_' || r == '*' || r == '/' || r == '\\'
	})
	var singleBuf strings.Builder
	singleCount := 0
	flushSingles := func() bool {
		if singleCount >= 3 {
			letters, hasContent := normalizeLeetLetters(singleBuf.String())
			if hasContent && isWordBlockedNormalized(letters) {
				return true
			}
		}
		singleBuf.Reset()
		singleCount = 0
		return false
	}
	for _, part := range sepParts {
		runes := []rune(part)
		if len(runes) == 1 && (unicode.IsLetter(runes[0]) || unicode.IsDigit(runes[0]) || runes[0] == '@' || runes[0] == '$' || runes[0] == '!') {
			singleBuf.WriteRune(runes[0])
			singleCount++
		} else if flushSingles() {
			return true
		}
	}
	return flushSingles()
}

// containsDisallowedLink menolak URL atau domain dalam pesan chat publik (CHT-001).
func containsDisallowedLink(body string) bool {
	clean := sanitizeForModeration(body)
	return disallowedLinkPattern.MatchString(clean)
}

// hasExcessiveCharSpam menolak pengulangan >= maxIdenticalCharRun karakter non-spasi berurutan.
func hasExcessiveCharSpam(body string) bool {
	var prev rune
	run := 0
	for _, r := range sanitizeForModeration(body) {
		if unicode.IsSpace(r) {
			run = 0
			prev = 0
			continue
		}
		if r == prev {
			run++
		} else {
			run = 1
			prev = r
		}
		if run >= maxIdenticalCharRun {
			return true
		}
	}
	return false
}

func splitWords(s string) []string {
	return strings.FieldsFunc(s, func(r rune) bool {
		return !unicode.IsLetter(r)
	})
}

func normalizeDuplicateKey(s string) string {
	var b strings.Builder
	b.Grow(len(s))
	for _, r := range s {
		if unicode.Is(unicode.Cf, r) {
			continue
		}
		b.WriteRune(r)
	}
	return strings.Join(strings.Fields(b.String()), " ")
}

// isDuplicateSpam melaporkan apakah body sama (setelah menanggalkan karakter
// invisible dan meratakan spasi berulang) dengan pesan terakhir pengirim dalam
// chatDuplicateWindow. Perbandingan tetap case-sensitive agar "TOLONG" dan
// "tolong" dianggap penekanan berbeda, bukan spam.
func isDuplicateSpam(body string, lastBody string, lastAt time.Time, now time.Time) bool {
	if normalizeDuplicateKey(body) != normalizeDuplicateKey(lastBody) {
		return false
	}
	return now.Sub(lastAt) < chatDuplicateWindow
}
