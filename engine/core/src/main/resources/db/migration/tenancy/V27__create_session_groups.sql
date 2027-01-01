-- Point 160, ADR-0007 rule 3: the host's groups that an end user is in, for one session of theirs. The token names the
-- session alone, as the browser can read a token, and it has no room for them: what a host puts into one may take 2 KB. Only
-- a session that came with groups has a row.
CREATE TABLE tenancy_session_groups (
    session_id     text COLLATE "C" PRIMARY KEY,
    tenant_id      text COLLATE "C" NOT NULL,
    application_id text COLLATE "C" NOT NULL,
    -- The contract allows 200 groups, each of 1 to 255 characters. None is null or empty.
    groups         text[] NOT NULL CHECK (
        cardinality(groups) BETWEEN 1 AND 200
        AND array_position(groups, NULL) IS NULL
        AND array_position(groups, '') IS NULL),
    -- When the session's token ends.
    expires_at     timestamptz NOT NULL,
    -- Foreign keys ignore row-level security, so the tenant is part of this one.
    FOREIGN KEY (tenant_id, application_id) REFERENCES tenancy_applications (tenant_id, application_id)
);

-- By which the worker finds those that have ended.
CREATE INDEX tenancy_session_groups_by_end ON tenancy_session_groups (tenant_id, expires_at);

ALTER TABLE tenancy_session_groups ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenancy_session_groups FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON tenancy_session_groups
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''));

-- Nothing changes the groups of a session: to be in others, a user starts another session.
GRANT SELECT, INSERT, DELETE ON tenancy_session_groups TO engine_app;
