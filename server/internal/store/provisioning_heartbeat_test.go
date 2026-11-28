// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package store

import (
	"context"
	"testing"
	"time"
)

func TestCreateNode_RequiresFirstHeartbeatBeforeListingPending(t *testing.T) {
	st := newTestStore(t)
	ctx := context.Background()

	const stationID = "NODE-HB000001"
	t.Cleanup(func() {
		_, _ = st.pool.Exec(ctx, `DELETE FROM iot_nodes WHERE station_id = $1`, stationID)
	})

	err := st.CreateNode(ctx, &NewNode{
		StationID:    stationID,
		SensorModel:  "MPU 6050",
		LocationName: "Cimahi Test",
		Lat:          -6.87,
		Lon:          107.54,
		SecretEnc:    []byte{0x01},
		SecretNonce:  []byte{0x02},
	})
	if err != nil {
		t.Fatalf("CreateNode: %v", err)
	}

	// Sebelum heartbeat pertama, node muncul di antrean operator (ListUnverifiedNodes)
	// tetapi BELUM muncul di ListSensorsWithin agar wizard tidak false-positive Pending.
	unverified, err := st.ListUnverifiedNodes(ctx)
	if err != nil {
		t.Fatalf("ListUnverifiedNodes: %v", err)
	}
	foundUnverified := false
	for _, n := range unverified {
		if n.StationID == stationID {
			foundUnverified = true
			break
		}
	}
	if !foundUnverified {
		t.Fatalf("%s harus ada di ListUnverifiedNodes sebelum heartbeat pertama", stationID)
	}

	listed, err := st.ListSensorsWithin(ctx, -6.87, 107.54, 10)
	if err != nil {
		t.Fatalf("ListSensorsWithin (pre-heartbeat): %v", err)
	}
	for _, s := range listed {
		if s.StationID == stationID {
			t.Fatalf("%s tidak boleh muncul di ListSensorsWithin sebelum heartbeat pertama", stationID)
		}
	}

	// Setelah heartbeat pertama masuk, node muncul di ListSensorsWithin sebagai Pending (Verified=false).
	latMs := 18
	known, err := st.UpdateHeartbeat(ctx, stationID, -55, &latMs)
	if err != nil {
		t.Fatalf("UpdateHeartbeat: %v", err)
	}
	if !known {
		t.Fatalf("UpdateHeartbeat(%s) known=false", stationID)
	}

	listed, err = st.ListSensorsWithin(ctx, -6.87, 107.54, 10)
	if err != nil {
		t.Fatalf("ListSensorsWithin (post-heartbeat): %v", err)
	}
	foundListed := false
	for _, s := range listed {
		if s.StationID == stationID {
			foundListed = true
			if s.Verified {
				t.Fatalf("Verified=true, mau false sebelum verifikasi operator")
			}
			if s.SecondsSincePing > 90 {
				t.Fatalf("SecondsSincePing=%d terlalu besar setelah heartbeat baru", s.SecondsSincePing)
			}
			break
		}
	}
	if !foundListed {
		t.Fatalf("%s harus muncul di ListSensorsWithin setelah heartbeat pertama", stationID)
	}
}

func TestPurgeAbandonedPendingNodes_ReapsNullHeartbeat(t *testing.T) {
	st := newTestStore(t)
	ctx := context.Background()

	const stationID = "NODE-HB000002"
	t.Cleanup(func() {
		_, _ = st.pool.Exec(ctx, `DELETE FROM iot_nodes WHERE station_id = $1`, stationID)
	})

	_, err := st.pool.Exec(ctx, `
		INSERT INTO iot_nodes (
			station_id, sensor_model, location_name, location,
			secret_key_enc, secret_key_nonce, created_at, last_heartbeat, verified
		) VALUES (
			$1, 'MPU 6050', 'Cimahi',
			ST_SetSRID(ST_MakePoint(107.54, -6.87), 4326)::geography,
			'\x00'::bytea, '\x00'::bytea,
			NOW() - interval '15 days',
			NULL,
			FALSE
		)`, stationID)
	if err != nil {
		t.Fatalf("insert stale null-heartbeat node: %v", err)
	}

	if _, err := st.PurgeAbandonedPendingNodes(ctx, 14*24*time.Hour); err != nil {
		t.Fatalf("PurgeAbandonedPendingNodes: %v", err)
	}
	if nodeExists(t, st, stationID) {
		t.Fatalf("%s dengan last_heartbeat NULL seharusnya sudah dihapus", stationID)
	}
}
