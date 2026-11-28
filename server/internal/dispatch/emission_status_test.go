// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package dispatch

import (
	"testing"

	"github.com/banana-pixel/quakealert/server/internal/consensus"
)

// EEW-T-08: status must follow the announced event state, not alert_type alone.
// The existing two-value vocabulary is retained: ADVISORY means "not a
// confirmed emission", CONFIRMED preserves the pre-lifecycle meaning.
func TestEmissionStatusFollowsAnnouncedState(t *testing.T) {
	cases := []struct {
		name       string
		alertType  string
		eventState string
		want       string
	}{
		{
			name:      "type alert unconfirmed is not confirmed",
			alertType: TypeAlert, eventState: "UNCONFIRMED",
			want: string(consensus.StatusAdvisory),
		},
		{
			name:      "type alert confirmed stays confirmed",
			alertType: TypeAlert, eventState: "CONFIRMED",
			want: string(consensus.StatusConfirmed),
		},
		{
			name:      "advisory keeps advisory",
			alertType: TypeAdvisory, eventState: "UNCONFIRMED",
			want: string(consensus.StatusAdvisory),
		},
		{
			name:      "legacy advisory without state keeps advisory",
			alertType: TypeAdvisory, eventState: "",
			want: string(consensus.StatusAdvisory),
		},
		{
			name:      "resolved keeps confirmed lifecycle status",
			alertType: TypeResolved, eventState: "RESOLVED",
			want: string(consensus.StatusConfirmed),
		},
		{
			name:      "cancelled keeps confirmed lifecycle status",
			alertType: TypeResolved, eventState: "CANCELLED",
			want: string(consensus.StatusConfirmed),
		},
		{
			name:      "legacy resolved without state keeps confirmed",
			alertType: TypeResolved, eventState: "",
			want: string(consensus.StatusConfirmed),
		},
		{
			name:      "type alert without state is the phase 2 compatible case",
			alertType: TypeAlert, eventState: "",
			want: string(consensus.StatusConfirmed),
		},
		{
			name:      "type alert with an unknown state is not promoted to confirmed",
			alertType: TypeAlert, eventState: "FUTURE_STATE",
			want: string(consensus.StatusAdvisory),
		},
		{
			name:      "unknown legacy type keeps previous fallback",
			alertType: "SOMETHING_ELSE", eventState: "",
			want: string(consensus.StatusConfirmed),
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			got := emissionStatus(&AlertMessage{Type: tc.alertType, EventState: tc.eventState})
			if got != tc.want {
				t.Fatalf("emissionStatus(%q, %q) = %q, want %q",
					tc.alertType, tc.eventState, got, tc.want)
			}
		})
	}
}
