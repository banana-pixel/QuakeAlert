// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package store

import (
	"context"
	"errors"
	"fmt"
	"strconv"
	"strings"
	"time"
)

// EarthquakeEvent adalah satu baris earthquake_events.
//
// Enam field terakhir adalah kolom lifecycle Fase 3 (migrasi 000008). Semuanya
// nol-value pada jalur Fase 2 yang masih memakai SaveEvent, dan itu benar: baris
// pra-Fase-3 memang tidak punya state, revisi, maupun waktu asal.
type EarthquakeEvent struct {
	EventID        string
	Status         string  // 'HAPPENING' | 'RESOLVED' — proyeksi dari EventState
	CentroidLat    float64 // estimated_centroid (BUKAN episenter)
	CentroidLon    float64
	LocationName   string
	MMIScale       string
	IntensityLabel string
	MaxPGA         float64 // gal (satuan kanonik)
	TriggeredNodes int
	StartedAtMs    int64 // ms epoch UTC

	// --- lifecycle Fase 3 (migrasi 000008) ---

	// EventState adalah state machine lima nilai; string kosong berarti "tidak
	// diketahui" dan ditulis sebagai NULL, sehingga baris pra-Fase-3 tetap
	// terbaca apa adanya.
	EventState           string
	Revision             int
	OriginTS             int64  // ms epoch; waktu TANAH BERGERAK, bukan waktu baris dibuat
	OriginTSSource       string // 'SENSOR' | 'PUBLISH_BOUND'
	IndependentCellCount int
	AlgoVer              string

	// LatestEvidence adalah evidence_summary dari baris event_state_log dengan
	// revisi tertinggi milik event ini. HANYA diisi oleh LoadOpenEvents, dan
	// tidak pernah ditulis: ia bukan kolom earthquake_events, melainkan bahan
	// rekonstruksi untuk Tracker.Reconcile (§15.3). nil berarti event tidak punya
	// baris state-log sama sekali — mungkin karena satuan persistensinya dibuang
	// (D30), mungkin karena barisnya berasal dari sebelum Fase 3.
	LatestEvidence []byte

	// LatestDecidedAt adalah decided_at dari baris event_state_log yang sama
	// (revisi tertinggi), ms epoch. HANYA diisi oleh LoadOpenEvents, dan ada
	// karena §15.3 langkah 3 butuh "waktu bukti terakhir" sementara
	// earthquake_events tidak menyimpan kolom seperti itu: transisi terakhirlah
	// satu-satunya jejak durable kapan event ini terakhir bergerak. Nol berarti
	// tidak ada baris log sama sekali, dan pemanggil yang memutuskan apa artinya
	// — Reconcile memakai StartedAtMs sebagai gantinya.
	LatestDecidedAt int64
}

// SaveEvent menyimpan event gempa ke earthquake_events dan mengembalikan
// event_id yang di-generate DB. estimated_centroid dibangun via ST_MakePoint
// (lon, lat) lalu di-cast ke GEOGRAPHY(4326).
func (s *Store) SaveEvent(ctx context.Context, e *EarthquakeEvent) (string, error) {
	const q = `
		INSERT INTO earthquake_events (
			status, estimated_centroid, location_name,
			mmi_scale, intensity_label, max_pga,
			triggered_nodes_count, started_at
		) VALUES (
			$1,
			ST_SetSRID(ST_MakePoint($2, $3), 4326)::geography,
			$4, $5, $6, $7, $8,
			to_timestamp($9::double precision / 1000.0)
		)
		RETURNING event_id`
	var id string
	err := s.pool.QueryRow(ctx, q,
		e.Status, e.CentroidLon, e.CentroidLat, e.LocationName,
		e.MMIScale, e.IntensityLabel, e.MaxPGA,
		e.TriggeredNodes, e.StartedAtMs,
	).Scan(&id)
	if err != nil {
		return "", fmt.Errorf("insert earthquake_event: %w", err)
	}
	return id, nil
}

// ErrEventNotFound dikembalikan ResolveEvent bila event_id tidak ada atau sudah
// bukan berstatus HAPPENING (idempoten: tidak mengubah event yang sudah RESOLVED).
var ErrEventNotFound = errors.New("event tidak ditemukan")

// ResolveEvent menandai event CONFIRMED menjadi RESOLVED (all-clear) dan
// mencatat resolved_at = NOW(). Hanya baris berstatus HAPPENING yang di-update,
// sehingga pemanggilan ganda (timer ganda) bersifat idempoten.
func (s *Store) ResolveEvent(ctx context.Context, eventID string) error {
	const q = `
		UPDATE earthquake_events
		SET status = 'RESOLVED', resolved_at = NOW(),
		    event_state = CASE WHEN event_state IS NULL THEN NULL ELSE 'RESOLVED' END
		WHERE event_id = $1 AND status = 'HAPPENING'`
	tag, err := s.pool.Exec(ctx, q, eventID)
	if err != nil {
		return fmt.Errorf("resolve event: %w", err)
	}
	if tag.RowsAffected() == 0 {
		return ErrEventNotFound
	}
	return nil
}

// ResolveStaleEvents menandai seluruh event HAPPENING yang mulai sebelum `before`
// menjadi RESOLVED. Dipakai saat startup untuk merekonsiliasi event yang masih
// aktif ketika proses mati sebelum state machine resolusi (in-memory di
// dispatcher) sempat mengeksekusi. Mengembalikan jumlah baris yang ter-update.
func (s *Store) ResolveStaleEvents(ctx context.Context, before time.Time) (int64, error) {
	const q = `
		UPDATE earthquake_events
		SET status = 'RESOLVED', resolved_at = NOW(),
		    event_state = CASE WHEN event_state IS NULL THEN NULL ELSE 'RESOLVED' END
		WHERE status = 'HAPPENING' AND started_at < $1`
	tag, err := s.pool.Exec(ctx, q, before)
	if err != nil {
		return 0, fmt.Errorf("resolve stale events: %w", err)
	}
	return tag.RowsAffected(), nil
}

// EventFilter membatasi ListEvents. nil = tanpa filter sama sekali.
//
// Keempat kriteria saling independen dan digabung dengan AND:
//   - spasial: aktif hanya bila RangeKm > 0 (ST_DWithin pada estimated_centroid
//     terhadap Lat/Lon). RangeKm == 0 berarti seluruh wilayah, sehingga filter
//     waktu atau intensitas dapat dipakai tanpa memaksa klien mengirim koordinat.
//   - MinPGA: ambang bawah max_pga dalam gal. Perbandingan dilakukan pada PGA,
//     bukan mmi_scale, karena mmi_scale adalah angka Romawi (VARCHAR) sementara
//     max_pga NUMERIC dapat dibandingkan langsung tanpa kolom turunan baru.
//   - Since/Until: batas inklusif pada started_at.
//
// Semua kriteria dievaluasi di SQL, bukan setelah paginasi: menyaring hasil di
// klien membuat halaman menjadi pendek dan membuat klien menyimpulkan data sudah
// habis padahal server masih menyimpan kecocokan.
type EventFilter struct {
	Lat     float64
	Lon     float64
	RangeKm int
	MinPGA  *float64
	Since   *time.Time
	Until   *time.Time
}

// HasCriteria melaporkan apakah filter benar-benar membatasi sesuatu. Filter
// non-nil yang semua fieldnya kosong diperlakukan sama dengan nil.
func (f *EventFilter) HasCriteria() bool {
	return f != nil && (f.RangeKm > 0 || f.MinPGA != nil || f.Since != nil || f.Until != nil)
}

// HasSpatial melaporkan apakah filter radius aktif. Dipakai handler untuk
// memutuskan apakah `range_km` ikut dikembalikan pada envelope respons.
func (f *EventFilter) HasSpatial() bool {
	return f != nil && f.RangeKm > 0
}

// Event adalah satu baris earthquake_events untuk endpoint GET /api/v1/events.
//
// Setiap baris yang sampai ke sini PERNAH mencapai CONFIRMED — sebelum Fase 3
// karena tabelnya tidak memuat yang lain, sejak Fase 3 karena
// eventPublicVisibility menyaringnya. Perbedaannya penting: tabelnya kini juga
// memuat baris UNCONFIRMED, jadi jaminan tersebut sekarang berasal dari predikat,
// bukan dari kebetulan isi tabel.
type Event struct {
	EventID        string
	Status         string  // 'HAPPENING' | 'RESOLVED'
	Lat            float64 // ST_Y(estimated_centroid) — centroid, BUKAN episenter
	Lon            float64 // ST_X(estimated_centroid)
	LocationName   string
	MMIScale       string
	IntensityLabel string
	MaxPGA         float64 // gal
	TriggeredNodes int
	StartedAt      time.Time
	ResolvedAt     *time.Time // nil selama status masih HAPPENING

	// Lima field siklus hidup Fase 3 (§10.2). SELURUHNYA aditif dan kosong untuk
	// baris pra-Fase-3, yang memang tidak punya kolomnya terisi: umpan publik
	// harus tetap menyajikan riwayat lama tanpa berpura-pura tahu state yang
	// tidak pernah dicatat.
	EventState           string // '' = baris pra-Fase-3
	Revision             int
	OriginTS             int64  // ms epoch UTC; 0 = tidak diketahui
	OriginTSSource       string // SENSOR | PUBLISH_BOUND | ''
	IndependentCellCount int
}

// Batas paginasi ListEvents (cermin kontrak OpenAPI GET /api/v1/events).
const (
	DefaultEventsLimit = 20
	MaxEventsLimit     = 100
)

// eventPublicVisibility membatasi GET /api/v1/events pada event yang PERNAH
// mencapai CONFIRMED, dan tidak pernah tidak.
//
// Predikat ini baru ada di Fase 3 karena sebelumnya ia tidak perlu ada: jalur
// Fase 2 hanya mempersistensikan event yang sudah CONFIRMED, sehingga "seluruh
// tabel" dan "seluruh event publik" adalah himpunan yang sama. Fase 3 juga
// menulis baris UNCONFIRMED (§9.5), jadi tanpa predikat ini umpan publik akan
// mulai memuat event satu-node — dan kontrak `triggered_nodes_count: minimum 3`
// di openapi.yaml akan berhenti benar tanpa satu pun perubahan pada kontraknya
// (§10.2, §11.4).
//
// Tiga cabang, masing-masing menjawab satu bentuk baris:
//   - event_state IS NULL — baris pra-Fase-3. Semuanya CONFIRMED by construction
//     (dispatcher lama tidak menyimpan yang lain), jadi menyertakannya menjaga
//     riwayat yang sudah dipublikasikan tetap utuh.
//   - 'CONFIRMED' — sedang berlangsung dan publik.
//   - terminal DAN pernah CONFIRMED — dibaca dari event_state_log, karena itulah
//     satu-satunya tempat yang menyimpan bahwa sebuah state pernah dipegang
//     (§9.3). Sebuah event yang hidup dan mati sebagai UNCONFIRMED tidak pernah
//     menjadi klaim publik dan tidak boleh muncul di riwayat publik.
//
// Tanpa placeholder: seluruh nilainya konstan, sehingga penomoran $n milik filter
// opsional tidak tergeser sama sekali.
const eventPublicVisibility = `(event_state IS NULL
	       OR event_state = 'CONFIRMED'
	       OR (event_state IN ('RESOLVED', 'CANCELLED')
	           AND EXISTS (SELECT 1 FROM event_state_log l
	                       WHERE l.event_id = earthquake_events.event_id
	                         AND (l.to_state = 'CONFIRMED' OR l.from_state = 'CONFIRMED'))))`

// eventSelect adalah proyeksi bersama kedua varian query ListEvents.
// max_pga di-cast ke double precision agar NUMERIC(8,4) tiba di pgx sebagai
// float8 dan dapat di-scan langsung ke float64.
const eventSelect = `
	SELECT event_id, status,
	       ST_Y(estimated_centroid::geometry) AS lat,
	       ST_X(estimated_centroid::geometry) AS lon,
	       location_name, mmi_scale, intensity_label,
	       max_pga::double precision AS max_pga,
	       triggered_nodes_count, started_at, resolved_at,
	       COALESCE(event_state, ''),
	       COALESCE(revision, 0),
	       COALESCE(origin_ts, 0),
	       COALESCE(origin_ts_source, ''),
	       COALESCE(independent_cell_count, 0)
	FROM earthquake_events`

// listEventsQuery menyusun query ListEvents beserta argumennya.
//
// Query dibangun dinamis karena kriteria filter opsional dan saling bebas, jadi
// jumlah kombinasinya (spasial x intensitas x waktu) tidak layak ditulis sebagai
// konstanta terpisah. Nilai tetap masuk sebagai placeholder $n — tidak ada nilai
// yang pernah diinterpolasi ke dalam SQL — sehingga pgx tetap memakai prepared
// statement dan tidak ada permukaan injeksi.
func listEventsQuery(filter *EventFilter, limit, offset int) (string, []any) {
	args := make([]any, 0, 7)
	// next menitipkan satu nilai ke args dan mengembalikan placeholder-nya.
	next := func(v any) string {
		args = append(args, v)
		return "$" + strconv.Itoa(len(args))
	}

	// Visibilitas publik selalu terpasang dan selalu lebih dulu: ia bukan filter
	// yang dipilih klien melainkan definisi tabel yang boleh dilihat klien.
	conds := make([]string, 0, 5)
	conds = append(conds, eventPublicVisibility)
	if filter != nil {
		if filter.RangeKm > 0 {
			lon, lat := next(filter.Lon), next(filter.Lat)
			meters := next(float64(filter.RangeKm) * 1000.0)
			conds = append(conds, fmt.Sprintf(
				"ST_DWithin(estimated_centroid, ST_SetSRID(ST_MakePoint(%s, %s), 4326)::geography, %s)",
				lon, lat, meters))
		}
		if filter.MinPGA != nil {
			conds = append(conds, "max_pga >= "+next(*filter.MinPGA))
		}
		if filter.Since != nil {
			conds = append(conds, "started_at >= "+next(*filter.Since))
		}
		if filter.Until != nil {
			conds = append(conds, "started_at <= "+next(*filter.Until))
		}
	}

	q := eventSelect + "\n\t\tWHERE " + strings.Join(conds, " AND ")
	q += "\n\t\tORDER BY started_at DESC\n\t\tLIMIT " + next(limit) + " OFFSET " + next(offset)
	return q, args
}

// ListEvents mengembalikan riwayat event terurut started_at DESC (terbaru dulu).
// filter nil (atau tanpa kriteria) = seluruh riwayat; selain itu kriteria pada
// [EventFilter] digabung dengan AND — radius memakai ST_DWithin pada GEOGRAPHY
// (satuan meter → RangeKm * 1000). limit di-clamp ke [1, MaxEventsLimit] dan
// offset ke >= 0 sebagai pertahanan berlapis di samping validasi handler.
func (s *Store) ListEvents(ctx context.Context, limit, offset int, filter *EventFilter) ([]Event, error) {
	if limit <= 0 {
		limit = DefaultEventsLimit
	}
	if limit > MaxEventsLimit {
		limit = MaxEventsLimit
	}
	if offset < 0 {
		offset = 0
	}

	if !filter.HasCriteria() {
		filter = nil
	}
	q, args := listEventsQuery(filter, limit, offset)
	rows, err := s.pool.Query(ctx, q, args...)
	if err != nil {
		return nil, fmt.Errorf("query events: %w", err)
	}
	defer rows.Close()

	out := make([]Event, 0, limit)
	for rows.Next() {
		var e Event
		if err := rows.Scan(
			&e.EventID, &e.Status, &e.Lat, &e.Lon,
			&e.LocationName, &e.MMIScale, &e.IntensityLabel,
			&e.MaxPGA, &e.TriggeredNodes, &e.StartedAt, &e.ResolvedAt,
			&e.EventState, &e.Revision, &e.OriginTS, &e.OriginTSSource,
			&e.IndependentCellCount,
		); err != nil {
			return nil, fmt.Errorf("scan event: %w", err)
		}
		out = append(out, e)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("iterate events: %w", err)
	}
	return out, nil
}
