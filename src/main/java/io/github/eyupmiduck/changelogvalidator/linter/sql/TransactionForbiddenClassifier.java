package io.github.eyupmiduck.changelogvalidator.linter.sql;

import io.github.eyupmiduck.changelogvalidator.linter.lexer.SqlStringLiterals;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.Token;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.TokenType;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.TokenWords;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Classifies statements PostgreSQL forbids inside a transaction block.
 *
 * <p>The classifier works on a statement's non-trivia tokens, so a keyword in a
 * string or comment cannot match. It is the basis of the rules that require such
 * a statement to live in a {@code runInTransaction="false"} changeset and to be
 * that changeset's only statement.
 *
 * <p>{@code ALTER TYPE ... ADD VALUE} is only forbidden before PostgreSQL 12, so
 * it is classified only when a {@code pgVersion} below 12 is supplied; a
 * {@code null} version does not classify it.
 */
public final class TransactionForbiddenClassifier {

    private static final int ALTER_TYPE_ADD_VALUE_ALLOWED_FROM = 12;
    private static final Map<String, Pattern> GLOB_CACHE = new ConcurrentHashMap<>();

    private TransactionForbiddenClassifier() {
    }

    /**
     * Mutable state carried across statements: subscriptions known to have no
     * replication slot. A caller can pass one state through several units so an
     * earlier statement that detaches a slot affects a later drop.
     */
    public static final class State {
        private final Set<String> slotlessSubscriptions = new HashSet<>();
    }

    /**
     * Classifies every statement in {@code statements} by its tokens.
     *
     * @param tokens     the tokens of the SQL the statements come from
     * @param statements the statements
     * @param pgVersion  the PostgreSQL major version, or null when unknown
     * @return the classifications, in statement order
     */
    public static List<Classification> classify(List<Token> tokens, List<SqlStatement> statements, Integer pgVersion) {
        return classify(tokens, statements, pgVersion, Set.of());
    }

    /**
     * Classifies every statement in {@code statements} by its tokens, including
     * configured {@code CALL} procedures that commit internally.
     *
     * @param tokens               the tokens of the SQL the statements come from
     * @param statements           the statements
     * @param pgVersion            the PostgreSQL major version, or null when unknown
     * @param committingProcedures glob patterns for {@code CALL} procedures that
     *                             commit and therefore cannot run in a transaction
     * @return the classifications, in statement order
     */
    public static List<Classification> classify(List<Token> tokens, List<SqlStatement> statements,
                                                Integer pgVersion, Set<String> committingProcedures) {
        return classify(tokens, statements, pgVersion, committingProcedures, new State());
    }

    /**
     * Classifies every statement in {@code statements} by its tokens, carrying
     * subscription-slot state in {@code state} across calls and units.
     *
     * @param tokens               the tokens of the SQL the statements come from
     * @param statements           the statements
     * @param pgVersion            the PostgreSQL major version, or null when unknown
     * @param committingProcedures glob patterns for {@code CALL} procedures that
     *                             commit and therefore cannot run in a transaction
     * @param state                mutable traversal state shared by the caller
     * @return the classifications, in statement order
     */
    public static List<Classification> classify(List<Token> tokens, List<SqlStatement> statements,
                                                Integer pgVersion, Set<String> committingProcedures,
                                                State state) {
        List<Token> nonTrivia = tokens.stream().filter(token -> !token.isTrivia()).toList();
        List<Classification> classifications = new ArrayList<>();
        int from = 0;
        for (SqlStatement statement : statements) {
            while (from < nonTrivia.size() && nonTrivia.get(from).endOffset() <= statement.startOffset()) {
                from++;
            }
            int to = from;
            while (to < nonTrivia.size() && nonTrivia.get(to).endOffset() <= statement.endOffset()) {
                to++;
            }
            List<Token> statementTokens = nonTrivia.subList(from, to);
            familyOf(statementTokens, pgVersion, committingProcedures,
                    state.slotlessSubscriptions)
                    .ifPresent(family -> classifications.add(new Classification(family, statement)));
            noteSlotlessSubscription(statementTokens, state.slotlessSubscriptions);
        }
        return List.copyOf(classifications);
    }

    /**
     * Classifies a single statement's tokens.
     *
     * @param statementTokens the statement's tokens; trivia is ignored, so raw
     *                        lexer output may be passed
     * @param pgVersion       the PostgreSQL major version, or null when unknown
     * @return the family, or empty when the statement is allowed in a transaction
     */
    public static Optional<Family> familyOf(List<Token> statementTokens, Integer pgVersion) {
        return familyOf(statementTokens, pgVersion, Set.of(), Set.of());
    }

    /**
     * Classifies a single statement's tokens with configured committing
     * routines.
     *
     * @param statementTokens      the statement's tokens; trivia is ignored
     * @param pgVersion            the PostgreSQL major version, or null
     * @param committingProcedures glob patterns for committing {@code CALL}s
     * @return the family, or empty when the statement is allowed in a transaction
     */
    public static Optional<Family> familyOf(List<Token> statementTokens, Integer pgVersion,
                                            Set<String> committingProcedures) {
        return familyOf(statementTokens, pgVersion, committingProcedures, Set.of());
    }

    private static Optional<Family> familyOf(List<Token> statementTokens, Integer pgVersion,
                                             Set<String> committingProcedures,
                                             Set<String> slotlessSubscriptions) {
        List<Token> tokens = statementTokens.stream().filter(token -> !token.isTrivia()).toList();
        List<Token> words = tokens.stream()
                .filter(token -> token.type() == TokenType.WORD)
                .toList();
        if (words.isEmpty()) {
            return Optional.empty();
        }
        Optional<Family> committingCall = committingCall(tokens, committingProcedures);
        if (committingCall.isPresent()) {
            return committingCall;
        }
        if (TokenWords.startsWith(words, "VACUUM")) {
            return Optional.of(Family.VACUUM);
        }
        if (TokenWords.startsWith(words, "CREATE", "DATABASE")) {
            return Optional.of(Family.CREATE_DATABASE);
        }
        if (TokenWords.startsWith(words, "DROP", "DATABASE")) {
            return Optional.of(Family.DROP_DATABASE);
        }
        if (TokenWords.startsWith(words, "CREATE", "TABLESPACE")) {
            return Optional.of(Family.CREATE_TABLESPACE);
        }
        if (TokenWords.startsWith(words, "DROP", "TABLESPACE")) {
            return Optional.of(Family.DROP_TABLESPACE);
        }
        if (TokenWords.startsWith(words, "ALTER", "SYSTEM")) {
            return Optional.of(Family.ALTER_SYSTEM);
        }
        if (TokenWords.startsWith(words, "CLUSTER") && clusterHasNoTable(tokens)) {
            return Optional.of(Family.CLUSTER);
        }
        if (TokenWords.startsWith(words, "ALTER", "DATABASE")
                && TokenWords.adjacent(tokens, "SET", "TABLESPACE")) {
            return Optional.of(Family.ALTER_DATABASE_SET_TABLESPACE);
        }
        if (TokenWords.startsWith(words, "DISCARD", "ALL")) {
            return Optional.of(Family.DISCARD_ALL);
        }
        if (TokenWords.startsWith(words, "COMMIT", "PREPARED")) {
            return Optional.of(Family.COMMIT_PREPARED);
        }
        if (TokenWords.startsWith(words, "ROLLBACK", "PREPARED")) {
            return Optional.of(Family.ROLLBACK_PREPARED);
        }
        if (TokenWords.startsWith(words, "CREATE", "SUBSCRIPTION")
                && createsSlot(tokens)) {
            return Optional.of(Family.CREATE_SUBSCRIPTION);
        }
        if (TokenWords.startsWith(words, "DROP", "SUBSCRIPTION")) {
            String name = subscriptionName(tokens, true);
            if (name == null || !slotlessSubscriptions.contains(name)) {
                return Optional.of(Family.DROP_SUBSCRIPTION);
            }
        }
        if (TokenWords.startsWith(words, "ALTER", "SUBSCRIPTION")
                && subscriptionRefresh(tokens)) {
            return Optional.of(Family.ALTER_SUBSCRIPTION_REFRESH_PUBLICATION);
        }
        if (isIndexConcurrently(words, "CREATE")) {
            return Optional.of(Family.CREATE_INDEX_CONCURRENTLY);
        }
        if (isIndexConcurrently(words, "DROP")) {
            return Optional.of(Family.DROP_INDEX_CONCURRENTLY);
        }
        Optional<Family> reindex = reindexFamily(tokens);
        if (reindex.isPresent()) {
            return reindex;
        }
        Optional<Family> detach = detachPartitionFamily(tokens);
        if (detach.isPresent()) {
            return detach;
        }
        if (isAlterTypeAddValue(tokens) && pgVersion != null && pgVersion < ALTER_TYPE_ADD_VALUE_ALLOWED_FROM) {
            return Optional.of(Family.ALTER_TYPE_ADD_VALUE);
        }
        return Optional.empty();
    }

    private static boolean isIndexConcurrently(List<Token> words, String command) {
        if (!TokenWords.startsWith(words, command)) {
            return false;
        }
        // CREATE [UNIQUE] INDEX CONCURRENTLY / DROP INDEX CONCURRENTLY: CONCURRENTLY
        // must immediately follow INDEX, so an identifier of the same name
        // elsewhere in the statement does not match.
        int index = 1;
        if ("CREATE".equalsIgnoreCase(command) && index < words.size() && words.get(index).matchesKeyword("UNIQUE")) {
            index++;
        }
        return index + 1 < words.size()
                && words.get(index).matchesKeyword("INDEX")
                && words.get(index + 1).matchesKeyword("CONCURRENTLY");
    }

    /**
     * Classifies {@code REINDEX} by the object kind after an optional option list
     * (for example {@code REINDEX (CONCURRENTLY) TABLE t}). A bare object named
     * {@code concurrently} is not the option: the option always precedes the
     * required object name.
     */
    private static Optional<Family> reindexFamily(List<Token> tokens) {
        if (!TokenWords.startsWith(tokens, "REINDEX")) {
            return Optional.empty();
        }
        int kindStart = 1;
        if (kindStart < tokens.size() && isPunctuation(tokens.get(kindStart), "(")) {
            int close = matchingParen(tokens, kindStart);
            if (close < 0) {
                return Optional.empty();
            }
            for (int i = kindStart + 1; i < close; i++) {
                if (!tokens.get(i).matchesKeyword("CONCURRENTLY")) {
                    continue;
                }
                // In TABLESPACE <name>, a name spelled concurrently is not the
                // option.
                if (i > kindStart + 1 && tokens.get(i - 1).matchesKeyword("TABLESPACE")) {
                    continue;
                }
                // The option grammar is CONCURRENTLY [boolean]: an explicit
                // false/off/0 disables it, so the statement is transaction-safe.
                if (i + 1 < close && isFalseLiteral(tokens.get(i + 1))) {
                    continue;
                }
                return Optional.of(Family.REINDEX_CONCURRENTLY);
            }
            kindStart = close + 1;
        }
        int kind = -1;
        for (int i = kindStart; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (token.matchesKeyword("INDEX")
                    || token.matchesKeyword("TABLE")
                    || token.matchesKeyword("SCHEMA")
                    || token.matchesKeyword("DATABASE")
                    || token.matchesKeyword("SYSTEM")) {
                kind = i;
                break;
            }
        }
        if (kind < 0) {
            return Optional.empty();
        }
        // The option precedes the required object name, so a trailing token named
        // concurrently is the object, not the option.
        if (kind + 2 < tokens.size()
                && tokens.get(kind + 1).matchesKeyword("CONCURRENTLY")
                && isName(tokens.get(kind + 2))) {
            return Optional.of(Family.REINDEX_CONCURRENTLY);
        }
        return switch (tokens.get(kind).text().toUpperCase(java.util.Locale.ROOT)) {
            case "SCHEMA", "DATABASE", "SYSTEM" -> Optional.of(Family.REINDEX);
            default -> Optional.empty();
        };
    }

    /**
     * Classifies {@code ALTER TABLE ... DETACH PARTITION name CONCURRENTLY},
     * ignoring an object merely named {@code concurrently}. The name is consumed
     * as a qualified name (one token, or {@code schema.name}) so a quoted name is
     * not mistaken for the option. FINALIZE is a transactional catalog step and
     * is not transaction-forbidden.
     */
    private static Optional<Family> detachPartitionFamily(List<Token> tokens) {
        if (!TokenWords.startsWith(tokens, "ALTER", "TABLE")) {
            return Optional.empty();
        }
        for (int i = 2; i + 2 < tokens.size(); i++) {
            if (!tokens.get(i).matchesKeyword("DETACH") || !tokens.get(i + 1).matchesKeyword("PARTITION")) {
                continue;
            }
            // Skip the partition name: a bare, quoted or schema-qualified name is
            // one qualified_name, so its tokens must not be read as the option.
            int next = i + 3;
            if (next < tokens.size() && ".".equals(tokens.get(next).text())) {
                next += 2;
            }
            if (next >= tokens.size()) {
                // No room for a variant; a later DETACH action may still match.
                continue;
            }
            if (tokens.get(next).matchesKeyword("CONCURRENTLY")) {
                return Optional.of(Family.DETACH_PARTITION_CONCURRENTLY);
            }
            // Not this action's variant: keep scanning for a later DETACH.
        }
        return Optional.empty();
    }

    /**
     * Recognises {@code ALTER TYPE ... ADD VALUE [IF NOT EXISTS] 'label'}. The
     * new enum value must be a string literal, so an adjacent {@code add value}
     * inside a composite attribute definition or a function call is not the
     * grammar form.
     */
    private static boolean isAlterTypeAddValue(List<Token> tokens) {
        if (!TokenWords.startsWith(tokens, "ALTER", "TYPE")) {
            return false;
        }
        for (int i = 0; i + 1 < tokens.size(); i++) {
            if (!tokens.get(i).matchesKeyword("ADD") || !tokens.get(i + 1).matchesKeyword("VALUE")) {
                continue;
            }
            int next = i + 2;
            if (next < tokens.size() && tokens.get(next).matchesKeyword("IF")) {
                if (next + 2 >= tokens.size()
                        || !tokens.get(next + 1).matchesKeyword("NOT")
                        || !tokens.get(next + 2).matchesKeyword("EXISTS")) {
                    return false;
                }
                next += 3;
            }
            if (next < tokens.size()) {
                TokenType type = tokens.get(next).type();
                if (type == TokenType.STRING || type == TokenType.E_STRING || type == TokenType.DOLLAR_STRING) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Optional<Family> committingCall(List<Token> tokens, Set<String> committingProcedures) {
        if (committingProcedures.isEmpty() || !TokenWords.startsWith(tokens, "CALL")) {
            return Optional.empty();
        }
        int start = 1;
        if (start >= tokens.size()) {
            return Optional.empty();
        }
        String first = identifier(tokens.get(start));
        if (first == null) {
            return Optional.empty();
        }
        StringBuilder name = new StringBuilder(first);
        int cursor = start + 1;
        while (cursor + 1 < tokens.size() && isPunctuation(tokens.get(cursor), ".")) {
            String next = identifier(tokens.get(cursor + 1));
            if (next == null) {
                break;
            }
            name.append('.').append(next);
            cursor += 2;
        }
        String normalized = name.toString();
        for (String pattern : committingProcedures) {
            if (globMatches(pattern, normalized)) {
                return Optional.of(Family.CALL_COMMITTING_PROCEDURE);
            }
        }
        return Optional.empty();
    }

    private static String identifier(Token token) {
        return switch (token.type()) {
            case WORD -> token.text().toLowerCase(Locale.ROOT);
            case QUOTED_IDENTIFIER -> token.identifier();
            default -> null;
        };
    }

    private static boolean globMatches(String configuredPattern, String value) {
        Pattern compiled = GLOB_CACHE.computeIfAbsent(configuredPattern,
                pattern -> compileGlob(normalizePattern(pattern)));
        return compiled.matcher(value).matches();
    }

    private static String normalizePattern(String pattern) {
        StringBuilder normalized = new StringBuilder(pattern.length());
        boolean quoted = false;
        for (int i = 0; i < pattern.length(); i++) {
            char character = pattern.charAt(i);
            if (character == '"') {
                if (quoted && i + 1 < pattern.length() && pattern.charAt(i + 1) == '"') {
                    normalized.append('"');
                    i++;
                } else {
                    quoted = !quoted;
                }
            } else if (quoted) {
                normalized.append(character);
            } else {
                normalized.append(Character.toLowerCase(character));
            }
        }
        return normalized.toString();
    }

    private static Pattern compileGlob(String pattern) {
        StringBuilder regex = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char character = pattern.charAt(i);
            if (character == '*') {
                regex.append(".*");
            } else if (character == '?') {
                regex.append('.');
            } else {
                regex.append(Pattern.quote(String.valueOf(character)));
            }
        }
        return Pattern.compile(regex.toString());
    }

    private static boolean clusterHasNoTable(List<Token> tokens) {
        int cursor = 1;
        if (cursor < tokens.size()
                && tokens.get(cursor).type() == TokenType.WORD
                && tokens.get(cursor).matchesKeyword("VERBOSE")) {
            cursor++;
        }
        if (cursor < tokens.size() && isPunctuation(tokens.get(cursor), "(")) {
            int close = matchingParen(tokens, cursor);
            if (close < 0) {
                return true;
            }
            cursor = close + 1;
        }
        return cursor >= tokens.size() || identifier(tokens.get(cursor)) == null;
    }

    private static boolean createsSlot(List<Token> tokens) {
        Options options = options(tokens);
        if (options.isFalse("connect") || options.isFalse("create_slot")) {
            return false;
        }
        return !options.isNone("slot_name");
    }

    private static boolean subscriptionRefresh(List<Token> tokens) {
        for (int i = 2; i + 1 < tokens.size(); i++) {
            if (tokens.get(i).matchesKeyword("REFRESH")
                    && tokens.get(i + 1).matchesKeyword("PUBLICATION")) {
                return true;
            }
        }
        boolean changesPublications = false;
        for (int i = 0; i + 2 < tokens.size(); i++) {
            if ((tokens.get(i).matchesKeyword("SET")
                    || tokens.get(i).matchesKeyword("ADD")
                    || tokens.get(i).matchesKeyword("DROP"))
                    && tokens.get(i + 1).matchesKeyword("PUBLICATION")) {
                changesPublications = true;
                break;
            }
        }
        if (!changesPublications) {
            return false;
        }
        Options options = options(tokens);
        return !options.isFalse("refresh");
    }

    private static void noteSlotlessSubscription(List<Token> statementTokens, Set<String> slotless) {
        List<Token> tokens = statementTokens.stream().filter(token -> !token.isTrivia()).toList();
        if (tokens.isEmpty()) {
            return;
        }
        List<Token> words = tokens.stream().filter(token -> token.type() == TokenType.WORD).toList();
        if (TokenWords.startsWith(words, "CREATE", "SUBSCRIPTION")) {
            String name = subscriptionName(tokens, false);
            if (name != null) {
                if (createsSlot(tokens)) {
                    slotless.remove(name);
                } else {
                    slotless.add(name);
                }
            }
            return;
        }
        if (TokenWords.startsWith(words, "DROP", "SUBSCRIPTION")) {
            String name = subscriptionName(tokens, true);
            if (name != null) {
                slotless.remove(name);
            }
            return;
        }
        if (!TokenWords.startsWith(words, "ALTER", "SUBSCRIPTION")) {
            return;
        }
        Options options = options(tokens);
        if (!options.hasSlotName()) {
            return;
        }
        String name = subscriptionName(tokens, false);
        if (name == null) {
            return;
        }
        if (options.isNone("slot_name")) {
            slotless.add(name);
        } else {
            slotless.remove(name);
        }
    }

    private static String subscriptionName(List<Token> tokens, boolean drop) {
        int cursor = 2;
        if (drop && TokenWords.at(tokens, cursor, "IF") && TokenWords.at(tokens, cursor + 1, "EXISTS")) {
            cursor += 2;
        }
        if (cursor >= tokens.size()) {
            return null;
        }
        return identifier(tokens.get(cursor));
    }

    private static Options options(List<Token> tokens) {
        boolean connectFalse = false;
        boolean createSlotFalse = false;
        boolean slotNameNone = false;
        boolean slotNamePresent = false;
        boolean refreshFalse = false;
        for (int i = 0; i + 1 < tokens.size(); i++) {
            boolean optionList = (tokens.get(i).matchesKeyword("WITH")
                    || tokens.get(i).matchesKeyword("SET"))
                    && isPunctuation(tokens.get(i + 1), "(");
            if (!optionList) {
                continue;
            }
            int close = matchingParen(tokens, i + 1);
            if (close < 0) {
                break;
            }
            List<Token> inner = tokens.subList(i + 2, close);
            for (int j = 0; j < inner.size(); j++) {
                Token key = inner.get(j);
                if (key.type() != TokenType.WORD && key.type() != TokenType.QUOTED_IDENTIFIER) {
                    continue;
                }
                String name = (key.type() == TokenType.WORD
                        ? key.text() : key.identifier()).toLowerCase(Locale.ROOT);
                int valueIndex = j + 1;
                if (valueIndex < inner.size() && inner.get(valueIndex).type() == TokenType.OPERATOR
                        && inner.get(valueIndex).text().equals("=")) {
                    valueIndex++;
                }
                Token value = valueIndex < inner.size() ? inner.get(valueIndex) : null;
                boolean falseValue = isFalseValue(value);
                boolean noneValue = isNoneValue(value);
                switch (name) {
                    case "connect" -> connectFalse |= falseValue;
                    case "create_slot" -> createSlotFalse |= falseValue;
                    case "slot_name" -> {
                        slotNamePresent = true;
                        slotNameNone |= noneValue;
                    }
                    case "refresh" -> refreshFalse |= falseValue;
                    default -> {
                    }
                }
                j = valueIndex;
            }
            i = close;
        }
        return new Options(connectFalse, createSlotFalse, slotNameNone, slotNamePresent, refreshFalse);
    }

    private static boolean isFalseValue(Token value) {
        if (value == null) {
            return false;
        }
        if (value.matchesKeyword("FALSE") || value.matchesKeyword("OFF")
                || value.matchesKeyword("NO")
                || (value.type() == TokenType.NUMBER && value.text().equals("0"))) {
            return true;
        }
        String literal = SqlStringLiterals.literalValue(value);
        if (literal == null) {
            return false;
        }
        String normalized = literal.strip().toLowerCase(Locale.ROOT);
        return normalized.equals("false") || normalized.equals("off")
                || normalized.equals("no") || normalized.equals("0");
    }

    private static boolean isNoneValue(Token value) {
        if (value == null) {
            return false;
        }
        if (value.matchesKeyword("NONE")) {
            return true;
        }
        String literal = SqlStringLiterals.literalValue(value);
        return literal != null && literal.strip().equalsIgnoreCase("none");
    }

    private static boolean isPunctuation(Token token, String punctuation) {
        return token.type() == TokenType.PUNCTUATION && punctuation.equals(token.text());
    }

    private static boolean isFalseLiteral(Token token) {
        return token.matchesKeyword("FALSE")
                || token.matchesKeyword("OFF")
                || (token.type() == TokenType.NUMBER && token.text().equals("0"));
    }

    private static boolean isName(Token token) {
        return token.type() == TokenType.WORD || token.type() == TokenType.QUOTED_IDENTIFIER;
    }

    private static int matchingParen(List<Token> tokens, int open) {
        int depth = 0;
        for (int i = open; i < tokens.size(); i++) {
            if (isPunctuation(tokens.get(i), "(")) {
                depth++;
            } else if (isPunctuation(tokens.get(i), ")")) {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    /**
     * A statement family that cannot run inside a transaction block.
     */
    public enum Family {

        /**
         * {@code CREATE [UNIQUE] INDEX CONCURRENTLY}.
         */
        CREATE_INDEX_CONCURRENTLY,

        /**
         * {@code DROP INDEX CONCURRENTLY}.
         */
        DROP_INDEX_CONCURRENTLY,

        /**
         * Retained for source compatibility; PostgreSQL permits {@code REFRESH
         * MATERIALIZED VIEW CONCURRENTLY} inside a transaction, so the classifier
         * no longer returns this family.
         */
        @Deprecated
        REFRESH_MATERIALIZED_VIEW_CONCURRENTLY,

        /**
         * {@code REINDEX ... CONCURRENTLY}.
         */
        REINDEX_CONCURRENTLY,

        /**
         * {@code REINDEX DATABASE/SYSTEM/SCHEMA} without {@code CONCURRENTLY}.
         */
        REINDEX,

        /**
         * {@code ALTER TABLE ... DETACH PARTITION ... CONCURRENTLY}.
         */
        DETACH_PARTITION_CONCURRENTLY,

        /**
         * {@code CREATE DATABASE}.
         */
        CREATE_DATABASE,

        /**
         * {@code DROP DATABASE}.
         */
        DROP_DATABASE,

        /**
         * {@code CREATE TABLESPACE}.
         */
        CREATE_TABLESPACE,

        /**
         * {@code DROP TABLESPACE}.
         */
        DROP_TABLESPACE,

        /**
         * {@code ALTER SYSTEM}.
         */
        ALTER_SYSTEM,

        /**
         * {@code VACUUM}.
         */
        VACUUM,

        /**
         * {@code ALTER TYPE ... ADD VALUE}, forbidden before PostgreSQL 12.
         */
        ALTER_TYPE_ADD_VALUE,

        /**
         * {@code CLUSTER} without a table name.
         */
        CLUSTER,

        /**
         * {@code ALTER DATABASE ... SET TABLESPACE}.
         */
        ALTER_DATABASE_SET_TABLESPACE,

        /**
         * {@code CREATE SUBSCRIPTION} that creates a replication slot.
         */
        CREATE_SUBSCRIPTION,

        /**
         * {@code DROP SUBSCRIPTION} that is still associated with a slot.
         */
        DROP_SUBSCRIPTION,

        /**
         * {@code ALTER SUBSCRIPTION ... REFRESH PUBLICATION} or a publication
         * change with refresh enabled.
         */
        ALTER_SUBSCRIPTION_REFRESH_PUBLICATION,

        /**
         * {@code DISCARD ALL}.
         */
        DISCARD_ALL,

        /**
         * {@code COMMIT PREPARED}.
         */
        COMMIT_PREPARED,

        /**
         * {@code ROLLBACK PREPARED}.
         */
        ROLLBACK_PREPARED,

        /**
         * A configured {@code CALL} to a procedure that commits internally.
         */
        CALL_COMMITTING_PROCEDURE
    }

    private record Options(boolean connectFalse, boolean createSlotFalse,
                           boolean slotNameNone, boolean slotNamePresent, boolean refreshFalse) {
        private boolean isFalse(String option) {
            return switch (option) {
                case "connect" -> connectFalse;
                case "create_slot" -> createSlotFalse;
                case "refresh" -> refreshFalse;
                default -> false;
            };
        }

        private boolean isNone(String option) {
            return "slot_name".equals(option) && slotNameNone;
        }

        private boolean hasSlotName() {
            return slotNamePresent;
        }
    }

    /**
     * A classified statement.
     *
     * @param family    the transaction-forbidden family
     * @param statement the statement, with its source span
     */
    public record Classification(Family family, SqlStatement statement) {
    }
}
