// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package store

import (
	"bytes"
	"context"
	"testing"
	"time"
)

// EEW-T-05: the authentication read and the trigger path's authoritative
// location must come from ONE iot_nodes query. This integration test proves the
// SQL returns both halves of that row; without TEST_DATABASE_URL it skips.
func TestGetNodeSecretIncludesAuthoritativeLocation(t *testing.T) {
	st := newTestStore(t)
	ctx := context.Background()

	const id = "NODE-HOT00001"
	st.seedNode(t, id, true, time.Hour, nil)

	wantSecret := []byte{0x10, 0x20, 0x30, 0x40}
	wantNonce := []byte{0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0x0c}
	if _, err := st.pool.Exec(ctx, `
		UPDATE iot_nodes
		SET secret_key_enc = $2, secret_key_nonce = $3, is_active = TRUE, last_seen_ts = 1234
		WHERE station_id = $1`, id, wantSecret, wantNonce); err != nil {
		t.Fatalf("siapkan secret node: %v", err)
	}

	node, err := st.GetNodeSecret(ctx, id)
	if err != nil {
		t.Fatalf("GetNodeSecret: %v", err)
	}
	if node.StationID != id {
		t.Errorf("StationID = %q, mau %q", node.StationID, id)
	}
	if !bytes.Equal(node.SecretEnc, wantSecret) {
		t.Errorf("SecretEnc = %x, mau %x", node.SecretEnc, wantSecret)
	}
	if !bytes.Equal(node.SecretNonce, wantNonce) {
		t.Errorf("SecretNonce = %x, mau %x", node.SecretNonce, wantNonce)
	}
	if node.LastSeenTS != 1234 {
		t.Errorf("LastSeenTS = %d, mau 1234", node.LastSeenTS)
	}
	if !node.IsActive || !node.Verified {
		t.Errorf("flag node = active:%v verified:%v, mau true/true", node.IsActive, node.Verified)
	}

	if node.Location == nil {
		t.Fatal("Location nil: lokasi tidak ikut dalam pembacaan secret")
	}
	if node.Location.StationID != id {
		t.Errorf("Location.StationID = %q, mau %q", node.Location.StationID, id)
	}
	if node.Location.Lat < -6.871 || node.Location.Lat > -6.869 {
		t.Errorf("Location.Lat = %v, mau ~-6.87", node.Location.Lat)
	}
	if node.Location.Lon < 107.539 || node.Location.Lon > 107.541 {
		t.Errorf("Location.Lon = %v, mau ~107.54", node.Location.Lon)
	}
	if node.Location.LocationName != "Cimahi" {
		t.Errorf("Location.LocationName = %q, mau Cimahi", node.Location.LocationName)
	}
}
