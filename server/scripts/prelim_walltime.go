// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

//go:build ignore

// prelim_walltime.go — alat RISET OFFLINE (bukan produksi): membaca satu
// jendela ledger dan menjawab pertanyaan timing yang dibutuhkan doc 12:
//
//	#2  berapa dinding-waktu trigger -> PRELIM (PRELIM.dur_ms, jam sensor)
//	#3  bagaimana distribusi ingest (received - publish, attempt 1;
//	    peringatan campur jam — lihat Caveats laporan)
//	#4  (parsial) bar 60/100/140 melintasi jendela PRELIM atau SETELAHNYA
//	    per episode; PLUS seberapa dini sebuah provisional (E2) SUDAH tiba
//	    di server dibandingkan publikasi FINAL yang menggerakkan peringatan
//	    lokal hari ini.
//
// TIGA sifat yang menentukan bentuk berkas ini (disiplin sama dengan
// admin_floor_sweep.go):
//
//  1. HANYA-BACA. Satu SELECT lewat store (ListObservationsForReplay),
//     tidak ada satu pun INSERT/UPDATE/DELETE. Logika analisisnya hidup di
//     internal/event/prelim_walltime.go (fungsi murni, diuji CI), sehingga
//     jalur keputusan produksi tidak menyentuh dan tidak tersentuh (S1/S6).
//
//  2. TIDAK MENGKLAIM APAPUN. Ini SEGMENTASI baris, bukan keputusan. n bisa
//     setipis satu episode; persentil adalah deskripsi baris, bukan laju.
//     Bukti di bawah (hasil + SHA256) milik siapa pun yang menjalankan.
//
//  3. DUA JAM, DIBERITAHUKAN. dur_ms konsisten pada jam sensor; delta
//     received-publish mencampur jam node & server. Laporan membawa
//     Caveats; jangan membacanya sebagai latensi transport bersih.
//
// Pemakaian (mode DB, jendela nyata):
//
//	FROM_TS=17***** TO_TS=17***** \
//	DATABASE_URL="postgres://readonly@host/quakealert?sslmode=disable" \
//	go run scripts/prelim_walltime.go
//
// Opsional:
//
//	BARS="60,100,140"     — daftar bar kandidat (default = DefaultPrelimBars)
//	JSON_OUT=/tmp/x.json  — arsip bukti maskinel + SHA256 di stdout
//
// FROM_TS <= received_ts <= TO_TS (ms epoch UTC, kedua ujung tertutup).
package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"
	"runtime/debug"
	"strconv"
	"strings"
	"time"

	"github.com/banana-pixel/quakealert/server/internal/event"
	"github.com/banana-pixel/quakealert/server/internal/store"
)

type evidenceBundle struct {
	SchemaVersion int       `json:"schema_version"`
	EvidenceClass string    `json:"evidence_class"`
	Tool          string    `json:"tool"`
	GeneratedAt   int64     `json:"generated_at"`
	GitRevision   string    `json:"git_revision,omitempty"`
	FromTS        int64     `json:"from_ts"`
	ToTS          int64     `json:"to_ts"`
	Bars          []float64 `json:"bars"`
	Report        any       `json:"report"`
}

func main() {
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()

	fromTS := mustInt("FROM_TS")
	toTS := mustInt("TO_TS")
	if fromTS > toTS {
		die("FROM_TS (%d) > TO_TS (%d)", fromTS, toTS)
	}

	bars := parseBars()
	// Normalisasi SEBELUM analisis dan bukti: default tidak boleh terekam sebagai
	// null di JSON bukti — himpunan bar yang dipakai adalah bagian dari provenance.
	if len(bars) == 0 {
		bars = event.DefaultPrelimBars
	}

	dbURL := os.Getenv("DATABASE_URL")
	if dbURL == "" {
		dbURL = "postgres://quakealert:devpassword@localhost:5432/quakealert?sslmode=disable"
	}
	st, err := store.New(ctx, dbURL)
	if err != nil {
		die("koneksi basis data: %v", err)
	}
	defer st.Close()

	obs, err := st.ListObservationsForReplay(ctx, fromTS, toTS)
	if err != nil {
		die("baca sensor_observations: %v", err)
	}

	banner(fromTS, toTS, bars, len(obs))

	rep := event.AnalyzePrelimWalltime(obs, bars)
	printReport(rep)

	if out := os.Getenv("JSON_OUT"); out != "" {
		writeEvidence(out, evidenceBundle{
			SchemaVersion: 1,
			EvidenceClass: "RESEARCH_READ_ONLY",
			Tool:          "prelim_walltime",
			GeneratedAt:   time.Now().UTC().UnixMilli(),
			GitRevision:   gitRev(),
			FromTS:        fromTS,
			ToTS:          toTS,
			Bars:          bars,
			Report:        rep,
		})
	}

	if rep.Counts.Episodes == 0 {
		fmt.Println("\nTIDAK ADA episode v2 di jendela ini — tidak ada yang bisa dianalisis.")
		os.Exit(2)
	}
}

// parseBars membaca BARS=daftar koma; kosong mengembalikan nil dan main yang
// menormalkan ke DefaultPrelimBars, agar bukti JSON ikut mencatat himpunan bar.
func parseBars() []float64 {
	raw := os.Getenv("BARS")
	if strings.TrimSpace(raw) == "" {
		return nil
	}
	var bars []float64
	for _, part := range strings.Split(raw, ",") {
		part = strings.TrimSpace(part)
		if part == "" {
			continue
		}
		f, err := strconv.ParseFloat(part, 64)
		if err != nil {
			die("BARS=%q: %q bukan bilangan pecahan", raw, part)
		}
		bars = append(bars, f)
	}
	return bars
}

func banner(fromTS, toTS int64, bars []float64, nObs int) {
	fmt.Println("===========================================================================")
	fmt.Println("QuakeAlert — DINDING-WAKTU PRELIM/FINAL (RISET, HANYA-BACA, TANPA KEPUTUSAN)")
	fmt.Println("===========================================================================")
	fmt.Println("Logika analisis: internal/event/prelim_walltime.go (murni, diuji CI).")
	fmt.Println("Menjawab doc 12 missing #2 (trigger->PRELIM), #3 (ingest attempt-1),")
	fmt.Println("#4 parsial (bar lintas jendela PRELIM vs setelahnya, prov-lead vs FINAL).")
	fmt.Println("PERINGATAN jam: dur_ms = jam sensor; delta received/publish = campur jam.")
	fmt.Println("---------------------------------------------------------------------------")
	fmt.Printf("jendela   : %d .. %d  (%s .. %s UTC)\n", fromTS, toTS,
		time.UnixMilli(fromTS).UTC().Format(time.RFC3339), time.UnixMilli(toTS).UTC().Format(time.RFC3339))
	fmt.Printf("observasi : %d baris (window by received_ts)\n", nObs)
	if len(bars) == 0 { // unreachable; dipertahankan agar banner tetap benar bila dipanggil ulang
		fmt.Printf("bar       : default %v gal\n", event.DefaultPrelimBars)
	} else {
		fmt.Printf("bar       : %v gal\n", bars)
	}
	fmt.Println("===========================================================================")
}

// printReport mencetak tabel episode + agregat + ring bar + caveats.
func printReport(rep *event.PrelimWalltimeReport) {
	c := rep.Counts
	fmt.Printf("\ntotal %d baris | OK %d | v1 %d | tak-terverifikasi %d | phase lain %d | dobel %d | attempt? %d | attempt>1 %d\n",
		c.RowsTotal, c.RowsOK, c.RowsV1Legacy, c.RowsNotVerified, c.RowsOtherPhase,
		c.DuplicatePhaseRows, c.RowsAttemptUnknown, c.RowsRetriedTransport)
	fmt.Printf("episode %d: lengkap %d | final-only %d (PRELIM hilang — jalur provisional gagal diam) | prelim-only %d (FINAL tak tiba dalam window)\n",
		c.Episodes, c.EpisodesComplete, c.EpisodesFinalOnly, c.EpisodesPrelimOnly)
	if c.OnsetInconsistent != 0 {
		fmt.Printf("PERINGATAN: onset PRELIM != FINAL pada %d episode (cacat data)\n", c.OnsetInconsistent)
	}

	if len(rep.Episodes) == 0 {
		return
	}

	fmt.Printf("\n%-13s %-9s %-4s %10s %10s %6s %6s %6s %6s %6s  %s\n",
		"node", "obs_seq", "kaki", "prelimPGA", "finalPGA", "ratio", "pDur", "fDur", "gain", "plead", "bar")
	for _, e := range rep.Episodes {
		legs := "F "
		switch {
		case e.Complete:
			legs = "PF"
		case e.PrelimOnly:
			legs = "P "
		}
		var pPga, fPga, ratio, pDur, fDur, gain, lead string
		mark := []rune{}
		if e.PrelimPga != nil {
			pPga = fmt.Sprintf("%.3f", *e.PrelimPga)
		}
		if e.FinalPga != nil {
			fPga = fmt.Sprintf("%.3f", *e.FinalPga)
		}
		if e.GrowthRatio != nil {
			ratio = fmt.Sprintf("%.2f", *e.GrowthRatio)
		}
		if e.PrelimDurMs != nil {
			pDur = fmt.Sprintf("%d", *e.PrelimDurMs)
		}
		if e.FinalDurMs != nil {
			fDur = fmt.Sprintf("%d", *e.FinalDurMs)
		}
		if e.SensorGainMs != nil {
			gain = fmt.Sprintf("%d", *e.SensorGainMs)
		}
		if e.ServerProvisionalLeadMs != nil {
			lead = fmt.Sprintf("%d", *e.ServerProvisionalLeadMs)
		}
		if len(e.Bars) == len(rep.Bars) {
			for i := range e.Bars {
				mark = append(mark, event.PrelimMarkOf(e.Bars[i]))
			}
		} else {
			for range rep.Bars {
				mark = append(mark, '-')
			}
		}
		fmt.Printf("%-13s %-9d %-4s %10s %10s %6s %6s %6s %6s %6s  %s\n",
			e.NodeID, e.ObsSeq, legs, pPga, fPga, ratio, pDur, fDur, gain, lead, string(mark))
	}

	fmt.Println("\nkolom: pDur/fDur/gain/plead dalam ms; ratio = final/prelim.")
	fmt.Println("bar  : P = bar terlewati di jendela PRELIM (provisional lebih dini),")
	fmt.Println("       F = baru setelahnya (provisional tidak lebih awal), . = tidak pernah.")

	printStats("PRELIM.dur_ms  (sensor)", rep.PrelimDurMs)
	printStats("FINAL.dur_ms   (sensor)", rep.FinalDurMs)
	printStats("gain sensor    (F-P)   ", rep.SensorGainMs)
	printStats("prov-lead di server", rep.ServerProvLeadMs)
	printStats("transport PRELIM", rep.PrelimTransportMs)
	printStats("transport FINAL ", rep.FinalTransportMs)
	printStats("ingest attempt-1", rep.IngestLatencyMs)
	printStats("growth ", rep.GrowthRatio)

	for _, s := range rep.Bars {
		fmt.Printf("\nbar %.0f : terbang@PRELIM %d %v | hanya@FINAL %d %v\n",
			s.Bar, len(s.FiredAtPrelim), s.FiredAtPrelim, len(s.FiredFinalOnly), s.FiredFinalOnly)
	}

	fmt.Println("\n--- peringatan laporan ---")
	for i, cav := range rep.Caveats {
		fmt.Printf("%d. %s\n", i+1, cav)
	}
}

func printStats(label string, s event.PrelimNumStats) {
	if s.Observed == 0 {
		fmt.Printf("%-22s  (tanpa sampel)\n", label)
		return
	}
	fmt.Printf("%-22s  n=%-3d min %v p50 %v p95 %v max %v\n",
		label, s.Observed, fP(*s.Min), fP(*s.P50), fP(*s.P95), fP(*s.Max))
}

func fP(v float64) string { return strconv.FormatFloat(v, 'f', -1, 64) }

func writeEvidence(path string, b evidenceBundle) {
	data, err := json.MarshalIndent(b, "", "  ")
	if err != nil {
		die("marshal bukti: %v", err)
	}
	if err := os.WriteFile(path, data, 0o644); err != nil {
		die("tulis bukti %s: %v", path, err)
	}
	sum := sha256.Sum256(data)
	fmt.Fprintf(os.Stderr, "bukti JSON  : %s (%d byte)\nSHA256      : %s\n", path, len(data), hex.EncodeToString(sum[:]))
}

func gitRev() string {
	if info, ok := debug.ReadBuildInfo(); ok {
		for _, s := range info.Settings {
			if s.Key == "vcs.revision" {
				return s.Value
			}
		}
	}
	return ""
}

func mustInt(key string) int64 {
	v := os.Getenv(key)
	if v == "" {
		die("%s wajib diisi (ms epoch UTC)", key)
	}
	n, err := strconv.ParseInt(v, 10, 64)
	if err != nil {
		die("%s=%q bukan bilangan bulat", key, v)
	}
	return n
}

func die(format string, args ...any) {
	fmt.Fprintf(os.Stderr, "prelim_walltime: "+format+"\n", args...)
	os.Exit(1)
}
