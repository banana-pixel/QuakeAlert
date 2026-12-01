-- ============================================================================
-- QuakeAlert — Migration 000012 (DOWN): Broadcast i18n & User Locale
-- ============================================================================

ALTER TABLE user_profiles
    DROP COLUMN IF EXISTS locale;

ALTER TABLE broadcasts
    DROP COLUMN IF EXISTS body_en,
    DROP COLUMN IF EXISTS title_en;
