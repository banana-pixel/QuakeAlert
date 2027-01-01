// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package dispatch

import (
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

func TestServeWS_PerUserEvictsOldest(t *testing.T) {
	h := NewHub(slog.New(slog.NewTextHandler(io.Discard, nil)), func(*http.Request) bool { return true })
	h.SetUserResolver(func(r *http.Request) string { return r.URL.Query().Get("uid") })

	srv := httptest.NewServer(http.HandlerFunc(h.ServeWS))
	defer srv.Close()

	wsURL := "ws" + strings.TrimPrefix(srv.URL, "http") + "?uid=user-1"
	conns := make([]*websocket.Conn, 0, 5)
	for i := 0; i < 5; i++ {
		c, _, err := websocket.DefaultDialer.Dial(wsURL, nil)
		if err != nil {
			t.Fatalf("dial %d: %v", i, err)
		}
		conns = append(conns, c)
		defer c.Close()
	}

	deadline := time.Now().Add(time.Second)
	for time.Now().Before(deadline) {
		if h.Count() == 3 {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	if got := h.Count(); got != 3 {
		t.Fatalf("hub.Count() = %d, want 3 (per-user cap with oldest eviction)", got)
	}
}
