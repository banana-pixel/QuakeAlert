// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package config

import (
	"strings"
	"testing"
	"time"
)

// --- D-044: peringatan pra-wujud PRODUKSI, fail-closed -----------------------

func TestLoadPrelimEarlyWarningDefaultsOff(t *testing.T) {
	setMinimalEnv(t)

	cfg, err := Load()
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if cfg.PrelimEarlyWarningBroadcast || cfg.PrelimEarlyWarningValidity != 0 {
		t.Fatalf("default harus MATI: broadcast=%v validity=%v",
			cfg.PrelimEarlyWarningBroadcast, cfg.PrelimEarlyWarningValidity)
	}
	if len(cfg.Warnings) != 0 {
		t.Fatalf("default tidak boleh berperingatan: %v", cfg.Warnings)
	}
}

func TestLoadPrelimEarlyWarningRequiresExplicitValidity(t *testing.T) {
	t.Run("broadcast tanpa validity = MATI", func(t *testing.T) {
		setMinimalEnv(t)
		t.Setenv("PRELIM_EARLY_WARNING_BROADCAST", "enabled")
		cfg, err := Load()
		if err != nil {
			t.Fatalf("Load: %v", err)
		}
		if cfg.PrelimEarlyWarningBroadcast {
			t.Fatal("broadcast menyala tanpa validity (DPE-6 harus fail-closed)")
		}
		if len(cfg.Warnings) == 0 {
			t.Fatal("harus berperingatan")
		}
	})

	t.Run("broadcast + validity sah = menyala", func(t *testing.T) {
		setMinimalEnv(t)
		t.Setenv("PRELIM_EARLY_WARNING_BROADCAST", "enabled")
		t.Setenv("PRELIM_EARLY_WARNING_VALIDITY_MS", "45000")
		cfg, err := Load()
		if err != nil {
			t.Fatalf("Load: %v", err)
		}
		if !cfg.PrelimEarlyWarningBroadcast {
			t.Fatal("broadcast harus menyala")
		}
		if cfg.PrelimEarlyWarningValidity != 45*time.Second {
			t.Fatalf("validity = %v, mau 45s", cfg.PrelimEarlyWarningValidity)
		}
		if len(cfg.Warnings) != 0 {
			t.Fatalf("keadaan layak tidak boleh berperingatan: %v", cfg.Warnings)
		}
	})

	t.Run("nilai lain tidak menyala", func(t *testing.T) {
		setMinimalEnv(t)
		t.Setenv("PRELIM_EARLY_WARNING_BROADCAST", "true")
		t.Setenv("PRELIM_EARLY_WARNING_VALIDITY_MS", "45000")
		cfg, err := Load()
		if err != nil {
			t.Fatalf("Load: %v", err)
		}
		if cfg.PrelimEarlyWarningBroadcast {
			t.Fatal("hanya \"enabled\" yang boleh menyala")
		}
	})

	t.Run("validity tidak sah = MATI + peringatan", func(t *testing.T) {
		for _, raw := range []string{"0", "-5", "abc", "1e3"} {
			t.Run(raw, func(t *testing.T) {
				setMinimalEnv(t)
				t.Setenv("PRELIM_EARLY_WARNING_BROADCAST", "enabled")
				t.Setenv("PRELIM_EARLY_WARNING_VALIDITY_MS", raw)
				cfg, err := Load()
				if err != nil {
					t.Fatalf("Load: %v", err)
				}
				if cfg.PrelimEarlyWarningBroadcast || cfg.PrelimEarlyWarningValidity != 0 {
					t.Fatalf("validity %q diterima: %v/%v",
						raw, cfg.PrelimEarlyWarningBroadcast, cfg.PrelimEarlyWarningValidity)
				}
				if len(cfg.Warnings) == 0 {
					t.Fatal("harus berperingatan")
				}
			})
		}
	})

	t.Run("validity tanpa broadcast = diabaikan berperingatan", func(t *testing.T) {
		setMinimalEnv(t)
		t.Setenv("PRELIM_EARLY_WARNING_VALIDITY_MS", "45000")
		cfg, err := Load()
		if err != nil {
			t.Fatalf("Load: %v", err)
		}
		if cfg.PrelimEarlyWarningBroadcast || cfg.PrelimEarlyWarningValidity != 0 {
			t.Fatal("validity tanpa broadcast tidak boleh menghasilkan jalur aktif")
		}
		if len(cfg.Warnings) != 1 || !strings.Contains(cfg.Warnings[0], "diabaikan") {
			t.Fatalf("peringatan tidak sesuai: %v", cfg.Warnings)
		}
	})
}

func TestLoadPrelimEarlyWarningExcludesTestMode(t *testing.T) {
	setMinimalEnv(t)
	t.Setenv("PRELIM_TEST_WARNING", "test")
	t.Setenv("PRELIM_TEST_TARGET_PSEUDONYM", "Quakezen-6EB53CF4")
	t.Setenv("PRELIM_EARLY_WARNING_BROADCAST", "enabled")
	t.Setenv("PRELIM_EARLY_WARNING_VALIDITY_MS", "45000")

	cfg, err := Load()
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if cfg.PrelimEarlyWarningBroadcast || cfg.PrelimTestWarning {
		t.Fatalf("kedua jalur harus MATI: prod=%v test=%v",
			cfg.PrelimEarlyWarningBroadcast, cfg.PrelimTestWarning)
	}
	if cfg.PrelimTestTargetPseudonym != "" {
		t.Fatal("pseudonim uji harus ikut dibersihkan saat kedua mode bentrok")
	}
	if len(cfg.Warnings) == 0 {
		t.Fatal("harus berperingatan")
	}
}
