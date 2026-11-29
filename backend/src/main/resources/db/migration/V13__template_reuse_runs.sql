-- TEMPLATE-02 (API-TEMPLATE-05..07): a reuse Run links the new Draft Plan to a copy of the template items, so deleting the
-- template later never breaks review. Status/result are derived from the Plan's catalog state; nothing here holds a price.
CREATE TABLE shopping_template_runs (
    id UUID PRIMARY KEY, owner_id UUID NOT NULL REFERENCES app_users(id),
    plan_id UUID NOT NULL REFERENCES shopping_plans(id), template_id UUID NOT NULL,
    input_version INTEGER NOT NULL CHECK (input_version>0),
    items JSONB NOT NULL CHECK (jsonb_typeof(items)='array' AND jsonb_array_length(items)>0),
    created_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX shopping_template_runs_plan ON shopping_template_runs(plan_id);
