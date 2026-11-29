-- Product settings and owned avatar assets. No user content is deleted.
ALTER TABLE t_user ALTER COLUMN avatar TYPE VARCHAR(512);
ALTER TABLE t_user ADD COLUMN IF NOT EXISTS avatar_key VARCHAR(256);
ALTER TABLE t_user ADD COLUMN IF NOT EXISTS preferences JSONB NOT NULL DEFAULT '{"theme":"system","pageSize":10}'::jsonb;
CREATE TABLE IF NOT EXISTS t_user_avatar_asset (
    object_key VARCHAR(256) PRIMARY KEY,
    user_id VARCHAR(20) NOT NULL,
    public_url VARCHAR(512) NOT NULL,
    create_time TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_avatar_asset_retention ON t_user_avatar_asset(create_time);
CREATE INDEX IF NOT EXISTS idx_user_avatar_key ON t_user(avatar_key) WHERE deleted=0 AND avatar_key IS NOT NULL;
COMMENT ON COLUMN t_user.avatar_key IS 'Server-owned avatar asset key; never accepted from a client';
COMMENT ON COLUMN t_user.preferences IS 'Validated personal theme and default page size';
COMMENT ON TABLE t_user_avatar_asset IS 'Owned avatar asset registry for bounded orphan cleanup';
