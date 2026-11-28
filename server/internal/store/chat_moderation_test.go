// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: AGPL-3.0-or-later

package store

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestInsertChatMessage_StoreEnforcesBodyBounds(t *testing.T) {
	st := &Store{} // ditolak sebelum menyentuh pool
	if _, err := st.InsertChatMessage(context.Background(), "global", "u-1", "Anon", "", "   ", ""); !errors.Is(err, ErrChatMessageEmpty) {
		t.Fatalf("empty body err = %v, mau ErrChatMessageEmpty", err)
	}
	tooLong := strings.Repeat("é", MaxChatBodyLen+1)
	if _, err := st.InsertChatMessage(context.Background(), "global", "u-1", "Anon", "", tooLong, ""); !errors.Is(err, ErrChatMessageTooLong) {
		t.Fatalf("too-long body err = %v, mau ErrChatMessageTooLong", err)
	}
}

func TestMigration000011AndChatModerationStore(t *testing.T) {
	st := newTestStore(t)
	ctx := context.Background()

	upPath := filepath.Join("..", "..", "..", "contracts", "db", "migrations", "000011_chat_moderation.up.sql")
	downPath := filepath.Join("..", "..", "..", "contracts", "db", "migrations", "000011_chat_moderation.down.sql")
	upSQL, err := os.ReadFile(upPath)
	if err != nil {
		t.Fatalf("baca migrasi up: %v", err)
	}
	downSQL, err := os.ReadFile(downPath)
	if err != nil {
		t.Fatalf("baca migrasi down: %v", err)
	}

	// Idempoten up 2x.
	for i := 1; i <= 2; i++ {
		if _, err := st.pool.Exec(ctx, string(upSQL)); err != nil {
			t.Fatalf("migrasi 000011 up ke-%d gagal: %v", i, err)
		}
	}

	// Down lalu up kembali agar skema tetap bersih dan siap uji.
	if _, err := st.pool.Exec(ctx, string(downSQL)); err != nil {
		t.Fatalf("migrasi 000011 down gagal: %v", err)
	}
	if _, err := st.pool.Exec(ctx, string(upSQL)); err != nil {
		t.Fatalf("migrasi 000011 re-up gagal: %v", err)
	}

	const testUserID = "11111111-1111-4111-8111-111111110011"
	const missingID = "99999999-9999-4999-8999-999999999999"

	t.Cleanup(func() {
		_, _ = st.pool.Exec(context.Background(), `DELETE FROM chat_messages WHERE sender_id = $1::uuid`, testUserID)
		_, _ = st.pool.Exec(context.Background(), `DELETE FROM user_profiles WHERE user_id = $1::uuid`, testUserID)
	})

	if _, err := st.CreateUserProfile(ctx, testUserID, "ModTestUser"); err != nil {
		t.Fatalf("seed profile: %v", err)
	}

	// Mute & baca ulang via GetUserChatIdentity.
	muteUntil := time.Now().UTC().Add(15 * time.Minute).Truncate(time.Second)
	ok, err := st.SetUserChatMute(ctx, testUserID, &muteUntil)
	if err != nil || !ok {
		t.Fatalf("SetUserChatMute = (%v, %v), mau (true, nil)", ok, err)
	}
	ident, err := st.GetUserChatIdentity(ctx, testUserID)
	if err != nil {
		t.Fatalf("GetUserChatIdentity: %v", err)
	}
	if ident.MutedUntil == nil || !ident.MutedUntil.Equal(muteUntil) {
		t.Fatalf("MutedUntil = %v, mau %v", ident.MutedUntil, muteUntil)
	}

	// Unmute & missing user check.
	ok, err = st.SetUserChatMute(ctx, testUserID, nil)
	if err != nil || !ok {
		t.Fatalf("unmute = (%v, %v), mau (true, nil)", ok, err)
	}
	ident, err = st.GetUserChatIdentity(ctx, testUserID)
	if err != nil || ident.MutedUntil != nil {
		t.Fatalf("unmute tidak membersihkan MutedUntil: (%+v, %v)", ident, err)
	}
	ok, err = st.SetUserChatMute(ctx, missingID, &muteUntil)
	if err != nil || ok {
		t.Fatalf("missing user mute = (%v, %v), mau (false, nil)", ok, err)
	}

	// Insert + DeleteChatMessage.
	msg, err := st.InsertChatMessage(ctx, GlobalChannelID, testUserID, "ModTestUser", "Bandung", "cek gempa aman", "")
	if err != nil {
		t.Fatalf("InsertChatMessage: %v", err)
	}
	deleted, err := st.DeleteChatMessage(ctx, msg.MessageID)
	if err != nil || !deleted {
		t.Fatalf("DeleteChatMessage = (%v, %v), mau (true, nil)", deleted, err)
	}
	deleted, err = st.DeleteChatMessage(ctx, msg.MessageID)
	if err != nil || deleted {
		t.Fatalf("DeleteChatMessage ulang = (%v, %v), mau (false, nil)", deleted, err)
	}

	// Constraint CHECK di level Postgres menolak > 500 karakter jika store di-bypass.
	if _, err := st.pool.Exec(ctx,
		`INSERT INTO chat_messages (channel_id, sender_id, sender_pseudonym, message) VALUES ('global', $1::uuid, 'ModTestUser', $2)`,
		testUserID, strings.Repeat("a", MaxChatBodyLen+1)); err == nil {
		t.Fatal("CHECK constraint Postgres seharusnya menolak pesan > 500 karakter")
	}
}
