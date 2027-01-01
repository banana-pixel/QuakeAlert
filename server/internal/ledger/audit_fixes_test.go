// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package ledger

import (
	"context"
	"testing"
	"time"

	"github.com/banana-pixel/quakealert/server/internal/store"
)

func TestHighQueueIsolatedFromFullObsQueue(t *testing.T) {
	es := newFakeEventStore()
	w := NewWriter(es, 2, testLogger())

	// Fill observation queue well beyond capacity without draining.
	for i := 0; i < 20; i++ {
		w.RecordObservation(obs("NODE-0A1B2C3D", VerifyResultOK))
	}
	// Enqueue an EventUnit — it must go to highQueue and never be dropped by obsQueue pressure.
	w.RecordEventUnit(&EventUnit{
		Event: &store.EarthquakeEvent{EventID: "EVT-1", Status: "HAPPENING", EventState: "CONFIRMED", Revision: 1},
	})

	if got := len(w.highQueue); got != 1 {
		t.Fatalf("highQueue len = %d, want 1", got)
	}
	if got := len(w.obsQueue); got != 2 {
		t.Fatalf("obsQueue len = %d, want 2", got)
	}

	ctx, cancel := context.WithCancel(context.Background())
	go w.Run(ctx)
	deadline := time.Now().Add(time.Second)
	for time.Now().Before(deadline) {
		es.mu.Lock()
		n := len(es.evts)
		es.mu.Unlock()
		if n == 1 {
			break
		}
		time.Sleep(5 * time.Millisecond)
	}
	cancel()
	w.Stop()

	es.mu.Lock()
	defer es.mu.Unlock()
	if len(es.evts) != 1 || es.evts[0].EventID != "EVT-1" {
		t.Fatalf("events written = %+v, want [EVT-1]", es.evts)
	}
}
