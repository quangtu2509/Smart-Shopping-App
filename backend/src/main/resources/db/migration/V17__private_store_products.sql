-- STORE-02: an owner can hide a product without deleting it. package_size is the User's own number, in the product's unit.
ALTER TABLE shopping_store_products
    ADD COLUMN status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','INACTIVE')),
    ADD COLUMN package_size NUMERIC CHECK (package_size IS NULL OR (package_size>0 AND package_size::TEXT ~ '^[0-9]+([.][0-9]+)?$'));
CREATE INDEX shopping_store_products_store ON shopping_store_products(store_id,id);
