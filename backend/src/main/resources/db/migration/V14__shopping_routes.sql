-- ROUTE-01 (API-ROUTE-01..03): one row per route run, sharing the id of its ROUTE artifact.
-- The artifact status carries the lifecycle (READY/ACTIVE/COMPLETED/INVALIDATED/FAILED); advance() already invalidates it on reopen.
CREATE TABLE shopping_routes (
    id UUID PRIMARY KEY REFERENCES shopping_artifacts(id),
    plan_id UUID NOT NULL, owner_id UUID NOT NULL, plan_revision INTEGER NOT NULL,
    -- payload is the RouteView for a READY route; a failed run keeps its error code and the retailers without a branch.
    payload JSONB, error_code TEXT, missing_retailer_ids JSONB NOT NULL DEFAULT '[]',
    created_at TIMESTAMPTZ NOT NULL,
    FOREIGN KEY (plan_id,owner_id) REFERENCES shopping_plans(id,owner_id),
    FOREIGN KEY (plan_id,plan_revision) REFERENCES shopping_plan_revisions(plan_id,revision),
    CHECK ((payload IS NULL) <> (error_code IS NULL)),
    CHECK (payload IS NULL OR jsonb_typeof(payload)='object'),
    CHECK (jsonb_typeof(missing_retailer_ids)='array')
);
CREATE INDEX shopping_routes_plan ON shopping_routes(plan_id,created_at);
ALTER TABLE shopping_sessions ADD COLUMN route_id UUID REFERENCES shopping_routes(id);
