-- Index fcm_token (partial) for fast UNREGISTERED token cleanup during earthquake fanout,
-- and pseudonym for fast targeted drill / PRELIM test lookups.
CREATE INDEX IF NOT EXISTS idx_user_profiles_fcm_token
    ON user_profiles (fcm_token)
    WHERE fcm_token IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_user_profiles_pseudonym
    ON user_profiles (pseudonym);
