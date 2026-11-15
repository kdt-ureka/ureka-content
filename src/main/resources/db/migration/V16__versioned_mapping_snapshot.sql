-- First stage of versioned mapping support. Keep V14's one-active-version index and
-- search function until a later migration switches validation atomically.
CREATE TABLE catalog.mapping_group_rules (
    mapping_version TEXT NOT NULL REFERENCES catalog.mapping_versions (mapping_version),
    group_option_id UUID NOT NULL REFERENCES catalog.preference_options (option_id),
    media_types TEXT[] NOT NULL CHECK (cardinality(media_types) > 0 AND media_types <@ ARRAY['movie', 'tv']::TEXT[]),
    must_genre_ids INTEGER[] NOT NULL DEFAULT '{}',
    PRIMARY KEY (mapping_version, group_option_id)
);

CREATE TABLE catalog.mapping_genre_rules (
    mapping_version TEXT NOT NULL,
    selected_option_id UUID NOT NULL REFERENCES catalog.preference_options (option_id),
    group_option_id UUID NOT NULL,
    any_genre_ids INTEGER[] NOT NULL CHECK (cardinality(any_genre_ids) > 0),
    PRIMARY KEY (mapping_version, selected_option_id),
    FOREIGN KEY (mapping_version, group_option_id)
        REFERENCES catalog.mapping_group_rules (mapping_version, group_option_id)
);

-- Fail migration if the live V13 seed no longer matches the published v1 mapping.
DO $$
DECLARE
    actual JSONB;
    expected JSONB := '{"00000000-0000-7000-8000-000000000111":[18],"00000000-0000-7000-8000-000000000112":[53],"00000000-0000-7000-8000-000000000115":[80]}'::JSONB;
BEGIN
    SELECT jsonb_object_agg(option_id::TEXT, genre_ids) INTO actual
    FROM (
        SELECT po.option_id, jsonb_agg(pog.genre_id ORDER BY pog.genre_id) AS genre_ids
        FROM catalog.preference_options po
        JOIN catalog.preference_option_genres pog ON pog.option_id = po.option_id
        WHERE po.parent_option_id = '00000000-0000-7000-8000-000000000101'
          AND po.kind = 'GENRE' AND po.is_active AND po.is_available
        GROUP BY po.option_id
    ) active_genres;
    IF actual IS DISTINCT FROM expected THEN
        RAISE EXCEPTION 'genre-map-v1 seed does not match the versioned snapshot: %', actual;
    END IF;
END $$;

INSERT INTO catalog.mapping_group_rules
    (mapping_version, group_option_id, media_types, must_genre_ids)
VALUES
    ('genre-map-v1', '00000000-0000-7000-8000-000000000101', ARRAY['movie', 'tv'], '{}');

INSERT INTO catalog.mapping_genre_rules
    (mapping_version, selected_option_id, group_option_id, any_genre_ids)
VALUES
    ('genre-map-v1', '00000000-0000-7000-8000-000000000111', '00000000-0000-7000-8000-000000000101', ARRAY[18]),
    ('genre-map-v1', '00000000-0000-7000-8000-000000000112', '00000000-0000-7000-8000-000000000101', ARRAY[53]),
    ('genre-map-v1', '00000000-0000-7000-8000-000000000115', '00000000-0000-7000-8000-000000000101', ARRAY[80]);
