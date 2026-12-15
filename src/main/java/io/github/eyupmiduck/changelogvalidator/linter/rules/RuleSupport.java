package io.github.eyupmiduck.changelogvalidator.linter.rules;

import io.github.eyupmiduck.changelogvalidator.linter.SqlUnit;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.SqlStringLiterals;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.Token;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.TokenType;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.TokenWords;
import io.github.eyupmiduck.changelogvalidator.linter.model.ChangeSet;
import io.github.eyupmiduck.changelogvalidator.linter.model.RoutineBodies;
import io.github.eyupmiduck.changelogvalidator.linter.model.SqlModification;
import io.github.eyupmiduck.changelogvalidator.linter.model.SqlSource;
import io.github.eyupmiduck.changelogvalidator.linter.sql.SqlStatement;
import io.github.eyupmiduck.changelogvalidator.linter.sql.TransactionForbiddenClassifier.Family;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Shared helpers for the rules: token selection within a statement, qualified
 * identifiers, and the display name of a transaction-forbidden family.
 *
 * <p>The family display string is the public {@code statement} key a whitelist
 * entry matches on, so it is defined once here rather than copied into each rule
 * that reports a family.
 */
final class RuleSupport {

    private RuleSupport() {
    }

    /**
     * Returns whether a changeset's {@code dbms} filter can run on PostgreSQL.
     * An unset filter, {@code all}, and a list that includes PostgreSQL qualify;
     * a filter that names only another database does not.
     *
     * @param changeSet the changeset
     * @return {@code true} when the changeset can run on PostgreSQL
     */
    static boolean appliesToPostgres(ChangeSet changeSet) {
        return SqlModification.appliesToPostgres(changeSet.dbms());
    }

    /**
     * Returns whether a SQL source's {@code dbms} filter can run on PostgreSQL.
     *
     * @param unit the SQL unit
     * @return {@code true} when the source can run on PostgreSQL
     */
    static boolean appliesToPostgres(SqlUnit unit) {
        return SqlModification.appliesToPostgres(unit.source().dbms());
    }

    /**
     * Returns the SQL units whose source-level {@code dbms} filter can run on
     * PostgreSQL, preserving order.
     *
     * @param units the units
     * @return the applicable units
     */
    static List<SqlUnit> applicableToPostgres(List<SqlUnit> units) {
        return units.stream().filter(RuleSupport::appliesToPostgres).toList();
    }

    /**
     * Returns whether a changeset has SQL that can run on PostgreSQL. A
     * changeset with no SQL sources (for example one using only structured change
     * types) is considered relevant, so rules that require a rollback still see
     * it.
     *
     * @param changeSet the changeset
     * @return {@code true} when the changeset has no sources or at least one
     * PostgreSQL-applicable source
     */
    static boolean hasPostgresSource(ChangeSet changeSet) {
        List<SqlSource> sources = new ArrayList<>(changeSet.sqlSources());
        sources.addAll(changeSet.rollbackSources());
        return sources.isEmpty() || sources.stream()
                .anyMatch(source -> SqlModification.appliesToPostgres(source.dbms()));
    }

    /**
     * Returns the normalized text of an identifier token: an unquoted word folds
     * to lower case, a quoted identifier keeps its case (doubled quotes are
     * unescaped). Returns {@code null} for a token that is not an identifier.
     *
     * @param token the token
     * @return the normalized identifier, or null
     */
    static String identifier(Token token) {
        return switch (token.type()) {
            case WORD -> token.text().toLowerCase(Locale.ROOT);
            case QUOTED_IDENTIFIER -> token.identifier();
            default -> null;
        };
    }

    /**
     * Returns whether the token is a {@code .} punctuation.
     *
     * @param token the token
     * @return {@code true} for a dot
     */
    static boolean isDot(Token token) {
        return token.type() == TokenType.PUNCTUATION && token.text().equals(".");
    }

    /**
     * Returns the routine bodies a rule should inspect in {@code unit}. A
     * routine source keeps the bare-body fallback for a hand-written body
     * fragment; an inline or file SQL unit only contributes recognised
     * {@code CREATE FUNCTION}/{@code CREATE PROCEDURE} declarations, never a
     * bare-body scan of unrelated SQL.
     *
     * @param unit the SQL unit
     * @return the routine bodies to inspect
     */
    static List<RoutineBodies.Body> routineBodies(SqlUnit unit) {
        List<RoutineBodies.Body> bodies = RoutineBodies.find(List.of(unit));
        if (unit.source().kind() == SqlSource.Kind.ROUTINE_BODY) {
            return bodies;
        }
        return bodies.stream()
                .filter(body -> body.kind() != RoutineBodies.Kind.UNKNOWN)
                .toList();
    }

    /**
     * Returns whether {@code unit} contains a top-level
     * {@code CREATE [OR REPLACE] FUNCTION}/{@code PROCEDURE} statement.
     *
     * @param unit the SQL unit
     * @return {@code true} when a routine declaration is present
     */
    static boolean containsRoutineDeclaration(SqlUnit unit) {
        for (SqlStatement statement : unit.commands()) {
            List<Token> tokens = nonTriviaWithin(unit.tokens(), statement);
            if (isRoutineDeclaration(tokens)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns whether a statement is a {@code CREATE [OR REPLACE] FUNCTION} or
     * {@code CREATE [OR REPLACE] PROCEDURE} declaration.
     *
     * @param tokens the statement's non-trivia tokens
     * @return {@code true} for a routine declaration
     */
    static boolean isRoutineDeclaration(List<Token> tokens) {
        if (!TokenWords.at(tokens, 0, "CREATE")) {
            return false;
        }
        int cursor = 1;
        if (TokenWords.at(tokens, cursor, "OR") && TokenWords.at(tokens, cursor + 1, "REPLACE")) {
            cursor += 2;
        }
        return TokenWords.at(tokens, cursor, "FUNCTION")
                || TokenWords.at(tokens, cursor, "PROCEDURE");
    }

    /**
     * Returns whether a statement belongs to a stored routine's definition:
     * creating, altering or commenting on a function or procedure. A routine
     * changeset may contain these statements without becoming irreversible DDL,
     * but any other top-level statement makes the exemption inapplicable.
     *
     * @param tokens the statement's non-trivia tokens
     * @return {@code true} for a routine definition or metadata statement
     */
    static boolean isRoutineDefinitionStatement(List<Token> tokens) {
        if (isRoutineDeclaration(tokens)) {
            return true;
        }
        if ((TokenWords.at(tokens, 0, "ALTER") || TokenWords.at(tokens, 0, "COMMENT"))
                && (!TokenWords.at(tokens, 0, "COMMENT")
                || TokenWords.at(tokens, 1, "ON"))) {
            int cursor = TokenWords.at(tokens, 0, "COMMENT") ? 2 : 1;
            return TokenWords.at(tokens, cursor, "FUNCTION")
                    || TokenWords.at(tokens, cursor, "PROCEDURE");
        }
        return false;
    }

    /**
     * Returns whether the token stream contains an {@code ALTER TABLE} phrase at
     * any position. An unsplit command can hold several commands, so a rule that
     * only inspects the first tokens would miss a later {@code ALTER TABLE}.
     */
    static boolean containsAlterTablePhrase(List<Token> tokens) {
        for (int i = 0; i + 1 < tokens.size(); i++) {
            if (tokens.get(i).matchesKeyword("ALTER") && tokens.get(i + 1).matchesKeyword("TABLE")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns whether {@code candidate} and {@code table} denote the same table
     * under the shared policy: an exact match, or equal simple names when at
     * least one side is unqualified.
     *
     * @param candidate a known or created table name
     * @param table     the table to compare
     * @return {@code true} when they denote the same table
     */
    static boolean sameTable(String candidate, String table) {
        if (candidate.equals(table)) {
            return true;
        }
        if (isQualified(table) && isQualified(candidate)) {
            return false;
        }
        return simpleName(candidate).equals(simpleName(table));
    }

    /**
     * Returns whether {@code table} is one of {@code tables}, comparing the final
     * name segment so a schema-qualified and an unqualified reference to the same
     * table match. Two different schema-qualified names never match, even when
     * their final segments are equal.
     *
     * @param tables the created table names
     * @param table  the table to look for
     * @return {@code true} when the table is present
     */
    static boolean containsTable(Set<String> tables, String table) {
        for (String candidate : tables) {
            if (sameTable(candidate, table)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isQualified(String name) {
        return name.lastIndexOf('.') >= 0;
    }

    private static String simpleName(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? name : name.substring(dot + 1);
    }

    /**
     * Returns whether the token is one of the {@code CREATE} modifiers that can
     * precede {@code TABLE}: {@code UNLOGGED}, {@code TEMPORARY}/{@code TEMP},
     * {@code GLOBAL} or {@code LOCAL}.
     *
     * @param token the token
     * @return {@code true} for a {@code CREATE TABLE} modifier
     */
    static boolean isCreateModifier(Token token) {
        return token.matchesKeyword("UNLOGGED")
                || token.matchesKeyword("TEMPORARY")
                || token.matchesKeyword("TEMP")
                || token.matchesKeyword("GLOBAL")
                || token.matchesKeyword("LOCAL");
    }

    /**
     * Returns the index of the table name in a {@code CREATE [modifier] TABLE}
     * statement that starts at {@code create}, or {@code -1} when the tokens do
     * not name a table (for example a {@code CREATE INDEX}).
     *
     * @param tokens the statement's tokens
     * @param create the index of the {@code CREATE} keyword
     * @return the index of the table name, or -1
     */
    static int createdTableNameIndex(List<Token> tokens, int create) {
        int table = create + 1;
        while (table < tokens.size() && isCreateModifier(tokens.get(table))) {
            table++;
        }
        if (!TokenWords.at(tokens, table, "TABLE")) {
            return -1;
        }
        int name = table + 1;
        if (TokenWords.at(tokens, name, "IF") && TokenWords.at(tokens, name + 1, "NOT")
                && TokenWords.at(tokens, name + 2, "EXISTS")) {
            name += 3;
        }
        return name;
    }

    /**
     * Returns the normalized table name created by a {@code CREATE [modifier]
     * TABLE} statement that starts at {@code create}, or {@code null}.
     *
     * @param tokens the statement's tokens
     * @param create the index of the {@code CREATE} keyword
     * @return the normalized table name, or null
     */
    static String createdTableAt(List<Token> tokens, int create) {
        int name = createdTableNameIndex(tokens, create);
        return name < 0 ? null : qualifiedName(tokens, name);
    }

    /**
     * Returns the normalized table name created by a statement that is
     * guaranteed to create a fresh table, excluding {@code IF NOT EXISTS}
     * because it may be a no-op on an existing table. Lock-safety exemptions use
     * this freshness test, while name-based dependency rules use
     * {@link #createdTableAt}.
     *
     * @param tokens the statement's tokens
     * @param create the index of the {@code CREATE} keyword
     * @return the normalized fresh table name, or null
     */
    static String createdFreshTableAt(List<Token> tokens, int create) {
        int table = create + 1;
        while (table < tokens.size() && isCreateModifier(tokens.get(table))) {
            table++;
        }
        if (!TokenWords.at(tokens, table, "TABLE")) {
            return null;
        }
        int name = table + 1;
        if (TokenWords.at(tokens, name, "IF") && TokenWords.at(tokens, name + 1, "NOT")
                && TokenWords.at(tokens, name + 2, "EXISTS")) {
            return null;
        }
        return qualifiedName(tokens, name);
    }

    /**
     * Returns tokens decoded from string literals that appear in an
     * {@code EXECUTE} statement, so rules can inspect simple dynamic SQL in a
     * routine or DO body. Literals outside an {@code EXECUTE} are ignored.
     *
     * @param tokens the body tokens, in order
     * @return the decoded non-trivia tokens, in order
     */
    static List<Token> dynamicSqlTokens(List<Token> tokens) {
        List<Token> decoded = new ArrayList<>();
        boolean inExecute = false;
        int parenDepth = 0;
        for (Token token : tokens) {
            if (token.isTrivia()) {
                continue;
            }
            if (inExecute && isPunctuation(token, ";") && parenDepth == 0) {
                inExecute = false;
            }
            if (!inExecute && token.matchesKeyword("EXECUTE")) {
                inExecute = true;
            }
            if (inExecute && token.isStringLiteral()) {
                List<Token> literalTokens = SqlStringLiterals.tokens(token);
                if (literalTokens != null) {
                    for (Token literalToken : literalTokens) {
                        if (!literalToken.isTrivia()) {
                            decoded.add(literalToken);
                        }
                    }
                }
            }
            if (isPunctuation(token, "(")) {
                parenDepth++;
            } else if (isPunctuation(token, ")") && parenDepth > 0) {
                parenDepth--;
            }
        }
        return List.copyOf(decoded);
    }

    static boolean isPunctuation(Token token, String punctuation) {
        return token.type() == TokenType.PUNCTUATION && punctuation.equals(token.text());
    }

    /**
     * Returns the dot-separated qualified name starting at {@code start}, or
     * {@code null} when that token is not an identifier. Only identifiers joined
     * by dots are consumed, so following keywords are not appended to the name.
     *
     * @param tokens the tokens
     * @param start  the index of the first identifier; may be negative
     * @return the normalized qualified name, or null when {@code start} is out
     * of range or does not point at an identifier
     */
    static String qualifiedName(List<Token> tokens, int start) {
        if (start < 0 || start >= tokens.size()) {
            return null;
        }
        String first = identifier(tokens.get(start));
        if (first == null) {
            return null;
        }
        StringBuilder name = new StringBuilder(first);
        int i = start + 1;
        while (i + 1 < tokens.size() && isDot(tokens.get(i))) {
            String next = identifier(tokens.get(i + 1));
            if (next == null) {
                break;
            }
            name.append('.').append(next);
            i += 2;
        }
        return name.toString();
    }

    /**
     * Returns the non-trivia tokens within a statement's span.
     *
     * @param tokens    the SQL's tokens
     * @param statement the statement
     * @return the non-trivia tokens in the span, in order
     */
    static List<Token> nonTriviaWithin(List<Token> tokens, SqlStatement statement) {
        return TokenWords.within(tokens, statement.startOffset(), statement.endOffset());
    }

    /**
     * Returns the first token within a statement's span, for a finding location.
     * The search is bounded by {@code statement.endOffset()}; a statement with no
     * token in its span falls back to the unit's first non-trivia token rather
     * than reading a later statement's token or pointing at leading whitespace.
     *
     * @param unit      the SQL unit
     * @param statement the statement
     * @return the first token in the span, or the unit's first non-trivia token
     * as a fallback
     * @throws IllegalStateException when the unit has no non-trivia token, so no
     *                               location can be produced
     */
    static Token firstToken(SqlUnit unit, SqlStatement statement) {
        for (Token token : unit.tokens()) {
            if (token.startOffset() >= statement.endOffset()) {
                break;
            }
            if (token.isTrivia()) {
                continue;
            }
            if (token.startOffset() >= statement.startOffset() && token.endOffset() <= statement.endOffset()) {
                return token;
            }
        }
        return unit.tokens().stream().filter(token -> !token.isTrivia()).findFirst()
                .orElseThrow(() -> new IllegalStateException("no token to report for the statement"));
    }

    /**
     * Returns the first unit with a command, for a finding location.
     *
     * @param units the SQL units
     * @return the first unit with a command
     * @throws IllegalStateException when no unit has a command
     */
    static SqlUnit firstUnit(List<SqlUnit> units) {
        return units.stream().filter(unit -> !unit.commands().isEmpty()).findFirst()
                .orElseThrow(() -> new IllegalStateException("no commands to report"));
    }

    /**
     * Returns the transaction-forbidden family's display name, the public
     * {@code statement} key a whitelist entry matches on.
     *
     * @param family the family
     * @return the display name
     */
    static String display(Family family) {
        return switch (family) {
            case CREATE_INDEX_CONCURRENTLY -> "CREATE INDEX CONCURRENTLY";
            case DROP_INDEX_CONCURRENTLY -> "DROP INDEX CONCURRENTLY";
            case REFRESH_MATERIALIZED_VIEW_CONCURRENTLY -> "REFRESH MATERIALIZED VIEW CONCURRENTLY";
            case REINDEX_CONCURRENTLY -> "REINDEX CONCURRENTLY";
            case REINDEX -> "REINDEX DATABASE/SYSTEM/SCHEMA";
            case DETACH_PARTITION_CONCURRENTLY -> "ALTER TABLE ... DETACH PARTITION CONCURRENTLY";
            case CREATE_DATABASE -> "CREATE DATABASE";
            case DROP_DATABASE -> "DROP DATABASE";
            case CREATE_TABLESPACE -> "CREATE TABLESPACE";
            case DROP_TABLESPACE -> "DROP TABLESPACE";
            case ALTER_SYSTEM -> "ALTER SYSTEM";
            case VACUUM -> "VACUUM";
            case ALTER_TYPE_ADD_VALUE -> "ALTER TYPE ... ADD VALUE";
            case CLUSTER -> "CLUSTER";
            case ALTER_DATABASE_SET_TABLESPACE -> "ALTER DATABASE ... SET TABLESPACE";
            case CREATE_SUBSCRIPTION -> "CREATE SUBSCRIPTION";
            case DROP_SUBSCRIPTION -> "DROP SUBSCRIPTION";
            case ALTER_SUBSCRIPTION_REFRESH_PUBLICATION -> "ALTER SUBSCRIPTION ... REFRESH PUBLICATION";
            case DISCARD_ALL -> "DISCARD ALL";
            case COMMIT_PREPARED -> "COMMIT PREPARED";
            case ROLLBACK_PREPARED -> "ROLLBACK PREPARED";
            case CALL_COMMITTING_PROCEDURE -> "CALL committing procedure";
        };
    }
}
