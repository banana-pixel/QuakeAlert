// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package store

import (
	"testing"
	"time"
)

func TestBuildPoolConfig_DefaultsAndStatementTimeout(t *testing.T) {
	cfg, err := buildPoolConfig("postgres://quakealert:dev@localhost:5432/quakealert?sslmode=disable")
	if err != nil {
		t.Fatalf("buildPoolConfig default error: %v", err)
	}
	if cfg.MaxConns != 25 || cfg.MinConns != 4 {
		t.Fatalf("conns = (%d, %d), mau (25, 4)", cfg.MaxConns, cfg.MinConns)
	}
	if cfg.MaxConnIdleTime != 5*time.Minute {
		t.Fatalf("MaxConnIdleTime = %v, mau 5m", cfg.MaxConnIdleTime)
	}
	if cfg.MaxConnLifetime != 30*time.Minute {
		t.Fatalf("MaxConnLifetime = %v, mau 30m", cfg.MaxConnLifetime)
	}
	if cfg.MaxConnLifetimeJitter != 5*time.Minute {
		t.Fatalf("MaxConnLifetimeJitter = %v, mau 5m", cfg.MaxConnLifetimeJitter)
	}
	if got := cfg.ConnConfig.RuntimeParams["statement_timeout"]; got != "5000" {
		t.Fatalf("statement_timeout = %q, mau \"5000\"", got)
	}

	overrideCfg, err := buildPoolConfig("postgres://quakealert:dev@localhost:5432/quakealert?sslmode=disable&statement_timeout=1234")
	if err != nil {
		t.Fatalf("buildPoolConfig override error: %v", err)
	}
	if got := overrideCfg.ConnConfig.RuntimeParams["statement_timeout"]; got != "1234" {
		t.Fatalf("statement_timeout override = %q, mau \"1234\"", got)
	}
}
