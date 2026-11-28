// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

//go:build ignore

// Run explicitly: go run scripts/t04_device_harness.go -help
package main

import (
	"bufio"
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"flag"
	"fmt"
	"io"
	"log/slog"
	"math"
	"net"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/banana-pixel/quakealert/server/internal/api"
	"github.com/banana-pixel/quakealert/server/internal/dispatch"
)

var steps = [...]string{"prelim", "final", "duplicate", "stale", "cleanup"}

// The connection wrapper observes Hub's actual transport, not an IP address or
// a count that could mistake a replacement connection for the selected device.
type watchedConn struct {
	net.Conn
	dead atomic.Bool
}

func (c *watchedConn) Read(p []byte) (int, error) {
	n, err := c.Conn.Read(p)
	if err != nil {
		c.dead.Store(true)
	}
	return n, err
}
func (c *watchedConn) Write(p []byte) (int, error) {
	n, err := c.Conn.Write(p)
	if err != nil {
		c.dead.Store(true)
	}
	return n, err
}
func (c *watchedConn) Close() error {
	c.dead.Store(true)
	return c.Conn.Close()
}

type watchedWriter struct {
	http.ResponseWriter
	conn *watchedConn
}

func (w *watchedWriter) Hijack() (net.Conn, *bufio.ReadWriter, error) {
	h, ok := w.ResponseWriter.(http.Hijacker)
	if !ok {
		return nil, nil, errors.New("hijacking unavailable")
	}
	c, rw, err := h.Hijack()
	if err != nil {
		return nil, nil, err
	}
	w.conn = &watchedConn{Conn: c}
	return w.conn, rw, nil
}

type harness struct {
	mu       sync.Mutex
	hub      *dispatch.Hub
	conn     *watchedConn
	selected *watchedConn
	invalid  bool
	index    int
	pending  string
	started  time.Time
	base     dispatch.AlertMessage
	final    dispatch.AlertMessage
	log      *slog.Logger
	now      func() time.Time
}

func newHarness(lat, lon float64, log *slog.Logger) (*harness, error) {
	if math.IsNaN(lat) || math.IsNaN(lon) || math.Abs(lat) > 90 || math.Abs(lon) > 180 {
		return nil, errors.New("explicit valid test-device coordinates required")
	}
	var id [16]byte
	if _, err := rand.Read(id[:]); err != nil {
		return nil, err
	}
	return &harness{
		hub: dispatch.NewHub(log, func(r *http.Request) bool { return r.Header.Get("Origin") == "" }),
		log: log, now: time.Now,
		base: dispatch.AlertMessage{
			Type: "EARTHQUAKE_ALERT", EventID: "test-t04-" + hex.EncodeToString(id[:]),
			EventState: "UNCONFIRMED", EventRevision: 2, IsTest: true,
			MMI: "VI", IntensityLabel: "strong", PGAGal: 150,
			CentroidLat: lat, CentroidLon: lon, LocationName: "T-04 DEVICE TEST — NOT AN EARTHQUAKE",
			NodeCount: 1, ValidityMs: 60000,
		},
	}, nil
}

func (h *harness) serveWS(w http.ResponseWriter, r *http.Request) {
	h.mu.Lock()
	defer h.mu.Unlock()
	// Never admit a second session, even after the first has disconnected.
	if h.conn != nil || h.invalid {
		h.invalid = true
		h.log.Warn("run invalidated: additional authenticated WS connection")
		http.Error(w, "run invalidated; restart harness", http.StatusConflict)
		return
	}
	ww := &watchedWriter{ResponseWriter: w}
	h.hub.ServeWS(ww, r)
	if ww.conn != nil {
		h.conn = ww.conn
		h.log.Info("one WS transport admitted; verify the device then type select")
	}
}

func exactlyOne(n int) error {
	if n != 1 {
		return errors.New("exactly one client required")
	}
	return nil
}

func (h *harness) checkSession() error {
	n := 0
	if h.conn != nil && !h.conn.dead.Load() {
		n = 1
	}
	if h.invalid || exactlyOne(n) != nil || h.selected == nil || h.selected != h.conn {
		return errors.New("selected session unavailable or invalidated; no send")
	}
	return nil
}

// command is the only frame control surface: stdin, never HTTP or arbitrary JSON.
func (h *harness) command(line string) error {
	h.mu.Lock()
	defer h.mu.Unlock()
	if line == "select" {
		if h.invalid || h.conn == nil || h.conn.dead.Load() || h.selected != nil {
			return errors.New("cannot select: need one fresh connection")
		}
		h.selected = h.conn
		h.log.Info("selected transport; operator must verify this is the intended debug device")
		return nil
	}
	if err := h.checkSession(); err != nil {
		return err
	}
	if strings.HasPrefix(line, "observed ") {
		if h.pending == "" || line != "observed "+h.pending {
			return errors.New("acknowledgment must name the pending step")
		}
		h.log.Info("operator reports device observation", "step", h.pending, "event_id", h.base.EventID)
		h.pending = ""
		return nil
	}
	if line == "cleanup" {
		if h.index == 0 || h.index == len(steps) {
			return errors.New("no unfinished sequence to clean up")
		}
		// Emergency cleanup is permitted even if receipt of the last frame is uncertain.
		h.index = 4
		h.pending = ""
	} else if line != "next" {
		return errors.New("commands: select, next, observed <step>, cleanup, quit")
	}
	if h.pending != "" {
		return errors.New("observe device outcome and acknowledge pending step first")
	}
	if h.index >= len(steps) {
		return errors.New("sequence complete; new process required for a new run")
	}
	if h.index > 0 && h.index < 4 && h.now().Sub(h.started) > 45*time.Second {
		return errors.New("45-second sequence window exceeded; use cleanup, not automatic test expiry")
	}
	if h.index == 0 {
		h.started = h.now()
	}
	m := h.frame(h.index)
	// Last operation before enqueue: no scenario, including cleanup, can omit this.
	m.IsTest = true
	n := h.hub.Broadcast(&m)
	h.log.Info("WS enqueue only; NOT device receipt", "step", steps[h.index], "event_id", m.EventID,
		"revision", m.EventRevision, "event_state", m.EventState, "trusted_local", m.TrustedLocal, "enqueued", n)
	if exactlyOne(n) != nil || h.conn.dead.Load() {
		h.invalid = true
		return errors.New("enqueue/session failure; outcome uncertain, no retry or reconnect replay")
	}
	h.pending = steps[h.index]
	h.index++
	return nil
}

func (h *harness) frame(i int) dispatch.AlertMessage {
	m := h.base
	m.Timestamp = h.now().UnixMilli()
	switch i {
	case 1:
		m.TrustedLocal = true
		h.final = m
	case 2:
		// Exact duplicate uses the original FINAL timestamp, still inside validity.
		m = h.final
	case 3:
		m.EventRevision = 1 // lower revision; ordinary PRELIM semantics
	case 4:
		m.Type = "EVENT_RESOLVED"
		m.EventState = "CANCELLED"
	}
	return m
}

func loopbackListener(port int) (net.Listener, error) {
	if port < 0 || port > 65535 {
		return nil, errors.New("invalid port")
	}
	return net.Listen("tcp4", net.JoinHostPort("127.0.0.1", strconv.Itoa(port)))
}

// No host parameter, environment proxy, DNS, redirect following, or arbitrary
// destination: every permitted request goes to this explicit IPv4 local port.
func localClient(port int) (*http.Client, *url.URL, error) {
	if port < 1 || port > 65535 {
		return nil, nil, errors.New("explicit local backend port required")
	}
	u, _ := url.Parse("http://127.0.0.1:" + strconv.Itoa(port))
	transport := &http.Transport{Proxy: nil, DialContext: (&net.Dialer{Timeout: 3 * time.Second}).DialContext}
	return &http.Client{Transport: transport, Timeout: 5 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}, u, nil
}

func routes(h *harness, secret []byte, upstreamPort int) (http.Handler, error) {
	client, upstream, err := localClient(upstreamPort)
	if err != nil {
		return nil, err
	}
	proxy := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		u := *upstream
		u.Path = r.URL.Path
		u.RawQuery = r.URL.RawQuery
		body := http.MaxBytesReader(w, r.Body, 16<<10)
		req, err := http.NewRequestWithContext(r.Context(), r.Method, u.String(), body)
		if err != nil {
			http.Error(w, "invalid request", 400)
			return
		}
		// No cookies, forwarded host, proxy authorization or caller routing headers.
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Authorization", r.Header.Get("Authorization"))
		resp, err := client.Do(req)
		if err != nil {
			http.Error(w, "local backend unavailable", 502)
			return
		}
		defer resp.Body.Close()
		if resp.StatusCode >= 300 && resp.StatusCode < 400 {
			http.Error(w, "upstream redirects forbidden", 502)
			return
		}
		data, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20+1))
		if err != nil || len(data) > 1<<20 {
			http.Error(w, "invalid backend response", 502)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		w.Header().Set("Cache-Control", "no-store")
		w.WriteHeader(resp.StatusCode)
		_, _ = w.Write(data)
	})
	auth := api.AuthMiddleware(secret, h.log)
	ws := auth(http.HandlerFunc(h.serveWS))
	protected := auth(proxy)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.IsAbs() || r.URL.RawPath != "" || strings.Contains(r.URL.Path, "..") {
			http.Error(w, "non-canonical target forbidden", 400)
			return
		}
		switch r.Method + " " + r.URL.Path {
		case "GET /ws":
			if r.URL.RawQuery != "" {
				http.Error(w, "WS query forbidden", 400)
				return
			}
			ws.ServeHTTP(w, r)
		case "POST /api/v1/auth/anonymous", "GET /healthz":
			if r.URL.RawQuery != "" {
				http.Error(w, "query forbidden", 400)
				return
			}
			proxy.ServeHTTP(w, r)
		case "GET /api/v1/events", "GET /api/v1/sensors", "PUT /api/v1/users/location":
			protected.ServeHTTP(w, r)
		default:
			http.Error(w, "route disabled in WS-only harness", http.StatusForbidden)
		}
	}), nil
}

func main() {
	port := flag.Int("port", 8080, "IPv4 loopback listener port")
	backend := flag.Int("backend-port", 0, "required isolated local backend port")
	keyFile := flag.String("local-jwt-secret-file", "", "required private file with local-only backend JWT signing secret")
	lat := flag.Float64("latitude", math.NaN(), "required test-device latitude")
	lon := flag.Float64("longitude", math.NaN(), "required test-device longitude")
	isolated := flag.Bool("confirm-isolated", false, "attest local-only backend/key, dedicated debug device and Firebase isolation checked")
	flag.Parse()
	log := slog.New(slog.NewTextHandler(os.Stderr, nil))
	if !*isolated || *keyFile == "" || *port == *backend || flag.NArg() != 0 {
		log.Error("explicit isolation attestation, secret file and distinct ports required")
		os.Exit(1)
	}
	info, err := os.Stat(*keyFile)
	if err != nil || !info.Mode().IsRegular() || info.Mode().Perm()&0077 != 0 || info.Size() > 4096 {
		log.Error("secret file must be a private regular file (0600 or stricter)")
		os.Exit(1)
	}
	secret, err := os.ReadFile(*keyFile)
	secret = []byte(strings.TrimSpace(string(secret)))
	if err != nil || len(secret) < 32 {
		log.Error("local JWT signing secret must have at least 32 bytes")
		os.Exit(1)
	}
	h, err := newHarness(*lat, *lon, log)
	if err != nil {
		log.Error("invalid harness settings")
		os.Exit(1)
	}
	handler, err := routes(h, secret, *backend)
	if err != nil {
		log.Error("invalid local backend port")
		os.Exit(1)
	}
	ln, err := loopbackListener(*port)
	if err != nil {
		log.Error("cannot bind IPv4 loopback listener")
		os.Exit(1)
	}
	server := &http.Server{Handler: handler, ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 10 * time.Second, WriteTimeout: 10 * time.Second, MaxHeaderBytes: 8192}
	go func() { _ = server.Serve(ln) }()
	defer func() {
		h.mu.Lock()
		if h.conn != nil {
			_ = h.conn.Close()
		}
		h.mu.Unlock()
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		_ = server.Shutdown(ctx)
	}()
	fmt.Println("WS-only harness", ln.Addr(), "event", h.base.EventID)
	fmt.Println("Verify ONE debug device; select; next; observed prelim; next; observed final; next; observed duplicate; next; observed stale; next; observed cleanup; quit")
	fmt.Println("Observed means inspected device outcome, not PASS. Use cleanup early on failure. Disconnect invalidates run; never auto-replay.")
	scanner := bufio.NewScanner(os.Stdin)
	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "quit" {
			break
		}
		if err := h.command(line); err != nil {
			log.Warn(err.Error())
		}
	}
	h.mu.Lock()
	unfinished := h.index > 0 && (h.index < len(steps) || h.pending != "")
	h.mu.Unlock()
	if unfinished {
		log.Warn("cleanup NOT confirmed; inspect and clear debug device manually")
	}
}
