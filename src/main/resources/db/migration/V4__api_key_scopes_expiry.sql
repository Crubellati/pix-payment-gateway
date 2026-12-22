-- Machine-to-machine API keys: least-privilege scopes, optional expiry and last-used audit timestamp.
-- Existing rows keep scopes = NULL and expires_at = NULL, which are treated as full access / no expiry.
ALTER TABLE api_keys ADD COLUMN scopes VARCHAR(500);
ALTER TABLE api_keys ADD COLUMN expires_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE api_keys ADD COLUMN last_used_at TIMESTAMP WITH TIME ZONE;
