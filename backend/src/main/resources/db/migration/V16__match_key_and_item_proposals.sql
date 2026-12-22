-- COMPARE-01/TEMPLATE-02: two products match only when the words of their names are identical once accents, case and the
-- pack size are removed. The size pattern must stay the same as PackSize.kt. "C" collation keeps the result host-independent.
CREATE FUNCTION shopping_match_key(name TEXT) RETURNS TEXT LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
    SELECT nullif(btrim(regexp_replace(regexp_replace(
        lower(translate(regexp_replace(normalize(name, NFKD) COLLATE "C", '[\u0300-\u036f]', '', 'g'), 'Đđ', 'dd')),
        '\m[0-9]+([.,][0-9]+)?\s*(kg|gram|gr|g|ml|lit|l)\M', ' ', 'g'), '[^a-z0-9]+', ' ', 'g')), '')
$$;
-- Generated, so rows already in the catalog get their key here without a new import.
ALTER TABLE shopping_products ADD COLUMN match_key TEXT COLLATE "C" GENERATED ALWAYS AS (shopping_match_key(payload->>'name')) STORED;
CREATE INDEX shopping_products_match_key ON shopping_products(match_key);

-- API-SESSION-04..07 and API-ROUTE-04/05: at most one pending change per Session. The proposed route lives here until the User
-- confirms; only then does it become a shopping_routes row, so rejecting is just deleting this row.
CREATE TABLE shopping_item_proposals (
    id UUID PRIMARY KEY, session_id UUID NOT NULL UNIQUE REFERENCES shopping_sessions(id),
    payload JSONB NOT NULL CHECK (jsonb_typeof(payload)='object'),
    route_proposal JSONB CHECK (route_proposal IS NULL OR jsonb_typeof(route_proposal)='object')
);
