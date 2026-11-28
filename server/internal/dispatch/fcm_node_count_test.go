// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package dispatch

import "testing"

func TestBuildAlertData_NodeCountAdditive(t *testing.T) {
	omitted := BuildAlertData(&AlertMessage{Type: TypeAlert, EventID: "event-1", NodeCount: 0})
	if _, exists := omitted["node_count"]; exists {
		t.Fatalf("node_count harus dihilangkan saat <= 0, dapat %q", omitted["node_count"])
	}

	neg := BuildAlertData(&AlertMessage{Type: TypeAlert, EventID: "event-1", NodeCount: -2})
	if _, exists := neg["node_count"]; exists {
		t.Fatalf("node_count harus dihilangkan saat negatif, dapat %q", neg["node_count"])
	}

	included := BuildAlertData(&AlertMessage{Type: TypeAlert, EventID: "event-1", NodeCount: 3})
	if got := included["node_count"]; got != "3" {
		t.Fatalf("node_count = %q, mau \"3\"", got)
	}
}
