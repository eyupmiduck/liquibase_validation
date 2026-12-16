package io.github.eyupmiduck.changelogvalidator;

import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ConditionalExpressionTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.ReturnTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.TypeCastTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.SqlLexer;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.Token;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.TokenType;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Checks that Java test sources do not pass hand-written SQL referencing
 * generated database objects to raw SQL execution APIs where jOOQ's generated
 * tables, views and routines can be used instead.
 *
 * <p>The check parses each {@code .java} file under a source root with the JDK
 * compiler's parser, finds calls to the configured raw-SQL execution methods
 * (the jOOQ plain-SQL overloads and JDBC {@code execute}/
 * {@code prepareStatement}/... methods by default), and resolves string
 * expressions, local variables and same-file helper returns into the SQL text
 * passed to the call. A call is reported only when its first statement is not
 * an allowed administrative/DDL/session/catalog form and its executable SQL
 * tokens reference one of the configured generated schemas, or one of the
 * optional generated object names.
 *
 * <p>The check deliberately ignores SQL inside comments, single-quoted string
 * literals and dollar-quoted bodies, so a catalog query that merely names a
 * generated object in a string argument is not a violation. SQL templates for
 * the migration runner are not calls to a raw-SQL execution method and are not
 * inspected. DDL, session settings, locks and privileges start with an allowed
 * keyword and are accepted; a deliberately malformed raw call or an
 * upgrade-test harness can be accepted with an explicit {@link AllowedRawSql}
 * entry. An allow-list entry that matches nothing is reported as stale.
 *
 * <p>The check uses the JDK compiler parser ({@code jdk.compiler}) and no
 * third-party parser dependency; it requires a full JDK at test time, which is
 * already required to run the tests.
 */
public final class JooqSqlUsageCheck {

    private static final Set<String> DEFAULT_RAW_SQL_METHODS = Set.of(
            "fetch", "fetchOne", "fetchAny", "fetchOptional", "fetchValue", "fetchSingle",
            "fetchCount", "fetchExists", "execute", "executeQuery", "executeUpdate",
            "executeLargeUpdate", "query", "resultQuery", "prepareStatement", "prepareCall",
            "addBatch");

    /**
     * Statement-leading keywords for raw SQL that is explicitly reserved for the
     * jOOQ policy: schema DDL/setup, session settings, locks, privileges, catalog
     * and transaction administration, and PostgreSQL's EXPLAIN feature.
     */
    private static final Set<String> ALLOWED_FIRST_KEYWORDS = Set.of(
            "create", "alter", "drop", "truncate", "vacuum", "analyze", "reindex", "cluster",
            "grant", "revoke", "comment", "set", "reset", "show", "lock", "begin", "commit",
            "rollback", "savepoint", "release", "deallocate", "prepare", "do", "copy", "discard",
            "listen", "notify", "unlisten", "checkpoint", "explain");

    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private JooqSqlUsageCheck() {
    }

    /**
     * Returns the raw-SQL execution method names checked by default.
     *
     * @return the immutable default method-name set
     */
    public static Set<String> defaultRawSqlMethods() {
        return DEFAULT_RAW_SQL_METHODS;
    }

    /**
     * Finds violations with the default options and no allow-list.
     *
     * @param sourceRoot       the Java test source directory to scan
     * @param generatedSchemas the generated schemas whose raw SQL references are
     *                         forbidden
     * @return the violations, sorted by file and line
     * @throws IOException if the source tree cannot be read or parsed
     */
    public static List<Violation> findViolations(Path sourceRoot,
                                                 Collection<String> generatedSchemas) throws IOException {
        return inspect(sourceRoot, Options.forSchemas(generatedSchemas), List.of()).unexpected();
    }

    /**
     * Inspects a source tree with the default options and an allow-list.
     *
     * @param sourceRoot       the Java test source directory to scan
     * @param generatedSchemas the generated schemas whose raw SQL references are
     *                         forbidden
     * @param allowed          the accepted exceptions
     * @return the report
     * @throws IOException if the source tree cannot be read or parsed
     */
    public static Report inspect(Path sourceRoot, Collection<String> generatedSchemas,
                                 Collection<AllowedRawSql> allowed) throws IOException {
        return inspect(sourceRoot, Options.forSchemas(generatedSchemas), allowed);
    }

    /**
     * Inspects a source tree.
     *
     * @param sourceRoot the Java test source directory to scan
     * @param options    the generated objects and raw execution methods to check
     * @param allowed    the accepted exceptions
     * @return the report
     * @throws IOException if the source tree cannot be read or parsed
     */
    public static Report inspect(Path sourceRoot, Options options,
                                 Collection<AllowedRawSql> allowed) throws IOException {
        Objects.requireNonNull(sourceRoot, "sourceRoot");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(allowed, "allowed");
        List<AllowedRawSql> allowanceList = List.copyOf(allowed);
        for (AllowedRawSql entry : allowanceList) {
            Objects.requireNonNull(entry, "allowed element");
        }

        Path root = sourceRoot.toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            throw new IOException("source root is not a directory: " + sourceRoot);
        }
        List<Path> files;
        try (Stream<Path> walk = Files.walk(root)) {
            files = walk.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".java"))
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
        }

        List<Violation> found = new ArrayList<>();
        for (Path file : files) {
            found.addAll(analyse(file, root.relativize(file), options));
        }
        found.sort(Comparator.comparing((Violation violation) -> violation.file().toString())
                .thenComparingInt(Violation::line)
                .thenComparing(Violation::message)
                .thenComparing(Violation::sql));

        List<Violation> unexpected = new ArrayList<>();
        Set<AllowedRawSql> matched = new LinkedHashSet<>();
        for (Violation violation : found) {
            boolean accepted = false;
            for (AllowedRawSql entry : allowanceList) {
                if (entry.file().equals(violation.file())
                        && violation.sql().contains(entry.sqlContains())) {
                    matched.add(entry);
                    accepted = true;
                }
            }
            if (!accepted) {
                unexpected.add(violation);
            }
        }
        List<AllowedRawSql> stale = allowanceList.stream()
                .filter(entry -> !matched.contains(entry))
                .toList();
        return new Report(unexpected, stale, files.size());
    }

    private static List<Violation> analyse(Path file, Path relativeFile, Options options)
            throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IOException("a full JDK is required to parse Java test sources: " + file);
        }
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(
                diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            Iterable<? extends JavaFileObject> units = fileManager.getJavaFileObjects(file.toFile());
            JavacTask task = (JavacTask) compiler.getTask(
                    null, fileManager, diagnostics, List.of("-proc:none"), null, units);
            List<CompilationUnitTree> parsed = new ArrayList<>();
            for (CompilationUnitTree unit : task.parse()) {
                parsed.add(unit);
            }
            List<String> errors = diagnostics.getDiagnostics().stream()
                    .filter(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR)
                    .map(diagnostic -> diagnostic.getLineNumber() + ": "
                            + diagnostic.getMessage(Locale.ROOT))
                    .toList();
            if (!errors.isEmpty()) {
                throw new IOException("cannot parse " + file + ": " + String.join("; ", errors));
            }
            SourcePositions positions = Trees.instance(task).getSourcePositions();
            List<Violation> violations = new ArrayList<>();
            for (CompilationUnitTree unit : parsed) {
                Map<String, List<ExpressionTree>> methodReturns = methodReturns(unit);
                SqlScanner scanner = new SqlScanner(unit, positions, relativeFile, options,
                        methodReturns, violations);
                scanner.scan(unit, null);
            }
            return violations;
        }
    }

    private static Map<String, List<ExpressionTree>> methodReturns(CompilationUnitTree unit) {
        Map<String, List<ExpressionTree>> returns = new HashMap<>();
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitMethod(MethodTree method, Void ignored) {
                List<ExpressionTree> methodReturnExpressions = new ArrayList<>();
                new TreeScanner<Void, Void>() {
                    @Override
                    public Void visitReturn(ReturnTree returnTree, Void inner) {
                        if (returnTree.getExpression() != null) {
                            methodReturnExpressions.add(returnTree.getExpression());
                        }
                        return super.visitReturn(returnTree, inner);
                    }

                    @Override
                    public Void visitLambdaExpression(LambdaExpressionTree lambda, Void inner) {
                        return null;
                    }

                    @Override
                    public Void visitClass(ClassTree nested, Void inner) {
                        return null;
                    }
                }.scan(method.getBody(), null);
                if (!methodReturnExpressions.isEmpty()) {
                    returns.computeIfAbsent(method.getName().toString(), key -> new ArrayList<>())
                            .addAll(methodReturnExpressions);
                }
                return super.visitMethod(method, ignored);
            }
        }.scan(unit, null);
        return returns;
    }

    private static final class SqlScanner extends TreePathScanner<Void, Void> {

        private final CompilationUnitTree unit;
        private final SourcePositions positions;
        private final Path relativeFile;
        private final Options options;
        private final Map<String, List<ExpressionTree>> methodReturns;
        private final List<Violation> violations;
        private final Deque<Map<String, ExpressionTree>> scopes = new ArrayDeque<>();
        private final Set<ExpressionTree> resolving =
                Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<String> resolvingMethods = new HashSet<>();

        private SqlScanner(CompilationUnitTree unit, SourcePositions positions, Path relativeFile,
                           Options options, Map<String, List<ExpressionTree>> methodReturns,
                           List<Violation> violations) {
            this.unit = unit;
            this.positions = positions;
            this.relativeFile = relativeFile;
            this.options = options;
            this.methodReturns = methodReturns;
            this.violations = violations;
        }

        @Override
        public Void visitClass(ClassTree node, Void ignored) {
            scopes.push(new HashMap<>());
            try {
                return super.visitClass(node, ignored);
            } finally {
                scopes.pop();
            }
        }

        @Override
        public Void visitBlock(com.sun.source.tree.BlockTree node, Void ignored) {
            scopes.push(new HashMap<>());
            try {
                return super.visitBlock(node, ignored);
            } finally {
                scopes.pop();
            }
        }

        @Override
        public Void visitLambdaExpression(LambdaExpressionTree node, Void ignored) {
            scopes.push(new HashMap<>());
            try {
                return super.visitLambdaExpression(node, ignored);
            } finally {
                scopes.pop();
            }
        }

        @Override
        public Void visitVariable(VariableTree node, Void ignored) {
            if (!scopes.isEmpty()) {
                scopes.peek().put(node.getName().toString(), node.getInitializer());
            }
            return super.visitVariable(node, ignored);
        }

        @Override
        public Void visitMethodInvocation(MethodInvocationTree node, Void ignored) {
            String method = methodName(node.getMethodSelect());
            if (method != null && options.rawSqlMethods().contains(method)
                    && !node.getArguments().isEmpty()) {
                ExpressionTree argument = node.getArguments().getFirst();
                String sql = resolve(argument).trim();
                if (!sql.isEmpty()) {
                    checkSql(sql, line(argument));
                }
            }
            return super.visitMethodInvocation(node, ignored);
        }

        private void checkSql(String sql, int line) {
            List<Token> tokens = SqlLexer.tokenize(sql);
            List<Token> significant = new ArrayList<>();
            for (Token token : tokens) {
                if (!token.isTrivia() && token.type() != TokenType.ERROR) {
                    significant.add(token);
                }
            }
            if (significant.isEmpty()) {
                return;
            }
            Token first = significant.getFirst();
            if (first.type() != TokenType.WORD) {
                return;
            }
            String keyword = first.text().toLowerCase(Locale.ROOT);
            if (ALLOWED_FIRST_KEYWORDS.contains(keyword)) {
                return;
            }
            List<Token> code = significant.stream()
                    .filter(token -> !token.isStringLiteral())
                    .toList();
            String target = generatedReference(code);
            if (target != null) {
                violations.add(new Violation(relativeFile, line, compact(sql),
                        "raw SQL references generated object " + target
                                + "; use the generated jOOQ tables/routines or the DSL instead"));
            }
        }

        private String generatedReference(List<Token> code) {
            for (int i = 0; i + 2 < code.size(); i++) {
                Token schema = code.get(i);
                Token dot = code.get(i + 1);
                Token object = code.get(i + 2);
                if (isIdentifier(schema) && dot.type() == TokenType.PUNCTUATION
                        && dot.text().equals(".") && isIdentifier(object)) {
                    String candidate = schema.identifier();
                    for (String configured : options.generatedSchemas()) {
                        if (configured.equalsIgnoreCase(candidate)) {
                            return configured;
                        }
                    }
                }
            }
            for (Token token : code) {
                if (!isIdentifier(token)) {
                    continue;
                }
                String candidate = token.identifier();
                for (String configured : options.generatedObjectNames()) {
                    if (configured.equalsIgnoreCase(candidate)) {
                        return configured;
                    }
                }
            }
            return null;
        }

        private static boolean isIdentifier(Token token) {
            return token.type() == TokenType.WORD || token.type() == TokenType.QUOTED_IDENTIFIER;
        }

        private int line(ExpressionTree expression) {
            long position = positions.getStartPosition(unit, expression);
            if (position < 0) {
                return 1;
            }
            return (int) unit.getLineMap().getLineNumber(position);
        }

        private String resolve(ExpressionTree expression) {
            if (expression == null) {
                return "";
            }
            if (!resolving.add(expression)) {
                return "?";
            }
            try {
                if (expression instanceof LiteralTree literal) {
                    if (literal.getKind() == Tree.Kind.STRING_LITERAL
                            && literal.getValue() instanceof String text) {
                        return text;
                    }
                    return "?";
                }
                if (expression instanceof BinaryTree binary
                        && binary.getKind() == Tree.Kind.PLUS) {
                    return resolve(binary.getLeftOperand()) + resolve(binary.getRightOperand());
                }
                if (expression instanceof ParenthesizedTree parenthesized) {
                    return resolve(parenthesized.getExpression());
                }
                if (expression instanceof TypeCastTree cast) {
                    return resolve(cast.getExpression());
                }
                if (expression instanceof ConditionalExpressionTree conditional) {
                    return resolve(conditional.getTrueExpression()) + " "
                            + resolve(conditional.getFalseExpression());
                }
                if (expression instanceof IdentifierTree identifier) {
                    return resolveVariable(identifier.getName().toString());
                }
                if (expression instanceof MethodInvocationTree invocation) {
                    return resolveMethod(invocation);
                }
                return "?";
            } finally {
                resolving.remove(expression);
            }
        }

        private String resolveVariable(String name) {
            for (Map<String, ExpressionTree> scope : scopes) {
                if (scope.containsKey(name)) {
                    ExpressionTree initializer = scope.get(name);
                    return initializer == null ? "?" : resolve(initializer);
                }
            }
            return "?";
        }

        private String resolveMethod(MethodInvocationTree invocation) {
            String method = methodName(invocation.getMethodSelect());
            if (method == null || !methodReturns.containsKey(method)
                    || !resolvingMethods.add(method)) {
                return "?";
            }
            try {
                StringBuilder resolved = new StringBuilder();
                for (ExpressionTree expression : methodReturns.get(method)) {
                    if (!resolved.isEmpty()) {
                        resolved.append(' ');
                    }
                    resolved.append(resolve(expression));
                }
                return resolved.toString();
            } finally {
                resolvingMethods.remove(method);
            }
        }

        private static String methodName(ExpressionTree select) {
            if (select instanceof IdentifierTree identifier) {
                return identifier.getName().toString();
            }
            if (select instanceof com.sun.source.tree.MemberSelectTree member) {
                return member.getIdentifier().toString();
            }
            return null;
        }

        private static String compact(String sql) {
            return WHITESPACE.matcher(sql).replaceAll(" ").trim();
        }
    }

    /**
     * The generated objects and raw-SQL methods to check.
     *
     * @param generatedSchemas     non-empty generated schemas; SQL identifiers
     *                             qualified with one of them are violations
     * @param generatedObjectNames optional generated table/view/routine names;
     *                             an unqualified identifier with one of these
     *                             names is also a violation
     * @param rawSqlMethods        non-empty method names whose first argument is
     *                             inspected as raw SQL
     */
    public record Options(Set<String> generatedSchemas, Set<String> generatedObjectNames,
                          Set<String> rawSqlMethods) {

        /**
         * Validates and copies the option collections.
         */
        public Options {
            generatedSchemas = copyNonBlank(generatedSchemas, "generatedSchemas", true);
            generatedObjectNames = copyNonBlank(generatedObjectNames, "generatedObjectNames", false);
            rawSqlMethods = copyNonBlank(rawSqlMethods, "rawSqlMethods", true);
        }

        /**
         * Returns options with the default raw-SQL execution methods and no
         * generated object names.
         *
         * @param generatedSchemas the generated schemas
         * @return the options
         */
        public static Options forSchemas(Collection<String> generatedSchemas) {
            return new Options(Set.copyOf(generatedSchemas), Set.of(), DEFAULT_RAW_SQL_METHODS);
        }

        private static Set<String> copyNonBlank(Collection<String> values, String name,
                                                boolean requireNonEmpty) {
            Objects.requireNonNull(values, name);
            Set<String> copy = new LinkedHashSet<>();
            for (String value : values) {
                if (value == null || value.isBlank()) {
                    throw new IllegalArgumentException(name + " elements must not be blank");
                }
                copy.add(value);
            }
            if (requireNonEmpty && copy.isEmpty()) {
                throw new IllegalArgumentException(name + " must not be empty");
            }
            return Set.copyOf(copy);
        }
    }

    /**
     * An accepted raw-SQL exception.
     *
     * @param file        the Java file relative to the source root
     * @param sqlContains a non-blank substring of the resolved SQL that identifies
     *                    the exception
     * @param reason      why the exception is allowed
     */
    public record AllowedRawSql(Path file, String sqlContains, String reason) {

        /**
         * Validates the exception entry.
         */
        public AllowedRawSql {
            Objects.requireNonNull(file, "file");
            if (file.isAbsolute()) {
                throw new IllegalArgumentException("file must be relative to the source root: " + file);
            }
            file = file.normalize();
            if (file.toString().isBlank() || file.startsWith("..")) {
                throw new IllegalArgumentException(
                        "file must name a Java source under the source root: " + file);
            }
            if (sqlContains == null || sqlContains.isBlank()) {
                throw new IllegalArgumentException("sqlContains must not be blank");
            }
            if (reason == null || reason.isBlank()) {
                throw new IllegalArgumentException("reason must not be blank");
            }
        }

        /**
         * Formats the entry for a failure message.
         *
         * @return the description
         */
        public String describe() {
            return file + " [" + sqlContains + "]: " + reason;
        }
    }

    /**
     * A raw-SQL usage violation.
     *
     * @param file    the Java file relative to the source root
     * @param line    the one-based line of the raw-SQL call argument
     * @param sql     the resolved SQL, whitespace-compacted
     * @param message why it is a violation
     */
    public record Violation(Path file, int line, String sql, String message) {

        /**
         * Validates the violation.
         */
        public Violation {
            Objects.requireNonNull(file, "file");
            if (line < 1) {
                throw new IllegalArgumentException("line must be one-based, was " + line);
            }
            Objects.requireNonNull(sql, "sql");
            Objects.requireNonNull(message, "message");
        }

        /**
         * Formats the violation for a failure message.
         *
         * @return the description
         */
        public String describe() {
            return file + ":" + line + ": " + message + " [" + sql + "]";
        }
    }

    /**
     * The result of inspecting a source tree.
     *
     * @param unexpected      the violations not covered by the allow-list
     * @param staleAllowList  the allow-list entries that matched no violation
     * @param scannedFiles    the number of Java files inspected
     */
    public record Report(List<Violation> unexpected, List<AllowedRawSql> staleAllowList,
                         int scannedFiles) {

        /**
         * Validates and copies the report lists.
         */
        public Report {
            unexpected = List.copyOf(unexpected);
            staleAllowList = List.copyOf(staleAllowList);
            if (scannedFiles < 0) {
                throw new IllegalArgumentException("scannedFiles must not be negative");
            }
        }
    }
}
