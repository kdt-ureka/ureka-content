-- V18 permits multiple supported mappings while keeping one current version for new requests.
-- V17 already validates each request against its own versioned snapshot.
ALTER TABLE catalog.mapping_versions
    ADD COLUMN is_current BOOLEAN NOT NULL DEFAULT false;

UPDATE catalog.mapping_versions SET is_current = true
WHERE mapping_version = 'genre-map-v1' AND is_active;

ALTER TABLE catalog.mapping_versions
    ADD CONSTRAINT mapping_current_requires_active CHECK (NOT is_current OR is_active);

DROP INDEX catalog.catalog_mapping_versions_one_active_idx;
CREATE UNIQUE INDEX catalog_mapping_versions_one_current_idx
    ON catalog.mapping_versions ((true)) WHERE is_current;

-- This deferred check lets an operator switch current versions in one transaction.
-- It also prevents an active version without a published rule snapshot, including
-- requests with an empty filter_groups array, from being silently accepted.
CREATE FUNCTION catalog.check_mapping_version_state() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF (SELECT count(*) FROM catalog.mapping_versions WHERE is_current) <> 1 THEN
        RAISE EXCEPTION 'exactly one current mapping version is required'
            USING ERRCODE = '23514';
    END IF;
    IF EXISTS (
        SELECT 1 FROM catalog.mapping_versions mv
        WHERE mv.is_active AND (
            NOT EXISTS (
                SELECT 1 FROM catalog.mapping_group_rules gr
                WHERE gr.mapping_version = mv.mapping_version
            ) OR NOT EXISTS (
                SELECT 1 FROM catalog.mapping_genre_rules sr
                WHERE sr.mapping_version = mv.mapping_version
            )
        )
    ) THEN
        RAISE EXCEPTION 'supported mapping version has no published snapshot'
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END $$;

CREATE CONSTRAINT TRIGGER catalog_mapping_version_state_check
    AFTER INSERT OR UPDATE OR DELETE ON catalog.mapping_versions
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION catalog.check_mapping_version_state();

-- Operators switch the current version through one transaction. Search requests
-- keep their explicit mapping_version and are unaffected by this pointer change.
CREATE FUNCTION catalog.set_current_mapping_version(p_mapping_version TEXT) RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    LOCK TABLE catalog.mapping_versions IN SHARE ROW EXCLUSIVE MODE;
    IF NOT EXISTS (
        SELECT 1 FROM catalog.mapping_versions
        WHERE mapping_version = p_mapping_version AND is_active
    ) THEN
        RAISE EXCEPTION 'target mapping version is not supported'
            USING ERRCODE = '22023';
    END IF;
    UPDATE catalog.mapping_versions SET is_current = false WHERE is_current;
    UPDATE catalog.mapping_versions SET is_current = true
    WHERE mapping_version = p_mapping_version;
END $$;
REVOKE ALL ON FUNCTION catalog.set_current_mapping_version(TEXT) FROM PUBLIC;
