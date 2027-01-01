// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package event

import (
	"context"
	"sync"
	"testing"
)

func TestTrackerStatsConcurrentWithTransitions(t *testing.T) {
	h := newHarness(t)
	h.node("N1", -6.9, 107.6)

	var wg sync.WaitGroup
	stop := make(chan struct{})
	wg.Add(1)
	go func() {
		defer wg.Done()
		for {
			select {
			case <-stop:
				return
			default:
				_ = h.trk.Stats()
			}
		}
	}()

	for i := 0; i < 40; i++ {
		h.ingest(v2("N1", MinPGAGal+10, onsetBase+int64(i)*30_000, PhaseFinal, int64(i+1)))
		h.trk.InvalidateContributor(context.Background(), "N1", ReasonEvidenceInvalid)
	}
	close(stop)
	wg.Wait()
}

func TestInvalidateLastContributorPreservesAnchorCentroid(t *testing.T) {
	h := newHarness(t)
	h.node("N1", -6.9175, 107.6191)
	h.ingest(v2("N1", MinPGAGal+20, onsetBase, PhaseFinal, 1))

	e := h.only()
	if e.State != StateUnconfirmed {
		t.Fatalf("state = %s, want UNCONFIRMED", e.State)
	}

	h.trk.InvalidateContributor(context.Background(), "N1", "")

	last := h.emit.frames[len(h.emit.frames)-1]
	if last.To != StateCancelled {
		t.Fatalf("to = %s, want CANCELLED", last.To)
	}
	if last.CentroidLat == 0 && last.CentroidLon == 0 {
		t.Fatalf("centroid collapsed to (0, 0) Null Island after invalidating last contributor")
	}
	if last.LocationName == "" {
		t.Fatalf("location_name cleared after invalidating last contributor")
	}
	if last.PeakPGA <= 0 {
		t.Fatalf("peak_pga = %v, want > 0", last.PeakPGA)
	}
}
