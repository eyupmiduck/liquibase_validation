package io.github.eyupmiduck.changelogvalidator;

import io.github.eyupmiduck.changelogvalidator.linter.config.YamlDocuments;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Policy checks for Dependabot auto-merge: only grouped minor/patch updates to
 * test libraries may merge without a human. GitHub Actions, Maven build plugins
 * and build tooling must never match an auto-merge group.
 */
class DependabotPolicyTest {

    private static final Path DEPENDABOT = Path.of(".github/dependabot.yml");
    private static final Path AUTOMERGE = Path.of(".github/workflows/dependabot-automerge.yml");

    private static Map<String, Object> loadYaml(Path path) throws IOException {
        return map(YamlDocuments.safe().load(Files.readString(path)), path.toString());
    }

    private static Map<String, Object> map(Object value, String description) {
        assertTrue(value instanceof Map<?, ?>, () -> description + " is not a mapping: " + value);
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) value;
        return map;
    }

    private static Map<String, Object> update(Map<String, Object> dependabot, String ecosystem) {
        Object updates = dependabot.get("updates");
        assertTrue(updates instanceof List<?>, "dependabot.yml has no updates list");
        for (Object item : (List<?>) updates) {
            Map<String, Object> update = map(item, "dependabot update");
            if (ecosystem.equals(update.get("package-ecosystem"))) {
                return update;
            }
        }
        throw new AssertionError("dependabot.yml has no update entry for " + ecosystem);
    }

    /**
     * All Maven auto-merge groups are non-empty explicit patterns (never "*"),
     * and none matches a Maven build plugin, the main runtime dependency or the
     * coverage/mutation tooling.
     */
    @Test
    void mavenAutoMergeGroupsExcludeBuildPluginsAndRuntimeDependency() throws IOException {
        Map<String, Object> maven = update(loadYaml(DEPENDABOT), "maven");
        Map<String, Object> groups = map(maven.get("groups"), "maven groups");
        assertFalse(groups.isEmpty(), "expected an explicit test-library auto-merge group");

        List<String> patterns = new ArrayList<>();
        for (Object value : groups.values()) {
            Map<String, Object> group = map(value, "maven group");
            Object groupPatterns = group.get("patterns");
            assertTrue(groupPatterns instanceof List<?> && !((List<?>) groupPatterns).isEmpty(),
                    () -> "maven group has no patterns: " + group);
            for (Object pattern : (List<?>) groupPatterns) {
                assertTrue(pattern instanceof String, () -> "group pattern is not a string: " + pattern);
                String text = (String) pattern;
                assertFalse("*".equals(text.strip()),
                        "a catch-all '*' group would auto-merge build plugins and actions");
                patterns.add(text.strip());
            }
        }

        List<String> forbidden = new ArrayList<>(pomBuildPlugins());
        forbidden.addAll(List.of(
                "org.yaml:snakeyaml",
                "org.jacoco:org.jacoco.core",
                "org.jacoco:org.jacoco.report",
                "org.pitest:pitest-junit5-plugin"));
        for (String coordinate : forbidden) {
            for (String pattern : patterns) {
                assertFalse(matches(pattern, coordinate),
                        () -> "auto-merge group pattern '" + pattern + "' matches " + coordinate);
            }
        }
    }

    /**
     * The github-actions ecosystem has no dependency group, so individual Action
     * updates can never satisfy the reusable workflow's grouped-only gate.
     */
    @Test
    void githubActionsAreNotGroupedForAutoMerge() throws IOException {
        Map<String, Object> actions = update(loadYaml(DEPENDABOT), "github-actions");
        Object groups = actions.get("groups");
        assertTrue(groups == null || (groups instanceof Map<?, ?> groupsMap && groupsMap.isEmpty()),
                () -> "github-actions must not be grouped for auto-merge: " + groups);
    }

    /**
     * The reusable auto-merge workflow is called with grouped-only enabled, so
     * individual Maven build-plugin, runtime or Action PRs stay unmerged.
     */
    @Test
    void autoMergeWorkflowRequiresGroupedPullRequests() throws IOException {
        Map<String, Object> workflow = loadYaml(AUTOMERGE);
        Map<String, Object> jobs = map(workflow.get("jobs"), "jobs");
        Map<String, Object> autoMerge = map(jobs.get("auto-merge"), "jobs.auto-merge");
        Map<String, Object> with = map(autoMerge.get("with"), "auto-merge with");
        assertEquals(Boolean.TRUE, with.get("grouped-only"),
                "dependabot auto-merge must pass grouped-only: true");
    }

    private static List<String> pomBuildPlugins() throws IOException {
        Document pom = XmlDocuments.parse(Path.of("pom.xml"));
        List<String> plugins = new ArrayList<>();
        NodeList pluginNodes = pom.getElementsByTagName("plugin");
        for (int i = 0; i < pluginNodes.getLength(); i++) {
            Element plugin = (Element) pluginNodes.item(i);
            String artifactId = childText(plugin, "artifactId");
            if (artifactId == null) {
                continue;
            }
            String groupId = childText(plugin, "groupId");
            if (groupId == null) {
                groupId = "org.apache.maven.plugins";
            }
            plugins.add(groupId + ":" + artifactId);
        }
        assertFalse(plugins.isEmpty(), "pom.xml declares no build plugins");
        return plugins;
    }

    private static String childText(Element parent, String name) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            if (children.item(i) instanceof Element child && name.equals(child.getTagName())) {
                return child.getTextContent().strip();
            }
        }
        return null;
    }

    private static boolean matches(String glob, String coordinate) {
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '*') {
                regex.append(".*");
            } else {
                regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        regex.append('$');
        return Pattern.compile(regex.toString()).matcher(coordinate).matches();
    }
}
