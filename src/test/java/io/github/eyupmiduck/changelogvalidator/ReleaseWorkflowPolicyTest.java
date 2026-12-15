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

import static org.junit.jupiter.api.Assertions.*;

/**
 * Policy checks for the release workflow and the release-related POM settings.
 *
 * <p>These are deliberately structural: they pin the security properties that
 * make a tag publish safe (tag on main, green CI, split token scopes, pinned
 * release helper plugin, reproducible timestamp) without depending on the
 * wording of individual steps.
 */
class ReleaseWorkflowPolicyTest {

    private static final Path PUBLISH = Path.of(".github/workflows/publish.yml");

    private static Map<String, Object> loadPublish() throws IOException {
        return map(YamlDocuments.safe().load(Files.readString(PUBLISH)), "publish workflow");
    }

    private static Map<String, Object> map(Object value, String description) {
        assertTrue(value instanceof Map<?, ?>, () -> description + " is not a mapping: " + value);
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) value;
        return map;
    }

    private static List<Map<String, Object>> steps(Map<String, Object> job, String description) {
        Object value = job.get("steps");
        assertTrue(value instanceof List<?>, () -> description + " has no steps: " + value);
        List<Map<String, Object>> steps = new ArrayList<>();
        for (Object item : (List<?>) value) {
            steps.add(map(item, description + " step"));
        }
        return steps;
    }

    private static String runScripts(Map<String, Object> job, String description) {
        StringBuilder scripts = new StringBuilder();
        for (Map<String, Object> step : steps(job, description)) {
            Object run = step.get("run");
            if (run != null) {
                scripts.append(run).append('\n');
            }
        }
        return scripts.toString();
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

    /**
     * The tag commit must be an ancestor of origin/main before anything is
     * built or published.
     */
    @Test
    void tagCommitMustBeAncestorOfOriginMain() throws IOException {
        Map<String, Object> jobs = map(loadPublish().get("jobs"), "jobs");
        String scripts = runScripts(map(jobs.get("verify"), "jobs.verify"), "jobs.verify");

        assertTrue(scripts.contains("git merge-base --is-ancestor"), "release verify does not check tag ancestry");
        assertTrue(scripts.contains("origin/main"), "release verify does not compare against origin/main");
    }

    /**
     * The verify job requires a completed, successful Build check for the exact
     * tagged commit.
     */
    @Test
    void requiresGreenBuildCheckForTheTagCommit() throws IOException {
        Map<String, Object> jobs = map(loadPublish().get("jobs"), "jobs");
        String scripts = runScripts(map(jobs.get("verify"), "jobs.verify"), "jobs.verify");

        assertTrue(scripts.contains("actions/workflows/build.yml/runs"),
                "release verify does not query the Build workflow runs");
        assertTrue(scripts.contains("--paginate"), "release verify does not paginate workflow runs");
        assertTrue(scripts.contains("--slurp"), "release verify does not concatenate workflow run pages");
        assertTrue(scripts.contains(".event == \"push\""), "release verify does not require a push run");
        assertTrue(scripts.contains(".head_branch == \"main\""), "release verify does not require a main run");
        assertTrue(scripts.contains("conclusion == \"success\""), "release verify does not require a green result");
    }

    /**
     * Verification runs with read-only package access, and deploy requires it,
     * runs in the protected release environment, and is the only job with
     * {@code packages: write}.
     */
    @Test
    void verifyHasReadOnlyTokenAndDeployNeedsIt() throws IOException {
        Map<String, Object> workflow = loadPublish();
        Map<String, Object> topPermissions = map(workflow.get("permissions"), "permissions");
        assertFalse("write".equals(topPermissions.get("packages")), "top-level workflow grants packages:write");

        Map<String, Object> jobs = map(workflow.get("jobs"), "jobs");
        Map<String, Object> verify = map(jobs.get("verify"), "jobs.verify");
        Map<String, Object> deploy = map(jobs.get("deploy"), "jobs.deploy");
        Map<String, Object> verifyPermissions = map(verify.get("permissions"), "verify permissions");
        Map<String, Object> deployPermissions = map(deploy.get("permissions"), "deploy permissions");

        assertEquals("read", verifyPermissions.get("packages"));
        assertFalse("write".equals(verifyPermissions.get("packages")));
        assertEquals("write", deployPermissions.get("packages"));
        assertEquals("verify", deploy.get("needs"));
        assertEquals("release", deploy.get("environment"));

        String verifyScripts = runScripts(verify, "jobs.verify");
        String deployScripts = runScripts(deploy, "jobs.deploy");
        assertTrue(verifyScripts.contains("verify"), "verify job does not run the Maven verify lifecycle");
        assertFalse(verifyScripts.contains(" deploy "), "verify job must not run deploy");
        assertTrue(deployScripts.contains(" deploy "), "deploy job does not run the Maven deploy goal");
        assertTrue(deployScripts.contains("-DskipTests"), "deploy job reruns tests with the write token");
        assertTrue(deployScripts.contains("-Dexec.skip=true"), "deploy job must skip the verify-phase exec gate");
        assertTrue(deployScripts.contains("-Dmdep.skip=true"), "deploy job must skip baseline resolution");
        assertTrue(deployScripts.contains("-Djapicmp.skip=true"), "deploy job must skip the API gate");
    }

    /**
     * Build tests only get packages:read in the test job, and untrusted fork or
     * Dependabot pull_request runs skip the GitHub Packages baseline/API gate.
     */
    @Test
    void buildWorkflowScopesPackageAccessAndSkipsUntrustedPrApiGate() throws IOException {
        Map<String, Object> workflow = map(
                YamlDocuments.safe().load(Files.readString(Path.of(".github/workflows/build.yml"))),
                "build workflow");
        Map<String, Object> topPermissions = map(workflow.get("permissions"), "build permissions");
        assertEquals(Map.of("contents", "read"), topPermissions,
                "only contents:read may be granted at build workflow scope");
        Map<String, Object> jobs = map(workflow.get("jobs"), "build jobs");
        Map<String, Object> test = map(jobs.get("test"), "build jobs.test");
        Map<String, Object> testPermissions = map(test.get("permissions"), "build test permissions");
        assertEquals("read", testPermissions.get("contents"));
        assertEquals("read", testPermissions.get("packages"));
        String scripts = runScripts(test, "build jobs.test");
        assertTrue(scripts.contains("-Ddisable-github-packages"), "untrusted PRs do not disable Packages");
        assertTrue(scripts.contains("-Dmdep.skip=true"), "untrusted PRs do not skip baseline copy");
        assertTrue(scripts.contains("-Djapicmp.skip=true"), "untrusted PRs do not skip the API gate");
    }

    /**
     * Release checkouts are pinned to the event commit rather than the mutable
     * tag ref, so a moved tag cannot publish an unverified commit.
     */
    @Test
    void releaseCheckoutsPinTheEventCommit() throws IOException {
        Map<String, Object> jobs = map(loadPublish().get("jobs"), "jobs");
        for (String name : List.of("verify", "deploy")) {
            boolean pinned = false;
            for (Map<String, Object> step : steps(map(jobs.get(name), "jobs." + name), "jobs." + name)) {
                if ("actions/checkout@v7.0.1".equals(step.get("uses"))) {
                    Map<String, Object> with = map(step.get("with"), name + " checkout with");
                    pinned = "${{ github.sha }}".equals(with.get("ref"));
                }
            }
            assertTrue(pinned, name + " checkout does not pin ref to github.sha");
        }
    }

    /**
     * The release helper plugin is pinned and the build timestamp is fixed so
     * published archives are reproducible.
     */
    @Test
    void releaseHelperPluginIsPinnedAndTimestampIsFixed() throws IOException {
        Document pom = XmlDocuments.parse(Path.of("pom.xml"));

        Element helpPlugin = null;
        NodeList plugins = pom.getElementsByTagName("plugin");
        for (int i = 0; i < plugins.getLength(); i++) {
            Element plugin = (Element) plugins.item(i);
            if ("maven-help-plugin".equals(childText(plugin, "artifactId"))) {
                helpPlugin = plugin;
            }
        }
        assertNotNull(helpPlugin, "pom.xml does not declare maven-help-plugin");
        String version = childText(helpPlugin, "version");
        assertFalse(version == null || version.isBlank(), "maven-help-plugin is not pinned to a version");
        assertFalse(version.contains("${"), "maven-help-plugin version must be literal and pinned");

        NodeList timestamps = pom.getElementsByTagName("project.build.outputTimestamp");
        assertEquals(1, timestamps.getLength(), "pom.xml must set project.build.outputTimestamp");
        assertFalse(timestamps.item(0).getTextContent().isBlank(),
                "project.build.outputTimestamp must not be blank");
    }
}
