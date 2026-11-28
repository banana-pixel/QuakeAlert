// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

// Analisis dinding-waktu PRELIM/FINAL (riset HANYA-BACA; pemenuhan parsial
// "missing measurements" #2, #3, #4 dalam
// docs/planning/admin-node-threshold/12-prelim-early-warning-research.md).
//
// Firmware v2 menerbitkan TEPAT DUA publikasi per event, keduanya memakai
// obs_seq yang sama dan dibedakan hanya oleh phase (contracts/mqtt/
// trigger.schema.json). Keduanya sudah tersimpan di ledger. Jadi pertanyaan
// timing kandidat PROVISIONAL (arsitektur E2, doc 12 §183) dapat dijawab
// dari baris yang ADA — tanpa OTA, tanpa kontrak baru, tanpa keputusan:
//
//	PRELIM.dur_ms = onset -> publish PRELIM menurut JAM SENSOR
//	                (~1.3 s: konfirmasi 300 ms + jendela 1000 ms, D-039)
//	FINAL.dur_ms  = onset -> penutup event menurut JAM SENSOR
//	                (detrigger atau cap 60 s)
//	received - publish = transport + skew: jam sensor node dan jam server
//	                     BERCAMPUR — bukan pengukuran bersih.
//
// Pertanyaan yang dijawab: pada bar kandidat mana PRELIM sudah cukup untuk
// memicu peringatan, dan seberapa dini ia akan tiba di server dibandingkan
// publikasi FINAL yang menggerakkan peringatan lokal hari ini.
//
// Empat batas kejujuran yang membentuk struct:
//
//  1. HANYA-BACA. Fungsi murni atas baris ledger; tidak menyentuh jalur
//     keputusan produksi dan tidak boleh dipanggil darinya (S1, S6).
//
//  2. DUA UJUNG, TANPA INSTAN TENGAH. Kurva PGA intra-event TIDAK terekam
//     (F-04): instan persis saat memotong 60/100/140 gal tidak dapat
//     dipulihkan. Yang diketahui hanya jendela mana yang melintasi bar
//     (jendela PRELIM, atau setelahnya). Pemenuhan penuh #4 butuh
//     instrumen firmware yang diusulkan pada paket keputusan — di luar
//     berkas ini.
//
//  3. DUA JAM. dur_ms konsisten pada jam sensor; menerima delta
//     received-publish berarti mencampur jam node dan server (skew NTP
//     ikut masuk). Keduanya dilaporkan TERPISAH dan Caveats menyebutnya
//     eksplisit — tidak pernah dijumlahkan sebagai satu "latensi" yang
//     diklaim pengukuran bersih.
//
//  4. POPULASI RENYAH. Denominator bisa setipis SATU episode (S5, S9).
//     Setiap persentil di sini adalah deskripsi baris yang ada, BUKAN laju
//     keberhasilan/kegagalan; seluruh nilai mentah dibawa keluar supaya
//     singularitas di belakang tiap persentil kelihatan.
package event

import (
	"fmt"
	"sort"

	"github.com/banana-pixel/quakealert/server/internal/store"
)

// DefaultPrelimBars adalah bar kandidat yang disapu: 60 (lantai FINAL yang
// berlaku hari ini, D-038 — kolom kontrol), 100, dan 140 (lantai D-007).
var DefaultPrelimBars = []float64{60, 100, 140}

// Penanda bar per episode, untuk tabel biner ala admin_floor_sweep.
const (
	BarFiredAtPrelim  = 'P' // PRELIM >= bar: provisional terbang lebih dini
	BarFiredFinalOnly = 'F' // bar terlewati hanya setelah jendela PRELIM
	BarNever          = '.' // FINAL pun di bawah bar
)

// PrelimBarCross adalah lintasan SATU bar pada SATU episode lengkap.
type PrelimBarCross struct {
	Bar float64 `json:"bar"`
	// FiredAtPrelim: PRELIM ada DAN PGA-nya >= bar — provisional pada bar ini
	// akan MEMBANGUNKAN audiens pada jendela PRELIM.
	FiredAtPrelim bool `json:"fired_at_prelim"`
	// FiredFinalOnly: bar terlewati HANYA setelah jendela PRELIM
	// (FINAL >= bar > PRELIM) — provisional pada bar ini tidak lebih awal
	// daripada FINAL pada episode ini.
	FiredFinalOnly bool `json:"fired_final_only"`
	// Crossed: FINAL >= bar, jalur mana pun. false berarti episode ini tidak
	// pernah menyentuh bar.
	Crossed bool `json:"crossed"`
}

// PrelimEpisodeReport adalah satu episode (satu event firmware), diberikan
// sebagai pasangan PRELIM/FINAL berbagi obs_seq, atau eksesifnya (salah satu
// kaki hilang).
type PrelimEpisodeReport struct {
	NodeID string `json:"node_id"`
	ObsSeq int64  `json:"obs_seq"`

	Complete bool `json:"complete"`
	// FinalOnly: FINAL tiba TANPA PRELIM (hilang di jalan, QoS0 tanpa
	// broker-retry). Tanpa PRELIM, jalur PROVISIONAL tidak ada sama sekali —
	// skema provisional pada bar mana pun gagal diam untuk episode ini.
	// DIHITUNG, bukan diluruskan.
	FinalOnly bool `json:"final_only"`
	// PrelimOnly: PRELIM tiba, FINAL tidak — jendela kueri berakhir sebelum
	// event menutup, atau FINAL yang mati di jalan. Di sini hanya DIHITUNG:
	// provisional versi episode ini akan terbang tanpa penarikan sepanjang
	// window; kelakuan tarik-kembali menjadi tugas paket keputusan (doc 12
	// Q3), bukan berkas ini.
	PrelimOnly bool `json:"prelim_only"`

	OnsetTS         int64  `json:"onset_ts"`
	OnsetTSSource   string `json:"onset_ts_source,omitempty"`
	OnsetConsistent bool   `json:"onset_consistent"`

	PrelimReceivedTS *int64   `json:"prelim_received_ts,omitempty"`
	FinalReceivedTS  *int64   `json:"final_received_ts,omitempty"`
	PrelimDurMs      *int64   `json:"prelim_dur_ms,omitempty"`
	FinalDurMs       *int64   `json:"final_dur_ms,omitempty"`
	PrelimPga        *float64 `json:"prelim_pga,omitempty"`
	FinalPga         *float64 `json:"final_pga,omitempty"`

	// SensorGainMs = FINAL.dur_ms - PRELIM.dur_ms — dua durasi pada JAM SENSOR
	// yang sama, jadi metrik paling bersih di laporan ini.
	SensorGainMs *int64 `json:"sensor_gain_ms,omitempty"`
	// GrowthRatio = FINAL.pga / PRELIM.pga — berapa bagian puncak yang sudah
	// diketahui di jendela ~1 s pertama (doc 16: median 7% -> 49% pada +2 s).
	GrowthRatio *float64 `json:"growth_ratio,omitempty"`

	// Keduanya mengcampur jam node & server; dibaca bersama Caveats, bukan
	// sebagai latensi transport bersih.
	PrelimTransportMs *int64 `json:"prelim_transport_ms,omitempty"`
	FinalTransportMs  *int64 `json:"final_transport_ms,omitempty"`
	// ServerProvisionalLeadMs = received(FINAL) - received(PRELIM): seberapa
	// dini sebuah provisional SUDAH TIBA DI SERVER dibandingkan publikasi
	// FINAL yang menggerakkan peringatan lokal hari ini.
	ServerProvisionalLeadMs *int64 `json:"server_provisional_lead_ms,omitempty"`

	Bars []PrelimBarCross `json:"bars,omitempty"`
}

// PrelimNumStats adalah ringkasan numerik dengan SELURUH nilai mentahnya.
type PrelimNumStats struct {
	Observed int       `json:"observed"`
	Min      *float64  `json:"min,omitempty"`
	P50      *float64  `json:"p50,omitempty"`
	P95      *float64  `json:"p95,omitempty"`
	Max      *float64  `json:"max,omitempty"`
	Raw      []float64 `json:"raw,omitempty"`
}

// PrelimBarSummary mengagregasi lintasan bar lintas episode-lengkap.
type PrelimBarSummary struct {
	Bar float64 `json:"bar"`
	// FiredAtPrelim: kunci "node#seq" episode yang provisional pada bar ini
	// akan bangun pada jendela PRELIM.
	FiredAtPrelim []string `json:"fired_at_prelim"`
	// FiredFinalOnly: kunci episode yang bar baru terlewati SETELAH jendela
	// PRELIM — provisional pada bar ini tidak membawa keuntungan waktu.
	FiredFinalOnly []string `json:"fired_final_only"`
}

// PrelimWalltimeCounts adalah akuntansi eksklusi: setiap baris yang tidak
// masuk harus kelihatan jalur mana yang menahannya — bukan hilang diam-diam.
type PrelimWalltimeCounts struct {
	RowsTotal int `json:"rows_total"`
	// RowsOK: verify_result 'OK', v2, phase PRELIM/FINAL — masuk pairing.
	RowsOK int `json:"rows_ok"`
	// RowsNotVerified: verify_result != 'OK'. verify_result mencatat
	// otentikasi saja (ingest/verifier.go), bukan menyalahkan sensor.
	RowsNotVerified int `json:"rows_not_verified"`
	// RowsV1Legacy: v1 (tanpa proto_ver/obs_seq). Onset-nya hanya batas atas
	// dan phase-nya selalu FINAL — TIDAK boleh dipasangkan dengan v2.
	RowsV1Legacy int `json:"rows_v1_legacy"`
	// RowsOtherPhase: v2 tapi phase di luar {PRELIM, FINAL}; wajib 0, dihitung
	// defensively.
	RowsOtherPhase int `json:"rows_other_phase"`
	// RowsAttemptUnknown: attempt_no NULL pada baris v2 (pelanggaran kontrak).
	RowsAttemptUnknown int `json:"rows_attempt_unknown"`
	// RowsRetriedTransport: OK-v2 dengan attempt_no > 1 — verifier wajib
	// mendedup (node, obs_seq, phase) SEBELUM ledger, jadi wajib 0.
	RowsRetriedTransport int `json:"rows_retried_transport"`
	// DuplicatePhaseRows: pengulangan (node, seq, phase); baris pertama dipakai,
	// sisanya dihitung di sini.
	DuplicatePhaseRows int `json:"duplicate_phase_rows"`

	Episodes           int `json:"episodes"`
	EpisodesComplete   int `json:"episodes_complete"`
	EpisodesFinalOnly  int `json:"episodes_final_only"`
	EpisodesPrelimOnly int `json:"episodes_prelim_only"`
	// OnsetInconsistent: PRELIM dan FINAL membawa onset_ts berbeda — cacat
	// data yang wajibnya tidak pernah terjadi (flag per-episode juga ada).
	OnsetInconsistent int `json:"onset_inconsistent"`
}

// PrelimWalltimeReport adalah seluruh hasil analisis. Marshal ke JSON boleh
// langsung membawa seluruh report ke arsip bukti.
type PrelimWalltimeReport struct {
	Counts PrelimWalltimeCounts `json:"counts"`

	Episodes []PrelimEpisodeReport `json:"episodes"`

	// Tujuh seri pertama diagregasi atas episode-lengkap SAJA:
	PrelimDurMs       PrelimNumStats `json:"prelim_dur_ms"`
	FinalDurMs        PrelimNumStats `json:"final_dur_ms"`
	SensorGainMs      PrelimNumStats `json:"sensor_gain_ms"`
	PrelimTransportMs PrelimNumStats `json:"prelim_transport_ms"`
	FinalTransportMs  PrelimNumStats `json:"final_transport_ms"`
	ServerProvLeadMs  PrelimNumStats `json:"server_provisional_lead_ms"`
	GrowthRatio       PrelimNumStats `json:"growth_ratio"`

	// ...dan satu seri atas SEMUA baris OK-v2 attempt=1, episode lengkap atau
	// tidak — inilah jawaban missing measurement #3:
	IngestLatencyMs PrelimNumStats `json:"ingest_latency_attempt1_ms"`

	Bars []PrelimBarSummary `json:"bars"`

	Caveats []string `json:"caveats"`
}

// AnalyzePrelimWalltime menganalisis baris ledger READ-ONLY. obs boleh apa
// adanya; urutan episode internal mengikuti urutan kanonik masukan. bars
// kosong berarti DefaultPrelimBars. Tidak ada efek samping selain alokasi.
func AnalyzePrelimWalltime(obs []store.ReplayObservation, bars []float64) *PrelimWalltimeReport {
	if len(bars) == 0 {
		bars = DefaultPrelimBars
	}
	sorted := append([]float64(nil), bars...)
	sort.Float64s(sorted)
	// Dedupe bar: 60,60,100 tidak boleh menggandakan kolom.
	bars = sorted[:0]
	for i, b := range sorted {
		if i == 0 || b != sorted[i-1] {
			bars = append(bars, b)
		}
	}

	c := &prelimAnalyzer{bars: bars, byKey: make(map[epKey]*epRowPair)}
	c.pairing(obs)
	return c.report()
}

// epKey adalah identitas episode: node_id + obs_seq — persis dedup key
// verifier (ingest/obsseq.go: node_id, obs_seq, phase) TANPA phase, supaya
// PRELIM dan FINAL berlabuh di satu kunci yang sama.
type epKey struct {
	node string
	seq  int64
}

// epRowPair menampung dua kaki satu episode.
type epRowPair struct {
	prelim, final *store.ReplayObservation
}

func epKString(k epKey) string { return fmt.Sprintf("%s#%d", k.node, k.seq) }

// prelimAnalyzer mengatur satu pemanggilan AnalyzePrelimWalltime.
type prelimAnalyzer struct {
	bars         []float64
	byKey        map[epKey]*epRowPair
	order        []epKey // urutan kanonik masukan; menahan determinisme.
	cnt          PrelimWalltimeCounts
	ingestSeries []int64
}

// pairing membaca observasi terurut kanonik sekali. First-wins: baris pertama
// kunci (node, seq, phase) dipakai; pengulangan hanya dihitung.
func (c *prelimAnalyzer) pairing(obs []store.ReplayObservation) {
	for i := range obs {
		row := &obs[i]
		c.cnt.RowsTotal++
		if row.VerifyResult != "OK" {
			c.cnt.RowsNotVerified++
			continue
		}
		if row.ObsSeq == nil || row.ProtoVer == nil {
			c.cnt.RowsV1Legacy++
			continue
		}
		if row.Phase != PhasePrelim && row.Phase != PhaseFinal {
			c.cnt.RowsOtherPhase++
			continue
		}

		key := epKey{node: row.NodeID, seq: *row.ObsSeq}
		pair := c.byKey[key]
		if pair == nil {
			pair = &epRowPair{}
			c.byKey[key] = pair
			c.order = append(c.order, key)
		}
		var slot **store.ReplayObservation
		if row.Phase == PhasePrelim {
			slot = &pair.prelim
		} else {
			slot = &pair.final
		}
		if *slot != nil {
			c.cnt.DuplicatePhaseRows++
			continue
		}
		*slot = row
		c.cnt.RowsOK++

		// Seri ingest attempt-1 (missing #3) — dihitung HANYA untuk baris yang
		// benar-benar masuk, tebasan dedup dilakukan dahulu. attempt_no > 1
		// seharusnya tepar oleh verifier; bilangan ini disajikan, bukan
		// disaring diam-diam.
		switch {
		case row.AttemptNo == nil:
			c.cnt.RowsAttemptUnknown++
		case *row.AttemptNo == 1:
			c.ingestSeries = append(c.ingestSeries, row.ReceivedTS-row.PublishTS)
		default:
			c.cnt.RowsRetriedTransport++
		}
	}

	c.cnt.Episodes = len(c.order)
	for _, key := range c.order {
		pair := c.byKey[key]
		switch {
		case pair.prelim != nil && pair.final != nil:
			c.cnt.EpisodesComplete++
		case pair.final != nil:
			c.cnt.EpisodesFinalOnly++
		default:
			c.cnt.EpisodesPrelimOnly++
		}
	}
}

// report membangun report lengkap dari pasangan yang telah dipasangkan.
func (c *prelimAnalyzer) report() *PrelimWalltimeReport {
	rep := &PrelimWalltimeReport{}
	rep.Episodes = make([]PrelimEpisodeReport, 0, len(c.order))

	prelimDurs, finalDurs, gains := intSeries{}, intSeries{}, intSeries{}
	prelimTr, finalTr, provLead := intSeries{}, intSeries{}, intSeries{}
	growths := floatSeries{}

	for _, key := range c.order {
		pair := c.byKey[key]
		rep.Episodes = append(rep.Episodes, c.episode(key, pair))
		if pair.prelim == nil || pair.final == nil {
			continue
		}
		p, f := pair.prelim, pair.final
		prelimDurs.add(p.DurMs)
		finalDurs.add(f.DurMs)
		gains.add(f.DurMs - p.DurMs)
		prelimTr.add(p.ReceivedTS - p.PublishTS)
		finalTr.add(f.ReceivedTS - f.PublishTS)
		provLead.add(f.ReceivedTS - p.ReceivedTS)
		if p.PGAGal > 0 {
			growths.add(f.PGAGal / p.PGAGal)
		}
	}

	rep.PrelimDurMs = prelimDurs.stats()
	rep.FinalDurMs = finalDurs.stats()
	rep.SensorGainMs = gains.stats()
	rep.PrelimTransportMs = prelimTr.stats()
	rep.FinalTransportMs = finalTr.stats()
	rep.ServerProvLeadMs = provLead.stats()
	rep.GrowthRatio = growths.stats()
	rep.IngestLatencyMs = (&intSeries{vals: c.ingestSeries}).stats()
	rep.Bars = c.barSummaries(rep.Episodes)
	rep.Caveats = prelWalltimeCaveats()
	// Counts disalin DI AKHIR: episode() menambah OnsetInconsistent saat
	// berjalan; salinan terlambat memastikan hasilnya termasuk.
	rep.Counts = c.cnt
	return rep
}

// barSummaries mengagregasi hasil bar per episode-lengkap. Episode final-only
// dan prelim-only tidak masuk ring: FinalOnly tak layak menerima provisional
// apa pun, dan PrelimOnly tetap menerima SEBELUM final — keduanya punya
// denominator sendiri di counts.
func (c *prelimAnalyzer) barSummaries(eps []PrelimEpisodeReport) []PrelimBarSummary {
	summaries := make([]PrelimBarSummary, 0, len(c.bars))
	for _, bar := range c.bars {
		s := PrelimBarSummary{Bar: bar}
		for _, e := range eps {
			for _, x := range e.Bars {
				if x.Bar != bar {
					continue
				}
				if x.FiredAtPrelim {
					s.FiredAtPrelim = append(s.FiredAtPrelim, epKString(epKey{e.NodeID, e.ObsSeq}))
				}
				if x.FiredFinalOnly {
					s.FiredFinalOnly = append(s.FiredFinalOnly, epKString(epKey{e.NodeID, e.ObsSeq}))
				}
			}
		}
		summaries = append(summaries, s)
	}
	return summaries
}

// episode membangun satu PrelimEpisodeReport dari pasangan baris.
func (c *prelimAnalyzer) episode(key epKey, pair *epRowPair) PrelimEpisodeReport {
	e := PrelimEpisodeReport{NodeID: key.node, ObsSeq: key.seq}
	complete := pair.prelim != nil && pair.final != nil
	e.Complete = complete
	e.FinalOnly = pair.prelim == nil && pair.final != nil
	e.PrelimOnly = pair.prelim != nil && pair.final == nil

	// Onset diambil dari baris mana pun yang ada; ketercapaian antar dua
	// baris ditandai lengkap.
	row := pair.prelim
	if row == nil {
		row = pair.final
	}
	e.OnsetTS = deref(row.OnsetTS)
	e.OnsetTSSource = row.OnsetTSSource
	if complete {
		a, b := deref(pair.prelim.OnsetTS), deref(pair.final.OnsetTS)
		e.OnsetConsistent = a == b
		if !e.OnsetConsistent {
			c.cnt.OnsetInconsistent++
		}
	} else {
		e.OnsetConsistent = true
	}

	if pair.prelim != nil {
		e.PrelimReceivedTS = &pair.prelim.ReceivedTS
		e.PrelimDurMs = &pair.prelim.DurMs
		e.PrelimPga = &pair.prelim.PGAGal
		t := pair.prelim.ReceivedTS - pair.prelim.PublishTS
		e.PrelimTransportMs = &t
	}
	if pair.final != nil {
		e.FinalReceivedTS = &pair.final.ReceivedTS
		e.FinalDurMs = &pair.final.DurMs
		e.FinalPga = &pair.final.PGAGal
		t := pair.final.ReceivedTS - pair.final.PublishTS
		e.FinalTransportMs = &t
	}
	if complete {
		g := pair.final.DurMs - pair.prelim.DurMs
		e.SensorGainMs = &g
		lead := pair.final.ReceivedTS - pair.prelim.ReceivedTS
		e.ServerProvisionalLeadMs = &lead
		if pair.prelim.PGAGal > 0 {
			r := pair.final.PGAGal / pair.prelim.PGAGal
			e.GrowthRatio = &r
		}
		// Bar hanya bermakna untuk episode lengkap — FinalOnly/PrelimOnly
		// tidak masuk ring bar (denominator masing-masing dihitung di counts).
		e.Bars = make([]PrelimBarCross, len(c.bars))
		for i, bar := range c.bars {
			atPrelim := pair.prelim.PGAGal >= bar
			e.Bars[i] = PrelimBarCross{
				Bar:            bar,
				FiredAtPrelim:  atPrelim,
				FiredFinalOnly: !atPrelim && pair.final.PGAGal >= bar,
				Crossed:        pair.final.PGAGal >= bar,
			}
		}
	}
	return e
}

func deref(p *int64) int64 {
	if p == nil {
		return 0
	}
	return *p
}

// intSeries mengumpulkan sampel int64 dan menumpahkannya menjadi PrelimNumStats.
type intSeries struct{ vals []int64 }

func (s *intSeries) add(v int64) { s.vals = append(s.vals, v) }

func (s *intSeries) stats() PrelimNumStats {
	if len(s.vals) == 0 {
		return PrelimNumStats{}
	}
	sorted := append([]int64(nil), s.vals...)
	sort.Slice(sorted, func(i, j int) bool { return sorted[i] < sorted[j] })
	out := PrelimNumStats{Observed: len(sorted), Raw: make([]float64, len(sorted))}
	for i, v := range sorted {
		out.Raw[i] = float64(v)
	}
	lo, hi := float64(sorted[0]), float64(sorted[len(sorted)-1])
	p50, p95 := float64(percentile(sorted, 50)), float64(percentile(sorted, 95))
	out.Min, out.P50, out.P95, out.Max = &lo, &p50, &p95, &hi
	return out
}

// floatSeries sama, untuk growth ratio (nilai pecahan).
type floatSeries struct{ vals []float64 }

func (s *floatSeries) add(v float64) { s.vals = append(s.vals, v) }

func (s *floatSeries) stats() PrelimNumStats {
	if len(s.vals) == 0 {
		return PrelimNumStats{}
	}
	sorted := append([]float64(nil), s.vals...)
	sort.Float64s(sorted)
	out := PrelimNumStats{Observed: len(sorted), Raw: append([]float64(nil), sorted...)}
	lo, hi := sorted[0], sorted[len(sorted)-1]
	p50, p95 := percentileFloat(sorted, 50), percentileFloat(sorted, 95)
	out.Min, out.P50, out.P95, out.Max = &lo, &p50, &p95, &hi
	return out
}

// percentileFloat = nearest-rank ala percentile() di latency.go, versi float.
func percentileFloat(sorted []float64, p int) float64 {
	if len(sorted) == 0 {
		return 0
	}
	rank := (p*len(sorted) + 99) / 100
	if rank < 1 {
		rank = 1
	}
	if rank > len(sorted) {
		rank = len(sorted)
	}
	return sorted[rank-1]
}

// prelWalltimeCaveats mengembalikan peringatan seluruh report; index 0 adalah
// batas riset — hal yang paling perlu dibaca dulu.
func prelWalltimeCaveats() []string {
	return []string{
		"RESEARCH ONLY. Tidak satu pun angka di berkas ini dipakai jalur " +
			"keputusan; gate, ambang, dan perilaku warning TIDAK berubah (S1, S6).",
		"DUA JAM. dur_ms konsisten pada jam sensor; selisih received-publish " +
			"mencampur jam node + server (skew NTP ikut). Angka transport dan " +
			"prov-lead bukan pengukuran transport bersih.",
		"DUA UJUNG per episode: instan persis memotong bar TIDAK terpulihkan " +
			"(F-04). Yang diketahui hanya jendela: P = bar terlewati di jendela " +
			"PRELIM (~1 s pertama), F = setelahnya.",
		"Denominator bisa setipis SATU episode (S5/S9). Persentil adalah " +
			"deskripsi baris yang ada, BUKAN laju; jangan klaim false-positive " +
			"atau detection-rate dari sini (doc 12 Q4 item 5).",
		"FinalOnly adalah evidence bahwa jalur QoS0 bisa menggugurkan PRELIM: " +
			"tanpa PRELIM, tidak ada provisional. PrelimOnly berarti provisional " +
			"akan terpuruk tanpa penarikan sepanjang window itu.",
	}
}

// PrelimMarkOf memetakan lintasan bar ke penanda kolom tabel skrip.
func PrelimMarkOf(c PrelimBarCross) rune {
	switch {
	case c.FiredAtPrelim:
		return BarFiredAtPrelim
	case c.FiredFinalOnly:
		return BarFiredFinalOnly
	default:
		return BarNever
	}
}
