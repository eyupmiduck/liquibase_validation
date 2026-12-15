package io.github.eyupmiduck.changelogvalidator.build;

import org.jacoco.core.analysis.Analyzer;
import org.jacoco.core.analysis.CoverageBuilder;
import org.jacoco.core.analysis.IBundleCoverage;
import org.jacoco.core.analysis.ICounter;
import org.jacoco.core.tools.ExecFileLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Verify-phase coverage floor for the shared test-support harness.
 *
 * <p>The harness is compiled into {@code target/test-classes} and ships in the
 * {@code tests} classifier jar, so the standard {@code jacoco:report} bundle
 * (which reads {@code target/classes}) does not measure it. This command reads
 * the same {@code jacoco.exec} produced by surefire and analyses only the class
 * files that the test-jar includes, using the same test-class exclusion
 * patterns as the maven-jar-plugin configuration.
 *
 * <p>Arguments: execution data file, harness class directory, minimum line
 * ratio, minimum branch ratio. Exits with an exception when a floor is missed
 * so {@code exec:java} fails the build.
 */
public final class HarnessCoverageGate {

    private static final String CLASS_SUFFIX = ".class";
    private static final List<String> TEST_SUFFIXES =
            List.of("Test", "Tests", "IT", "Spec", "TestCase");

    private HarnessCoverageGate() {
    }

    /**
     * Runs the harness coverage check.
     *
     * @param args execution data file, harness classes directory, minimum line
     *             ratio, minimum branch ratio
     * @throws IOException if the execution data or class files cannot be read
     */
    public static void main(String[] args) throws IOException {
        if (args.length != 4) {
            throw new IllegalArgumentException(
                    "expected: <jacoco.exec> <harness classes dir> <min line> <min branch>");
        }
        Path executionData = Path.of(args[0]);
        Path classesDirectory = Path.of(args[1]);
        double minLine = parseRatio(args[2], "line minimum");
        double minBranch = parseRatio(args[3], "branch minimum");

        if (!Files.isRegularFile(executionData)) {
            throw new IllegalStateException("missing JaCoCo execution data: " + executionData);
        }
        if (!Files.isDirectory(classesDirectory)) {
            throw new IllegalStateException("missing harness classes directory: " + classesDirectory);
        }

        ExecFileLoader loader = new ExecFileLoader();
        loader.load(executionData.toFile());
        CoverageBuilder coverage = new CoverageBuilder();
        Analyzer analyzer = new Analyzer(loader.getExecutionDataStore(), coverage);

        List<Path> classFiles;
        try (Stream<Path> paths = Files.walk(classesDirectory)) {
            classFiles = paths
                    .filter(Files::isRegularFile)
                    .filter(HarnessCoverageGate::isShippedHarnessClass)
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
        }
        if (classFiles.isEmpty()) {
            throw new IllegalStateException("no shipped harness classes under " + classesDirectory);
        }
        for (Path classFile : classFiles) {
            analyzer.analyzeAll(classFile.toFile());
        }

        IBundleCoverage bundle = coverage.getBundle("harness");
        ICounter lines = bundle.getLineCounter();
        ICounter branches = bundle.getBranchCounter();
        double lineRatio = lines.getCoveredRatio();
        double branchRatio = branches.getCoveredRatio();
        System.out.printf(Locale.ROOT,
                "Harness coverage (%d shipped classes): line %.1f%% (%d/%d), branch %.1f%% (%d/%d); "
                        + "minimums line %.0f%%, branch %.0f%%%n",
                classFiles.size(),
                lineRatio * 100, lines.getCoveredCount(), lines.getTotalCount(),
                branchRatio * 100, branches.getCoveredCount(), branches.getTotalCount(),
                minLine * 100, minBranch * 100);

        if (lineRatio < minLine) {
            throw new IllegalStateException(String.format(Locale.ROOT,
                    "harness line coverage %.1f%% is below the %.1f%% minimum",
                    lineRatio * 100, minLine * 100));
        }
        if (branchRatio < minBranch) {
            throw new IllegalStateException(String.format(Locale.ROOT,
                    "harness branch coverage %.1f%% is below the %.1f%% minimum",
                    branchRatio * 100, minBranch * 100));
        }
    }

    private static double parseRatio(String value, String description) {
        double ratio;
        try {
            ratio = Double.parseDouble(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(description + " is not a number: " + value, e);
        }
        if (!(ratio >= 0.0 && ratio <= 1.0)) {
            throw new IllegalArgumentException(description + " must be between 0 and 1: " + value);
        }
        return ratio;
    }

    /**
     * Returns whether {@code path} is a class file included by the test-jar
     * (not one of the library's own test classes or their nested probes).
     */
    static boolean isShippedHarnessClass(Path path) {
        String name = path.getFileName().toString();
        if (!name.endsWith(CLASS_SUFFIX)) {
            return false;
        }
        String stem = name.substring(0, name.length() - CLASS_SUFFIX.length());
        int nested = stem.indexOf('$');
        String outer = nested < 0 ? stem : stem.substring(0, nested);
        for (String suffix : TEST_SUFFIXES) {
            if (outer.endsWith(suffix)) {
                return false;
            }
        }
        return true;
    }
}
