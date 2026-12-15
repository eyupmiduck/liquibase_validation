CREATE OR REPLACE FUNCTION ddl_utils_lib.operation_lock_key(
    i_context ddl_utils.non_null_text,
    i_keys ddl_utils.non_empty_non_null_text_array
)
    RETURNS bigint
    LANGUAGE plpgsql
    STABLE
    SECURITY INVOKER
AS
$$
BEGIN
    -- Sort the keys so a caller cannot deadlock itself by supplying the same
    -- relations in the opposite order (reciprocal foreign-key calls). The keys
    -- are encoded as a JSON array rather than joined with '|': a separator
    -- character inside a context or key could otherwise make two different
    -- inputs produce the same string, and therefore the same lock. Sorting
    -- uses the "C" collation so the key does not depend on the database locale.
    RETURN pg_catalog.hashtextextended(
            pg_catalog.jsonb_build_array(
                    i_context,
                    ARRAY(SELECT t.key
                          FROM pg_catalog.unnest(i_keys) AS t(key)
                          ORDER BY t.key COLLATE "C")
            )::text,
            0);
END;
$$;

COMMENT ON FUNCTION ddl_utils_lib.operation_lock_key(
    ddl_utils.non_null_text,
    ddl_utils.non_empty_non_null_text_array
    ) IS
    'Builds a deterministic, order-independent advisory-lock key from a '
        'routine context and its quoted identifier keys.';
