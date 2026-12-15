package io.github.eyupmiduck.changelogvalidator.linter;

import io.github.eyupmiduck.changelogvalidator.SqlTextFiles;
import io.github.eyupmiduck.changelogvalidator.linter.config.LinterConfig;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.SqlLexer;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.Token;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.TokenType;
import io.github.eyupmiduck.changelogvalidator.linter.model.*;
import io.github.eyupmiduck.changelogvalidator.linter.sql.SqlNormalizer;
import io.github.eyupmiduck.changelogvalidator.linter.sql.SqlStatement;
import io.github.eyupmiduck.changelogvalidator.linter.sql.SqlStatementSplitter;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs a set of {@link Rule}s over changesets from a changelog model.
 *
 * <p>Rules are registered explicitly and run in that order within each changeset,
 * so the configuration decides which rules run and at what severity. A
 * configuration that references a rule id the engine does not know is rejected,
 * so a typo cannot silently disable a rule, and a duplicate rule id is rejected
 * so a rule cannot report twice.
 */
public final class Linter {

    /**
     * The suppression marker: {@code -- liquibase-linter:ignore [rule[,rule]]
     * reason=...}. A line comment only; a block comment is not a suppression.
     */
    private static final Pattern SUPPRESSION =
            Pattern.compile("(?i)^--\\s*liquibase-linter:ignore\\b(.*)$");

    private final List<Rule> rules;
    private final List<ProjectRule> projectRules;
    private final List<ProjectAnalysisRule> projectAnalysisRules;
    private final LinterConfig config;
    private final Set<String> knownRuleIds;

    /**
     * Creates a linter with no project rules.
     *
     * @param rules  the per-changeset rules to run
     * @param config the configuration
     * @throws IllegalArgumentException if two rules share an id, or the
     *                                  configuration references an unknown rule id
     */
    public Linter(List<Rule> rules, LinterConfig config) {
        this(rules, List.of(), List.of(), config);
    }

    /**
     * Creates a linter with changeset-only project rules.
     *
     * @param rules        the per-changeset rules to run
     * @param projectRules the whole-graph rules to run after them
     * @param config       the configuration
     * @throws IllegalArgumentException if two rules share an id, or the
     *                                  configuration references an unknown rule id
     */
    public Linter(List<Rule> rules, List<ProjectRule> projectRules, LinterConfig config) {
        this(rules, projectRules, List.of(), config);
    }

    /**
     * Creates a linter.
     *
     * @param rules                the per-changeset rules to run
     * @param projectRules         the changeset-only whole-graph rules
     * @param projectAnalysisRules the project-model rules, run after the others
     * @param config               the configuration
     * @throws IllegalArgumentException if two rules share an id, or the
     *                                  configuration references an unknown rule id
     */
    public Linter(List<Rule> rules, List<ProjectRule> projectRules,
                  List<ProjectAnalysisRule> projectAnalysisRules, LinterConfig config) {
        Objects.requireNonNull(rules, "rules");
        Objects.requireNonNull(projectRules, "projectRules");
        Objects.requireNonNull(projectAnalysisRules, "projectAnalysisRules");
        Objects.requireNonNull(config, "config");
        Set<String> known = new HashSet<>();
        for (Rule rule : rules) {
            Objects.requireNonNull(rule, "rule");
            register(known, rule.id());
        }
        for (ProjectRule rule : projectRules) {
            Objects.requireNonNull(rule, "project rule");
            register(known, rule.id());
        }
        for (ProjectAnalysisRule rule : projectAnalysisRules) {
            Objects.requireNonNull(rule, "project analysis rule");
            register(known, rule.id());
        }
        for (String id : config.referencedRuleIds()) {
            if (!known.contains(id)) {
                throw new IllegalArgumentException("unknown rule id in configuration: " + id);
            }
        }
        this.rules = List.copyOf(rules);
        this.projectRules = List.copyOf(projectRules);
        this.projectAnalysisRules = List.copyOf(projectAnalysisRules);
        this.config = config;
        this.knownRuleIds = Set.copyOf(known);
    }

    private static void register(Set<String> known, String id) {
        Objects.requireNonNull(id, "rule id");
        if (!id.matches("[a-z][a-z0-9]*(?:-[a-z0-9]+)*")) {
            throw new IllegalArgumentException("rule id must be lower-case kebab-case: " + id);
        }
        if (!known.add(id)) {
            throw new IllegalArgumentException("duplicate rule id: " + id);
        }
    }

    /**
     * Creates a linter with the default configuration.
     *
     * @param rules the rules to run
     * @return the linter
     */
    public static Linter withRules(List<Rule> rules) {
        return new Linter(rules, List.of(), List.of(), LinterConfig.defaults());
    }

    /**
     * Creates a linter with the default configuration and project rules.
     *
     * @param rules        the per-changeset rules to run
     * @param projectRules the whole-graph rules to run after them
     * @return the linter
     */
    public static Linter withRules(List<Rule> rules, List<ProjectRule> projectRules) {
        return new Linter(rules, projectRules, List.of(), LinterConfig.defaults());
    }

    /**
     * Creates a linter with the default configuration and project-analysis rules.
     *
     * @param rules                the per-changeset rules to run
     * @param projectRules         the changeset-only whole-graph rules
     * @param projectAnalysisRules the project-model rules
     * @return the linter
     */
    public static Linter withRules(List<Rule> rules, List<ProjectRule> projectRules,
                                   List<ProjectAnalysisRule> projectAnalysisRules) {
        return new Linter(rules, projectRules, projectAnalysisRules, LinterConfig.defaults());
    }

    static int indexOfIgnoreCase(String text, String target) {
        if (target.isEmpty()) {
            return 0;
        }
        for (int index = 0; index + target.length() <= text.length(); index++) {
            if (text.regionMatches(true, index, target, 0, target.length())) {
                return index;
            }
        }
        return -1;
    }

    /**
     * Returns whether only horizontal whitespace precedes {@code offset} on its
     * line, so a suppression pasted after SQL code on the same line is not
     * treated as a directive.
     */
    private static boolean startsLine(String sql, int offset) {
        for (int index = offset - 1; index >= 0; index--) {
            char character = sql.charAt(index);
            if (character == '\n' || character == '\r') {
                return true;
            }
            if (character != ' ' && character != '\t') {
                return false;
            }
        }
        return true;
    }

    private static String unquote(String value) {
        if (value.length() >= 2
                && (value.charAt(0) == '"' || value.charAt(0) == '\'')
                && value.charAt(value.length() - 1) == value.charAt(0)) {
            return value.substring(1, value.length() - 1).strip();
        }
        return value;
    }

    private static int endLine(Token token) {
        int line = token.line();
        String text = token.text();
        for (int i = 0; i < text.length(); i++) {
            char current = text.charAt(i);
            if (current == '\n') {
                line++;
            } else if (current == '\r') {
                line++;
                if (i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                    i++;
                }
            }
        }
        return line;
    }

    /**
     * Runs every enabled rule over {@code changeSets}.
     *
     * @param changeSets the changesets
     * @return the findings, in changeset then rule order
     * @throws IOException              if a SQL file cannot be read
     * @throws IllegalStateException    if property substitution in a changeset's SQL
     *                                  cycles, does not converge, or exceeds the
     *                                  safety bound
     * @throws IllegalArgumentException if a suppression comment is malformed or
     *                                  names an unknown rule
     */
    public List<Finding> lint(List<ChangeSet> changeSets) throws IOException {
        return lint(ChangelogProject.of(changeSets));
    }

    /**
     * Runs every enabled rule over a whole changelog project.
     *
     * @param project the changelog graph and its changesets
     * @return the findings, in per-changeset, project, then analysis order
     * @throws IOException              if a SQL file cannot be read
     * @throws IllegalStateException    if property substitution in a changeset's SQL
     *                                  cycles, does not converge, or exceeds the
     *                                  safety bound
     * @throws IllegalArgumentException if a suppression comment is malformed or
     *                                  names an unknown rule
     */
    public List<Finding> lint(ChangelogProject project) throws IOException {
        Objects.requireNonNull(project, "project");
        boolean anyChangesetRule = rules.stream().anyMatch(config::isEnabled);
        boolean anyProjectRule = projectRules.stream()
                .anyMatch(rule -> config.isEnabled(rule.id(), rule.enabledByDefault()));
        boolean anyAnalysisRule = projectAnalysisRules.stream()
                .anyMatch(rule -> config.isEnabled(rule.id(), rule.enabledByDefault()));
        if (!anyChangesetRule && !anyProjectRule && !anyAnalysisRule) {
            return List.of();
        }
        List<Finding> findings = new ArrayList<>();
        List<ProjectAnalysisRule.AnalyzedChangeSet> analyzed = new ArrayList<>();
        Map<ChangeSet, List<Suppression>> suppressionsByChangeSet = new IdentityHashMap<>();
        if (anyChangesetRule || anyAnalysisRule) {
            for (ChangeSet changeSet : project.changesets()) {
                RuleContext context = context(changeSet);
                ContextInfo info = new ContextInfo(context,
                        ranges(context.forward()), ranges(context.rollback()));
                analyzed.add(new ProjectAnalysisRule.AnalyzedChangeSet(changeSet, context));
                List<Suppression> suppressions = suppressions(context);
                suppressionsByChangeSet.put(changeSet, suppressions);
                if (anyChangesetRule) {
                    for (Rule rule : rules) {
                        if (!config.isEnabled(rule)) {
                            continue;
                        }
                        Severity severity = config.severityFor(rule);
                        List<Rule.Violation> violations = Objects.requireNonNull(rule.check(context),
                                () -> "rule " + rule.id() + " returned null from check()");
                        for (Rule.Violation violation : violations) {
                            Direction direction = direction(rule, info, violation);
                            if (suppressed(suppressions, rule.id(), violation.file(),
                                    violation.line(), violation.column(), direction)) {
                                continue;
                            }
                            findings.add(new Finding(rule.id(), severity, changeSet.id(), changeSet.author(),
                                    violation.file(), violation.line(), violation.column(),
                                    violation.statement(), violation.message(), violation.help()));
                        }
                    }
                }
            }
        } else {
            // A project-rules-only run must not read SQL files (they may not
            // exist yet), but an inline suppression can still target a project
            // rule by id.
            for (ChangeSet changeSet : project.changesets()) {
                List<Suppression> suppressions = inlineSuppressions(changeSet);
                if (!suppressions.isEmpty()) {
                    suppressionsByChangeSet.put(changeSet, suppressions);
                }
            }
        }
        for (ProjectRule rule : projectRules) {
            if (!config.isEnabled(rule.id(), rule.enabledByDefault())) {
                continue;
            }
            Severity severity = config.severityFor(rule.id(), rule.defaultSeverity());
            List<ProjectRule.Violation> violations = Objects.requireNonNull(rule.check(project.changesets()),
                    () -> "project rule " + rule.id() + " returned null from check()");
            for (ProjectRule.Violation violation : violations) {
                ChangeSet changeSet = violation.changeSet();
                List<Suppression> suppressions = suppressionsByChangeSet.getOrDefault(changeSet, List.of());
                if (suppressedChangeSet(suppressions, rule.id())) {
                    continue;
                }
                findings.add(new Finding(rule.id(), severity, changeSet.id(), changeSet.author(),
                        changeSet.changelogFile(), violation.line(), violation.column(),
                        violation.statement(), violation.message(), violation.help()));
            }
        }
        if (anyAnalysisRule) {
            ProjectAnalysisRule.ProjectContext context = new ProjectAnalysisRule.ProjectContext(project, analyzed);
            for (ProjectAnalysisRule rule : projectAnalysisRules) {
                if (!config.isEnabled(rule.id(), rule.enabledByDefault())) {
                    continue;
                }
                Severity severity = config.severityFor(rule.id(), rule.defaultSeverity());
                List<ProjectAnalysisRule.Violation> violations = Objects.requireNonNull(rule.check(context),
                        () -> "project analysis rule " + rule.id() + " returned null from check()");
                for (ProjectAnalysisRule.Violation violation : violations) {
                    ChangeSet changeSet = violation.changeSet();
                    if (changeSet != null) {
                        List<Suppression> suppressions =
                                suppressionsByChangeSet.getOrDefault(changeSet, List.of());
                        if (suppressedChangeSet(suppressions, rule.id())) {
                            continue;
                        }
                    }
                    findings.add(new Finding(rule.id(), severity,
                            changeSet == null ? "" : changeSet.id(),
                            changeSet == null ? "" : changeSet.author(),
                            violation.file(), violation.line(), violation.column(),
                            violation.statement(), violation.message(), violation.help()));
                }
            }
        }
        for (ChangeSet changeSet : project.changesets()) {
            for (Suppression suppression : suppressionsByChangeSet.getOrDefault(changeSet, List.of())) {
                if (!suppression.used) {
                    String rules = String.join(",", suppression.ruleIds);
                    findings.add(new Finding("unused-inline-suppression", Severity.ERROR,
                            changeSet.id(), changeSet.author(), suppression.file, suppression.line,
                            suppression.column, "inline suppression",
                            "unused inline suppression (stale): " + rules + " did not match a finding",
                            "Remove the stale suppression or correct the rule id/reason."));
                }
            }
        }
        return List.copyOf(findings);
    }

    /**
     * Returns whether {@code findings} should fail the run under the configured
     * {@code failOn} threshold. A null threshold ({@code failOn: none}) never
     * fails.
     *
     * @param findings the findings
     * @return {@code true} when at least one finding is at or above the threshold
     */
    public boolean fails(List<Finding> findings) {
        return config.failOn() != null
                && findings.stream().anyMatch(finding -> finding.severity().atLeast(config.failOn()));
    }

    private RuleContext context(ChangeSet changeSet) throws IOException {
        return new RuleContext(changeSet,
                units(changeSet, changeSet.sqlSources(), false),
                units(changeSet, changeSet.rollbackSources(), true));
    }

    private List<Suppression> suppressions(RuleContext context) {
        List<Suppression> suppressions = new ArrayList<>();
        scanUnits(context.forward(), false, suppressions);
        scanUnits(context.rollback(), true, suppressions);
        return suppressions;
    }

    private List<Suppression> inlineSuppressions(ChangeSet changeSet) throws IOException {
        List<SqlUnit> forward = units(changeSet, changeSet.sqlSources().stream()
                .filter(SqlSource::isInline).toList(), false);
        List<SqlUnit> rollback = units(changeSet, changeSet.rollbackSources().stream()
                .filter(SqlSource::isInline).toList(), true);
        return suppressions(new RuleContext(changeSet, forward, rollback));
    }

    private void scanUnits(List<SqlUnit> units, boolean rollback, List<Suppression> suppressions) {
        for (SqlUnit unit : units) {
            Set<String> seen = new HashSet<>();
            scanSuppressions(unit.tokens(), unit, rollback, seen, suppressions);
            for (RoutineBodies.Body body : RoutineBodies.find(List.of(unit))) {
                if (body.kind() != RoutineBodies.Kind.UNKNOWN) {
                    scanSuppressions(body.tokens(), unit, rollback, seen, suppressions);
                }
            }
            for (DoBodies.Body body : DoBodies.find(List.of(unit))) {
                scanSuppressions(body.tokens(), unit, rollback, seen, suppressions);
            }
        }
    }

    private void scanSuppressions(List<Token> tokens, SqlUnit unit, boolean rollback,
                                  Set<String> seen, List<Suppression> suppressions) {
        for (Token token : tokens) {
            if (token.type() != TokenType.LINE_COMMENT && token.type() != TokenType.DIRECTIVE) {
                continue;
            }
            if (!startsLine(unit.sql(), token.startOffset())) {
                continue;
            }
            String key = token.type() + ":" + token.startOffset() + ":" + token.endOffset();
            if (!seen.add(key)) {
                continue;
            }
            Matcher matcher = SUPPRESSION.matcher(token.text());
            if (matcher.matches()) {
                suppressions.add(parseSuppression(matcher.group(1), unit, token, rollback));
            }
        }
    }

    private Suppression parseSuppression(String body, SqlUnit unit, Token token, boolean rollback) {
        Path file = unit.file();
        int line = token.line();
        String rest = body.strip();
        int reasonIndex = indexOfIgnoreCase(rest, "reason=");
        if (reasonIndex < 0) {
            throw new IllegalArgumentException("suppression comment requires reason=... at "
                    + file + ":" + line);
        }
        String rulesPart = rest.substring(0, reasonIndex).strip();
        String reason = unquote(rest.substring(reasonIndex + "reason=".length()).strip());
        if (reason.isEmpty()) {
            throw new IllegalArgumentException("suppression comment requires a non-empty reason=... at "
                    + file + ":" + line);
        }
        if (rulesPart.isEmpty()) {
            throw new IllegalArgumentException("suppression comment must name explicit rule ids before reason=... at "
                    + file + ":" + line);
        }
        Set<String> ruleIds = new LinkedHashSet<>();
        for (String id : rulesPart.split("[,\\s]+")) {
            if (id.isBlank()) {
                continue;
            }
            if ("*".equals(id)) {
                throw new IllegalArgumentException("blanket suppression '*' is not allowed; "
                        + "name explicit rule ids at " + file + ":" + line);
            }
            if (!knownRuleIds.contains(id)) {
                throw new IllegalArgumentException("unknown rule id in suppression: " + id
                        + " at " + file + ":" + line);
            }
            ruleIds.add(id);
        }
        if (ruleIds.isEmpty()) {
            throw new IllegalArgumentException("suppression comment names no rule ids at "
                    + file + ":" + line);
        }
        for (String word : reason.split("[,\\s]+")) {
            if ("*".equals(word) || knownRuleIds.contains(word)) {
                throw new IllegalArgumentException("suppression rule ids must appear before reason=... at "
                        + file + ":" + line);
            }
        }
        int[] target = targetStatementOffsets(unit, token);
        return new Suppression(Collections.unmodifiableSet(new LinkedHashSet<>(ruleIds)), file, line,
                token.column(), rollback, target[0], target[1], lineStarts(unit.sql()));
    }

    private int[] targetStatementOffsets(SqlUnit unit, Token directive) {
        List<SqlStatement> statements = unit.commands();
        SqlStatement target = null;
        for (SqlStatement statement : statements) {
            if (statement.startOffset() >= directive.endOffset()) {
                target = statement;
                break;
            }
        }
        if (target == null) {
            for (SqlStatement statement : statements) {
                if (statement.startOffset() <= directive.startOffset()
                        && directive.startOffset() <= statement.endOffset()) {
                    target = statement;
                    break;
                }
            }
        }
        if (target == null) {
            return new int[]{directive.startOffset(), directive.endOffset()};
        }
        return new int[]{target.startOffset(), target.endOffset()};
    }

    /**
     * Computes the zero-based offset of each line start once, so a line/column
     * location can be checked against a suppression's statement span even when
     * several statements share a line.
     */
    private static int[] lineStarts(String sql) {
        List<Integer> starts = new ArrayList<>();
        starts.add(0);
        for (int i = 0; i < sql.length(); i++) {
            char current = sql.charAt(i);
            if (current == '\n') {
                starts.add(i + 1);
            } else if (current == '\r') {
                if (i + 1 < sql.length() && sql.charAt(i + 1) == '\n') {
                    i++;
                }
                starts.add(i + 1);
            }
        }
        return starts.stream().mapToInt(Integer::intValue).toArray();
    }

    private static List<UnitRange> ranges(List<SqlUnit> units) {
        List<UnitRange> ranges = new ArrayList<>();
        for (SqlUnit unit : units) {
            int prefix = unit.source().isInline()
                    ? unit.source().line() - 1 + unit.source().column() - 1
                    : 0;
            int start = Integer.MAX_VALUE;
            int end = 0;
            for (Token token : unit.tokens()) {
                if (token.startOffset() < prefix) {
                    continue;
                }
                start = Math.min(start, token.line());
                end = Math.max(end, endLine(token));
            }
            if (start == Integer.MAX_VALUE) {
                start = unit.source().line();
                end = start;
            }
            ranges.add(new UnitRange(unit.file(), start, end));
        }
        return List.copyOf(ranges);
    }

    private boolean inUnits(List<UnitRange> ranges, Path file, int line) {
        for (UnitRange range : ranges) {
            if (range.file().equals(file) && line >= range.startLine() && line <= range.endLine()) {
                return true;
            }
        }
        return false;
    }

    private Direction direction(Rule rule, ContextInfo info, Rule.Violation violation) {
        boolean forward = inUnits(info.forwardRanges(), violation.file(), violation.line());
        boolean rollback = inUnits(info.rollbackRanges(), violation.file(), violation.line());
        if (forward && !rollback) {
            return Direction.FORWARD;
        }
        if (rollback && !forward) {
            return Direction.ROLLBACK;
        }
        SideResults side = info.sideResults().computeIfAbsent(rule.id(), id -> new SideResults(
                rule.check(new RuleContext(info.context().changeSet(), info.context().forward(), List.of())),
                rule.check(new RuleContext(info.context().changeSet(), List.of(), info.context().rollback()))));
        boolean inForward = side.forward().contains(violation);
        boolean inRollback = side.rollback().contains(violation);
        if (inForward && !inRollback) {
            return Direction.FORWARD;
        }
        if (inRollback && !inForward) {
            return Direction.ROLLBACK;
        }
        if (inForward) {
            return Direction.AMBIGUOUS;
        }
        return Direction.BOTH;
    }

    private boolean suppressedChangeSet(List<Suppression> suppressions, String ruleId) {
        List<Suppression> matching = new ArrayList<>();
        for (Suppression suppression : suppressions) {
            if (suppression.ruleIds.contains(ruleId)) {
                matching.add(suppression);
            }
        }
        for (Suppression suppression : matching) {
            suppression.used = true;
        }
        return !matching.isEmpty();
    }

    private boolean suppressed(List<Suppression> suppressions, String ruleId,
                               Path file, int line, int column, Direction direction) {
        if (direction == Direction.AMBIGUOUS) {
            return false;
        }
        List<Suppression> matching = new ArrayList<>();
        for (Suppression suppression : suppressions) {
            if (!suppression.ruleIds.contains(ruleId) || !suppression.file.equals(file)) {
                continue;
            }
            if (direction == Direction.FORWARD && suppression.rollback) {
                continue;
            }
            if (direction == Direction.ROLLBACK && !suppression.rollback) {
                continue;
            }
            if (!suppression.contains(line, column)) {
                continue;
            }
            matching.add(suppression);
        }
        for (Suppression suppression : matching) {
            suppression.used = true;
        }
        return !matching.isEmpty();
    }

    private List<SqlUnit> units(ChangeSet changeSet, List<SqlSource> sources, boolean rollback) throws IOException {
        List<SqlUnit> units = new ArrayList<>();
        for (SqlSource source : sources) {
            Path file = source.isInline() ? changeSet.changelogFile() : source.path();
            String raw = source.isInline() ? source.text() : SqlTextFiles.readUtf8(file);
            String sql = SqlNormalizer.normalise(raw, changeSet.normalisation(), rollback);
            if (source.isInline() && (source.line() > 1 || source.column() > 1)) {
                // Inline SQL is reported against the changelog file; shift token
                // lines and first-line columns to the declaring XML element.
                sql = "\n".repeat(source.line() - 1) + " ".repeat(source.column() - 1) + sql;
            }
            List<Token> initialTokens = SqlLexer.tokenize(sql);
            SqlStatementSplitter.SplitResult split = SqlStatementSplitter.splitWithTokens(
                    sql, initialTokens, source.splitStatements(), source.endDelimiter(), source.stripComments());
            units.add(new SqlUnit(source, file, sql, split.tokens(), split.statements()));
        }
        return units;
    }

    private enum Direction {
        FORWARD, ROLLBACK, BOTH, AMBIGUOUS
    }

    private static final class UnitRange {
        private final Path file;
        private final int startLine;
        private final int endLine;

        private UnitRange(Path file, int startLine, int endLine) {
            this.file = file;
            this.startLine = startLine;
            this.endLine = endLine;
        }

        private Path file() {
            return file;
        }

        private int startLine() {
            return startLine;
        }

        private int endLine() {
            return endLine;
        }
    }

    private static final class SideResults {
        private final List<Rule.Violation> forward;
        private final List<Rule.Violation> rollback;

        private SideResults(List<Rule.Violation> forward, List<Rule.Violation> rollback) {
            this.forward = forward;
            this.rollback = rollback;
        }

        private List<Rule.Violation> forward() {
            return forward;
        }

        private List<Rule.Violation> rollback() {
            return rollback;
        }
    }

    private static final class ContextInfo {
        private final RuleContext context;
        private final List<UnitRange> forwardRanges;
        private final List<UnitRange> rollbackRanges;
        private final Map<String, SideResults> sideResults = new HashMap<>();

        private ContextInfo(RuleContext context, List<UnitRange> forwardRanges,
                            List<UnitRange> rollbackRanges) {
            this.context = context;
            this.forwardRanges = forwardRanges;
            this.rollbackRanges = rollbackRanges;
        }

        private RuleContext context() {
            return context;
        }

        private List<UnitRange> forwardRanges() {
            return forwardRanges;
        }

        private List<UnitRange> rollbackRanges() {
            return rollbackRanges;
        }

        private Map<String, SideResults> sideResults() {
            return sideResults;
        }
    }

    private static final class Suppression {
        private final Set<String> ruleIds;
        private final Path file;
        private final int line;
        private final int column;
        private final boolean rollback;
        private final int targetStartOffset;
        private final int targetEndOffset;
        private final int[] lineStarts;
        private boolean used;

        private Suppression(Set<String> ruleIds, Path file, int line, int column,
                            boolean rollback, int targetStartOffset, int targetEndOffset,
                            int[] lineStarts) {
            this.ruleIds = ruleIds;
            this.file = file;
            this.line = line;
            this.column = column;
            this.rollback = rollback;
            this.targetStartOffset = targetStartOffset;
            this.targetEndOffset = targetEndOffset;
            this.lineStarts = lineStarts;
        }

        private boolean contains(int violationLine, int violationColumn) {
            if (violationLine < 1 || violationLine > lineStarts.length) {
                return false;
            }
            int offset = lineStarts[violationLine - 1] + Math.max(0, violationColumn - 1);
            return offset >= targetStartOffset && offset < targetEndOffset;
        }
    }
}
