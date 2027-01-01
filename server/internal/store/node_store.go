// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package store

import (
	"context"
	"errors"
	"fmt"
	"time"

	"github.com/jackc/pgx/v5"
)

// NodeSecret memuat data yang dibutuhkan untuk verifikasi HMAC & anti-replay,
// plus koordinat otoritatif dari baris iot_nodes yang SAMA. Location sengaja
// dibaca bersama secret: trigger hot path tidak perlu query kedua ke tabel yang
// sama setelah verifikasi. Nil berarti baris uji/fake tidak menyertakan lokasi;
// Tracker tetap memiliki fallback GetNodeLocation untuk pemanggil non-trigger.
type NodeSecret struct {
	StationID   string
	SecretEnc   []byte
	SecretNonce []byte
	LastSeenTS  int64
	IsActive    bool
	// Verified adalah gerbang konsensus (migrasi 000005): node yang belum
	// dikonfirmasi operator boleh heartbeat (tampak di /sensors), tetapi
	// trigger-nya ditolak sehingga tidak pernah ikut voting menuju CONFIRMED.
	Verified bool
	// IsAdminNode adalah lencana operator (migrasi 000010): dibaca bersama
	// secret agar jalur ingest dapat mengenali kontribusi Admin Node tanpa
	// query tambahan — satu baris yang sama, tanpa I/O baru di hot path.
	IsAdminNode bool
	// Location adalah koordinat + nama lokasi dari baris yang sama. Skema
	// iot_nodes menjamin keduanya NOT NULL untuk baris nyata.
	Location *NodeLocation
}

var ErrNodeNotFound = errors.New("node tidak ditemukan")

// GetNodeSecret mengambil secret terenkripsi, last_seen_ts, dan koordinat
// otoritatif node dalam SATU query. Menggabungkan location ke pembacaan yang
// sudah dilakukan untuk autentikasi menghapus satu round trip terpisah pada
// trigger hot path tanpa cache dan tanpa mengubah sumber kebenaran.
func (s *Store) GetNodeSecret(ctx context.Context, stationID string) (*NodeSecret, error) {
	const q = `
		SELECT station_id, secret_key_enc, secret_key_nonce, last_seen_ts, is_active, verified, is_admin_node,
		       ST_Y(location::geometry) AS lat,
		       ST_X(location::geometry) AS lon,
		       location_name
		FROM iot_nodes
		WHERE station_id = $1`
	row := s.pool.QueryRow(ctx, q, stationID)

	var n NodeSecret
	var lat, lon *float64
	var locationName *string
	err := row.Scan(
		&n.StationID, &n.SecretEnc, &n.SecretNonce, &n.LastSeenTS, &n.IsActive, &n.Verified, &n.IsAdminNode,
		&lat, &lon, &locationName,
	)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, ErrNodeNotFound
	}
	if err != nil {
		return nil, fmt.Errorf("scan node secret: %w", err)
	}
	// Skema nyata menjamin location/location_name NOT NULL. Pointer di sini
	// menjaga perilaku lama bila baris rusak: Location nil, verifier tidak
	// menempelkan koordinat, dan Tracker memakai fallback GetNodeLocation yang
	// tetap gagal-tertutup — bukan menerima (0,0) sebagai koordinat sah.
	if lat != nil && lon != nil && locationName != nil {
		n.Location = &NodeLocation{
			StationID:    n.StationID,
			Lat:          *lat,
			Lon:          *lon,
			LocationName: *locationName,
		}
	}
	return &n, nil
}

// UpdateLastSeen memajukan last_seen_ts secara atomik HANYA jika ts lebih baru
// (anti-replay pada level DB). Mengembalikan true bila baris ter-update.
func (s *Store) UpdateLastSeen(ctx context.Context, stationID string, ts int64) (bool, error) {
	const q = `
		UPDATE iot_nodes
		SET last_seen_ts = $2, last_heartbeat = NOW()
		WHERE station_id = $1 AND last_seen_ts < $2`
	tag, err := s.pool.Exec(ctx, q, stationID, ts)
	if err != nil {
		return false, fmt.Errorf("update last_seen: %w", err)
	}
	return tag.RowsAffected() == 1, nil
}

// UpdateHeartbeat memutakhirkan telemetri liveness node dari heartbeat MQTT:
// last_rssi (dBm), last_latency_ms (ms), dan last_heartbeat = NOW() yang dipakai
// endpoint /sensors untuk menentukan Online/Offline serta label "Ns ago".
// Sengaja TIDAK menyentuh last_seen_ts: kolom itu milik anti-replay trigger
// ber-HMAC, sedangkan heartbeat tidak terautentikasi.
// Mengembalikan false bila station_id tidak dikenal (0 baris ter-update).
//
// latencyMs nil berarti latency tidak terukur pada heartbeat ini (node tanpa jam
// tersinkronisasi, O4). Nilai LAMA dipertahankan lewat COALESCE, bukan ditimpa
// dengan 0: nol akan terbaca di /sensors sebagai latency sempurna, yaitu
// kebalikan dari keadaan sebenarnya. last_heartbeat tetap dimutakhirkan — itulah
// yang membuat node tersebut tampak hidup alih-alih hilang.
func (s *Store) UpdateHeartbeat(ctx context.Context, stationID string, rssi int, latencyMs *int) (bool, error) {
	const q = `
		UPDATE iot_nodes
		SET last_rssi = $2,
		    last_latency_ms = COALESCE($3, last_latency_ms),
		    last_heartbeat = NOW()
		WHERE station_id = $1`
	tag, err := s.pool.Exec(ctx, q, stationID, rssi, latencyMs)
	if err != nil {
		return false, fmt.Errorf("update heartbeat: %w", err)
	}
	return tag.RowsAffected() == 1, nil
}

// NodeLocation adalah koordinat + nama lokasi sebuah node, dipakai konsensus
// untuk pengelompokan spasial & weighted centroid.
type NodeLocation struct {
	StationID    string
	Lat          float64
	Lon          float64
	LocationName string
}

// GetNodeLocation mengambil koordinat node dari kolom GEOGRAPHY(Point,4326).
// ST_Y = latitude, ST_X = longitude (urutan lon/lat pada tipe geometry).
func (s *Store) GetNodeLocation(ctx context.Context, stationID string) (*NodeLocation, error) {
	const q = `
		SELECT station_id,
		       ST_Y(location::geometry) AS lat,
		       ST_X(location::geometry) AS lon,
		       location_name
		FROM iot_nodes
		WHERE station_id = $1`
	row := s.pool.QueryRow(ctx, q, stationID)

	var n NodeLocation
	err := row.Scan(&n.StationID, &n.Lat, &n.Lon, &n.LocationName)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, ErrNodeNotFound
	}
	if err != nil {
		return nil, fmt.Errorf("scan node location: %w", err)
	}
	return &n, nil
}

// GetNodeLocations mengambil koordinat banyak node sekaligus dalam satu query
// untuk menghindari pola N+1 saat rekonsiliasi startup.
func (s *Store) GetNodeLocations(ctx context.Context, stationIDs []string) (map[string]*NodeLocation, error) {
	out := make(map[string]*NodeLocation, len(stationIDs))
	if len(stationIDs) == 0 {
		return out, nil
	}

	const q = `
		SELECT station_id,
		       ST_Y(location::geometry) AS lat,
		       ST_X(location::geometry) AS lon,
		       location_name
		FROM iot_nodes
		WHERE station_id = ANY($1)`
	rows, err := s.pool.Query(ctx, q, stationIDs)
	if err != nil {
		return nil, fmt.Errorf("query node locations: %w", err)
	}
	defer rows.Close()

	for rows.Next() {
		var n NodeLocation
		if err := rows.Scan(&n.StationID, &n.Lat, &n.Lon, &n.LocationName); err != nil {
			return nil, fmt.Errorf("scan node location: %w", err)
		}
		out[n.StationID] = &n
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("iterate node locations: %w", err)
	}
	return out, nil
}

// NewNode adalah data untuk membuat node baru saat provisioning. Secret HMAC
// disimpan terenkripsi AES-256-GCM (secret_key_enc + nonce), BUKAN hash.
type NewNode struct {
	StationID    string
	SensorModel  string
	LocationName string
	Lat          float64
	Lon          float64
	SecretEnc    []byte
	SecretNonce  []byte
}

// ErrNodeAlreadyExists dikembalikan CreateNode bila station_id sudah terdaftar
// (PRIMARY KEY iot_nodes.station_id). Node yang sudah pernah di-provision harus
// memakai secret di NVS-nya, bukan meminta yang baru — API memetakan ini ke
// HTTP 409 alih-alih 500.
var ErrNodeAlreadyExists = errors.New("station_id sudah terdaftar")

// CreateNode menyisipkan node baru. location dibangun via ST_MakePoint(lon, lat).
func (s *Store) CreateNode(ctx context.Context, n *NewNode) error {
	const q = `
		INSERT INTO iot_nodes (
			station_id, sensor_model, location_name, location,
			secret_key_enc, secret_key_nonce, last_heartbeat
		) VALUES (
			$1, $2, $3,
			ST_SetSRID(ST_MakePoint($4, $5), 4326)::geography,
			$6, $7, NULL
		)`
	_, err := s.pool.Exec(ctx, q,
		n.StationID, n.SensorModel, n.LocationName,
		n.Lon, n.Lat, n.SecretEnc, n.SecretNonce,
	)
	if err != nil {
		if isUniqueViolation(err) {
			return fmt.Errorf("%w: %s", ErrNodeAlreadyExists, n.StationID)
		}
		return fmt.Errorf("insert iot_node: %w", err)
	}
	return nil
}

// PendingNode adalah satu baris daftar verifikasi operator: node yang sudah
// terdaftar tetapi belum dikonfirmasi (migrasi 000005).
type PendingNode struct {
	StationID    string
	SensorModel  string
	LocationName string
	Lat          float64
	Lon          float64
	CreatedAt    time.Time
}

// ListUnverifiedNodes mengembalikan seluruh node yang menunggu konfirmasi
// operator, terbaru dulu. Dipakai endpoint admin GET /api/v1/admin/nodes/pending.
const (
	maxPendingNodesLimit = 500
	maxSensorsListLimit  = 500
)

func (s *Store) ListUnverifiedNodes(ctx context.Context) ([]PendingNode, error) {
	const q = `
		SELECT station_id, sensor_model, location_name,
		       ST_Y(location::geometry) AS lat,
		       ST_X(location::geometry) AS lon,
		       created_at
		FROM iot_nodes
		WHERE NOT verified
		ORDER BY created_at DESC
		LIMIT $1`
	rows, err := s.pool.Query(ctx, q, maxPendingNodesLimit)
	if err != nil {
		return nil, fmt.Errorf("query unverified nodes: %w", err)
	}
	defer rows.Close()

	var out []PendingNode
	for rows.Next() {
		var n PendingNode
		if err := rows.Scan(&n.StationID, &n.SensorModel, &n.LocationName, &n.Lat, &n.Lon, &n.CreatedAt); err != nil {
			return nil, fmt.Errorf("scan unverified node: %w", err)
		}
		out = append(out, n)
	}
	return out, rows.Err()
}

// DeleteUnverifiedNode menghapus baris node yang BELUM terverifikasi, dan hanya
// itu. Predikat `verified = FALSE` ada DI DALAM SQL, bukan di handler: satu
// statement DELETE bersyarat adalah atomik terhadap UPDATE verifikasi operator
// (Postgres menserialisasi keduanya pada lock baris), sehingga node yang sudah
// sah TIDAK MUNGKIN terhapus lewat jalur ini — meski balapan dengan klik verify
// di admin, dan berapa pun keadaan kode pemanggil. Mengembalikan false bila
// station_id tidak dikenal ATAU sudah terverifikasi (pemanggil API membedakan
// keduanya via GetNodeSecret sebelum memanggil).
func (s *Store) DeleteUnverifiedNode(ctx context.Context, stationID string) (bool, error) {
	tag, err := s.pool.Exec(ctx,
		`DELETE FROM iot_nodes WHERE station_id = $1 AND verified = FALSE`, stationID)
	if err != nil {
		return false, fmt.Errorf("delete unverified node: %w", err)
	}
	return tag.RowsAffected() == 1, nil
}

// PurgeAbandonedPendingNodes menghapus node yang terdaftar tetapi TIDAK PERNAH
// mengirim heartbeat dalam masa retensi — kelas zombie provisioning: baris
// dicetak wizard lalu sesi dibuang (proses mati, respons jaringan hilang)
// sebelum ESP32 sempat dikonfigurasi.
//
// Dua predikat, keduanya wajib, dan itulah seluruh keselamatan loop ini:
//   - `verified = FALSE`  → node produksi (terverifikasi operator) mustahil
//     tersentuh, berapa pun umurnya;
//   - `last_heartbeat < created_at + interval '90 seconds'` → hanya node yang
//     tidak pernah "melapor tugas": instalasi sah yang menunggu konfirmasi
//     operator tetap berdenyut (UpdateHeartbeat menulis last_heartbeat = NOW()),
//     jadi usia saja tidak pernah menjadi alasan penghapusan. Ambang 90 s adalah
//     onlineThresholdSec di internal/api — batas yang sama yang membedakan
//     Online dari Offline.
//
// DELETE tanpa ORDER/LIMIT bersifat set-at-a-time dan idempoten: sweep berulang
// pada basis data yang sudah bersih menghapus 0 baris. Mengembalikan jumlah
// baris terhapus untuk observability; tidak ada field secret yang disentuh.
func (s *Store) PurgeAbandonedPendingNodes(ctx context.Context, olderThan time.Duration) (int64, error) {
	ids, err := s.PurgeAbandonedPendingNodeIDs(ctx, olderThan)
	return int64(len(ids)), err
}

// PurgeAbandonedPendingNodeIDs menghapus node pending terlantar dan
// mengembalikan daftar station_id yang terhapus supaya pemanggil dapat ikut
// membersihkan kredensial MQTT di Mosquitto DynSec.
func (s *Store) PurgeAbandonedPendingNodeIDs(ctx context.Context, olderThan time.Duration) ([]string, error) {
	const q = `
		DELETE FROM iot_nodes
		WHERE verified = FALSE
		  AND created_at < NOW() - $1::interval
		  AND (last_heartbeat IS NULL OR last_heartbeat < created_at + interval '90 seconds')
		RETURNING station_id`
	rows, err := s.pool.Query(ctx, q, olderThan.String())
	if err != nil {
		return nil, fmt.Errorf("purge abandoned pending nodes: %w", err)
	}
	defer rows.Close()

	var ids []string
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			return nil, fmt.Errorf("scan purged station_id: %w", err)
		}
		ids = append(ids, id)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("iterate purged station_ids: %w", err)
	}
	return ids, nil
}

// SetNodeVerified mengubah status verifikasi node. Mengembalikan false bila
// station_id tidak dikenal — pemanggil API memetakannya ke 404, bukan 500,
// karena ID yang salah adalah kesalahan operator yang dapat ditindaklanjuti.
//
// Menarik verifikasi (verified=false) OTOMATIS mencabut kapabilitas Admin Node
// (is_admin_node = FALSE) dalam statement yang sama (D-036): kepercayaan yang
// dicabut tidak boleh meninggalkan lencana admin pada node yang buktinya sudah
// tidak dipercaya. Arah sebaliknya tidak retroaktif — memverifikasi node tidak
// menyentuh is_admin_node, designate tetap eksplisit lewat DesignateAdminNode.
func (s *Store) SetNodeVerified(ctx context.Context, stationID string, verified bool) (bool, error) {
	tag, err := s.pool.Exec(ctx,
		`UPDATE iot_nodes SET verified = $2,
			is_admin_node = CASE WHEN $2 THEN is_admin_node ELSE FALSE END
			WHERE station_id = $1`, stationID, verified)
	if err != nil {
		return false, fmt.Errorf("update node verified: %w", err)
	}
	return tag.RowsAffected() == 1, nil
}

// SensorStatus merepresentasikan satu baris status sensor untuk endpoint /sensors.
type SensorStatus struct {
	StationID     string
	SensorModel   string
	LocationName  string
	Lat           float64
	Lon           float64
	IsActive      bool
	LastRSSI      int
	LastLatencyMs int
	// Verified (migrasi 000005): node pending tetap muncul di daftar, tetapi
	// API menandainya sebagai status tersendiri dan tidak menghitungnya ke
	// active_sensors_count — kepercayaan tidak boleh terlihat sama dengan
	// kesehatan.
	Verified bool
	// SecondsSincePing = detik sejak last_heartbeat; dipakai untuk status
	// Online/Offline & label "Ns ago".
	SecondsSincePing int64
	// IsAdminNode (migrasi 000010, D-036 PROPOSED): lencana operator pada
	// daftar sensor. Hanya penanda — tidak mengubah status Online/Offline/
	// Pending maupun active_sensors_count.
	IsAdminNode bool
}

// ListSensorsWithin mengembalikan sensor dalam radius rangeKm dari (lat, lon)
// user memakai ST_DWithin pada GEOGRAPHY (satuan meter → rangeKm * 1000).
// Diurutkan dari yang terdekat.
func (s *Store) ListSensorsWithin(ctx context.Context, lat, lon float64, rangeKm int) ([]SensorStatus, error) {
	const q = `
		SELECT station_id, sensor_model, location_name,
		       ST_Y(location::geometry) AS lat,
		       ST_X(location::geometry) AS lon,
		       is_active, verified, last_rssi, last_latency_ms,
		       is_admin_node,
		       COALESCE(EXTRACT(EPOCH FROM (NOW() - last_heartbeat))::bigint, 999999999) AS secs_since_ping
		FROM iot_nodes
		WHERE (verified = TRUE OR last_heartbeat IS NOT NULL)
		  AND ST_DWithin(location, ST_SetSRID(ST_MakePoint($2, $1), 4326)::geography, $3)
		ORDER BY location <-> ST_SetSRID(ST_MakePoint($2, $1), 4326)::geography
		LIMIT $4`
	rows, err := s.pool.Query(ctx, q, lat, lon, float64(rangeKm)*1000.0, maxSensorsListLimit)
	if err != nil {
		return nil, fmt.Errorf("query sensors: %w", err)
	}
	defer rows.Close()

	var out []SensorStatus
	for rows.Next() {
		var s SensorStatus
		if err := rows.Scan(
			&s.StationID, &s.SensorModel, &s.LocationName,
			&s.Lat, &s.Lon, &s.IsActive, &s.Verified, &s.LastRSSI, &s.LastLatencyMs,
			&s.IsAdminNode, &s.SecondsSincePing,
		); err != nil {
			return nil, fmt.Errorf("scan sensor: %w", err)
		}
		out = append(out, s)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("iterate sensors: %w", err)
	}
	return out, nil
}
