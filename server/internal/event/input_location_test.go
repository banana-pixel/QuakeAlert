// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package event

import (
	"testing"

	"github.com/banana-pixel/quakealert/server/internal/ingest"
)

// EEW-T-05: the verifier reads the authoritative location from the same
// iot_nodes row as the secret, so the trigger path must not ask the store for
// the same location again. These tests pin both directions: pre-populated
// location -> zero locator calls; absent metadata -> the existing fallback.

func TestObservationFromCopiesVerifiedNodeLocation(t *testing.T) {
	tr := &ingest.Trigger{
		NodeID: "NODE-00000001",
		PGA:    42.5,
		DurMs:  8000,
		TS:     1_700_000_000_000,

		NodeLat:           -6.9175,
		NodeLon:           107.6191,
		NodeLocationName:  "Bandung",
		NodeLocationKnown: true,
	}

	in := ObservationFrom(tr)

	if !in.LocationKnown {
		t.Fatal("metadata lokasi verifier hilang")
	}
	if in.Lat != -6.9175 || in.Lon != 107.6191 || in.LocationName != "Bandung" {
		t.Fatalf("lokasi tersalin salah: %+v", in)
	}
}

func TestTrackerIngestUsesVerifiedLocationWithoutLookup(t *testing.T) {
	h := newHarness(t)

	// Deliberately do not register the node with fakeLoc: a second lookup would
	// fail and drop the observation.
	in := v2("NODE-00000001", MinPGAGal+10, onsetBase, PhasePrelim, 1)
	in.LocationKnown = true
	in.Lat = -6.9175
	in.Lon = 107.6191
	in.LocationName = "Bandung"
	h.ingest(in)

	if got := h.loc.calls; got != 0 {
		t.Fatalf("GetNodeLocation dipanggil %d kali, mau 0 saat lokasi sudah dibawa verifier", got)
	}
	if len(h.events()) != 1 {
		t.Fatalf("event = %d, mau 1", len(h.events()))
	}
	c := h.only().Contributors["NODE-00000001"]
	if c == nil {
		t.Fatal("kontributor tidak tercatat")
	}
	if c.Lat != -6.9175 || c.Lon != 107.6191 || c.LocationName != "Bandung" {
		t.Fatalf("lokasi kontributor salah: %+v", c)
	}
}

func TestTrackerIngestFallsBackWhenLocationNotCarried(t *testing.T) {
	h := newHarness(t)
	h.node("NODE-00000001", -6.9175, 107.6191)

	h.ingest(v2("NODE-00000001", MinPGAGal+10, onsetBase, PhasePrelim, 1))

	if got := h.loc.calls; got != 1 {
		t.Fatalf("GetNodeLocation dipanggil %d kali, mau 1 untuk pemanggil non-trigger", got)
	}
	c := h.only().Contributors["NODE-00000001"]
	if c == nil || c.LocationName != "NODE-00000001 site" {
		t.Fatalf("lokasi fallback tidak terpakai: %+v", c)
	}
}

func TestTrackerIngestStillDropsMissingFallbackLocation(t *testing.T) {
	h := newHarness(t)

	// No node registered and no verified metadata: the old fail-closed path.
	h.ingest(v2("NODE-00000001", MinPGAGal+10, onsetBase, PhasePrelim, 1))

	if got := h.loc.calls; got != 1 {
		t.Fatalf("GetNodeLocation dipanggil %d kali, mau 1", got)
	}
	if len(h.events()) != 0 {
		t.Fatalf("event = %d, mau 0 saat lokasi tidak tersedia", len(h.events()))
	}
}
