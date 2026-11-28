// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package event

import (
	"encoding/json"
	"testing"

	"github.com/banana-pixel/quakealert/server/internal/store"
)

// pengAnalisis membangun baris ReplayObservation v2 setia pada apa yang setter
// ListObservationsForReplay kembalikan: kolom mentah, tanpa turunan apa pun.
//
// pub/recv adalah publish_ts/received_ts baris tersebut. attempt 0 artinya
// attempt_no sengaja dibiarkan NULL (kasus pelanggaran kontrak diuji).
// detrigger hanya diisi untuk FINAL (contract: PRELIM tanpa detrigger_ts).
func pengAnalisis(obsID int64, node, phase string, seq int64, pga float64,
	durMs, onset, pub, recv int64, attempt int16, detrigger bool) store.ReplayObservation {

	o := store.ReplayObservation{
		ObservationID: obsID,
		NodeID:        node,
		Phase:         phase,
		ProtoVer:      int16Peng(2),
		ObsSeq:        int64Peng(seq),
		PGAGal:        pga,
		DurMs:         durMs,
		PublishTS:     pub,
		ReceivedTS:    recv,
		OnsetTS:       int64Peng(onset),
		OnsetTSSource: OnsetSourceSensor,
		VerifyResult:  "OK",
	}
	if attempt >= 1 {
		o.AttemptNo = int16Peng(attempt)
	}
	if phase == PhaseFinal && detrigger {
		d := onset + durMs
		o.DetriggerTS = int64Peng(d)
	}
	return o
}

func int16Peng(v int16) *int16 { return &v }
func int64Peng(v int64) *int64 { return &v }

// onsetDasar dipakai seluruh kumpulan baris eksperimen: satu jendela kocok.
const onsetDasar int64 = 1723891233820

// Nilai menyusul contoh trigger.schema.json v2: PRELIM terbit sekitar
// onset+1300 (konfirmasi 300 ms + jendela 1000 ms), FINAL pada detrigger.

func TestAnalyzePrelimWalltimeCompleteEpisode(t *testing.T) {
	onset := onsetDasar
	rows := []store.ReplayObservation{
		pengAnalisis(1, "NODE-A", PhasePrelim, 1507330, 70.0, 1300, onset, onset+1300, onset+1400, 1, false),
		pengAnalisis(2, "NODE-A", PhaseFinal, 1507330, 280.0, 6000, onset, onset+6010, onset+6100, 1, true),
	}

	rep := AnalyzePrelimWalltime(rows, nil)

	if got := rep.Counts; got != (PrelimWalltimeCounts{
		RowsTotal: 2, RowsOK: 2, Episodes: 1, EpisodesComplete: 1,
	}) {
		t.Fatalf("counts = %+v, harusnya persis itu", got)
	}

	e := rep.Episodes[0]
	if !e.Complete || e.FinalOnly || e.PrelimOnly {
		t.Errorf("klasifikasi episode salah: %+v", e)
	}
	if e.OnsetTS != onset || e.OnsetTSSource != OnsetSourceSensor || !e.OnsetConsistent {
		t.Errorf("onset salah: ts=%d source=%q konsisten=%v", e.OnsetTS, e.OnsetTSSource, e.OnsetConsistent)
	}

	// dur dan gain: 6000 - 1300 = 4700, jam sensor keduanya.
	if e.SensorGainMs == nil || *e.SensorGainMs != 4700 {
		t.Errorf("SensorGainMs = %v, harusnya 4700", e.SensorGainMs)
	}
	// growth = 280/70.
	if e.GrowthRatio == nil || *e.GrowthRatio != 4.0 {
		t.Errorf("GrowthRatio = %v, harusnya 4.0", e.GrowthRatio)
	}
	// transport: recv - pub (campur jam, tapi di uji nilainya pasti).
	if *e.PrelimTransportMs != 100 || *e.FinalTransportMs != 90 {
		t.Errorf("transport PRELIM=%v FINAL=%v, harusnya 100 & 90", e.PrelimTransportMs, e.FinalTransportMs)
	}
	// prov-lead = recv(final) - recv(prelim) = 6100 - 1400 = 4700 (campur jam).
	if e.ServerProvisionalLeadMs == nil || *e.ServerProvisionalLeadMs != 4700 {
		t.Errorf("ServerProvisionalLeadMs = %v, harusnya 4700", e.ServerProvisionalLeadMs)
	}

	// Bar 60: PRELIM 70 >= 60 -> fired-at-prelim. Bar 100: PRELIM 70 < 100
	// <= FINAL 280 -> final-only. Bar 140: idem.
	if len(e.Bars) != 3 {
		t.Fatalf("bars = %d, harusnya 3", len(e.Bars))
	}
	if !e.Bars[0].FiredAtPrelim || e.Bars[0].FiredFinalOnly || !e.Bars[0].Crossed {
		t.Errorf("bar 60 salah: %+v", e.Bars[0])
	}
	if e.Bars[1].FiredAtPrelim || !e.Bars[1].FiredFinalOnly || !e.Bars[1].Crossed {
		t.Errorf("bar 100 salah (70 < 100 <= 280): %+v", e.Bars[1])
	}
	if e.Bars[2].FiredAtPrelim || !e.Bars[2].FiredFinalOnly || !e.Bars[2].Crossed {
		t.Errorf("bar 140 salah: %+v", e.Bars[2])
	}
	if PrelimMarkOf(e.Bars[2]) != BarFiredFinalOnly {
		t.Errorf("penanda kolom bar 140 = %q, harusnya F", string(PrelimMarkOf(e.Bars[2])))
	}
}

func TestAnalyzePrelimWalltimeAggregates(t *testing.T) {
	// Tiga episode pada satu node, gain 1000/2000/3000, pga 30->60/90/120.
	onset := onsetDasar
	rows := make([]store.ReplayObservation, 0, 6)
	for _, cfg := range []struct{ pDur, fDur, pPga, fPga int64 }{
		{1300, 2300, 30, 60},  // gain 1000, growth 2
		{1300, 3300, 30, 90},  // gain 2000, growth 3
		{1300, 4300, 30, 120}, // gain 3000, growth 4
	} {
		o := onset + int64(len(rows))*10000
		rows = append(rows,
			pengAnalisis(int64(len(rows)+1), "NODE-B", PhasePrelim, 5000+int64(len(rows)/2), float64(cfg.pPga), cfg.pDur, o, o+cfg.pDur+10, o+cfg.pDur+20, 1, false),
			pengAnalisis(int64(len(rows)+1), "NODE-B", PhaseFinal, 5000+int64(len(rows)/2), float64(cfg.fPga), cfg.fDur, o, o+cfg.fDur+10, o+cfg.fDur+20, 1, true),
		)
	}

	rep := AnalyzePrelimWalltime(rows, nil)
	if rep.Counts.EpisodesComplete != 3 {
		t.Fatalf("episodes_complete = %d, harusnya 3", rep.Counts.EpisodesComplete)
	}

	check := func(name string, s PrelimNumStats, wantMin, wantP50, wantP95, wantMax float64) {
		t.Helper()
		if s.Observed != 3 {
			t.Fatalf("%s observed = %d, harusnya 3", name, s.Observed)
		}
		if *s.Min != wantMin || *s.P50 != wantP50 || *s.P95 != wantP95 || *s.Max != wantMax {
			t.Errorf("%s = min %v p50 %v p95 %v max %v, harusnya %v %v %v %v",
				name, *s.Min, *s.P50, *s.P95, *s.Max, wantMin, wantP50, wantP95, wantMax)
		}
		if len(s.Raw) != 3 {
			t.Errorf("%s raw panjang = %d, harusnya 3", name, len(s.Raw))
		}
	}
	check("gain", rep.SensorGainMs, 1000, 2000, 3000, 3000)
	check("growth", rep.GrowthRatio, 2, 3, 4, 4)

	// Inggest attempt-1: enam baris, semuanya recv-pub = 10.
	if rep.IngestLatencyMs.Observed != 6 || *rep.IngestLatencyMs.P50 != 10 {
		t.Errorf("ingest obs=%d p50=%v, harusnya 6 & 10", rep.IngestLatencyMs.Observed, rep.IngestLatencyMs.P50)
	}
}

func TestAnalyzePrelimWalltimeExclusionsAccounted(t *testing.T) {
	onset := onsetDasar
	peng := int64Peng
	rows := []store.ReplayObservation{
		// v1: tanpa proto_ver/obs_seq — tidak boleh dipasangkan.
		{ObservationID: 1, NodeID: "NODE-V1", Phase: PhaseFinal, PGAGal: 100, DurMs: 3000,
			PublishTS: onset + 3000, ReceivedTS: onset + 3100, VerifyResult: "OK"},
		// tidak terverifikasi.
		{ObservationID: 2, NodeID: "NODE-BAD", Phase: PhasePrelim, ProtoVer: int16Peng(2), ObsSeq: peng(9),
			PGAGal: 100, DurMs: 1300, PublishTS: onset, ReceivedTS: onset + 50, VerifyResult: "BAD_SIG"},
		// phase asing (defensive).
		{ObservationID: 3, NodeID: "NODE-B", Phase: "OTHER", ProtoVer: int16Peng(2), ObsSeq: peng(6),
			PGAGal: 10, DurMs: 100, PublishTS: onset, ReceivedTS: onset, VerifyResult: "OK"},
		// episode normal: PRELIM lalu FINAL.
		pengAnalisis(4, "NODE-C", PhasePrelim, 7, 50.0, 1300, onset, onset+1300, onset+1320, 1, false),
		pengAnalisis(5, "NODE-C", PhaseFinal, 7, 300.0, 5000, onset, onset+5010, onset+5050, 1, true),
		// pengulangan PRELIM — first-wins; baris ini juga attempt 2 dan TIDAK
		// bolos masuk seri ingest attempt-1.
		pengAnalisis(6, "NODE-C", PhasePrelim, 7, 51.0, 1300, onset, onset+2300, onset+2340, 2, false),
		// attempt_no NULL — dihitung, tidak disaring dari episode.
		pengAnalisis(7, "NODE-D", PhaseFinal, 8, 99.0, 4000, onset, onset+4000, onset+4080, 0, true),
	}

	rep := AnalyzePrelimWalltime(rows, nil)
	got := rep.Counts
	if got.RowsTotal != 7 {
		t.Errorf("RowsTotal = %d, harusnya 7", got.RowsTotal)
	}
	if got.RowsV1Legacy != 1 || got.RowsNotVerified != 1 || got.RowsOtherPhase != 1 {
		t.Errorf("eksklusi = v1 %d nv %d other %d, harusnya 1 1 1",
			got.RowsV1Legacy, got.RowsNotVerified, got.RowsOtherPhase)
	}
	if got.DuplicatePhaseRows != 1 {
		t.Errorf("DuplicatePhaseRows = %d, harusnya 1", got.DuplicatePhaseRows)
	}
	if got.RowsAttemptUnknown != 1 {
		t.Errorf("RowsAttemptUnknown = %d, harusnya 1", got.RowsAttemptUnknown)
	}
	if got.RowsRetriedTransport != 0 {
		// attempt 2 milik baris dobel digugurkan dedup lebih dahulu, sehingga
		// tidak mendaftar sebagai retry — itulah perilaku yang diharapkan.
		t.Errorf("RowsRetriedTransport = %d, harusnya 0 (dobel digugurkan dedup dulu)", got.RowsRetriedTransport)
	}
	if got.RowsOK != 3 {
		t.Errorf("RowsOK = %d, harusnya 3", got.RowsOK)
	}
	if got.Episodes != 2 || got.EpisodesComplete != 1 || got.EpisodesFinalOnly != 1 {
		t.Errorf("episode = %d cmp %d fonly %d, harusnya 2 1 1",
			got.Episodes, got.EpisodesComplete, got.EpisodesFinalOnly)
	}

	// Seri ingest attempt-1: baris 4 (20 ms), 5 (40 ms). Dobel baris 6 tidak
	// dihitung.
	if rep.IngestLatencyMs.Observed != 2 || len(rep.IngestLatencyMs.Raw) != 2 {
		t.Errorf("ingest = obs %d raw %v, harusnya 2 baris [20 40]", rep.IngestLatencyMs.Observed, rep.IngestLatencyMs.Raw)
	}
	if rep.IngestLatencyMs.Raw[0] != 20 || rep.IngestLatencyMs.Raw[1] != 40 {
		t.Errorf("ingest raw = %v, harusnya [20 40]", rep.IngestLatencyMs.Raw)
	}

	// Episode NODE-C: PRELIM pertama (PGA 50) dipakai first-wins; baris dobel
	// (PGA 51) tidak dipakai. Buatkan baris dobel setia menunggu diperiksa.
	if got := rep.Episodes[0]; got.NodeID != "NODE-C" || !got.Complete || *got.PrelimPga != 50.0 {
		t.Errorf("episode NODE-C salah: %+v", got)
	}
	// Ring bar HANYA untuk episode lengkap. NODE-C (prelim 50 < semua bar,
	// final 300 >= semua bar) masuk FiredFinalOnly pada ketiga bar; NODE-D
	// (final-only, PGA 99 >= bar 60) TIDAK boleh masuk ring apa pun.
	for _, s := range rep.Bars {
		if len(s.FiredAtPrelim) != 0 || len(s.FiredFinalOnly) != 1 ||
			s.FiredFinalOnly[0] != "NODE-C#7" {
			t.Errorf("bar %v = P %v F %v, harusnya P kosong dan hanya NODE-C#7 di F ",
				s.Bar, s.FiredAtPrelim, s.FiredFinalOnly)
		}
	}
}

func TestAnalyzePrelimWalltimeFinalOnlyAndPrelimOnly(t *testing.T) {
	onset := onsetDasar
	rows := []store.ReplayObservation{
		// FINAL tanpa PRELIM (hilang QoS0, tanpa broker-retry): PGA tinggi,
		// namun tidak boleh masuk ring bar.
		pengAnalisis(1, "NODE-E", PhaseFinal, 11, 500.0, 9000, onset, onset+9010, onset+9100, 1, true),
		// PRELIM tanpa FINAL (event tidak tertutup dalam window).
		pengAnalisis(2, "NODE-F", PhasePrelim, 12, 30.0, 1300, onset+50000, onset+501300, onset+501450, 1, false),
	}

	rep := AnalyzePrelimWalltime(rows, nil)
	if rep.Counts.Episodes != 2 || rep.Counts.EpisodesComplete != 0 ||
		rep.Counts.EpisodesFinalOnly != 1 || rep.Counts.EpisodesPrelimOnly != 1 {
		t.Fatalf("counts = %+v, harusnya fonly 1 ponly 1", rep.Counts)
	}
	if !rep.Episodes[0].FinalOnly {
		t.Errorf("NODE-E harusnya FinalOnly: %+v", rep.Episodes[0])
	}
	if !rep.Episodes[1].PrelimOnly {
		t.Errorf("NODE-F harusnya PrelimOnly: %+v", rep.Episodes[1])
	}

	// Seri metrik episode-lengkap kosong.
	if rep.ServerProvLeadMs.Observed != 0 || rep.SensorGainMs.Observed != 0 {
		t.Errorf("angka lengkap tidak boleh terisi tanpa episode lengkap: %+v %+v",
			rep.ServerProvLeadMs, rep.SensorGainMs)
	}
	// Ingest TETAP terisi dari kedua baris.
	if rep.IngestLatencyMs.Observed != 2 {
		t.Errorf("ingest obs = %d, harusnya 2", rep.IngestLatencyMs.Observed)
	}
	for _, s := range rep.Bars {
		if len(s.FiredAtPrelim) != 0 || len(s.FiredFinalOnly) != 0 {
			t.Errorf("bar %v posisi %v/%v, harusnya kosong — tidak ada episode lengkap",
				s.Bar, s.FiredAtPrelim, s.FiredFinalOnly)
		}
	}
}

func TestAnalyzePrelimWalltimeBarBoundary(t *testing.T) {
	// PRELIM tepat == bar: >= artinya fired-at-prelim (setia pada perbandingan
	// '< floor' yang menolak di gate admin).
	onset := onsetDasar
	rows := []store.ReplayObservation{
		pengAnalisis(1, "NODE-G", PhasePrelim, 21, 60.0, 1300, onset, onset+1300, onset+1320, 1, false),
		pengAnalisis(2, "NODE-G", PhaseFinal, 21, 60.0, 1300, onset, onset+1310, onset+1340, 1, true),
	}
	rep := AnalyzePrelimWalltime(rows, []float64{140, 60}) // input tak terurut: diurutkan [60,140]
	if rep.Bars[0].Bar != 60 || rep.Bars[1].Bar != 140 {
		t.Fatalf("bar tidak terurut: %v %v", rep.Bars[0].Bar, rep.Bars[1].Bar)
	}
	b60 := rep.Episodes[0].Bars[0]
	if !b60.FiredAtPrelim || b60.FiredFinalOnly || !b60.Crossed {
		t.Errorf("bar 60 pada PGA 60/60: %+v, harusnya P", b60)
	}
	// Gain = 0: event ditutup saat jendela belum selesai (dur sama).
	if *rep.Episodes[0].SensorGainMs != 0 {
		t.Errorf("gain = %v, harusnya 0", *rep.Episodes[0].SensorGainMs)
	}
	if *rep.Episodes[0].ServerProvisionalLeadMs != 1340-1320 {
		t.Errorf("prov-lead = %v, harusnya 20", *rep.Episodes[0].ServerProvisionalLeadMs)
	}
}

// Pengujian marshal JSON: seluruh bukti akan diarsipkan sebagai JSON, jadi
// seluruh tipe di dalamnya wajib banget marshal tanpa error.
func TestAnalyzePrelimWalltimeMarshals(t *testing.T) {
	onset := onsetDasar
	rows := []store.ReplayObservation{
		pengAnalisis(1, "NODE-J", PhasePrelim, 41, 70.0, 1300, onset, onset+1300, onset+1320, 1, false),
		pengAnalisis(2, "NODE-J", PhaseFinal, 41, 280.0, 6000, onset, onset+6010, onset+6100, 1, true),
		// final-only: diklarifikasi di episode; tetap marshal.
		pengAnalisis(3, "NODE-K", PhaseFinal, 42, 99.0, 4000, onset, onset+4010, onset+4080, 1, true),
		// v1-legacy: tidak masuk episode; ikut menghitung.
		{ObservationID: 4, NodeID: "NODE-V", Phase: PhaseFinal, PGAGal: 10, DurMs: 900,
			PublishTS: onset, ReceivedTS: onset, VerifyResult: "OK"},
	}
	rep := AnalyzePrelimWalltime(rows, nil)

	b, err := json.Marshal(rep)
	if err != nil {
		t.Fatalf("marshal report: %v", err)
	}
	// Top-level fieldnya harus ada — 'counts' adalah akuntansi yang tak boleh
	// hilang dari arsip byutik.
	var probe struct {
		Counts   json.RawMessage `json:"counts"`
		Episodes json.RawMessage `json:"episodes"`
		Bars     json.RawMessage `json:"bars"`
		Caveats  []string        `json:"caveats"`
	}
	if err := json.Unmarshal(b, &probe); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if len(probe.Caveats) == 0 || probe.Counts == nil || probe.Episodes == nil || probe.Bars == nil {
		t.Errorf("bidang top-level hilang dari JSON: %+v", probe)
	}
}

func TestAnalyzePrelimWalltimeOnsetInconsistent(t *testing.T) {
	onset := onsetDasar
	rows := []store.ReplayObservation{
		pengAnalisis(1, "NODE-H", PhasePrelim, 31, 70.0, 1300, onset, onset+1300, onset+1320, 1, false),
		// FINAL membawa onset berbeda: cacat data; wajib dicatat, bukan dipilih.
		pengAnalisis(2, "NODE-H", PhaseFinal, 31, 280.0, 6000, onset+500, onset+6010, onset+6100, 1, true),
	}
	rep := AnalyzePrelimWalltime(rows, nil)
	if !rep.Episodes[0].Complete {
		t.Fatalf("episode harusnya tetap lengkap: %+v", rep.Episodes[0])
	}
	if rep.Episodes[0].OnsetConsistent || rep.Counts.OnsetInconsistent != 1 {
		t.Errorf("onset dua baris yang berbeda wajib ditangkap: konsisten=%v, count=%d",
			rep.Episodes[0].OnsetConsistent, rep.Counts.OnsetInconsistent)
	}
}
