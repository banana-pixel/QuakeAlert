// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package dispatch

import (
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

func TestServeWS_ConnectBroadcastDisconnect(t *testing.T) {
	h := NewHub(slog.New(slog.NewTextHandler(io.Discard, nil)), func(*http.Request) bool { return true })
	srv := httptest.NewServer(http.HandlerFunc(h.ServeWS))
	defer srv.Close()

	wsURL := "ws" + strings.TrimPrefix(srv.URL, "http")
	c1, _, err := websocket.DefaultDialer.Dial(wsURL, nil)
	if err != nil {
		t.Fatalf("dial c1: %v", err)
	}
	defer c1.Close()

	c2, _, err := websocket.DefaultDialer.Dial(wsURL, nil)
	if err != nil {
		t.Fatalf("dial c2: %v", err)
	}
	defer c2.Close()

	deadline := time.Now().Add(1 * time.Second)
	for time.Now().Before(deadline) {
		if h.Count() == 2 {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	if got := h.Count(); got != 2 {
		t.Fatalf("hub.Count() = %d, want 2", got)
	}

	sent := h.Broadcast(&AlertMessage{
		Type:       TypeAlert,
		EventID:    "evt-ws-serve-test",
		EventState: "UNCONFIRMED",
	})
	if sent != 2 {
		t.Fatalf("Broadcast() sent = %d, want 2", sent)
	}

	for i, c := range []*websocket.Conn{c1, c2} {
		_ = c.SetReadDeadline(time.Now().Add(2 * time.Second))
		_, raw, err := c.ReadMessage()
		if err != nil {
			t.Fatalf("c%d ReadMessage: %v", i+1, err)
		}
		var got AlertMessage
		if err := json.Unmarshal(raw, &got); err != nil {
			t.Fatalf("c%d unmarshal: %v", i+1, err)
		}
		if got.EventID != "evt-ws-serve-test" || got.Type != TypeAlert {
			t.Fatalf("c%d got = %+v, want evt-ws-serve-test / %s", i+1, got, TypeAlert)
		}
	}

	_ = c1.Close()
	_ = c2.Close()

	deadline = time.Now().Add(1 * time.Second)
	for time.Now().Before(deadline) {
		if h.Count() == 0 {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	if got := h.Count(); got != 0 {
		t.Fatalf("hub.Count() after close = %d, want 0", got)
	}
}
