-- ============================================================================
-- QuakeAlert — Migration 000011 (DOWN): Rollback Chat Moderation & Length Guard
-- ============================================================================

ALTER TABLE user_profiles
    DROP COLUMN IF EXISTS chat_muted_until;

DROP INDEX IF EXISTS idx_chat_messages_sender_created;

ALTER TABLE chat_messages
    DROP CONSTRAINT IF EXISTS chat_messages_length_check;
