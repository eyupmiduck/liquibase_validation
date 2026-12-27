package io.github.eyupmiduck.changelogvalidator.linter.config;

import io.github.eyupmiduck.changelogvalidator.linter.Severity;
import org.yaml.snakeyaml.error.YAMLException;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Loads {@link LinterConfig} from a YAML file.
 *
 * <p>{@link #load(Path)} is for the implicit default config path: a missing
 * file yields {@link LinterConfig#defaults()}. {@link #loadRequired(Path)} is
 * for an explicit path (the CLI's {@code --config} or a contract's configured
 * file): a missing file fails loudly instead of silently disabling every
 * opt-in rule. Unknown keys and malformed values fail fast, matching the
 * linter's fail-closed posture.
 */
public final class LinterConfigLoader {

    private static final Set<String> KNOWN_KEYS = Set.of("pgVersion", "failOn", "exclude", "include", "rules");
    private static final Set<String> KNOWN_RULE_KEYS = Set.of("severity", "options");

    private LinterConfigLoader() {
    }

    /**
     * Loads the configuration from {@code configFile}.
     *
     * @param configFile the YAML file; a missing implicit default file yields
     *                   the defaults
     * @return the configuration
     * @throws IOException if the file cannot be read
     */
    public static LinterConfig load(Path configFile) throws IOException {
        if (Files.notExists(configFile)) {
            return LinterConfig.defaults();
        }
        return loadExists(configFile);
    }

    /**
     * Loads the configuration from an explicitly configured path, failing when
     * the file does not exist so a typo or moved module cannot silently fall
     * back to defaults.
     *
     * @param configFile the YAML file
     * @return the configuration
     * @throws IOException if the file does not exist or cannot be read
     */
    public static LinterConfig loadRequired(Path configFile) throws IOException {
        if (Files.notExists(configFile)) {
            throw new IOException("config file not found: " + configFile);
        }
        return loadExists(configFile);
    }

    private static LinterConfig loadExists(Path configFile) throws IOException {
        try (Reader reader = Files.newBufferedReader(configFile)) {
            List<Object> documents = new ArrayList<>();
            try {
                YamlDocuments.safe().loadAll(reader).forEach(documents::add);
            } catch (YAMLException e) {
                throw new IllegalArgumentException("config is not valid YAML: " + configFile, e);
            }
            if (documents.size() > 1) {
                throw new IllegalArgumentException("config must contain exactly one YAML document: " + configFile);
            }
            if (documents.isEmpty() || documents.getFirst() == null) {
                return LinterConfig.defaults();
            }
            if (!(documents.getFirst() instanceof Map<?, ?> map)) {
                throw new IllegalArgumentException("config must be a mapping: " + configFile);
            }
            return parse(map);
        }
    }

    private static LinterConfig parse(Map<?, ?> map) {
        for (Object key : map.keySet()) {
            if (!KNOWN_KEYS.contains(String.valueOf(key))) {
                throw new IllegalArgumentException("unknown config key: " + key);
            }
        }
        return new LinterConfig(
                optionalString(map, "pgVersion"),
                map.containsKey("failOn") ? failOn(requireString(map, "failOn")) : Severity.ERROR,
                stringList(map, "exclude"),
                stringList(map, "include"),
                rules(map));
    }

    /**
     * Parses the {@code failOn} threshold. {@code none} is a valid value even
     * though it is not a finding severity: it means no finding fails the run, so
     * the threshold is represented by {@code null}.
     */
    private static Severity failOn(String value) {
        if ("none".equalsIgnoreCase(value.strip())) {
            return null;
        }
        return Severity.from(value);
    }

    private static Map<String, LinterConfig.RuleSettings> rules(Map<?, ?> map) {
        Object value = map.get("rules");
        if (value == null) {
            return Map.of();
        }
        if (!(value instanceof Map<?, ?> ruleMap)) {
            throw new IllegalArgumentException("rules must be a mapping");
        }
        Map<String, LinterConfig.RuleSettings> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : ruleMap.entrySet()) {
            if (!(entry.getKey() instanceof String id)) {
                throw new IllegalArgumentException("rule id must be a string, got: " + entry.getKey());
            }
            result.put(id, ruleSettings(id, entry.getValue()));
        }
        return result;
    }

    private static LinterConfig.RuleSettings ruleSettings(String id, Object value) {
        if (value instanceof String severity) {
            return new LinterConfig.RuleSettings(Severity.from(severity), Map.of());
        }
        if (value instanceof Map<?, ?> settings) {
            for (Object key : settings.keySet()) {
                if (!KNOWN_RULE_KEYS.contains(String.valueOf(key))) {
                    throw new IllegalArgumentException("unknown key for rule " + id + ": " + key);
                }
            }
            Severity severity = settings.containsKey("severity")
                    ? Severity.from(requireString(settings, "severity")) : null;
            Object options = settings.get("options");
            if (options == null) {
                return new LinterConfig.RuleSettings(severity, Map.of());
            }
            if (!(options instanceof Map<?, ?> optionMap)) {
                throw new IllegalArgumentException("options for rule " + id + " must be a mapping");
            }
            Map<String, Object> normalized = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : optionMap.entrySet()) {
                if (!(entry.getKey() instanceof String key)) {
                    throw new IllegalArgumentException(
                            "option key for rule " + id + " must be a string, got: " + entry.getKey());
                }
                if (entry.getValue() == null) {
                    throw new IllegalArgumentException("option " + key + " for rule " + id + " has no value");
                }
                normalized.put(key, entry.getValue());
            }
            return new LinterConfig.RuleSettings(severity, normalized);
        }
        throw new IllegalArgumentException("rule " + id + " must be a severity or a mapping");
    }

    private static List<String> stringList(Map<?, ?> map, String key) {
        Object value = map.get(key);
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> list)) {
            throw new IllegalArgumentException(key + " must be a list");
        }
        List<String> result = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof String text)) {
                throw new IllegalArgumentException(key + " must contain strings");
            }
            result.add(text);
        }
        return result;
    }

    private static String requireString(Map<?, ?> map, String key) {
        Object value = map.get(key);
        if (value == null) {
            throw new IllegalArgumentException("missing value for " + key);
        }
        return String.valueOf(value);
    }

    private static String optionalString(Map<?, ?> map, String key) {
        Object value = map.get(key);
        return value == null ? null : String.valueOf(value);
    }
}
