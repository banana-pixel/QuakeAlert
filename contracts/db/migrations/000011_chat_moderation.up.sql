-- ============================================================================
-- QuakeAlert — Migration 000011 (UP): Chat Moderation & Length Guard
-- Menegakkan batas panjang pesan di level Postgres (API-010), menambah indeks
-- riwayat per pengirim (DB-003/CHT-003), dan menambah dukungan mute sementara
-- oleh operator darurat (CHT-002).
-- ============================================================================

ALTER TABLE chat_messages
    DROP CONSTRAINT IF EXISTS chat_messages_length_check;
ALTER TABLE chat_messages
    ADD CONSTRAINT chat_messages_length_check
    CHECK (char_length(message) > 0 AND char_length(message) <= 500) NOT VALID;

CREATE INDEX IF NOT EXISTS idx_chat_messages_sender_created
    ON chat_messages (sender_id, created_at DESC);

ALTER TABLE user_profiles
    ADD COLUMN IF NOT EXISTS chat_muted_until TIMESTAMPTZ;
