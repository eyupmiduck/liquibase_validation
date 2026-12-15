package io.github.eyupmiduck.changelogvalidator.linter.rules;

import io.github.eyupmiduck.changelogvalidator.linter.SqlUnit;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.Token;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.TokenType;
import io.github.eyupmiduck.changelogvalidator.linter.lexer.TokenWords;
import io.github.eyupmiduck.changelogvalidator.linter.model.DoBodies;
import io.github.eyupmiduck.changelogvalidator.linter.sql.SqlStatement;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Finds {@code CREATE INDEX} and {@code DROP INDEX} statements that do not use
 * {@code CONCURRENTLY}, and the tables a set of SQL units creates.
 *
 * <p>This is a token-level heuristic, not a parser: it recognises the statement
 * phrases and the {@code ON <table>} / {@code CREATE TABLE <table>} names. The
 * names are normalised (unquoted identifiers fold to lower case, quoted
 * identifiers keep their case) so an index and the table it is created with can
 * be compared.
 *
 * <p>Each phrase is searched for anywhere in a statement's tokens, not only at
 * position zero: a unit whose SQL was not split into individual statements (for
 * example {@code splitStatements=false}) is one statement whose first token is
 * the first command, and a trailing {@code CREATE INDEX} must still be seen.
 */
final class ConcurrentIndexes {

    private ConcurrentIndexes() {
    }

    /**
     * Finds every {@code CREATE INDEX} / {@code DROP INDEX} statement without
     * {@code CONCURRENTLY} in {@code units}.
     *
     * @param units the SQL units to scan
     * @return the candidates, in statement order
     */
    static List<Candidate> find(List<SqlUnit> units) {
        List<Candidate> candidates = new ArrayList<>();
        for (SqlUnit unit : units) {
            for (SqlStatement statement : unit.statements()) {
                candidates.addAll(candidates(RuleSupport.nonTriviaWithin(unit.tokens(), statement), unit));
            }
            for (DoBodies.Body body : DoBodies.find(unit)) {
                candidates.addAll(candidates(body.tokens().stream().filter(token -> !token.isTrivia()).toList(),
                        unit));
            }
        }
        return List.copyOf(candidates);
    }

    /**
     * Returns the normalised names of the tables created by {@code units}, so a
     * fresh-schema changeset can build its indexes without {@code CONCURRENTLY}.
     *
     * @param units the SQL units to scan
     * @return the table names
     */
    static Set<String> tablesCreatedIn(List<SqlUnit> units) {
        Set<String> tables = new HashSet<>();
        for (SqlUnit unit : units) {
            for (SqlStatement statement : unit.statements()) {
                createdTables(RuleSupport.nonTriviaWithin(unit.tokens(), statement), tables);
            }
            for (DoBodies.Body body : DoBodies.find(unit)) {
                List<Token> bodyTokens = body.tokens().stream()
                        .filter(token -> !token.isTrivia()).toList();
                createdTables(bodyTokens, tables);
                createdTables(RuleSupport.dynamicSqlTokens(bodyTokens), tables);
            }
        }
        return tables;
    }

    private static void createdTables(List<Token> tokens, Set<String> tables) {
        for (int i = 0; i < tokens.size(); i++) {
            if (tokens.get(i).matchesKeyword("CREATE")) {
                String table = RuleSupport.createdFreshTableAt(tokens, i);
                if (table != null) {
                    tables.add(table);
                }
            }
        }
    }

    private static List<Candidate> candidates(List<Token> tokens, SqlUnit unit) {
        List<Candidate> result = new ArrayList<>();
        for (int i = 0; i < tokens.size(); i++) {
            if (tokens.get(i).matchesKeyword("CREATE")) {
                Candidate candidate = createIndex(tokens, i, unit);
                if (candidate != null) {
                    result.add(candidate);
                }
            } else if (tokens.get(i).matchesKeyword("DROP")) {
                Candidate candidate = dropIndex(tokens, i, unit);
                if (candidate != null) {
                    result.add(candidate);
                }
            } else if (tokens.get(i).matchesKeyword("ALTER")
                    && TokenWords.at(tokens, i + 1, "TABLE")) {
                alterTableConstraints(tokens, i, unit, result);
            }
        }
        return result;
    }

    private static void alterTableConstraints(List<Token> tokens, int alter, SqlUnit unit,
                                              List<Candidate> result) {
        int cursor = alter + 2;
        if (TokenWords.at(tokens, cursor, "IF") && TokenWords.at(tokens, cursor + 1, "EXISTS")) {
            cursor += 2;
        }
        if (TokenWords.at(tokens, cursor, "ONLY")) {
            cursor++;
        }
        String table = RuleSupport.qualifiedName(tokens, cursor);
        if (table == null) {
            return;
        }
        int end = commandEnd(tokens, cursor);
        int depth = 0;
        for (int i = cursor + 1; i < end; i++) {
            Token token = tokens.get(i);
            if (token.type() == TokenType.PUNCTUATION) {
                if (token.text().equals("(")) {
                    depth++;
                } else if (token.text().equals(")")) {
                    if (depth > 0) {
                        depth--;
                    }
                }
            }
            if (depth != 0 || !token.matchesKeyword("ADD")) {
                continue;
            }
            int clause = i + 1;
            if (TokenWords.at(tokens, clause, "CONSTRAINT")) {
                clause++;
                if (clause < end && RuleSupport.identifier(tokens.get(clause)) != null) {
                    clause++;
                }
            } else if (clause < end && RuleSupport.identifier(tokens.get(clause)) != null
                    && (TokenWords.at(tokens, clause + 1, "UNIQUE")
                    || TokenWords.at(tokens, clause + 1, "PRIMARY"))) {
                clause++;
            }
            int clauseEnd = constraintClauseEnd(tokens, clause, end);
            boolean unique = clause < end && TokenWords.at(tokens, clause, "UNIQUE");
            boolean primary = clause + 1 < end && TokenWords.at(tokens, clause, "PRIMARY")
                    && TokenWords.at(tokens, clause + 1, "KEY");
            if (!unique && !primary) {
                boolean[] columnConstraint = topLevelUniqueOrPrimary(tokens, clause, clauseEnd);
                unique = columnConstraint[0];
                primary = columnConstraint[1];
            }
            if (!unique && !primary) {
                i = clauseEnd - 1;
                continue;
            }
            boolean usingIndex = false;
            int clauseDepth = 0;
            for (int j = clause; j < clauseEnd; j++) {
                Token current = tokens.get(j);
                if (isPunctuation(current, "(")) {
                    clauseDepth++;
                } else if (isPunctuation(current, ")")) {
                    if (clauseDepth > 0) {
                        clauseDepth--;
                    }
                }
                if (clauseDepth == 0 && current.matchesKeyword("USING")
                        && j + 2 < clauseEnd
                        && tokens.get(j + 1).matchesKeyword("INDEX")
                        && RuleSupport.identifier(tokens.get(j + 2)) != null
                        && !tokens.get(j + 2).matchesKeyword("TABLESPACE")) {
                    usingIndex = true;
                    break;
                }
            }
            if (!usingIndex) {
                result.add(new Candidate(primary ? Kind.ADD_PRIMARY_KEY : Kind.ADD_UNIQUE,
                        table, unit, token));
            }
            i = clauseEnd - 1;
        }
    }

    private static boolean[] topLevelUniqueOrPrimary(List<Token> tokens, int from, int end) {
        boolean unique = false;
        boolean primary = false;
        int depth = 0;
        for (int i = from; i < end; i++) {
            Token token = tokens.get(i);
            if (isPunctuation(token, "(")) {
                depth++;
            } else if (isPunctuation(token, ")")) {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0) {
                if (token.matchesKeyword("UNIQUE")) {
                    unique = true;
                } else if (token.matchesKeyword("PRIMARY") && i + 1 < end
                        && tokens.get(i + 1).matchesKeyword("KEY")) {
                    primary = true;
                }
            }
        }
        return new boolean[]{unique, primary};
    }

    private static int constraintClauseEnd(List<Token> tokens, int from, int end) {
        int depth = 0;
        for (int i = from; i < end; i++) {
            Token token = tokens.get(i);
            if (token.type() == TokenType.PUNCTUATION) {
                if (token.text().equals("(")) {
                    depth++;
                } else if (token.text().equals(")")) {
                    if (depth > 0) {
                        depth--;
                    }
                } else if (depth == 0 && token.text().equals(",")) {
                    return i;
                }
            }
            if (depth == 0 && i > from && token.matchesKeyword("ADD")) {
                return i;
            }
        }
        return end;
    }

    private static int commandEnd(List<Token> tokens, int from) {
        int depth = 0;
        for (int i = from; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (token.type() == TokenType.PUNCTUATION) {
                if (token.text().equals("(")) {
                    depth++;
                } else if (token.text().equals(")")) {
                    if (depth > 0) {
                        depth--;
                    }
                } else if (depth == 0 && token.text().equals(";")) {
                    return i;
                }
            }
            if (depth == 0 && i > from && token.matchesKeyword("ALTER")
                    && TokenWords.at(tokens, i + 1, "TABLE")) {
                return i;
            }
        }
        return tokens.size();
    }

    private static boolean isPunctuation(Token token, String punctuation) {
        return token.type() == TokenType.PUNCTUATION && punctuation.equals(token.text());
    }

    private static Candidate createIndex(List<Token> tokens, int start, SqlUnit unit) {
        int index = start + 1;
        if (index < tokens.size() && tokens.get(index).matchesKeyword("UNIQUE")) {
            index++;
        }
        if (index >= tokens.size() || !tokens.get(index).matchesKeyword("INDEX")) {
            return null;
        }
        // CONCURRENTLY, when present, immediately follows INDEX.
        if (index + 1 < tokens.size() && tokens.get(index + 1).matchesKeyword("CONCURRENTLY")) {
            return null;
        }
        int on = TokenWords.indexOf(tokens, "ON", index + 1);
        if (on < 0) {
            return null;
        }
        int nameStart = on + 1;
        if (nameStart < tokens.size() && tokens.get(nameStart).matchesKeyword("ONLY")) {
            nameStart++;
        }
        String table = RuleSupport.qualifiedName(tokens, nameStart);
        if (table == null) {
            return null;
        }
        return new Candidate(Kind.CREATE, table, unit, tokens.get(start));
    }

    private static Candidate dropIndex(List<Token> tokens, int start, SqlUnit unit) {
        if (start + 1 >= tokens.size() || !tokens.get(start + 1).matchesKeyword("INDEX")) {
            return null;
        }
        if (start + 2 < tokens.size() && tokens.get(start + 2).matchesKeyword("CONCURRENTLY")) {
            return null;
        }
        return new Candidate(Kind.DROP, null, unit, tokens.get(start));
    }

    /**
     * The index command.
     */
    enum Kind {

        /**
         * {@code CREATE [UNIQUE] INDEX}.
         */
        CREATE,

        /**
         * {@code DROP INDEX}.
         */
        DROP,

        /**
         * {@code ALTER TABLE ... ADD UNIQUE} without {@code USING INDEX}.
         */
        ADD_UNIQUE,

        /**
         * {@code ALTER TABLE ... ADD PRIMARY KEY} without {@code USING INDEX}.
         */
        ADD_PRIMARY_KEY
    }

    /**
     * A non-concurrent index statement.
     *
     * @param kind  the command
     * @param table the normalised indexed table for index-creating candidates, otherwise null
     * @param unit  the SQL unit the statement is in
     * @param token the phrase's first token, for the location
     */
    record Candidate(Kind kind, String table, SqlUnit unit, Token token) {
    }
}
