package io.github.eyupmiduck.changelogvalidator;

import io.github.eyupmiduck.changelogvalidator.linter.lexer.SqlLexer;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.Token;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.TokenType;

import java.sql.*;
import java.util.*;

/**
 * Checks that a lower schema does not reference a higher one, using the routine
 * bodies and signatures in the PostgreSQL catalog.
 *
 * <p>The schema list is ordered highest to lowest, for example
 * {@code dml_utils}, {@code dml_utils_lib}, {@code dml_utils_data}. A routine in
 * a lower schema may reference a schema below it, but not one above it. The
 * check tokenizes each routine body and its arguments (including default
 * expressions) and result, so a schema name in a comment or a string is not a
 * reference and a quoted identifier is handled. Dynamic SQL inside a
 * dollar-quoted string is opaque, so a reference that only appears at run time
 * is not seen. A reference that is not written as {@code schema.object} is not
 * seen either; the check deliberately avoids guessing from unqualified names.
 *
 * <p>The text scan is complemented by {@code pg_depend} and each routine's
 * {@code proconfig}: a trigger, column default, view, constraint or
 * SQL-standard body ({@code BEGIN ATOMIC}) that depends on a higher-schema
 * object is reported even though its SQL text is not in a routine body, and a
 * routine whose pinned {@code search_path} names a higher schema is reported
 * too.
 *
 * <p>Extension-owned routines are excluded, like the other routine checks. An
 * explicit {@link Reference} allow-list suppresses a known exception; an entry
 * that matches nothing is stale and reported. The report also counts the
 * routines and objects in each schema, so a contract can fail when a schema is
 * empty and the check would otherwise pass vacuously.
 */
public final class SchemaLayeringCheck {

    private SchemaLayeringCheck() {
    }

    /**
     * Inspects the configured schemas.
     *
     * @param connection the database connection
     * @param schemas    the schemas, ordered highest to lowest
     * @param allowed    the accepted exceptions
     * @return the report
     * @throws SQLException             if the catalog cannot be read
     * @throws IllegalArgumentException if the schema list is empty or contains
     *                                  duplicates
     */
    public static Report inspect(Connection connection, List<String> schemas, Set<Reference> allowed)
            throws SQLException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(schemas, "schemas");
        Objects.requireNonNull(allowed, "allowed");
        if (schemas.isEmpty()) {
            throw new IllegalArgumentException("at least one schema is required");
        }
        if (new HashSet<>(schemas).size() != schemas.size()) {
            throw new IllegalArgumentException("schemas must not contain duplicates: " + schemas);
        }
        Map<String, Integer> routines = new LinkedHashMap<>();
        for (String schema : schemas) {
            routines.put(schema, 0);
        }
        Set<Reference> found = new LinkedHashSet<>();
        Array schemaArray = connection.createArrayOf("text", schemas.toArray());
        Throwable failure = null;
        try {
            String sql = """
                    SELECT n.nspname AS schema_name,
                           p.proname AS routine_name,
                           p.prosrc AS body,
                           p.proconfig AS proconfig,
                           pg_catalog.pg_get_function_arguments(p.oid) AS arguments,
                           pg_catalog.pg_get_function_result(p.oid) AS result
                    FROM pg_catalog.pg_proc AS p
                    JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace
                    WHERE n.nspname = ANY (?)
                      AND p.prokind IN ('f', 'p')
                      AND NOT EXISTS (
                          SELECT 1
                          FROM pg_catalog.pg_depend AS d
                          WHERE d.classid = 'pg_catalog.pg_proc'::pg_catalog.regclass
                            AND d.objid = p.oid
                            AND d.deptype = 'e'
                      )
                    ORDER BY 1, 2, p.oid
                    """;
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setArray(1, schemaArray);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        String fromSchema = rows.getString("schema_name");
                        String routine = rows.getString("routine_name");
                        routines.merge(fromSchema, 1, Integer::sum);
                        // Tokenize each fragment once; the loop below may scan it
                        // against several higher schemas. A SQL-standard body has
                        // no prosrc, so there is nothing to scan (documented).
                        String bodySql = rows.getString("body");
                        List<Token> body = bodySql == null ? List.of() : tokens(bodySql);
                        List<Token> signature = tokens(
                                rows.getString("arguments") + " " + rows.getString("result"));
                        int index = schemas.indexOf(fromSchema);
                        Array proconfig = rows.getArray("proconfig");
                        try {
                            String[] settings = proconfig == null ? null : (String[]) proconfig.getArray();
                            for (int higher = 0; higher < index; higher++) {
                                String toSchema = schemas.get(higher);
                                for (String object : references(body, toSchema)) {
                                    found.add(new Reference(fromSchema, routine, toSchema, object));
                                }
                                for (String object : references(signature, toSchema)) {
                                    found.add(new Reference(fromSchema, routine, toSchema, object));
                                }
                                if (searchPathNames(settings, toSchema)) {
                                    found.add(new Reference(fromSchema, routine, toSchema, null));
                                }
                            }
                        } finally {
                            if (proconfig != null) {
                                try {
                                    proconfig.free();
                                } catch (SQLException ignored) {
                                    // A cleanup failure must not mask the catalog read error.
                                }
                            }
                        }
                    }
                }
            }
            found.addAll(dependencyReferences(connection, schemas, schemaArray));
            Map<String, Integer> objects = objectsBySchema(connection, schemas, schemaArray);
            List<Reference> unexpected = new ArrayList<>();
            for (Reference reference : found) {
                if (allowed.stream().noneMatch(entry -> matches(entry, reference))) {
                    unexpected.add(reference);
                }
            }
            List<Reference> stale = allowed.stream()
                    .filter(entry -> found.stream().noneMatch(reference -> matches(entry, reference)))
                    .toList();
            return new Report(unexpected, stale, routines, objects);
        } catch (SQLException | RuntimeException | Error e) {
            failure = e;
            throw e;
        } finally {
            try {
                schemaArray.free();
            } catch (SQLException cleanup) {
                if (failure == null) {
                    throw cleanup;
                }
                // java.sql.Array is not AutoCloseable, so mirror the
                // try-with-resources rule: keep the primary failure and attach
                // the cleanup failure as suppressed context.
                failure.addSuppressed(cleanup);
            }
        }
    }

    /**
     * Returns whether a routine's {@code proconfig} pins a {@code search_path}
     * naming {@code schema}. PostgreSQL stores the elements comma-separated,
     * with quoted identifiers where needed.
     */
    private static boolean searchPathNames(String[] proconfig, String schema) {
        if (proconfig == null) {
            return false;
        }
        for (String setting : proconfig) {
            if (setting != null && setting.startsWith("search_path=")) {
                for (String element : splitSearchPath(setting.substring("search_path=".length()))) {
                    if (element.equals(schema)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static List<String> splitSearchPath(String searchPath) {
        List<String> elements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < searchPath.length(); i++) {
            char c = searchPath.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < searchPath.length() && searchPath.charAt(i + 1) == '"') {
                        current.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    current.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                elements.add(current.toString().trim());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        elements.add(current.toString().trim());
        return elements;
    }

    /**
     * Reports dependencies recorded in {@code pg_depend} from an object in a
     * lower schema to an object in a higher one. This covers objects whose SQL
     * text is not a routine body (triggers, defaults, views, constraints) and
     * SQL-standard bodies, which store {@code prosqlbody} instead of
     * {@code prosrc}.
     */
    private static Set<Reference> dependencyReferences(Connection connection, List<String> schemas,
                                                       Array schemaArray) throws SQLException {
        Set<Reference> references = new LinkedHashSet<>();
        String sql = """
                SELECT dep_n.nspname AS from_schema,
                       tg.tgname AS from_object,
                       ref_n.nspname AS to_schema,
                       p.proname AS to_object
                FROM pg_catalog.pg_trigger AS tg
                JOIN pg_catalog.pg_class AS c ON c.oid = tg.tgrelid
                JOIN pg_catalog.pg_namespace AS dep_n ON dep_n.oid = c.relnamespace
                JOIN pg_catalog.pg_proc AS p ON p.oid = tg.tgfoid
                JOIN pg_catalog.pg_namespace AS ref_n ON ref_n.oid = p.pronamespace
                WHERE NOT tg.tgisinternal
                  AND dep_n.nspname = ANY (?) AND ref_n.nspname = ANY (?)
                  AND NOT EXISTS (
                      SELECT 1 FROM pg_catalog.pg_depend AS ext
                      WHERE ext.classid = 'pg_catalog.pg_class'::pg_catalog.regclass
                        AND ext.objid = c.oid AND ext.deptype = 'e'
                  )
                  AND NOT EXISTS (
                      SELECT 1 FROM pg_catalog.pg_depend AS ext
                      WHERE ext.classid = 'pg_catalog.pg_trigger'::pg_catalog.regclass
                        AND ext.objid = tg.oid AND ext.deptype = 'e'
                  )
                
                UNION
                
                SELECT dep_n.nspname, c.relname || '.' || a.attname,
                       ref_n.nspname, p.proname
                FROM pg_catalog.pg_attrdef AS ad
                JOIN pg_catalog.pg_class AS c ON c.oid = ad.adrelid
                JOIN pg_catalog.pg_namespace AS dep_n ON dep_n.oid = c.relnamespace
                JOIN pg_catalog.pg_attribute AS a
                    ON a.attrelid = ad.adrelid AND a.attnum = ad.adnum
                JOIN pg_catalog.pg_depend AS d
                    ON d.classid = 'pg_catalog.pg_attrdef'::pg_catalog.regclass
                        AND d.objid = ad.oid
                        AND d.refclassid = 'pg_catalog.pg_proc'::pg_catalog.regclass
                        AND d.deptype = 'n'
                JOIN pg_catalog.pg_proc AS p ON p.oid = d.refobjid
                JOIN pg_catalog.pg_namespace AS ref_n ON ref_n.oid = p.pronamespace
                WHERE dep_n.nspname = ANY (?) AND ref_n.nspname = ANY (?)
                  AND NOT EXISTS (
                      SELECT 1 FROM pg_catalog.pg_depend AS ext
                      WHERE ext.classid = 'pg_catalog.pg_class'::pg_catalog.regclass
                        AND ext.objid = c.oid AND ext.deptype = 'e'
                  )
                
                UNION
                
                SELECT dep_n.nspname, c.relname || '.' || a.attname,
                       ref_n.nspname, t.typname
                FROM pg_catalog.pg_attribute AS a
                JOIN pg_catalog.pg_class AS c ON c.oid = a.attrelid
                JOIN pg_catalog.pg_namespace AS dep_n ON dep_n.oid = c.relnamespace
                JOIN pg_catalog.pg_type AS t ON t.oid = a.atttypid
                JOIN pg_catalog.pg_namespace AS ref_n ON ref_n.oid = t.typnamespace
                WHERE a.attnum > 0 AND NOT a.attisdropped
                  AND dep_n.nspname = ANY (?) AND ref_n.nspname = ANY (?)
                  AND NOT EXISTS (
                      SELECT 1 FROM pg_catalog.pg_depend AS ext
                      WHERE ext.classid = 'pg_catalog.pg_class'::pg_catalog.regclass
                        AND ext.objid = c.oid AND ext.deptype = 'e'
                  )
                
                UNION
                
                SELECT dep_n.nspname, v.relname, ref_n.nspname, ref_c.relname
                FROM pg_catalog.pg_rewrite AS r
                JOIN pg_catalog.pg_class AS v ON v.oid = r.ev_class
                JOIN pg_catalog.pg_namespace AS dep_n ON dep_n.oid = v.relnamespace
                JOIN pg_catalog.pg_depend AS d
                    ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass
                        AND d.objid = r.oid
                        AND d.refclassid = 'pg_catalog.pg_class'::pg_catalog.regclass
                        AND d.deptype = 'n'
                JOIN pg_catalog.pg_class AS ref_c ON ref_c.oid = d.refobjid
                JOIN pg_catalog.pg_namespace AS ref_n ON ref_n.oid = ref_c.relnamespace
                WHERE dep_n.nspname = ANY (?) AND ref_n.nspname = ANY (?)
                  AND NOT EXISTS (
                      SELECT 1 FROM pg_catalog.pg_depend AS ext
                      WHERE ext.classid = 'pg_catalog.pg_class'::pg_catalog.regclass
                        AND ext.objid = v.oid AND ext.deptype = 'e'
                  )
                
                UNION
                
                SELECT dep_n.nspname, v.relname, ref_n.nspname, ref_p.proname
                FROM pg_catalog.pg_rewrite AS r
                JOIN pg_catalog.pg_class AS v ON v.oid = r.ev_class
                JOIN pg_catalog.pg_namespace AS dep_n ON dep_n.oid = v.relnamespace
                JOIN pg_catalog.pg_depend AS d
                    ON d.classid = 'pg_catalog.pg_rewrite'::pg_catalog.regclass
                        AND d.objid = r.oid
                        AND d.refclassid = 'pg_catalog.pg_proc'::pg_catalog.regclass
                        AND d.deptype = 'n'
                JOIN pg_catalog.pg_proc AS ref_p ON ref_p.oid = d.refobjid
                JOIN pg_catalog.pg_namespace AS ref_n ON ref_n.oid = ref_p.pronamespace
                WHERE dep_n.nspname = ANY (?) AND ref_n.nspname = ANY (?)
                  AND NOT EXISTS (
                      SELECT 1 FROM pg_catalog.pg_depend AS ext
                      WHERE ext.classid = 'pg_catalog.pg_class'::pg_catalog.regclass
                        AND ext.objid = v.oid AND ext.deptype = 'e'
                  )
                
                UNION
                
                SELECT dep_n.nspname, dep_p.proname, ref_n.nspname, ref_p.proname
                FROM pg_catalog.pg_depend AS d
                JOIN pg_catalog.pg_proc AS dep_p
                    ON d.classid = 'pg_catalog.pg_proc'::pg_catalog.regclass
                        AND dep_p.oid = d.objid
                JOIN pg_catalog.pg_namespace AS dep_n ON dep_n.oid = dep_p.pronamespace
                JOIN pg_catalog.pg_proc AS ref_p
                    ON d.refclassid = 'pg_catalog.pg_proc'::pg_catalog.regclass
                        AND ref_p.oid = d.refobjid
                JOIN pg_catalog.pg_namespace AS ref_n ON ref_n.oid = ref_p.pronamespace
                WHERE d.deptype = 'n'
                  AND dep_n.nspname = ANY (?) AND ref_n.nspname = ANY (?)
                  AND NOT EXISTS (
                      SELECT 1 FROM pg_catalog.pg_depend AS ext
                      WHERE ext.classid = 'pg_catalog.pg_proc'::pg_catalog.regclass
                        AND ext.objid = dep_p.oid AND ext.deptype = 'e'
                  )
                
                UNION
                
                SELECT dep_n.nspname,
                       COALESCE(c.relname, t.typname) || '.' || con.conname,
                       ref_n.nspname,
                       COALESCE(ref_p.proname, ref_c.relname)
                FROM pg_catalog.pg_constraint AS con
                LEFT JOIN pg_catalog.pg_class AS c ON c.oid = con.conrelid
                LEFT JOIN pg_catalog.pg_type AS t ON t.oid = con.contypid
                JOIN pg_catalog.pg_namespace AS dep_n
                    ON dep_n.oid = COALESCE(c.relnamespace, t.typnamespace)
                JOIN pg_catalog.pg_depend AS d
                    ON d.classid = 'pg_catalog.pg_constraint'::pg_catalog.regclass
                        AND d.objid = con.oid AND d.deptype = 'n'
                LEFT JOIN pg_catalog.pg_proc AS ref_p
                    ON d.refclassid = 'pg_catalog.pg_proc'::pg_catalog.regclass
                        AND ref_p.oid = d.refobjid
                LEFT JOIN pg_catalog.pg_class AS ref_c
                    ON d.refclassid = 'pg_catalog.pg_class'::pg_catalog.regclass
                        AND ref_c.oid = d.refobjid
                JOIN pg_catalog.pg_namespace AS ref_n
                    ON ref_n.oid = COALESCE(ref_p.pronamespace, ref_c.relnamespace)
                WHERE (ref_p.oid IS NOT NULL OR ref_c.oid IS NOT NULL)
                  AND dep_n.nspname = ANY (?) AND ref_n.nspname = ANY (?)
                  AND NOT EXISTS (
                      SELECT 1 FROM pg_catalog.pg_depend AS ext
                      WHERE ext.classid = 'pg_catalog.pg_constraint'::pg_catalog.regclass
                        AND ext.objid = con.oid AND ext.deptype = 'e'
                  )
                  AND NOT EXISTS (
                      SELECT 1 FROM pg_catalog.pg_depend AS ext
                      WHERE ext.classid = 'pg_catalog.pg_class'::pg_catalog.regclass
                        AND ext.objid = c.oid AND ext.deptype = 'e'
                  )
                
                ORDER BY 1, 2, 3, 4
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            int placeholders = 0;
            for (int i = 0; i < sql.length(); i++) {
                if (sql.charAt(i) == '?') {
                    placeholders++;
                }
            }
            for (int parameter = 1; parameter <= placeholders; parameter++) {
                statement.setArray(parameter, schemaArray);
            }
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String fromSchema = rows.getString("from_schema");
                    String toSchema = rows.getString("to_schema");
                    int fromIndex = schemas.indexOf(fromSchema);
                    int toIndex = schemas.indexOf(toSchema);
                    if (fromIndex < 0 || toIndex < 0 || fromIndex <= toIndex) {
                        continue;
                    }
                    String fromObject = rows.getString("from_object");
                    String toObject = rows.getString("to_object");
                    if (fromObject == null || fromObject.isBlank()) {
                        continue;
                    }
                    references.add(new Reference(fromSchema, fromObject, toSchema,
                            toObject == null || toObject.isBlank() ? null : toObject));
                }
            }
        }
        return references;
    }

    private static Map<String, Integer> objectsBySchema(Connection connection, List<String> schemas,
                                                        Array schemaArray) throws SQLException {
        Map<String, Integer> objects = new LinkedHashMap<>();
        for (String schema : schemas) {
            objects.put(schema, 0);
        }
        String sql = """
                SELECT n.nspname AS schema_name, count(*)::int AS object_count
                FROM (
                    SELECT p.pronamespace AS namespace
                    FROM pg_catalog.pg_proc AS p
                    WHERE p.prokind IN ('f', 'p')
                      AND NOT EXISTS (
                          SELECT 1
                          FROM pg_catalog.pg_depend AS d
                          WHERE d.classid = 'pg_catalog.pg_proc'::pg_catalog.regclass
                            AND d.objid = p.oid
                            AND d.deptype = 'e'
                      )
                    UNION ALL
                    SELECT c.relnamespace AS namespace
                    FROM pg_catalog.pg_class AS c
                    WHERE c.relkind <> 't'
                    UNION ALL
                    SELECT t.typnamespace AS namespace
                    FROM pg_catalog.pg_type AS t
                    WHERE t.typtype IN ('b', 'd', 'e', 'r', 'c', 'm')
                      AND t.typelem = 0
                      AND NOT EXISTS (
                          SELECT 1 FROM pg_catalog.pg_class AS c WHERE c.reltype = t.oid
                      )
                ) AS objects
                JOIN pg_catalog.pg_namespace AS n ON n.oid = objects.namespace
                WHERE n.nspname = ANY (?)
                GROUP BY 1
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setArray(1, schemaArray);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    objects.put(rows.getString("schema_name"), rows.getInt("object_count"));
                }
            }
        }
        return objects;
    }

    private static boolean matches(Reference allowed, Reference actual) {
        return allowed.fromSchema().equals(actual.fromSchema())
                && allowed.fromRoutine().equals(actual.fromRoutine())
                && allowed.toSchema().equals(actual.toSchema())
                && (allowed.toObject() == null || allowed.toObject().equals(actual.toObject()));
    }

    /**
     * Returns the objects a SQL fragment references as {@code schema.object}.
     * Comments and strings are trivia or string tokens, so a mention there is not
     * a reference.
     */
    private static Set<String> references(String sql, String schema) {
        return references(tokens(sql), schema);
    }

    /**
     * Returns the objects a token stream references as {@code schema.object}.
     * An unquoted name folds to lower case, as PostgreSQL does; a quoted
     * identifier compares exactly.
     */
    private static Set<String> references(List<Token> tokens, String schema) {
        Set<String> objects = new LinkedHashSet<>();
        for (int i = 0; i + 2 < tokens.size(); i++) {
            Token first = tokens.get(i);
            if (!matchesSchema(first, schema)
                    || tokens.get(i + 1).type() != TokenType.PUNCTUATION
                    || !tokens.get(i + 1).text().equals(".")) {
                continue;
            }
            String object = objectName(tokens.get(i + 2));
            if (!object.isBlank()) {
                objects.add(object);
            }
        }
        return objects;
    }

    private static List<Token> tokens(String sql) {
        return SqlLexer.tokenize(sql).stream()
                .filter(token -> !token.isTrivia())
                .toList();
    }

    private static boolean matchesSchema(Token token, String schema) {
        return switch (token.type()) {
            case WORD -> token.text().toLowerCase(Locale.ROOT).equals(schema);
            case QUOTED_IDENTIFIER -> token.identifier().equals(schema);
            default -> false;
        };
    }

    private static String objectName(Token token) {
        return switch (token.type()) {
            case WORD -> token.text().toLowerCase(Locale.ROOT);
            case QUOTED_IDENTIFIER -> token.identifier();
            default -> "";
        };
    }

    private static String requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    /**
     * A reference from a routine to an object in another schema. A {@code null}
     * {@code toObject} in an allow-list entry matches any object.
     *
     * @param fromSchema  the referencing schema
     * @param fromRoutine the referencing routine
     * @param toSchema    the referenced schema
     * @param toObject    the referenced object, or {@code null} to match any
     */
    public record Reference(String fromSchema, String fromRoutine, String toSchema, String toObject) {

        /**
         * Validates the required values; only {@code toObject} may be null.
         */
        public Reference {
            fromSchema = requireNonBlank(fromSchema, "fromSchema");
            fromRoutine = requireNonBlank(fromRoutine, "fromRoutine");
            toSchema = requireNonBlank(toSchema, "toSchema");
            if (toObject != null && toObject.isBlank()) {
                throw new IllegalArgumentException("toObject must be null or non-blank");
            }
        }

        /**
         * Formats the reference for a test failure.
         *
         * @return a one-line description
         */
        public String describe() {
            return fromSchema + "." + fromRoutine + " -> " + toSchema
                    + (toObject == null ? "" : "." + toObject);
        }
    }

    /**
     * The layering report.
     *
     * @param unexpected       the references not covered by the allow-list
     * @param staleAllowList   the allow-list entries that matched nothing
     * @param routinesBySchema the routine count per configured schema
     * @param objectsBySchema  the routine, relation and type count per configured
     *                         schema, for the non-vacuity check
     */
    public record Report(List<Reference> unexpected, List<Reference> staleAllowList,
                         Map<String, Integer> routinesBySchema,
                         Map<String, Integer> objectsBySchema) {

        /**
         * Copies the collections and keeps the configured schema order.
         */
        public Report {
            unexpected = List.copyOf(unexpected);
            staleAllowList = List.copyOf(staleAllowList);
            routinesBySchema = Collections.unmodifiableMap(new LinkedHashMap<>(routinesBySchema));
            objectsBySchema = Collections.unmodifiableMap(new LinkedHashMap<>(objectsBySchema));
        }

        /**
         * The total number of routines inspected.
         *
         * @return the routine count
         */
        public int routines() {
            return routinesBySchema.values().stream().mapToInt(Integer::intValue).sum();
        }

        /**
         * The configured schemas that contain no routine, relation or type.
         *
         * @return the empty schemas, in configured order
         */
        public Set<String> emptySchemas() {
            Set<String> empty = new LinkedHashSet<>();
            for (String schema : routinesBySchema.keySet()) {
                if (objectsBySchema.getOrDefault(schema, 0) == 0) {
                    empty.add(schema);
                }
            }
            return empty;
        }
    }
}
