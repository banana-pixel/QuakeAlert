// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestAdminDeleteChatMessage(t *testing.T) {
	const validMsgID = "8f14e45f-ceea-467a-9c3f-2b0c4d5e6f70"

	t.Run("berhasil hapus", func(t *testing.T) {
		repo := &fakeRepo{}
		h := newAdminServer(repo, nil, adminTestKey)
		req := httptest.NewRequest(http.MethodDelete, "/api/v1/admin/chat/messages/"+validMsgID, nil)
		req.Header.Set(AdminKeyHeader, adminTestKey)

		rec := do(h, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("status = %d, mau 200: %s", rec.Code, rec.Body.String())
		}
		if repo.deletedMsgID != validMsgID {
			t.Fatalf("deletedMsgID = %q, mau %q", repo.deletedMsgID, validMsgID)
		}
		var resp deleteChatMessageResponse
		if err := json.Unmarshal(rec.Body.Bytes(), &resp); err != nil || !resp.Deleted || resp.MessageID != validMsgID {
			t.Fatalf("resp = %+v, err = %v", resp, err)
		}
	})

	t.Run("tanpa atau salah admin key ditolak 401", func(t *testing.T) {
		h := newAdminServer(&fakeRepo{}, nil, adminTestKey)
		req := httptest.NewRequest(http.MethodDelete, "/api/v1/admin/chat/messages/"+validMsgID, nil)
		rec := do(h, req)
		if rec.Code != http.StatusUnauthorized {
			t.Fatalf("status = %d, mau 401", rec.Code)
		}
	})

	t.Run("uuid cacat ditolak 400", func(t *testing.T) {
		h := newAdminServer(&fakeRepo{}, nil, adminTestKey)
		req := httptest.NewRequest(http.MethodDelete, "/api/v1/admin/chat/messages/bukan-uuid", nil)
		req.Header.Set(AdminKeyHeader, adminTestKey)
		rec := do(h, req)
		if rec.Code != http.StatusBadRequest {
			t.Fatalf("status = %d, mau 400", rec.Code)
		}
	})

	t.Run("pesan tidak ada menjawab 404", func(t *testing.T) {
		h := newAdminServer(&fakeRepo{delMsgMissing: true}, nil, adminTestKey)
		req := httptest.NewRequest(http.MethodDelete, "/api/v1/admin/chat/messages/"+validMsgID, nil)
		req.Header.Set(AdminKeyHeader, adminTestKey)
		rec := do(h, req)
		if rec.Code != http.StatusNotFound {
			t.Fatalf("status = %d, mau 404", rec.Code)
		}
	})
}

func TestAdminMuteChatUser(t *testing.T) {
	const validUserID = "3a78f1c2-9d4e-4b0a-8f77-2c1b5e9a6d30"

	t.Run("mute dan unmute berhasil", func(t *testing.T) {
		repo := &fakeRepo{}
		h := newAdminServer(repo, nil, adminTestKey)

		req := httptest.NewRequest(http.MethodPost, "/api/v1/admin/chat/users/"+validUserID+"/mute",
			strings.NewReader(`{"duration_minutes":60}`))
		req.Header.Set(AdminKeyHeader, adminTestKey)
		rec := do(h, req)
		if rec.Code != http.StatusOK {
			t.Fatalf("mute status = %d, mau 200: %s", rec.Code, rec.Body.String())
		}
		if repo.mutedUserID != validUserID || repo.mutedUntilSet == nil {
			t.Fatalf("mute repo = (%q, %v)", repo.mutedUserID, repo.mutedUntilSet)
		}
		var resp muteChatUserResponse
		if err := json.Unmarshal(rec.Body.Bytes(), &resp); err != nil || resp.MutedUntil == nil {
			t.Fatalf("mute resp = %+v, err = %v", resp, err)
		}

		// duration_minutes = 0 mencabut mute.
		unmuteReq := httptest.NewRequest(http.MethodPost, "/api/v1/admin/chat/users/"+validUserID+"/mute",
			strings.NewReader(`{"duration_minutes":0}`))
		unmuteReq.Header.Set(AdminKeyHeader, adminTestKey)
		unmuteRec := do(h, unmuteReq)
		if unmuteRec.Code != http.StatusOK {
			t.Fatalf("unmute status = %d, mau 200", unmuteRec.Code)
		}
		if repo.mutedUntilSet != nil {
			t.Fatalf("unmute seharusnya menyimpan nil, dapat %v", repo.mutedUntilSet)
		}
		var unmuteResp muteChatUserResponse
		if err := json.Unmarshal(unmuteRec.Body.Bytes(), &unmuteResp); err != nil || unmuteResp.MutedUntil != nil {
			t.Fatalf("unmute resp = %+v, err = %v", unmuteResp, err)
		}
	})

	t.Run("durasi di luar rentang dan uuid cacat ditolak 400", func(t *testing.T) {
		h := newAdminServer(&fakeRepo{}, nil, adminTestKey)

		badDur := httptest.NewRequest(http.MethodPost, "/api/v1/admin/chat/users/"+validUserID+"/mute",
			strings.NewReader(`{"duration_minutes":50000}`))
		badDur.Header.Set(AdminKeyHeader, adminTestKey)
		if rec := do(h, badDur); rec.Code != http.StatusBadRequest {
			t.Fatalf("durasi > max status = %d, mau 400", rec.Code)
		}

		badUUID := httptest.NewRequest(http.MethodPost, "/api/v1/admin/chat/users/bad-id/mute",
			strings.NewReader(`{"duration_minutes":10}`))
		badUUID.Header.Set(AdminKeyHeader, adminTestKey)
		if rec := do(h, badUUID); rec.Code != http.StatusBadRequest {
			t.Fatalf("bad UUID status = %d, mau 400", rec.Code)
		}
	})

	t.Run("tanpa admin key 401 dan user tidak ada 404", func(t *testing.T) {
		hMissing := newAdminServer(&fakeRepo{muteMissing: true}, nil, adminTestKey)

		noKey := httptest.NewRequest(http.MethodPost, "/api/v1/admin/chat/users/"+validUserID+"/mute",
			strings.NewReader(`{"duration_minutes":10}`))
		if rec := do(hMissing, noKey); rec.Code != http.StatusUnauthorized {
			t.Fatalf("no key status = %d, mau 401", rec.Code)
		}

		notFound := httptest.NewRequest(http.MethodPost, "/api/v1/admin/chat/users/"+validUserID+"/mute",
			strings.NewReader(`{"duration_minutes":10}`))
		notFound.Header.Set(AdminKeyHeader, adminTestKey)
		if rec := do(hMissing, notFound); rec.Code != http.StatusNotFound {
			t.Fatalf("missing user status = %d, mau 404", rec.Code)
		}
	})
}
