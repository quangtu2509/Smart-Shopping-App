-- TEMPLATE-01 (API-TEMPLATE-01..04): reusable needs (product/custom name, quantity, priority). No price is stored.
-- Sources are references only, without FKs: deleting a template never touches its source, and an unfinalized
-- source Plan stays deletable (API-PLAN-05).
CREATE TABLE shopping_templates (
    id UUID PRIMARY KEY, owner_id UUID NOT NULL REFERENCES app_users(id),
    version INTEGER NOT NULL DEFAULT 1 CHECK (version>0),
    name TEXT NOT NULL CHECK (btrim(name)<>'' AND length(name)<=120),
    source_plan_id UUID, source_history_id UUID,
    items JSONB NOT NULL CHECK (jsonb_typeof(items)='array' AND jsonb_array_length(items)>0),
    created_at TIMESTAMPTZ NOT NULL,
    CHECK ((source_plan_id IS NULL)<>(source_history_id IS NULL))
);
CREATE INDEX shopping_templates_owner ON shopping_templates(owner_id,created_at,id);
