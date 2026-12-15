package io.github.eyupmiduck.changelogvalidator.linter;

import io.github.eyupmiduck.changelogvalidator.linter.config.LinterConfig;
import io.github.eyupmiduck.changelogvalidator.linter.config.LinterConfigLoader;
import io.github.eyupmiduck.changelogvalidator.linter.config.Whitelist;
import io.github.eyupmiduck.changelogvalidator.linter.model.ChangeSet;
import io.github.eyupmiduck.changelogvalidator.linter.model.ChangelogModel;
import io.github.eyupmiduck.changelogvalidator.linter.rules.Rules;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Golden lint suite over the vendored consumer changelogs.
 *
 * <p>Runs the same linter stack, configuration and whitelist the two consumers
 * use on their pinned changelog trees (see {@code consumer-corpus/README.md}),
 * and compares the resulting finding list ({@code rule}, {@code file},
 * {@code line}, {@code statement}) with {@code golden-findings.json}. Any new
 * finding on real consumer SQL (a false positive or a newly detected real
 * issue) or removal of an existing one fails the build for review. Regenerate
 * with {@code -DupdateConsumerCorpusGolden=true}.
 */
class ConsumerCorpusGoldenTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String UPDATE_PROPERTY = "updateConsumerCorpusGolden";
    private static final Path GOLDEN = Path.of("src/test/resources/consumer-corpus/golden-findings.json");

    /**
     * The dml_utils consumer corpus produces exactly the golden findings.
     */
    @Test
    void dmlUtilsCorpusMatchesGoldenFindings() throws Exception {
        assertConsumerCorpusMatchesGolden("dml_utils");
    }

    /**
     * The ddl_utils consumer corpus produces exactly the golden findings.
     */
    @Test
    void ddlUtilsCorpusMatchesGoldenFindings() throws Exception {
        assertConsumerCorpusMatchesGolden("ddl_utils");
    }

    private static void assertConsumerCorpusMatchesGolden(String consumer) throws Exception {
        Path corpus = corpusDirectory().resolve(consumer);
        Path root = corpus.resolve("db/changelog");
        Path master = root.resolve("db.changelog-master.xml");
        LinterConfig config = LinterConfigLoader.load(corpus.resolve("linter.yml"));

        List<ChangeSet> changeSets = ChangelogModel.changesets(root, master);
        assertFalse(changeSets.isEmpty(), () -> consumer + " corpus produced no changesets");
        Linter linter = new Linter(Rules.all(config), Rules.projectRules(),
                Rules.projectAnalysisRules(config), config);
        List<Finding> findings = linter.lint(changeSets);

        Whitelist.Report report = Whitelist.load(corpus.resolve("whitelist.yml")).apply(findings);
        assertTrue(report.stale().isEmpty(),
                () -> consumer + " whitelist has stale entries: " + report.stale());

        ArrayNode actual = JSON.createArrayNode();
        Path normalizedRoot = root.toAbsolutePath().normalize();
        report.unmatched().stream()
                .sorted(Comparator
                        .comparing((Finding finding) -> relativeFile(normalizedRoot, finding.file()))
                        .thenComparingInt(Finding::line)
                        .thenComparing(Finding::ruleId)
                        .thenComparing(finding -> finding.statement() == null ? "" : finding.statement()))
                .forEach(finding -> {
                    ObjectNode entry = actual.addObject();
                    entry.put("rule", finding.ruleId());
                    entry.put("file", relativeFile(normalizedRoot, finding.file()));
                    entry.put("line", finding.line());
                    if (finding.statement() == null) {
                        entry.putNull("statement");
                    } else {
                        entry.put("statement", finding.statement());
                    }
                });

        ObjectNode golden = readGolden();
        if (Boolean.getBoolean(UPDATE_PROPERTY)) {
            golden.set(consumer, actual);
            Files.writeString(GOLDEN,
                    JSON.writerWithDefaultPrettyPrinter().writeValueAsString(golden) + System.lineSeparator());
            return;
        }
        JsonNode expected = golden.get(consumer);
        assertNotNull(expected, () -> "golden-findings.json has no entry for " + consumer);
        assertEquals(expected, actual,
                () -> consumer + " findings differ from golden-findings.json.\nExpected:\n"
                        + expected.toPrettyString() + "\nActual:\n" + actual.toPrettyString());
    }

    private static ObjectNode readGolden() throws IOException {
        if (!Files.exists(GOLDEN)) {
            return JSON.createObjectNode();
        }
        JsonNode node = JSON.readTree(GOLDEN);
        assertTrue(node.isObject(), () -> GOLDEN + " must contain a JSON object keyed by consumer");
        return (ObjectNode) node;
    }

    private static Path corpusDirectory() throws URISyntaxException {
        var url = ConsumerCorpusGoldenTest.class.getClassLoader().getResource("consumer-corpus");
        assertNotNull(url, "consumer-corpus test resources are missing");
        return Path.of(url.toURI());
    }

    private static String relativeFile(Path normalizedRoot, Path file) {
        Path normalized = file.toAbsolutePath().normalize();
        String relative = normalized.startsWith(normalizedRoot)
                ? normalizedRoot.relativize(normalized).toString()
                : normalized.toString();
        return relative.replace(File.separatorChar, '/');
    }
}
