// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package event

import "sort"

// keyOf menghitung kunci indeks event dari centroid-nya SAAT INI. Indeks
// mengikuti centroid, bukan node pembuat: predikat §4.3 mengukur jarak ke
// centroid, jadi pembuktian kecukupan 3x3 hanya berlaku bila titik yang
// diindeks adalah titik yang sama yang diukur.
func (t *Tracker) keyOf(e *Event) indexKey {
	c := e.centroid()
	return indexKey{
		cell:   lookupCell(c.Lat, c.Lon),
		bucket: onsetBucket(e.OriginTS, t.opt.CorrelationWindowMs),
	}
}

func (t *Tracker) indexLocked(e *Event, k indexKey) {
	m := t.index[k]
	if m == nil {
		m = make(map[string]*Event, 1)
		t.index[k] = m
	}
	m[e.ID] = e
	e.lookupKey, e.bucket = k.cell, k.bucket
}

func (t *Tracker) unindexLocked(e *Event) {
	k := indexKey{cell: e.lookupKey, bucket: e.bucket}
	m := t.index[k]
	if m == nil {
		return
	}
	delete(m, e.ID)
	if len(m) == 0 {
		delete(t.index, k)
	}
}

// reindexLocked memindahkan entri indeks bila centroid sudah menyeberang batas sel.
// Ember tidak pernah berubah: ia berasal dari OriginTS, yang tidak pernah bergerak.
func (t *Tracker) reindexLocked(e *Event) {
	k := t.keyOf(e)
	if k.cell == e.lookupKey && k.bucket == e.bucket {
		return
	}
	t.unindexLocked(e)
	t.indexLocked(e, k)
}

// transitionLocked menjalankan §6.2 langkah 10-11. reason kosong berarti
// "turunkan dari state tujuan"; pemanggil yang punya alasan lebih spesifik
// (invalidasi, resolusi paksa) memberikannya sendiri.
func (t *Tracker) transitionLocked(e *Event, now int64, reason string) *Snapshot {
	next := classify(e)
	// Observability B: rekam near-confirmed bahkan bila state tidak berubah
	// (misalnya kontributor ke-2 tiba saat event sudah UNCONFIRMED). Pemanggil
	// forceTransitionLocked sudah memanggil recordNearConfirmedLocked di dalam
	// transisi nyata; panggilan ini menangkap kasus "lebih banyak bukti,
	// state sama".
	// DETECTED dikecualikan: event yang belum pernah publik tidak boleh masuk log.
	if e.State != StateDetected {
		t.queueNearConfirmedLocked(e, now)
	}
	return t.forceTransitionLocked(e, next, now, reason)
}

func (t *Tracker) forceTransitionLocked(e *Event, next State, now int64, reason string) *Snapshot {
	if next == e.State || !legal(e.State, next) {
		return nil
	}
	if reason == "" {
		reason = reasonFor(next)
	}

	from := e.State
	e.State = next
	e.Revision++
	e.DecidedAt = now
	if next == StateConfirmed {
		e.EverConfirmed = true
	}
	if isTerminal(next) {
		e.TerminalAt = now
	}
	t.counters.transitions[next]++

	// Observability B: rekam kondisi near-confirmed setelah state baru diterapkan.
	t.queueNearConfirmedLocked(e, now)

	s := e.snapshot(from, reason)
	return &s
}

// queueNearConfirmedLocked mencatat kondisi near-confirmed dan MENGUMPULKAN
// perubahannya untuk diantrekan setelah kunci dilepas (P4-M2′).
//
// Terpisah dari recordNearConfirmedLocked supaya yang terakhir tetap murni
// "perbarui memori dan laporkan apa yang berubah", dan supaya kedua pemanggilnya
// tidak perlu mengulang pengumpulannya. WAJIB dipanggil dengan t.mu terkunci.
func (t *Tracker) queueNearConfirmedLocked(e *Event, now int64) {
	if changed := t.recordNearConfirmedLocked(e, now); changed != nil {
		t.nearPending = append(t.nearPending, *changed)
	}
}

// reasonFor memetakan state tujuan ke kosakata reason §5.3. Tertutup dan kecil:
// tabel ini ada supaya kolomnya dapat diagregasi, bukan dibaca satu-satu.
func reasonFor(to State) string {
	switch to {
	case StateUnconfirmed:
		return ReasonFloorMet
	case StateConfirmed:
		return ReasonQuorumMet
	case StateResolved:
		return ReasonNoNewEvidence
	case StateCancelled:
		return ReasonEvidenceInvalid
	default:
		return ReasonFirstObservation
	}
}

// enforceBoundsLocked menegakkan kedua langit-langit §15.4 sebelum sebuah event
// baru masuk. Keduanya dihitung dan dievakuasi SECARA TERPISAH: sebuah tombstone
// tidak boleh menekan event yang masih hidup keluar dari map, dan sebaliknya.
func (t *Tracker) enforceBoundsLocked(now int64) []Snapshot {
	var out []Snapshot

	for len(t.tombstonesLocked()) >= t.opt.MaxTombstones {
		oldest := oldestBy(t.tombstonesLocked(), func(e *Event) int64 { return e.TerminalAt })
		if oldest == nil {
			break
		}
		t.dropLocked(oldest)
		// Nol dalam operasi normal: tombstone dievakuasi oleh USIA (§6.8), bukan
		// oleh tekanan. Bukan nol berarti jaminan "tidak ada alert ganda yang dapat
		// dilihat pengguna" sedang melemah, dan itu harus terlihat.
		t.counters.tombstoneEvictions++
	}

	for len(t.openLocked()) >= t.opt.MaxOpen {
		oldest := oldestBy(t.openLocked(), func(e *Event) int64 { return e.CreatedAt })
		if oldest == nil {
			break
		}
		// DETECTED tidak pernah "diselesaikan": ia tidak pernah publik, jadi
		// tidak ada apa pun untuk ditutup dan D->RESOLVED ilegal (§5.2). Ia
		// KEDALUWARSA.
		if s := t.forceTransitionLocked(oldest, StateResolved, now, ReasonNoNewEvidence); s != nil {
			out = append(out, *s)
		} else {
			t.dropLocked(oldest)
		}
		t.counters.forcedResolutions++
	}
	return out
}

// dropLocked mencabut event dari map dan indeks. Satu-satunya tempat penghapusan
// terjadi, sehingga entri indeks tidak dapat hidup lebih lama dari event-nya.
func (t *Tracker) dropLocked(e *Event) {
	t.unindexLocked(e)
	delete(t.events, e.ID)
}

// openLocked dan tombstonesLocked mengiterasi map. Map itu berbatas 256 + 512
// entri (§15.4), jadi iterasi jauh lebih murah daripada dua counter yang dapat
// menyimpang dari kebenaran tanpa ada yang menyadarinya.
func (t *Tracker) openLocked() []*Event {
	out := make([]*Event, 0, len(t.events))
	for _, e := range t.events {
		if !e.isTerminal() {
			out = append(out, e)
		}
	}
	return out
}

func (t *Tracker) tombstonesLocked() []*Event {
	out := make([]*Event, 0, len(t.events))
	for _, e := range t.events {
		if e.isTerminal() {
			out = append(out, e)
		}
	}
	return out
}

// oldestBy memilih event dengan stempel terkecil; seri diputus oleh event_id
// supaya evakuasi tidak bergantung pada urutan iterasi map.
func oldestBy(es []*Event, stamp func(*Event) int64) *Event {
	if len(es) == 0 {
		return nil
	}
	sort.Slice(es, func(i, j int) bool {
		si, sj := stamp(es[i]), stamp(es[j])
		if si != sj {
			return si < sj
		}
		return es[i].ID < es[j].ID
	})
	return es[0]
}
