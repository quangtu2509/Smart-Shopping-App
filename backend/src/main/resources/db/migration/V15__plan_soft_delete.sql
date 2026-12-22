-- API-PLAN-05: a Plan that was finalized at least once is hidden instead of deleted, because its immutable revisions,
-- Session and History still reference it. Never-finalized Plans are still removed for real (deleted_at stays NULL).
ALTER TABLE shopping_plans ADD COLUMN deleted_at TIMESTAMPTZ;
