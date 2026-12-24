-- API-CATALOG-01, API-COMPARE-01 and API-STORE-04 search without accents or case. Unlike shopping_match_key, sizes stay searchable.
CREATE FUNCTION shopping_search_text(value TEXT) RETURNS TEXT LANGUAGE sql IMMUTABLE PARALLEL SAFE AS $$
    SELECT lower(translate(regexp_replace(normalize(value, NFKD) COLLATE "C", '[\u0300-\u036f]', '', 'g'), 'Đđ', 'dd'))
$$;
-- Generated, so rows already in the catalog become searchable here without a new import.
ALTER TABLE shopping_products ADD COLUMN search_name TEXT COLLATE "C" GENERATED ALWAYS AS (shopping_search_text(payload->>'name')) STORED;
ALTER TABLE shopping_brands ADD COLUMN search_name TEXT COLLATE "C" GENERATED ALWAYS AS (shopping_search_text(name)) STORED;

-- API-STORE-10: a private Store that a finished Plan still references is hidden instead of deleted.
ALTER TABLE shopping_stores ADD COLUMN deleted_at TIMESTAMPTZ;
