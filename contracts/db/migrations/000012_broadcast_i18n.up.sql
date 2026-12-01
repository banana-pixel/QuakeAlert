-- ============================================================================
-- QuakeAlert — Migration 000012 (UP): Broadcast i18n & User Locale
-- Menambahkan terjemahan opsional bahasa Inggris (title_en, body_en) pada
-- broadcasts dan preferensi bahasa terakhir perangkat (locale) pada
-- user_profiles. Aditif & idempoten, kompatibel dengan klien beta.14.
-- ============================================================================

ALTER TABLE broadcasts
    ADD COLUMN IF NOT EXISTS title_en VARCHAR(120),
    ADD COLUMN IF NOT EXISTS body_en  VARCHAR(500);

ALTER TABLE user_profiles
    ADD COLUMN IF NOT EXISTS locale VARCHAR(10) NOT NULL DEFAULT 'id';
