-- Track face-centered square recrop version so existing cached artist avatars
-- can be processed idempotently in background batches without re-scraping.
ALTER TABLE artist_profiles
    ADD COLUMN IF NOT EXISTS avatar_crop_version SMALLINT NOT NULL DEFAULT 0;

CREATE INDEX IF NOT EXISTS idx_artist_profiles_avatar_recrop
    ON artist_profiles (updated_at, artist_key)
    WHERE artist_kind IN ('PERSON', 'GROUP')
      AND avatar_status = 'READY'
      AND avatar_path IS NOT NULL
      AND trim(avatar_path) <> ''
      AND avatar_crop_version < 1;
