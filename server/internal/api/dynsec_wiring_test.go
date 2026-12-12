// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"testing"
)

type fakeMQTTProvisioner struct {
	provisioned map[string]string
	disabled    []string
	enabled     []string
	deleted     []string
}

func (f *fakeMQTTProvisioner) ProvisionNode(_ context.Context, stationID, password string) error {
	if f.provisioned == nil {
		f.provisioned = make(map[string]string)
	}
	f.provisioned[stationID] = password
	return nil
}

func (f *fakeMQTTProvisioner) DisableNode(_ context.Context, stationID string) error {
	f.disabled = append(f.disabled, stationID)
	return nil
}

func (f *fakeMQTTProvisioner) EnableNode(_ context.Context, stationID string) error {
	f.enabled = append(f.enabled, stationID)
	return nil
}

func (f *fakeMQTTProvisioner) DeleteNode(_ context.Context, stationID string) error {
	f.deleted = append(f.deleted, stationID)
	return nil
}

func TestDynSecProvisionVerifyRevokeWiring(t *testing.T) {
	repo := &fakeRepo{}
	srv := NewServer(repo, fakeDecryptCipher{}, NewMemoryRateLimiter(),
		MQTTPublic{Broker: "broker.quakealert.web.id", Port: 8883, TLS: true},
		AuthConfig{JWTSecret: []byte(testSecret), TokenTTL: testTokenTTL},
		testLogger())
	prov := &fakeMQTTProvisioner{}
	srv.SetMQTTProvisioner(prov)
	srv.SetAdminAPIKey("admin-secret-key-for-test-minimum-32-chars")
	h := srv.Router(nil, testLogger())

	// 1. Provision node -> returns mqtt_username & mqtt_password
	body := `{"station_id":"NODE-AABBCCDD","sensor_model":"MPU 6050","location_name":"Bandung, Jawa Barat","latitude":-6.9175,"longitude":107.6191}`
	req := authedRequest(http.MethodPost, "/api/v1/nodes/provision", body, testSecret, "user-1")
	rec := do(h, req)
	if rec.Code != http.StatusCreated {
		t.Fatalf("provision status = %d, want 201 (%s)", rec.Code, rec.Body.String())
	}
	var pResp provisionResponse
	if err := json.Unmarshal(rec.Body.Bytes(), &pResp); err != nil {
		t.Fatalf("decode provision response: %v", err)
	}
	if pResp.MQTTUsername != "NODE-AABBCCDD" || len(pResp.MQTTPassword) != 48 {
		t.Fatalf("unexpected mqtt creds: user=%q passLen=%d", pResp.MQTTUsername, len(pResp.MQTTPassword))
	}
	if prov.provisioned["NODE-AABBCCDD"] != pResp.MQTTPassword {
		t.Fatalf("provisioner did not receive matching password")
	}

	// 2. Admin verify=true -> EnableNode; verify=false -> DisableNode
	for _, verified := range []bool{true, false} {
		vBody, _ := json.Marshal(map[string]bool{"verified": verified})
		vReq, _ := http.NewRequest(http.MethodPost, "/api/v1/admin/nodes/NODE-AABBCCDD/verify", bytes.NewReader(vBody))
		vReq.Header.Set("X-Admin-Key", "admin-secret-key-for-test-minimum-32-chars")
		vRec := do(h, vReq)
		if vRec.Code != http.StatusOK {
			t.Fatalf("verify=%v status=%d body=%s", verified, vRec.Code, vRec.Body.String())
		}
	}
	if len(prov.enabled) != 1 || prov.enabled[0] != "NODE-AABBCCDD" {
		t.Fatalf("expected EnableNode call, got %v", prov.enabled)
	}
	if len(prov.disabled) != 1 || prov.disabled[0] != "NODE-AABBCCDD" {
		t.Fatalf("expected DisableNode call, got %v", prov.disabled)
	}

	// 3. Revoke unverified node -> DeleteNode
	rRepo := pendingNodeRepo()
	rSrv := NewServer(rRepo, fakeDecryptCipher{}, NewMemoryRateLimiter(),
		MQTTPublic{Broker: "broker.quakealert.web.id", Port: 8883, TLS: true},
		AuthConfig{JWTSecret: []byte(testSecret), TokenTTL: testTokenTTL},
		testLogger())
	rSrv.SetMQTTProvisioner(prov)
	rH := rSrv.Router(nil, testLogger())
	rBody, _ := json.Marshal(revokeRequest{
		StationID:          revokeStation,
		ProvisioningSecret: revokeSecret,
	})
	rReq := authedRequest(http.MethodPost, "/api/v1/nodes/revoke", string(rBody), testSecret, "user-1")
	rRec := do(rH, rReq)
	if rRec.Code != http.StatusOK {
		t.Fatalf("revoke status = %d, want 200 (%s)", rRec.Code, rRec.Body.String())
	}
	if len(prov.deleted) != 1 || prov.deleted[0] != revokeStation {
		t.Fatalf("expected DeleteNode call, got %v", prov.deleted)
	}
}
