// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"bytes"
	"context"
	"encoding/json"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/banana-pixel/quakealert/server/internal/store"
)

func TestOpenAIModeration(t *testing.T) {
	origEndpoint := openAIModerationEndpoint
	origClient := openAIModerationClient
	t.Cleanup(func() {
		openAIModerationEndpoint = origEndpoint
		openAIModerationClient = origClient
	})

	t.Run("empty api key fails open", func(t *testing.T) {
		t.Setenv("OPENAI_MODERATION_API_KEY", "")
		if isFlaggedByOpenAIModeration(context.Background(), nil, "I will hurt you") {
			t.Fatal("expected false when API key is empty")
		}
	})

	t.Run("flagged true blocks message", func(t *testing.T) {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"results":[{"flagged":true,"category_scores":{"harassment":0.9}}]}`))
		}))
		defer srv.Close()

		openAIModerationEndpoint = srv.URL
		openAIModerationClient = srv.Client()
		t.Setenv("OPENAI_MODERATION_API_KEY", "test-key")

		if !isFlaggedByOpenAIModeration(context.Background(), nil, "bad text") {
			t.Fatal("expected true when flagged=true")
		}
	})

	t.Run("strict threshold blocks harassment score", func(t *testing.T) {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"results":[{"flagged":false,"category_scores":{"harassment":0.50}}]}`))
		}))
		defer srv.Close()

		openAIModerationEndpoint = srv.URL
		openAIModerationClient = srv.Client()
		t.Setenv("OPENAI_MODERATION_API_KEY", "test-key")

		if !isFlaggedByOpenAIModeration(context.Background(), nil, "insult") {
			t.Fatal("expected true when harassment score >= 0.45")
		}
	})

	t.Run("non-200 fails open", func(t *testing.T) {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.WriteHeader(http.StatusTooManyRequests)
		}))
		defer srv.Close()

		openAIModerationEndpoint = srv.URL
		openAIModerationClient = srv.Client()
		t.Setenv("OPENAI_MODERATION_API_KEY", "test-key")

		if isFlaggedByOpenAIModeration(context.Background(), nil, "hello") {
			t.Fatal("expected false on non-200 status")
		}
	})

	t.Run("200 below threshold allows message", func(t *testing.T) {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"results":[{"flagged":false,"category_scores":{"harassment":0.10}}]}`))
		}))
		defer srv.Close()

		openAIModerationEndpoint = srv.URL
		openAIModerationClient = srv.Client()
		t.Setenv("OPENAI_MODERATION_API_KEY", "test-key")

		if isFlaggedByOpenAIModeration(context.Background(), nil, "gempa terasa di Bandung") {
			t.Fatal("expected false when flagged=false and scores below threshold")
		}
	})

	t.Run("payload contains only model and input", func(t *testing.T) {
		var raw map[string]any
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if err := json.NewDecoder(r.Body).Decode(&raw); err != nil {
				t.Fatalf("decode request body: %v", err)
			}
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"results":[{"flagged":false,"category_scores":{}}]}`))
		}))
		defer srv.Close()

		openAIModerationEndpoint = srv.URL
		openAIModerationClient = srv.Client()
		t.Setenv("OPENAI_MODERATION_API_KEY", "test-key")

		if isFlaggedByOpenAIModeration(context.Background(), nil, "halo gempa") {
			t.Fatal("expected false")
		}
		if len(raw) != 2 || raw["model"] != "omni-moderation-latest" || raw["input"] != "halo gempa" {
			t.Fatalf("unexpected moderation payload: %+v", raw)
		}
	})

	t.Run("401 fails open and increments counter", func(t *testing.T) {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.WriteHeader(http.StatusUnauthorized)
		}))
		defer srv.Close()

		openAIModerationEndpoint = srv.URL
		openAIModerationClient = srv.Client()
		t.Setenv("OPENAI_MODERATION_API_KEY", "test-key")

		before := openAIModerationFailOpenCount()
		if isFlaggedByOpenAIModeration(context.Background(), nil, "hello") {
			t.Fatal("expected false on 401")
		}
		if got := openAIModerationFailOpenCount() - before; got != 1 {
			t.Fatalf("fail-open counter delta = %d, want 1", got)
		}
	})

	t.Run("500 fails open and increments counter", func(t *testing.T) {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.WriteHeader(http.StatusInternalServerError)
		}))
		defer srv.Close()

		openAIModerationEndpoint = srv.URL
		openAIModerationClient = srv.Client()
		t.Setenv("OPENAI_MODERATION_API_KEY", "test-key")

		before := openAIModerationFailOpenCount()
		if isFlaggedByOpenAIModeration(context.Background(), nil, "hello") {
			t.Fatal("expected false on 500")
		}
		if got := openAIModerationFailOpenCount() - before; got != 1 {
			t.Fatalf("fail-open counter delta = %d, want 1", got)
		}
	})

	t.Run("timeout fails open and increments counter", func(t *testing.T) {
		done := make(chan struct{})
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			select {
			case <-r.Context().Done():
			case <-done:
			}
		}))
		defer srv.Close()
		defer close(done)

		openAIModerationEndpoint = srv.URL
		openAIModerationClient = &http.Client{Timeout: 50 * time.Millisecond}
		t.Setenv("OPENAI_MODERATION_API_KEY", "test-key")

		before := openAIModerationFailOpenCount()
		if isFlaggedByOpenAIModeration(context.Background(), nil, "hello") {
			t.Fatal("expected false on timeout")
		}
		if got := openAIModerationFailOpenCount() - before; got != 1 {
			t.Fatalf("fail-open counter delta = %d, want 1", got)
		}
	})

	t.Run("malformed json fails open and increments counter", func(t *testing.T) {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{bad`))
		}))
		defer srv.Close()

		openAIModerationEndpoint = srv.URL
		openAIModerationClient = srv.Client()
		t.Setenv("OPENAI_MODERATION_API_KEY", "test-key")

		before := openAIModerationFailOpenCount()
		if isFlaggedByOpenAIModeration(context.Background(), nil, "hello") {
			t.Fatal("expected false on malformed json")
		}
		if got := openAIModerationFailOpenCount() - before; got != 1 {
			t.Fatalf("fail-open counter delta = %d, want 1", got)
		}
	})

	t.Run("empty results logs warn and increments counter", func(t *testing.T) {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{"results":[]}`))
		}))
		defer srv.Close()

		openAIModerationEndpoint = srv.URL
		openAIModerationClient = srv.Client()
		t.Setenv("OPENAI_MODERATION_API_KEY", "test-key")

		var buf bytes.Buffer
		log := slog.New(slog.NewTextHandler(&buf, nil))
		before := openAIModerationFailOpenCount()
		if isFlaggedByOpenAIModeration(context.Background(), log, "hello") {
			t.Fatal("expected false on empty results")
		}
		if got := openAIModerationFailOpenCount() - before; got != 1 {
			t.Fatalf("fail-open counter delta = %d, want 1", got)
		}
		if !strings.Contains(buf.String(), "openai moderation empty results") {
			t.Fatalf("expected warn log for empty results, got %q", buf.String())
		}
	})
}

func TestCreateChatMessage_ThrottledRequestSkipsOpenAIModeration(t *testing.T) {
	origEndpoint := openAIModerationEndpoint
	origClient := openAIModerationClient
	t.Cleanup(func() {
		openAIModerationEndpoint = origEndpoint
		openAIModerationClient = origClient
	})

	var hits atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"results":[{"flagged":false,"category_scores":{}}]}`))
	}))
	defer srv.Close()

	openAIModerationEndpoint = srv.URL
	openAIModerationClient = srv.Client()
	t.Setenv("OPENAI_MODERATION_API_KEY", "test-key")

	_, h := chatServer(&fakeRepo{}, NewMemoryRateLimiter(), nil)

	// 1. First send by u-1 succeeds and hits moderation once.
	first := do(h, authedRequest(http.MethodPost, "/api/v1/chat/messages", `{"message":"gempa terasa"}`, testSecret, "u-1"))
	if first.Code != http.StatusCreated {
		t.Fatalf("first status = %d, want 201: %s", first.Code, first.Body.String())
	}
	if hits.Load() != 1 {
		t.Fatalf("hits after first send = %d, want 1", hits.Load())
	}

	// 2. Second immediate send by u-1 is rate-limited (per-user window) with zero extra egress.
	second := do(h, authedRequest(http.MethodPost, "/api/v1/chat/messages", `{"message":"gempa lagi"}`, testSecret, "u-1"))
	if second.Code != http.StatusTooManyRequests {
		t.Fatalf("second status = %d, want 429: %s", second.Code, second.Body.String())
	}
	if hits.Load() != 1 {
		t.Fatalf("hits after per-user throttle = %d, want 1", hits.Load())
	}

	// 3. Duplicate body check blocks before moderation egress.
	dupRepo := &fakeRepo{lastChat: &store.ChatMessage{Body: "butuh bantuan", CreatedAt: time.Now()}}
	_, dupH := chatServer(dupRepo, NewMemoryRateLimiter(), nil)
	dup := do(dupH, authedRequest(http.MethodPost, "/api/v1/chat/messages", `{"message":"butuh bantuan"}`, testSecret, "u-dup"))
	if dup.Code != http.StatusTooManyRequests {
		t.Fatalf("dup status = %d, want 429: %s", dup.Code, dup.Body.String())
	}
	if hits.Load() != 1 {
		t.Fatalf("hits after duplicate check = %d, want 1", hits.Load())
	}

	// 4. Per-IP burst limit blocks before moderation egress.
	for i := 0; i < chatIPBurstMax; i++ {
		uid := "burst-mod-" + string(rune('a'+i))
		req := authedRequest(http.MethodPost, "/api/v1/chat/messages", `{"message":"laporan `+uid+`"}`, testSecret, uid)
		req.RemoteAddr = "198.51.100.88:43210"
		res := do(h, req)
		if res.Code != http.StatusCreated {
			t.Fatalf("burst %d status = %d, want 201: %s", i+1, res.Code, res.Body.String())
		}
	}
	beforeBurstBlock := hits.Load()
	overReq := authedRequest(http.MethodPost, "/api/v1/chat/messages", `{"message":"melebihi burst"}`, testSecret, "burst-mod-over")
	overReq.RemoteAddr = "198.51.100.88:43211"
	overRes := do(h, overReq)
	if overRes.Code != http.StatusTooManyRequests {
		t.Fatalf("over-burst status = %d, want 429: %s", overRes.Code, overRes.Body.String())
	}
	if hits.Load() != beforeBurstBlock {
		t.Fatalf("hits after IP burst throttle = %d, want %d", hits.Load(), beforeBurstBlock)
	}
}
