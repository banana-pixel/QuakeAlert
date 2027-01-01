// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package event

import (
	"sort"

	"github.com/banana-pixel/quakealert/server/internal/consensus"
)

// ingestLocked adalah keseluruhan §6.2 langkah 3-11. Wajib dipanggil dengan t.mu
// terkunci dan tidak boleh melakukan I/O.
func (t *Tracker) ingestLocked(in Input) []Snapshot {
	now := t.now().UnixMilli()

	e, split := t.selectTargetLocked(in)

	// Tombstone (§6.8): bukti yang terlambat MENEMPEL pada event yang
	// dijelaskannya, lalu berhenti di situ. classify tidak dijalankan, jadi tidak
	// ada revisi, tidak ada baris log, tidak ada frame.
	if e != nil && e.isTerminal() {
		t.upsertContributorLocked(e, in)
		t.counters.staleAbsorbed++
		return nil
	}

	var out []Snapshot
	if e == nil {
		created, forced := t.newEventLocked(in, now)
		out = append(out, forced...)
		e = created
		if split {
			t.counters.reonsetSplits++
		}
	} else {
		// Tepi FINAL (D-037, pengecualian eksplisit D-003): hanya kontribusi
		// Admin yang boleh menjadi kandidat. FINAL Regular tetap bukti biasa,
		// tetapi tidak boleh menghabiskan hak Admin.
		// Tepi-PRELIM Admin (keputusan D-043): PRELIM yang sudah ada tetap
		// boleh mengirim kandidat pembaruan; Bridge yang memutuskan kelayakan
		// dan mengakui tepat-sekali setelah gate lolos.
		t.upsertContributorLocked(e, in)
		// BUKAN transisi: state, revision, dan event_state_log tidak
		// tersentuh di sini. Snapshot hanya parsel bukti terkini untuk
		// evaluasi async di luar kunci; kelayakan (designation, heartbeat)
		// tetap diputuskan di sana, bukan di sini.
		if !e.adminEdgeFired && in.IsAdminNode && e.State == StateUnconfirmed {
			if c, ok := e.Contributors[in.NodeID]; ok && c.Phase == PhaseFinal {
				// Kandidat, bukan konsumsi: Bridge mengakui setelah gate FINAL
				// yang sebenarnya lolos. FINAL berulang yang lebih tinggi tetap
				// dapat dicoba selama belum ada acknowledgment.
				t.localPending = append(t.localPending, e.snapshot(e.State, ""))
			}
		}
	}

	e.LastEvidenceTS = now
	t.reindexLocked(e)

	var trans *Snapshot
	if s := t.transitionLocked(e, now, ""); s != nil {
		out = append(out, *s)
		trans = s
	}
	// Tepi-PRELIM Admin (keputusan D-043): kandidat dikirim ke evaluator
	// setiap kali Admin PRELIM belum pernah dicatat sebagai tepi. `wasPrelim`
	// tidak lagi memblokir pembaruan: episode yang PRELIM pertamanya tidak
	// lolos gate warning harus tetap dapat mencoba PRELIM berikutnya. Flag
	// `adminPrelimEdgeFired` hanya diakui Bridge setelah gate lolos.
	if trans == nil && len(out) == 0 && e.State == StateUnconfirmed && !e.adminPrelimEdgeFired &&
		in.IsAdminNode && in.Phase == PhasePrelim {
		t.prelimPending = append(t.prelimPending, e.snapshot(e.State, ""))
	}
	// Snapshot pra-wujud S4 (pemilik menyetujui): masukan PRELIM Admin yang
	// SENDIRI mengantarkan event ke UNCONFIRMED (jalur-pembuatan, maupun
	// DETECTED yang naik kelas lewat ambang 16,6). Inilah titik evaluasi
	// arsitektur doc 12 §E2: PRELIM terbit ~300 ms setelah onset — jauh
	// sebelum detrigger/FINAL — jadi barulah di sini penadahan peringatan
	// pra-wujud mendapat kesempatan menilai. Pendeteksian TIDAK berpegang
	// pada adminPrelimEdgeFired: flag itu milik advisory D-043, dan dua
	// kursor ini independen; tepat-sekali pengangkatan dijamin map pending
	// penadahan (prelim_warning.go observePrelim) yang menolak event_id
	// yang sudah diangkat, dan bayangan S1 dilindungi LoadOrStore per
	// event_id. Hisab lengkap: replay obs_seq sama menempel (bukan
	// pembuatan) — bukan transisi; PRELIM berulang dalam jendela korelasi
	// menjadi kandidat sampai gate lolos; PRELIM >20 s MEMBELAH event baru
	// (isSecondEpisodeLocked) dengan spend yang terpisah.
	if trans != nil && trans.To == StateUnconfirmed && in.IsAdminNode && in.Phase == PhasePrelim {
		t.prelimCreatedPending = append(t.prelimCreatedPending, *trans)
	}
	return out
}

// selectTargetLocked mengembalikan event yang harus menerima observasi ini, atau
// nil bila observasi harus memulai event baru. split menandai bahwa nil berasal
// dari aturan re-onset §6.5 nomor 4, bukan dari tiadanya kandidat.
func (t *Tracker) selectTargetLocked(in Input) (target *Event, split bool) {
	open, tombstones := t.candidatesLocked(in)

	// Event terbuka lebih dulu: bila sebuah event yang masih hidup dan sebuah
	// tombstone sama-sama cocok, menyerap bukti ke dalam tombstone akan mencabutnya
	// dari event yang justru masih dapat mengambil keputusan. §4.3 menyebut
	// "beberapa event TERBUKA" dan urutan ini yang membuatnya benar.
	for _, cand := range [][]*Event{open, tombstones} {
		if len(cand) == 0 {
			continue
		}
		ordered := make([]*Event, len(cand))
		copy(ordered, cand)
		sort.Slice(ordered, func(i, j int) bool {
			di := in.OnsetTS - ordered[i].OriginTS
			if di < 0 {
				di = -di
			}
			dj := in.OnsetTS - ordered[j].OriginTS
			if dj < 0 {
				dj = -dj
			}
			if di != dj {
				return di < dj
			}
			return ordered[i].ID < ordered[j].ID
		})
		split := false
		for _, e := range ordered {
			if e.isTerminal() {
				return e, false
			}
			if t.isSecondEpisodeLocked(e, in) {
				// Episode kedua di node yang sudah menyumbang: diskriminator terkuat
				// yang dapat dihasilkan fleet ini (§6.6). Jangan menempel ke event ini,
				// tetapi tetap periksa kandidat terbuka lain sebelum membelah.
				split = true
				continue
			}
			if t.wouldExceedDiameterLocked(e, in) {
				t.counters.diameterRejections++
				continue
			}
			return e, false
		}
		if split {
			return nil, true
		}
	}
	return nil, false
}

// candidatesLocked menyelidiki lingkungan sel lookup di sekitar observasi kali
// TIGA ember onset — b-1, b, b+1.
//
// Lebar lingkungannya DITURUNKAN, bukan dipatok. Bentuk 3x3 yang lama menutupi
// AttachRadiusKm hanya selama LookupCellDeg * KmPerDegree * cos(lat) >= radius,
// yang berhenti berlaku di |lat| ~= 41,5°: di atas itu sebuah event yang benar
// berada di dalam radius attach dapat berada di luar lingkungan yang diselidiki,
// tidak pernah diperiksa matches(), dan menjadi event_id KEDUA — PEMBELAHAN,
// dua alert untuk satu gempa, atau dua belahan yang keduanya gagal mencapai
// kuorum sehingga TIDAK ADA alert sama sekali. Lebar kini dihitung dari lintang
// observasi itu sendiri (probeSpan), sehingga invarian I-COV berlaku di setiap
// lintang. Di bawah 41,5° kedua lebar tetap 1 dan lingkungan yang diselidiki
// IDENTIK dengan 3x3 yang lama.
//
// Sumbu bujur DILIPAT (wrapCellX): sel bujur adalah lingkaran, dan probe yang
// tidak melipat memperlakukan 179,9° dan -179,9° sebagai 600 sel berjauhan
// meski keduanya bertetangga.
//
// Tiga ember, bukan dua: buktinya di §4.3, dan dua ember mengandaikan jangkar
// sebuah event tidak pernah lebih baru dari onset yang sedang datang, yang gagal
// setiap kali observasi tak berurut menyeberangi batas ember. Kegagalannya juga
// PEMBELAHAN.
//
// Indeks hanya MENYEMPITKAN; matches() tetap satu-satunya penentu. Karena itu
// lingkungan yang terlalu lebar hanya biaya, bukan kesalahan: entri yang dibaca
// berlebih adalah kunci map yang kosong, karena indeks memegang paling banyak
// MaxOpen + MaxTombstones event apa pun lebarnya.
func (t *Tracker) candidatesLocked(in Input) (open, tombstones []*Event) {
	c := lookupCell(in.Lat, in.Lon)
	b := onsetBucket(in.OnsetTS, t.opt.CorrelationWindowMs)
	nx, ny, allLon := probeSpan(in.Lat, t.opt.AttachRadiusKm)

	seen := make(map[string]struct{})
	consider := func(k indexKey) {
		for id, e := range t.index[k] {
			if _, dup := seen[id]; dup {
				continue
			}
			seen[id] = struct{}{}
			if !matches(e, in.OnsetTS, in.Lat, in.Lon, t.opt.CorrelationWindowMs, t.opt.AttachRadiusKm) {
				continue
			}
			if e.isTerminal() {
				tombstones = append(tombstones, e)
			} else {
				open = append(open, e)
			}
		}
	}

	// Kasus polar (allLon): lingkaran radius attach memuat sebuah kutub, jadi
	// SETIAP bujur berada di dalamnya dan tidak ada bound bujur yang bermakna.
	// Ditangani eksplisit — seluruh cincin bujur diselidiki untuk setiap baris
	// lintang — alih-alih dibiarkan menjadi pembagian oleh cos(lat) yang menuju
	// nol. Lebarnya paling banyak 600 kunci per baris per ember, dan hanya di
	// dalam ~50 km dari kutub.
	xs := make([]int32, 0, 2*int(nx)+1)
	if allLon {
		half := lonCellCount / 2
		for x := -half; x < half; x++ {
			xs = append(xs, x)
		}
	} else {
		for dx := -nx; dx <= nx; dx++ {
			xs = append(xs, wrapCellX(c.X+dx))
		}
	}

	for dy := -ny; dy <= ny; dy++ {
		y := c.Y + dy
		for _, x := range xs {
			for db := int64(-1); db <= 1; db++ {
				consider(indexKey{cell: cellKey{X: x, Y: y}, bucket: b + db})
			}
		}
	}
	return open, tombstones
}

// bestMatch memilih kandidat dengan |onset - origin_ts| terkecil; seri diputus
// oleh urutan leksikografis event_id, sehingga hasilnya tidak pernah bergantung
// pada urutan iterasi map.
func bestMatch(cands []*Event, onsetTS int64) *Event {
	var best *Event
	var bestD int64
	for _, e := range cands {
		d := onsetTS - e.OriginTS
		if d < 0 {
			d = -d
		}
		switch {
		case best == nil, d < bestD, d == bestD && e.ID < best.ID:
			best, bestD = e, d
		}
	}
	return best
}

// isSecondEpisodeLocked menerapkan §6.5 aturan 1/4/5.
//
// Episode yang SAMA (obs_seq cocok) selalu sebuah revisi. Selain itu, onset di
// LUAR CorrelationWindowMs dari onset kontributor yang tercatat berarti node itu
// melaporkan guncangan kedua yang berbeda di lokasi yang diketahui. Untuk node v1
// obs_seq tidak ada di kedua sisi, jadi yang tersisa hanyalah uji jendela — tepat
// seperti §6.6 menyatakannya.
func (t *Tracker) isSecondEpisodeLocked(e *Event, in Input) bool {
	c, ok := e.Contributors[in.NodeID]
	if !ok {
		return false
	}
	if c.ObsSeq != nil && in.ObsSeq != nil && *c.ObsSeq == *in.ObsSeq {
		return false
	}
	d := in.OnsetTS - c.OnsetTS
	if d < 0 {
		d = -d
	}
	return d > t.opt.CorrelationWindowMs
}

// wouldExceedDiameterLocked menguji tutup diameter §6.4 SEBELUM kontributor
// dikomit: centroid berbobot PGA dapat melayang ke arah anggota ber-PGA tinggi dan
// menarik batas efektif bersamanya, jadi radius menempel saja tidak cukup.
func (t *Tracker) wouldExceedDiameterLocked(e *Event, in Input) bool {
	if t.opt.MaxEventDiameterKm <= 0 {
		return false
	}
	// An existing contributor's escalating FINAL phase must never split its own episode.
	if _, exists := e.Contributors[in.NodeID]; exists {
		return false
	}
	limit := t.opt.MaxEventDiameterKm / 2

	rs := e.readings()
	found := false
	for i := range rs {
		if rs[i].NodeID == in.NodeID {
			found = true
			if in.PGA > rs[i].PGA {
				rs[i].PGA = in.PGA
			}
			break
		}
	}
	if !found {
		rs = append(rs, consensus.Reading{
			NodeID: in.NodeID, Lat: in.Lat, Lon: in.Lon,
			PGA: in.PGA, TS: in.OnsetTS, LocationName: in.LocationName,
		})
	}

	c := consensus.WeightedCentroidGlobal(rs)
	for _, r := range rs {
		if consensus.HaversineKm(r.Lat, r.Lon, c.Lat, c.Lon) > limit {
			return true
		}
	}
	return false
}

// newEventLocked membuat event baru dan mendaftarkannya di indeks. Batas §15.4
// ditegakkan di sini, karena pembuatan adalah satu-satunya tempat map dapat
// bertumbuh: transisi yang dipaksakan olehnya ikut dikembalikan supaya ia juga
// sampai ke klien — dipaksa bukan berarti diam-diam.
func (t *Tracker) newEventLocked(in Input, now int64) (*Event, []Snapshot) {
	forced := t.enforceBoundsLocked(now)

	e := &Event{
		ID:             t.newID(),
		State:          StateDetected,
		OriginTS:       in.OnsetTS,
		OriginTSSource: in.OnsetSource,
		DecidedAt:      now,
		LastEvidenceTS: now,
		CreatedAt:      now,
		Contributors:   make(map[string]*Contributor, 4),
		minCells:       t.opt.MinIndependentCells,
		minSepKm:       t.opt.IndependenceCellKm,
	}
	t.upsertContributorLocked(e, in)
	t.events[e.ID] = e
	t.indexLocked(e, t.keyOf(e))
	t.counters.created++
	return e, forced
}

// upsertContributorLocked menerapkan §6.5 aturan 0-5 pada satu kontributor.
func (t *Tracker) upsertContributorLocked(e *Event, in Input) {
	c, ok := e.Contributors[in.NodeID]
	if !ok {
		e.Contributors[in.NodeID] = &Contributor{
			NodeID:        in.NodeID,
			Lat:           in.Lat,
			Lon:           in.Lon,
			LocationName:  in.LocationName,
			Cell:          independenceCell(in.Lat, in.Lon, t.opt.IndependenceCellKm),
			ObsSeq:        in.ObsSeq,
			Phase:         in.Phase,
			PeakPGA:       in.PGA,
			OnsetTS:       in.OnsetTS,
			OnsetSource:   in.OnsetSource,
			LastPublishTS: in.PublishTS,
			DetriggerTS:   in.DetriggerTS,
			Revisions:     1,
		}
		return
	}

	// PGA hanya boleh naik. Regresi fase (FINAL lalu PRELIM yang tertunda) adalah
	// kejadian normal — dedup verifier bekerja per fase — dan puncak yang menyusut
	// karenanya akan menurunkan intensitas yang sudah disiarkan.
	if in.PGA > c.PeakPGA {
		c.PeakPGA = in.PGA
	}
	if in.Phase == PhaseFinal {
		c.Phase = PhaseFinal
	}
	if in.ObsSeq != nil && (c.ObsSeq == nil || *in.ObsSeq > *c.ObsSeq) {
		c.ObsSeq = in.ObsSeq
	}
	if in.DetriggerTS != nil {
		c.DetriggerTS = in.DetriggerTS
	}
	if in.PublishTS > c.LastPublishTS {
		c.LastPublishTS = in.PublishTS
	}
	c.Revisions++
	// OnsetTS dan OnsetSource TIDAK disentuh: first-bound-wins (D29).
}
