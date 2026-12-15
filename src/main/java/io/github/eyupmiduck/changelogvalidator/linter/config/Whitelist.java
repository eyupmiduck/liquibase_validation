package io.github.eyupmiduck.changelogvalidator.linter.config;

import io.github.eyupmiduck.changelogvalidator.linter.Finding;
import org.yaml.snakeyaml.error.YAMLException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * The accepted linter findings, loaded from
 * {@code .liquibase-linter-whitelist.yml}.
 *
 * <p>An entry requires a {@code rule} plus a {@code changeset} or {@code file}
 * narrowing selector, so a single selector cannot become a permanent catch-all.
 * Any further omitted field matches any value. Matching is fail-closed: a finding
 * no entry accepts is reported, an entry that matches no finding is stale and
 * reported, and a finding that matches several entries is rejected as ambiguous.
 * The latter two keep the whitelist from rotting or becoming a catch-all.
 */
public final class Whitelist {

    private static final Set<String> KNOWN_KEYS = Set.of("rule", "file", "changeset", "statement", "reason");

    private final List<AllowedFinding> entries;

    private Whitelist(List<AllowedFinding> entries) {
        this.entries = List.copyOf(entries);
    }

    /**
     * Returns a whitelist that accepts nothing.
     *
     * @return the empty whitelist
     */
    public static Whitelist empty() {
        return new Whitelist(List.of());
    }

    /**
     * Loads a whitelist from a YAML file. A missing file yields the empty
     * whitelist, so a project without a whitelist still lints its findings.
     *
     * @param file the YAML file
     * @return the whitelist
     * @throws IOException if the file cannot be read or is malformed
     */
    public static Whitelist load(Path file) throws IOException {
        if (Files.notExists(file)) {
            return empty();
        }
        try (InputStream input = Files.newInputStream(file)) {
            return load(input);
        }
    }

    /**
     * Loads a whitelist from a YAML document: a list of mappings with
     * {@code rule}, {@code file}, {@code changeset}, {@code statement} and
     * {@code reason} keys. The {@code file} selector matches a case-insensitive
     * path suffix of the finding's file, so include a directory component to keep
     * the match narrow; it must name a relative file path with no leading slash
     * and no {@code "."}/{@code ".."} segments. The reason is required and
     * non-empty; unknown keys and an entry that sets none of the selector keys
     * fail fast. Ambiguity is detected when the whitelist is applied to findings,
     * because overlap depends on the finding values.
     *
     * @param input the YAML document; an empty document yields the empty whitelist
     * @return the whitelist
     * @throws IOException if the document is malformed
     */
    public static Whitelist load(InputStream input) throws IOException {
        Object loaded;
        try {
            loaded = YamlDocuments.safe().load(input);
        } catch (YAMLException e) {
            // SnakeYAML reports malformed YAML as an unchecked YAMLException; the
            // documented contract here is IOException, so a caller that handles it
            // still sees malformed input.
            throw new IOException("linter whitelist is not valid YAML", e);
        }
        if (loaded == null) {
            return empty();
        }
        if (!(loaded instanceof List<?> items)) {
            throw new IOException("linter whitelist must be a YAML list");
        }
        List<AllowedFinding> entries = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            if (!(items.get(i) instanceof Map<?, ?> map)) {
                throw new IOException("linter whitelist entry " + i + " must be a mapping");
            }
            entries.add(entry(i, map));
        }
        return new Whitelist(entries);
    }

    private static AllowedFinding entry(int index, Map<?, ?> map) throws IOException {
        for (Object key : map.keySet()) {
            if (!KNOWN_KEYS.contains(String.valueOf(key))) {
                throw new IOException("linter whitelist entry " + index + " has an unknown key: " + key);
            }
        }
        String reason = asString(index, "reason", map.get("reason"));
        try {
            return new AllowedFinding(
                    selector(index, map, "rule"),
                    selector(index, map, "file"),
                    selector(index, map, "changeset"),
                    selector(index, map, "statement"),
                    reason);
        } catch (IllegalArgumentException e) {
            throw new IOException("linter whitelist entry " + index + ": " + e.getMessage(), e);
        }
    }

    private static String selector(int index, Map<?, ?> map, String key) throws IOException {
        if (!map.containsKey(key)) {
            return null;
        }
        String value = asString(index, key, map.get(key));
        if (value == null) {
            throw new IOException("linter whitelist entry " + index + " field " + key
                    + " must not be null; omit it to match any value");
        }
        if (value.isBlank()) {
            throw new IOException("linter whitelist entry " + index + " field " + key + " must not be blank");
        }
        return value;
    }

    private static String asString(int index, String key, Object value) throws IOException {
        if (value == null) {
            return null;
        }
        if (!(value instanceof String text)) {
            throw new IOException("linter whitelist entry " + index + " field " + key
                    + " must be a string, got: " + value);
        }
        return text;
    }

    /**
     * Creates a whitelist from explicit entries, for the update-whitelist mode.
     * The {@link AllowedFinding} constructor enforces the same invariants
     * {@link #load} does, so these entries cannot produce a whitelist the next
     * run would reject.
     *
     * @param entries the entries
     * @return the whitelist
     */
    public static Whitelist of(List<AllowedFinding> entries) {
        Objects.requireNonNull(entries, "entries");
        return new Whitelist(entries);
    }

    /**
     * Writes the entries as the YAML list this class reads.
     *
     * @param entries the entries to write
     * @param file    the destination
     * @throws IOException if the file cannot be written
     */
    public static void write(List<AllowedFinding> entries, Path file) throws IOException {
        Objects.requireNonNull(entries, "entries");
        Objects.requireNonNull(file, "file");
        List<Map<String, String>> maps = new ArrayList<>();
        for (AllowedFinding entry : entries) {
            Map<String, String> map = new LinkedHashMap<>();
            if (entry.rule() != null) {
                map.put("rule", entry.rule());
            }
            if (entry.file() != null) {
                map.put("file", entry.file());
            }
            if (entry.changeset() != null) {
                map.put("changeset", entry.changeset());
            }
            if (entry.statement() != null) {
                map.put("statement", entry.statement());
            }
            map.put("reason", entry.reason());
            maps.add(map);
        }
        Files.writeString(file, YamlDocuments.dump(maps));
    }

    /**
     * Returns the accepted findings.
     *
     * @return the entries
     */
    public List<AllowedFinding> entries() {
        return entries;
    }

    /**
     * Splits {@code findings} into those no entry accepts and the entries that
     * matched no finding.
     *
     * @param findings the findings to check
     * @return the report
     * @throws IllegalArgumentException if a finding matches more than one entry
     */
    public Report apply(List<Finding> findings) {
        List<Finding> unmatched = new ArrayList<>();
        boolean[] matched = new boolean[entries.size()];
        for (Finding finding : findings) {
            int matches = 0;
            for (int i = 0; i < entries.size(); i++) {
                if (entries.get(i).matches(finding)) {
                    matched[i] = true;
                    matches++;
                }
            }
            if (matches > 1) {
                throw new IllegalArgumentException("finding " + finding.ruleId() + " in " + finding.file()
                        + " matches " + matches + " whitelist entries; make the entries unambiguous");
            }
            if (matches == 0) {
                unmatched.add(finding);
            }
        }
        List<AllowedFinding> stale = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            if (!matched[i]) {
                stale.add(entries.get(i));
            }
        }
        return new Report(unmatched, stale);
    }

    /**
     * One accepted finding. A {@code null} selector matches any value.
     *
     * @param rule      the rule id, or {@code null}
     * @param file      a path suffix of the finding's file, or {@code null}
     * @param changeset the changeset id, or {@code null}
     * @param statement the offending statement label, or {@code null}
     * @param reason    why the finding is accepted; required and non-empty
     */
    public record AllowedFinding(String rule, String file, String changeset, String statement, String reason) {

        /**
         * Enforces the invariants every whitelist entry must satisfy, so the
         * {@code of}/{@code write} paths cannot produce a whitelist that
         * {@link Whitelist#load} would reject.
         */
        public AllowedFinding {
            if (reason == null || reason.isBlank()) {
                throw new IllegalArgumentException("whitelist entry must set a non-empty reason");
            }
            if (rule == null || rule.isBlank()) {
                throw new IllegalArgumentException(
                        "whitelist entry must set a non-blank rule");
            }
            if ((file == null || file.isBlank()) && (changeset == null || changeset.isBlank())) {
                throw new IllegalArgumentException(
                        "whitelist entry must set rule plus changeset or file");
            }
            if (isBlank(rule) || isBlank(changeset) || isBlank(statement) || isBlank(file)) {
                throw new IllegalArgumentException(
                        "whitelist entry selectors must not be blank; omit the field to match any value");
            }
            if (file != null) {
                String normalized = normalizePath(file);
                List<String> segments = List.of(normalized.split("/"));
                String first = segments.getFirst();
                // Reject a selector that can never match a finding path: an
                // absolute path (POSIX or a Windows drive), a directory, an
                // empty segment, or one carrying "."/".." segments.
                if (normalized.isEmpty() || normalized.startsWith("/")
                        || first.matches("[a-z]:")
                        || file.endsWith("/") || file.endsWith("\\")
                        || segments.contains("") || segments.contains(".")
                        || segments.contains("..")) {
                    throw new IllegalArgumentException(
                            "whitelist entry field file must name a file path, got: " + file);
                }
            }
        }

        private static boolean matches(String expected, String actual) {
            return expected == null || expected.equals(actual);
        }

        private static boolean isBlank(String value) {
            return value != null && value.isBlank();
        }

        private static String orAny(String value) {
            return value == null ? "*" : value;
        }

        private static String normalizePath(String path) {
            String normalized = path.replace('\\', '/');
            while (normalized.startsWith("./")) {
                normalized = normalized.substring(2);
            }
            while (normalized.endsWith("/")) {
                normalized = normalized.substring(0, normalized.length() - 1);
            }
            // Compare case-insensitively so a path that differs only in case (a
            // case-insensitive filesystem) is not reported as a stale entry.
            return normalized.toLowerCase(Locale.ROOT);
        }

        /**
         * Returns whether this entry accepts the given finding.
         *
         * @param finding the finding to test
         * @return {@code true} when every non-null selector matches
         */
        public boolean matches(Finding finding) {
            return matches(rule, finding.ruleId())
                    && matches(changeset, finding.changeSetId())
                    && matches(statement, finding.statement())
                    && matchesFile(finding.file());
        }

        private boolean matchesFile(Path actual) {
            if (file == null) {
                return true;
            }
            String candidate = normalizePath(actual.toString());
            String expected = normalizePath(file);
            return candidate.equals(expected) || candidate.endsWith("/" + expected);
        }

        /**
         * Formats the entry for a report.
         *
         * @return a human-readable description
         */
        public String describe() {
            return "rule=" + orAny(rule) + " file=" + orAny(file) + " changeset=" + orAny(changeset)
                    + " statement=" + orAny(statement) + ": " + reason;
        }
    }

    /**
     * The result of {@link #apply}: findings no entry accepted and entries that
     * matched nothing.
     *
     * @param unmatched findings no entry accepted
     * @param stale     entries that matched no finding
     */
    public record Report(List<Finding> unmatched, List<AllowedFinding> stale) {

        /**
         * Creates an immutable report.
         */
        public Report {
            unmatched = List.copyOf(unmatched);
            stale = List.copyOf(stale);
        }

        /**
         * Returns whether the run passed.
         *
         * @return {@code true} when no finding is unmatched and no entry is stale
         */
        public boolean isEmpty() {
            return unmatched.isEmpty() && stale.isEmpty();
        }
    }
}
