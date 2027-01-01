CREATE INDEX IF NOT EXISTS idx_chat_messages_created_at ON chat_messages (created_at);
CREATE INDEX IF NOT EXISTS idx_events_happening ON earthquake_events (started_at DESC) WHERE status = 'HAPPENING';
CREATE INDEX IF NOT EXISTS idx_event_state_log_decided_at ON event_state_log (decided_at);
