// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package dispatch

import (
	"context"
	"net/http"
	"testing"
	"time"

	"github.com/banana-pixel/quakealert/server/internal/ledger"
)

func prelimProdFixture(t *testing.T, tokens []string) (*Dispatcher, *fakeFCM, *fakeEmissionWriter, *fakeTargetedSaver, *client) {
	t.Helper()
	fcm := &fakeFCM{}
	h := NewHub(testLogger(), func(*http.Request) bool { return true })
	saver := &fakeTargetedSaver{tokens: tokens}
	d := NewDispatcher(saver, h, fcm, time.Hour, testLogger())
	w := &fakeEmissionWriter{}
	d.SetLedger(w)
	return d, fcm, w, saver, registerClient(h)
}

func prelimProdAlert() *AlertMessage {
	return &AlertMessage{
		Type:          TypeAlert,
		EventID:       "E0000000-0000-4000-8000-000000000044",
		MMI:           "VIII",
		PGAGal:        300,
		CentroidLat:   -6.87,
		CentroidLon:   107.54,
		EventState:    "UNCONFIRMED",
		EventRevision: 3,
		NodeCount:     1,
		ValidityMs:    30000,
	}
}

// Frame produksi: token 20 km saja, TIDAK PERNAH GeoTopic walau severe dan
// satu node; ledger mencatat audiens 20 km serta state/revisi yang diumumkan.
func TestDispatchPrelimEarlyWarningFrameAudience(t *testing.T) {
	d, fcm, w, saver, client := prelimProdFixture(t, []string{"tok-a", "tok-b"})

	d.DispatchPrelimEarlyWarningFrame(context.Background(), prelimProdAlert())

	tokens, topics := fcm.targets()
	if len(tokens) != 2 || len(topics) != 0 {
		t.Fatalf("target FCM = tokens %v topics %v, mau 2 token tanpa topik", tokens, topics)
	}
	if len(saver.calls) != 1 || saver.calls[0] != TrustedLocalRadiusKm {
		t.Fatalf("radius token = %v, mau [%d]", saver.calls, TrustedLocalRadiusKm)
	}

	row := firstRow(t, w)
	if row.Audience != ledger.AudienceTokensRadiusLocal {
		t.Fatalf("audience = %q, mau %q", row.Audience, ledger.AudienceTokensRadiusLocal)
	}
	if row.EventState == nil || *row.EventState != "UNCONFIRMED" {
		t.Fatalf("event_state = %v, mau UNCONFIRMED", row.EventState)
	}
	if row.EventRevision == nil || *row.EventRevision != 3 {
		t.Fatalf("event_revision = %v, mau 3", row.EventRevision)
	}
	if row.Status != "ADVISORY" {
		t.Fatalf("status = %q, mau ADVISORY untuk PRELIM UNCONFIRMED", row.Status)
	}
	if row.FCMAttempted == nil || *row.FCMAttempted != 2 {
		t.Fatalf("fcm_attempted = %v, mau 2", row.FCMAttempted)
	}
	readMessage(t, client.send)
}

// Penanda terlarang dan validity tidak sah ditolak SEBELUM ada siaran/ledger.
func TestDispatchPrelimEarlyWarningFrameRejectsUnsafe(t *testing.T) {
	cases := map[string]func(*AlertMessage){
		"is_test":                 func(m *AlertMessage) { m.IsTest = true },
		"trusted_local":           func(m *AlertMessage) { m.TrustedLocal = true },
		"validity nol":            func(m *AlertMessage) { m.ValidityMs = 0 },
		"state bukan UNCONFIRMED": func(m *AlertMessage) { m.EventState = "CONFIRMED" },
		"tipe advisory":           func(m *AlertMessage) { m.Type = TypeAdvisory },
	}
	for name, mutate := range cases {
		t.Run(name, func(t *testing.T) {
			d, fcm, w, _, client := prelimProdFixture(t, []string{"tok-a"})
			msg := prelimProdAlert()
			mutate(msg)
			d.DispatchPrelimEarlyWarningFrame(context.Background(), msg)

			if got := fcm.count(); got != 0 {
				t.Fatalf("FCM terkirim untuk frame terlarang: %d", got)
			}
			if rows := w.snapshot(); len(rows) != 0 {
				t.Fatalf("ledger ditulis untuk frame terlarang: %d baris", len(rows))
			}
			if got := len(client.send); got != 0 {
				t.Fatalf("WebSocket disiarkan untuk frame terlarang: %d pesan", got)
			}
		})
	}
}

// Tanpa token 20 km: tidak ada fallback GeoTopic; ledger NONE dengan
// fcm_configured=true (nol yang teramati).
func TestDispatchPrelimEarlyWarningFrameNoTokensNoFallback(t *testing.T) {
	d, fcm, w, _, client := prelimProdFixture(t, nil)

	d.DispatchPrelimEarlyWarningFrame(context.Background(), prelimProdAlert())

	tokens, topics := fcm.targets()
	if len(tokens) != 0 || len(topics) != 0 {
		t.Fatalf("fallback FCM terjadi: tokens %v topics %v", tokens, topics)
	}
	row := firstRow(t, w)
	if row.Audience != ledger.AudienceNone {
		t.Fatalf("audience = %q, mau %q", row.Audience, ledger.AudienceNone)
	}
	if row.FCMAttempted == nil || *row.FCMAttempted != 0 {
		t.Fatalf("fcm_attempted = %v, mau 0", row.FCMAttempted)
	}
	readMessage(t, client.send)
}
