# prelim-walltime — demo FIXTUR SINTETIS (Bukan data produksi)

Tanggal arsip : 2026-10-18
Alat          : `server/scripts/prelim_walltime.go` (tag `//go:build ignore`,
                logika murni di `server/internal/event/prelim_walltime.go`,
                diuji CI `server/internal/event/prelim_walltime_test.go`)
Klasifikasi   : RESEARCH_READ_ONLY — riset HANYA-BACA, tanpa keputusan (S1, S6)

## Apa ini

Bukti bahwa jalur basis data alat dinding-waktu PRELIM/FINAL berjalan ujung-ke-ujung
lewat jalur baca produksi yang sama (`store.New` + `store.ListObservationsForReplay`
pada `server/internal/store/event_lifecycle.go`), dijalankan pada Postgres lokal
dengan data FIXTUR SINTETIS.

**SANGGAHAN**: angka di arsip ini adalah data buatan untuk demonstrasi jalur,
BUKAN pengukuran armada. Tidak ada klaim kinetik apa pun boleh dikutip dari sini.
Laporan produksi menunggu operator menjalankan alat yang sama pada ledger VPS
lihat bagian "Menjalankan atas data asli" di bawah.

## Isi

- `seed-synthetic-fixture.sql`  — 12 baris observasi sintetis yang disisipkan
  persis: 4 episode lengkap (A/B/C/D memotong bar berbeda: PPP / PFF / FFF / ...),
  1 final-only (E, PGA 500 tanpa PRELIM), 1 prelim-only (F), 1 v1 legacy,
  1 gagal verifikasi (BAD_SIG).
- `demo-run-synthetic.stdout.txt` — keluaran lengkap alat di atas fixtur.
- `demo-synthetic.evidence.json` — arsip bukti maskinel (`schema_version: 1`,
  `evidence_class: RESEARCH_READ_ONLY`, himpunan bar `[60,100,140]`, laporan
  lengkap episode + statistik).
- `SHA256SUMS.txt` — ceksum tiga berkas di atas.

Hasil demonstrasi yang diharapkan (dan terpicu oleh fixtur): agg statistik
(pDur 1300 tetap; gain min 700 p50 3600 max 6780; prov-lead min 700 p50 3605
max 6775; ingest attempt-1 n=10 p50 30 p95 95) dan ring bar
`bar 60: P 2 [A B] | F 1 [C]`, `bar 100: P 1 [A] | F 2 [B C]`,
`bar 140: P 1 [A] | F 2 [B C]`.

## Menjalankan ulang demo (lokal, menulis hanya ke DB buangan)

```bash
mkdir -p /tmp/qademo && cp contracts/db/migrations/*.up.sql /tmp/qademo/
sudo -u postgres createdb prelimdemo
for f in /tmp/qademo/*.up.sql; do sudo -u postgres psql -d prelimdemo -f "$f"; done
sudo -u postgres psql -c "create role prelimdemo login password 'prelimdemo123'"
sudo -u postgres psql -d prelimdemo -c "grant all on schema public, all tables/sequences to prelimdemo"
PGPASSWORD=prelimdemo123 psql -h localhost -U prelimdemo -d prelimdemo \
  -f docs/evidence/prelim-walltime/2026-10-18-synthetic-fixture-demo/seed-synthetic-fixture.sql
cd server && FROM_TS=1723890000000 TO_TS=1723893000000 \
  DATABASE_URL="postgres://prelimdemo:prelimdemo123@localhost:5432/prelimdemo?sslmode=disable" \
  JSON_OUT=/tmp/prelimdemo.evidence.json go run scripts/prelim_walltime.go
# buang DB setelah selesai: sudo -u postgres dropdb prelimdemo && drop role
```

## Menjalankan atas data asli (tugas OPERATOR, bukan asisten)

Alat hanya-baca; satu kueri `SELECT` ledger. Di VPS produksi:

```bash
FROM_TS=<ms-awal> TO_TS=<ms-akhir> \
  DATABASE_URL="<dsn produksi>" JSON_OUT=/root/prelim_walltime_<jendela>.json \
  ./server/scripts/prelim_walltime.go   # atau: go run scripts/prelim_walltime.go
```

- Verifikasi sendiri jendela: `min(received_ts) / max(received_ts)` ledger.
- Arsipkan `JSON_OUT` plus `sha256sum` berkas itu dan stdout ujung-ke-ujung
  ke `docs/evidence/prelim-walltime/<tanggal>-<sumber>/` lalu referensikan dari
  `docs/planning/admin-node-threshold/12-prelim-early-warning-research.md`.
- Jendela ARP harus mengandung gempa tercatat (doc 12 missing #2 monitor) —
  pilih jendela yang memuat eventiograf terisi, bukan jam sunyi.

## Batas pengukuran (bacakan sebelum mengutip angka mana pun)

1. `dur_ms` = jam sensor konsisten dari akhir-ke-akhir; selisih
   `received-publish` = campur jam node + server (skew NTP ikut).
2. Dua ujung per episode: instan persis memotong bar TIDAK terpulihkan (F-04) —
   yang terukur hanya jendela P (`bar terlewati di jendela PRELIM`, ~1 s pertama)
   vs F (setelahnya).
3. Denominator bisa setipis SATU episode (S5/S9): persentil = deskripsi baris
   yang ada, bukan laju; jangan klaim false-positive / detection rate dari sini.
4. `FinalOnly` = jalur QoS0 bisa menggugurkan PRELIM (tanpa PRELIM tidak ada
   provisional). `PrelimOnly` = provisional akan terpuruk tanpa penarikan.
