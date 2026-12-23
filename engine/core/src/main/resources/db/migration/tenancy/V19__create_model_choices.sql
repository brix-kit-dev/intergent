-- Point 53-7-2 (ADR-0002 decision 1): an application that brings its own keys chooses which models answer each task, 1 to
-- 3 in its own order, out of those the cell's region pack lets it choose. The engine checks a choice against the pack when
-- it is made and again before each answer, as a later pack may let it choose others; the database checks its form alone.
--
-- An application has one choice per task, and a new one takes its place. A choice counts only while the application has a
-- key in use for its models' providers (tenancy_model_keys), and stays when the key is removed.

CREATE TABLE tenancy_model_choices (
    tenant_id      text NOT NULL,
    application_id text NOT NULL,
    -- The task in the region pack, such as customer_chat.
    task           text NOT NULL CHECK (task ~ '^[a-z][a-z0-9_]{0,63}$'),
    -- The models' IDs in the region pack, such as anthropic/claude-haiku-5-5, first choice first. None is null, each is
    -- there once, and none holds a space.
    models         text[] NOT NULL CHECK (
        cardinality(models) BETWEEN 1 AND 3
        AND array_position(models, NULL) IS NULL
        AND array_to_string(models, ' ') ~ '^[a-z0-9._/-]+( [a-z0-9._/-]+)*$'
        AND cardinality(string_to_array(array_to_string(models, ' '), ' ')) = cardinality(models)
        AND (cardinality(models) < 2 OR models[1] <> models[2])
        AND (cardinality(models) < 3 OR models[3] <> ALL (models[1:2]))),
    -- The application's server key that made the choice (S-10), and when.
    chosen_by      text NOT NULL CHECK (chosen_by ~ '^key_[0-9A-Z]{26}$'),
    chosen_at      timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant_id, application_id, task),
    -- Foreign keys ignore row-level security, so the tenant is part of this one.
    FOREIGN KEY (tenant_id, application_id) REFERENCES tenancy_applications (tenant_id, application_id)
);

ALTER TABLE tenancy_model_choices ENABLE ROW LEVEL SECURITY;
ALTER TABLE tenancy_model_choices FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON tenancy_model_choices
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''))
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), ''));

-- engine_app may change what was chosen, by whom and when, and nothing else: it may not move a row or delete one.
GRANT SELECT, INSERT ON tenancy_model_choices TO engine_app;
GRANT UPDATE (models, chosen_by, chosen_at) ON tenancy_model_choices TO engine_app;
