-- Google accounts authenticate with Google's ID token and have no local password hash.
-- Keep this migration safe to run on every startup and with freshly generated schemas.
ALTER TABLE IF EXISTS usuarios ALTER COLUMN password_hash DROP NOT NULL;
