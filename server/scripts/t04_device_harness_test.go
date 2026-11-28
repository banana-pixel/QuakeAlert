// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

//go:build ignore

// Standalone test for the ignored T-04 device harness. Run explicitly:
//
//	go test scripts/t04_device_harness.go scripts/t04_device_harness_test.go
//
// Normal `go test ./...` does NOT execute this file because of the ignore tag;
// that is intentional: the harness is a development tool, not a package.
package main

import (
	"encoding/json"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/banana-pixel/quakealert/server/internal/api"
	"github.com/gorilla/websocket"
)

const testSecret = "t04-harness-test-secret-0123456789abcdef"

type discard struct{}

func (discard) Write(p []byte) (int, error) { return len(p), nil }

func newHarnessForTest(t *testing.T) *harness {
	t.Helper()
	h, err := newHarness(-6.2, 106.8, slog.New(slog.NewTextHandler(discard{}, nil)))
	if err != nil {
		t.Fatalf("newHarness: %v", err)
	}
	return h
}

// harnessTestServer starts the full routes() handler (WS + proxied backend) on
// httptest's loopback listener, exercising the real auth, allowlist, and Hub
// upgrade path against a real WebSocket client.
func harnessTestServer(t *testing.T) (*harness, *httptest.Server, []byte) {
	t.Helper()
	h := newHarnessForTest(t)

	// Minimal isolated "local backend": answers only the proxied routes.
	backend := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(`{"ok":true}`))
	}))
	t.Cleanup(backend.Close)

	port, err := strconv.Atoi(strings.TrimPrefix(backend.URL, "http://127.0.0.1:"))
	if err != nil {
		t.Fatalf("backend port: %v", err)
	}
	handler, err := routes(h, []byte(testSecret), port)
	if err != nil {
		t.Fatalf("routes: %v", err)
	}
	srv := httptest.NewServer(handler)
	t.Cleanup(srv.Close)
	return h, srv, []byte(testSecret)
}

func dialWS(t *testing.T, srv *httptest.Server, secret []byte) (*websocket.Conn, *http.Response) {
	t.Helper()
	tok, err := api.MintHS256("device-under-test", secret, time.Hour)
	if err != nil {
		t.Fatalf("mint token: %v", err)
	}
	u := "ws" + strings.TrimPrefix(srv.URL, "http") + "/ws"
	hdr := http.Header{}
	hdr.Set("Authorization", "Bearer "+tok)
	conn, resp, err := websocket.DefaultDialer.Dial(u, hdr)
	if err != nil {
		t.Fatalf("dial %s: %v (resp=%v)", u, err, resp)
	}
	return conn, resp
}

func waitForDead(t *testing.T, c *watchedConn) {
	t.Helper()
	deadline := time.Now().Add(2 * time.Second)
	for time.Now().Before(deadline) {
		if c.dead.Load() {
			return
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatal("harness never observed the client disconnect")
}

func readFrame(t *testing.T, conn *websocket.Conn) map[string]any {
	t.Helper()
	conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	_, payload, err := conn.ReadMessage()
	if err != nil {
		t.Fatalf("read frame: %v", err)
	}
	var m map[string]any
	if err := json.Unmarshal(payload, &m); err != nil {
		t.Fatalf("unmarshal frame: %v", err)
	}
	return m
}

func runStep(t *testing.T, h *harness, conn *websocket.Conn, step string) map[string]any {
	t.Helper()
	if err := h.command("next"); err != nil {
		t.Fatalf("next (%s): %v", step, err)
	}
	frame := readFrame(t, conn)
	if err := h.command("observed " + step); err != nil {
		t.Fatalf("observed %s: %v", step, err)
	}
	return frame
}

func str(m map[string]any, key string) string {
	v, _ := m[key].(string)
	return v
}

func num(m map[string]any, key string) float64 {
	v, _ := m[key].(float64)
	return v
}

// --- Full sequence over a real WebSocket -------------------------------------

func TestFullSequenceOverRealWebSocket(t *testing.T) {
	h, srv, secret := harnessTestServer(t)
	conn, _ := dialWS(t, srv, secret)
	defer conn.Close()

	if err := h.command("select"); err != nil {
		t.Fatalf("select: %v", err)
	}

	prelim := runStep(t, h, conn, "prelim")
	if str(prelim, "type") != "EARTHQUAKE_ALERT" || str(prelim, "event_state") != "UNCONFIRMED" {
		t.Fatalf("bad prelim frame: %v", prelim)
	}
	if _, has := prelim["trusted_local"]; has {
		t.Fatalf("prelim must omit trusted_local, got %v", prelim["trusted_local"])
	}
	if num(prelim, "event_revision") == 0 {
		t.Fatal("prelim revision must be non-zero")
	}
	if prelim["is_test"] != true {
		t.Fatal("prelim must be test-marked on the wire")
	}
	rev := num(prelim, "event_revision")

	final := runStep(t, h, conn, "final")
	if final["trusted_local"] != true {
		t.Fatalf("final must carry trusted_local=true, got %v", final)
	}
	if num(final, "event_revision") != rev {
		t.Fatalf("final revision %v must equal prelim revision %v", final["event_revision"], rev)
	}
	if str(final, "event_id") != str(prelim, "event_id") {
		t.Fatal("final must share the prelim event id")
	}

	dup := runStep(t, h, conn, "duplicate")
	if str(dup, "type") != "EARTHQUAKE_ALERT" || dup["trusted_local"] != true {
		t.Fatalf("duplicate must be an alert FINAL, got %v", dup)
	}

	stale := runStep(t, h, conn, "stale")
	if num(stale, "event_revision") >= rev {
		t.Fatalf("stale revision %v must be below %v", stale["event_revision"], rev)
	}

	cleanup := runStep(t, h, conn, "cleanup")
	if str(cleanup, "type") != "EVENT_RESOLVED" {
		t.Fatalf("cleanup type must be EVENT_RESOLVED, got %q", str(cleanup, "type"))
	}
	if str(cleanup, "event_id") != str(prelim, "event_id") {
		t.Fatal("cleanup must target the same event id")
	}
	if cleanup["is_test"] != true {
		t.Fatal("cleanup must be test-marked on the wire")
	}

	// Sequence complete: a further next must be refused (no replay/restart).
	if err := h.command("next"); err == nil {
		t.Fatal("next after the completed sequence must be refused")
	}
}

// --- Fail-closed session ownership -------------------------------------------

func TestSecondConnectionRejectedAndInvalidatesRun(t *testing.T) {
	h, srv, secret := harnessTestServer(t)
	conn, _ := dialWS(t, srv, secret)
	defer conn.Close()
	if err := h.command("select"); err != nil {
		t.Fatalf("select: %v", err)
	}

	// A second authenticated dial must be refused before joining the Hub.
	_, resp, err := websocket.DefaultDialer.Dial(
		"ws"+strings.TrimPrefix(srv.URL, "http")+"/ws",
		http.Header{"Authorization": {"Bearer " + mustToken(t, secret)}})
	if err == nil {
		t.Fatal("second WS dial must fail")
	}
	if resp == nil || resp.StatusCode != http.StatusConflict {
		t.Fatalf("second dial must get 409, got resp=%v err=%v", resp, err)
	}

	// The run is invalidated; the first client can no longer send.
	if err := h.command("next"); err == nil {
		t.Fatal("next after a second-connection attempt must be refused")
	}
}

func mustToken(t *testing.T, secret []byte) string {
	t.Helper()
	tok, err := api.MintHS256("device-under-test", secret, time.Hour)
	if err != nil {
		t.Fatalf("mint: %v", err)
	}
	return tok
}

func TestDisconnectInvalidatesRunAndNeverReplays(t *testing.T) {
	h, srv, secret := harnessTestServer(t)
	conn, _ := dialWS(t, srv, secret)
	if err := h.command("select"); err != nil {
		t.Fatalf("select: %v", err)
	}
	if err := h.command("next"); err != nil {
		t.Fatalf("next (prelim): %v", err)
	}

	conn.Close()
	waitForDead(t, h.conn)

	// No retry, no replay: after disconnect every command fails closed.
	if err := h.command("next"); err == nil {
		t.Fatal("next after disconnect must be refused")
	}
	// A reconnect attempt must not resurrect the run either.
	_, resp, err := websocket.DefaultDialer.Dial(
		"ws"+strings.TrimPrefix(srv.URL, "http")+"/ws",
		http.Header{"Authorization": {"Bearer " + mustToken(t, secret)}})
	if err == nil {
		t.Fatal("reconnect after disconnect must be refused")
	}
	if resp != nil && resp.StatusCode != http.StatusConflict {
		t.Fatalf("reconnect must get 409, got %v", resp.StatusCode)
	}
	if err := h.command("observed prelim"); err == nil {
		t.Fatal("observed after disconnect must be refused")
	}
}

// --- Operator acknowledgment gating ------------------------------------------

func TestOperatorAcknowledgmentGatesSequence(t *testing.T) {
	h, srv, secret := harnessTestServer(t)
	conn, _ := dialWS(t, srv, secret)
	defer conn.Close()
	if err := h.command("select"); err != nil {
		t.Fatalf("select: %v", err)
	}

	if err := h.command("observed prelim"); err == nil {
		t.Fatal("observed without a pending step must be refused")
	}
	if err := h.command("next"); err != nil {
		t.Fatalf("next (prelim): %v", err)
	}
	readFrame(t, conn) // drain so nothing is pending on the wire
	if err := h.command("observed final"); err == nil {
		t.Fatal("observed with the wrong step name must be refused")
	}
	if err := h.command("next"); err == nil {
		t.Fatal("next before observing the pending step must be refused")
	}
	if err := h.command("observed prelim"); err != nil {
		t.Fatalf("observed prelim: %v", err)
	}
	if err := h.command("observed prelim"); err == nil {
		t.Fatal("double acknowledgment must be refused")
	}
}

// --- Frame marking survives a corrupted base ----------------------------------

func TestIsTestForcedBeforeBroadcast(t *testing.T) {
	h, srv, secret := harnessTestServer(t)
	conn, _ := dialWS(t, srv, secret)
	defer conn.Close()
	if err := h.command("select"); err != nil {
		t.Fatalf("select: %v", err)
	}

	h.base.IsTest = false // corrupt; the pre-broadcast assignment must repair
	if err := h.command("next"); err != nil {
		t.Fatalf("next: %v", err)
	}
	frame := readFrame(t, conn)
	if frame["is_test"] != true {
		t.Fatalf("is_test must be forced true immediately before broadcast, got %v", frame["is_test"])
	}
}

// --- Credentials never reach harness logs -------------------------------------

func TestLogsNeverContainCredentials(t *testing.T) {
	var buf strings.Builder
	h, err := newHarness(-6.2, 106.8, slog.New(slog.NewTextHandler(&buf, nil)))
	if err != nil {
		t.Fatalf("newHarness: %v", err)
	}

	backend := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
	}))
	defer backend.Close()
	port, _ := strconv.Atoi(strings.TrimPrefix(backend.URL, "http://127.0.0.1:"))
	handler, err := routes(h, []byte(testSecret), port)
	if err != nil {
		t.Fatalf("routes: %v", err)
	}
	srv := httptest.NewServer(handler)
	defer srv.Close()

	conn, _ := dialWS(t, srv, []byte(testSecret))
	defer conn.Close()
	_ = h.command("select")
	_ = h.command("next")
	_ = h.command("cleanup")

	if strings.Contains(buf.String(), testSecret) {
		t.Fatal("JWT secret must never appear in harness logs")
	}
	if strings.Contains(buf.String(), "Bearer") {
		t.Fatal("authorization material must never appear in harness logs")
	}
}

// --- Pure-logic checks ---------------------------------------------------------

func TestExactlyOneClientCount(t *testing.T) {
	if err := exactlyOne(1); err != nil {
		t.Fatalf("exactlyOne(1): %v", err)
	}
	if err := exactlyOne(0); err == nil {
		t.Fatal("exactlyOne(0) must fail")
	}
	if err := exactlyOne(2); err == nil {
		t.Fatal("exactlyOne(2) must fail")
	}
}

func TestUnselectedSessionRefusedWithoutHubClients(t *testing.T) {
	h := newHarnessForTest(t)
	if err := h.command("next"); err == nil {
		t.Fatal("next with no connection at all must be refused")
	}
}

func TestLoopbackListenerOnly(t *testing.T) {
	ln, err := loopbackListener(0)
	if err != nil {
		t.Fatalf("loopbackListener: %v", err)
	}
	defer ln.Close()
	if addr := ln.Addr().String(); !strings.HasPrefix(addr, "127.0.0.1:") {
		t.Fatalf("listener must bind 127.0.0.1, got %q", addr)
	}
	if _, err := loopbackListener(70000); err == nil {
		t.Fatal("port above 65535 must be rejected")
	}
}

func TestNewHarnessRejectsInvalidCoordinates(t *testing.T) {
	log := slog.New(slog.NewTextHandler(discard{}, nil))
	if _, err := newHarness(-6.2, 106.8, log); err != nil {
		t.Fatalf("valid coordinates must be accepted: %v", err)
	}
	if _, err := newHarness(91, 0, log); err == nil {
		t.Fatal("latitude above 90 must be rejected")
	}
	if _, err := newHarness(0, 181, log); err == nil {
		t.Fatal("longitude above 180 must be rejected")
	}
}
