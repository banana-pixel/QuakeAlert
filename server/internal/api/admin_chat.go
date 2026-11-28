// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"net/http"
	"time"

	"github.com/go-chi/chi/v5"
)

// --- Moderasi chat darurat oleh operator (CHT-002) ---

const maxChatMuteMinutes = 43_200 // 30 hari

type deleteChatMessageResponse struct {
	MessageID string `json:"message_id"`
	Deleted   bool   `json:"deleted"`
}

// HandleAdminDeleteChatMessage melayani DELETE /api/v1/admin/chat/messages/{messageID}.
func (s *Server) HandleAdminDeleteChatMessage(w http.ResponseWriter, r *http.Request) {
	messageID := chi.URLParam(r, "messageID")
	if !clientMessageIDPattern.MatchString(messageID) {
		writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "message_id harus UUID yang valid")
		return
	}

	deleted, err := s.repo.DeleteChatMessage(r.Context(), messageID)
	if err != nil {
		s.log.Error("gagal hapus pesan chat", "message_id", messageID, "err", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal menghapus pesan chat")
		return
	}
	if !deleted {
		writeError(w, http.StatusNotFound, "NOT_FOUND", "pesan chat tidak ditemukan")
		return
	}

	s.log.Warn("pesan chat dihapus operator", "message_id", messageID, "ip", clientIP(r))
	writeJSON(w, http.StatusOK, deleteChatMessageResponse{MessageID: messageID, Deleted: true})
}

type muteChatUserRequest struct {
	DurationMinutes int `json:"duration_minutes"`
}

type muteChatUserResponse struct {
	UserID     string  `json:"user_id"`
	MutedUntil *string `json:"muted_until"`
}

// HandleAdminMuteChatUser melayani POST /api/v1/admin/chat/users/{userID}/mute.
// duration_minutes = 0 mencabut mute; 1..43200 menetapkan mute selama durasi tersebut.
func (s *Server) HandleAdminMuteChatUser(w http.ResponseWriter, r *http.Request) {
	userID := chi.URLParam(r, "userID")
	if !clientMessageIDPattern.MatchString(userID) {
		writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "user_id harus UUID yang valid")
		return
	}

	var req muteChatUserRequest
	if !s.decodeBody(w, r, &req) {
		return
	}
	if req.DurationMinutes < 0 || req.DurationMinutes > maxChatMuteMinutes {
		writeError(w, http.StatusBadRequest, "INVALID_ARGUMENT", "duration_minutes harus 0..43200")
		return
	}

	var until *time.Time
	var untilISO *string
	if req.DurationMinutes > 0 {
		t := time.Now().UTC().Add(time.Duration(req.DurationMinutes) * time.Minute)
		until = &t
		s := t.Format(time.RFC3339)
		untilISO = &s
	}

	updated, err := s.repo.SetUserChatMute(r.Context(), userID, until)
	if err != nil {
		s.log.Error("gagal set mute user chat", "user_id", userID, "err", err)
		writeError(w, http.StatusInternalServerError, "INTERNAL", "gagal memperbarui status mute chat")
		return
	}
	if !updated {
		writeError(w, http.StatusNotFound, "NOT_FOUND", "user tidak ditemukan")
		return
	}

	s.log.Warn("status mute chat user diubah operator",
		"user_id", userID, "duration_minutes", req.DurationMinutes, "ip", clientIP(r))
	writeJSON(w, http.StatusOK, muteChatUserResponse{UserID: userID, MutedUntil: untilISO})
}
