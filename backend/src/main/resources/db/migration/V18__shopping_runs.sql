-- API-OPT-01..03 and API-SUGGEST-01..03: the computed result of a run, sharing the id of its artifact. The artifact status carries
-- the lifecycle, so advance() invalidates a run as soon as the Plan changes. Nothing here is applied until the User accepts it.
CREATE TABLE shopping_runs (
    id UUID PRIMARY KEY REFERENCES shopping_artifacts(id),
    plan_id UUID NOT NULL, owner_id UUID NOT NULL,
    -- Digest of the items and prices an optimization was computed from; a later price change makes it stale.
    review_id TEXT,
    payload JSONB NOT NULL CHECK (jsonb_typeof(payload)='object'),
    created_at TIMESTAMPTZ NOT NULL,
    FOREIGN KEY (plan_id,owner_id) REFERENCES shopping_plans(id,owner_id)
);
CREATE INDEX shopping_runs_plan ON shopping_runs(plan_id,created_at);
