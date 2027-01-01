// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package api

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"os"
	"strings"
	"sync/atomic"
	"time"
)

const (
	// Dijaga jauh di bawah defaultRequestIOTimeout (2s) agar bila OpenAI lambat
	// sistem dapat fail-open dan r.Context() masih memiliki cukup sisa waktu
	// untuk InsertChatMessage.
	openAIModerationTimeout  = 800 * time.Millisecond
	openAIModerationMaxBytes = 64 << 10
)

var (
	// Injectable test seams; tests mutating these must run serially (no t.Parallel())
	// and restore them via t.Cleanup.
	openAIModerationEndpoint = "https://api.openai.com/v1/moderations"
	openAIModerationClient   = &http.Client{Timeout: openAIModerationTimeout}
	openAIModerationFailOpen atomic.Uint64

	// Threshold tambahan yang sedikit lebih ketat untuk pelecehan, ujaran kebencian,
	// dan konten seksual, tanpa memperketat "violence" agar laporan gempa tetap aman.
	strictModerationThresholds = map[string]float64{
		"harassment":             0.45,
		"harassment/threatening": 0.30,
		"hate":                   0.45,
		"hate/threatening":       0.30,
		"sexual":                 0.50,
		"sexual/minors":          0.20,
	}
)

func openAIModerationFailOpenCount() uint64 {
	return openAIModerationFailOpen.Load()
}

// Data minimization: only model and input (raw message body) leave the server.
// Never add user ID, pseudonym, location, or IP.
type openAIModerationRequest struct {
	Model string `json:"model"`
	Input string `json:"input"`
}

type openAIModerationResponse struct {
	Results []struct {
		Flagged        bool               `json:"flagged"`
		CategoryScores map[string]float64 `json:"category_scores"`
	} `json:"results"`
}

// isFlaggedByOpenAIModeration memeriksa teks pesan menggunakan OpenAI Moderation API.
// Bersifat fail-open: bila API key kosong, timeout (>2s), atau gagal jaringan,
// fungsi mengembalikan false agar jalur chat darurat tetap berjalan.
func isFlaggedByOpenAIModeration(ctx context.Context, log *slog.Logger, body string) bool {
	apiKey := strings.TrimSpace(os.Getenv("OPENAI_MODERATION_API_KEY"))
	if apiKey == "" {
		return false
	}

	payload, err := json.Marshal(openAIModerationRequest{
		Model: "omni-moderation-latest",
		Input: body,
	})
	if err != nil {
		openAIModerationFailOpen.Add(1)
		if log != nil {
			log.Warn("openai moderation marshal failed", "err", err)
		}
		return false
	}

	timeout := openAIModerationTimeout
	if dl, ok := ctx.Deadline(); ok {
		if half := time.Until(dl) / 2; half > 0 && half < timeout {
			timeout = half
		}
	}
	reqCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()

	req, err := http.NewRequestWithContext(reqCtx, http.MethodPost, openAIModerationEndpoint, bytes.NewReader(payload))
	if err != nil {
		openAIModerationFailOpen.Add(1)
		if log != nil {
			log.Warn("openai moderation request build failed", "err", err)
		}
		return false
	}
	req.Header.Set("Authorization", "Bearer "+apiKey)
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("User-Agent", "QuakeAlert-Server/1.0")

	resp, err := openAIModerationClient.Do(req)
	if err != nil {
		openAIModerationFailOpen.Add(1)
		if log != nil {
			log.Warn("openai moderation request failed", "err", err)
		}
		return false
	}
	defer func() {
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, openAIModerationMaxBytes))
		_ = resp.Body.Close()
	}()

	if resp.StatusCode != http.StatusOK {
		openAIModerationFailOpen.Add(1)
		if log != nil {
			log.Warn("openai moderation non-200 status", "status", resp.StatusCode)
		}
		return false
	}

	var out openAIModerationResponse
	if err := json.NewDecoder(io.LimitReader(resp.Body, openAIModerationMaxBytes)).Decode(&out); err != nil {
		openAIModerationFailOpen.Add(1)
		if log != nil {
			log.Warn("openai moderation decode failed", "err", err)
		}
		return false
	}
	if len(out.Results) == 0 {
		openAIModerationFailOpen.Add(1)
		if log != nil {
			log.Warn("openai moderation empty results")
		}
		return false
	}
	res := out.Results[0]
	if res.Flagged {
		return true
	}
	for cat, limit := range strictModerationThresholds {
		if res.CategoryScores[cat] >= limit {
			return true
		}
	}
	return false
}
