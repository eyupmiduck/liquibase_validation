package io.github.eyupmiduck.changelogvalidator.linter.rules;

import io.github.eyupmiduck.changelogvalidator.linter.Rule;
import io.github.eyupmiduck.changelogvalidator.linter.RuleContext;
import io.github.eyupmiduck.changelogvalidator.linter.Severity;
import io.github.eyupmiduck.changelogvalidator.linter.model.SqlSource;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link SqlLexErrorRule}: unclassifiable tokens anywhere in the
 * source, including inside a DO block or routine body, are reported as errors.
 */
class SqlLexErrorRuleTest {

    private static List<Rule.Violation> check(String sql) {
        return new SqlLexErrorRule().check(RuleTestSupport.forwardOnly(sql));
    }

    /**
     * An unterminated literal or comment is reported at its start token.
     */
    @Test
    void reportsUnterminatedInput() {
        List<Rule.Violation> violations = check("SELECT 'x;\nALTER TABLE t ADD COLUMN c int;");

        assertEquals(1, violations.size(), violations.toString());
        assertEquals("lex error", violations.getFirst().statement());
        assertEquals(1, violations.getFirst().line());
        assertEquals(8, violations.getFirst().column());

        assertEquals(1, check("SELECT 1; /* open").size());
    }

    /**
     * An unknown character is reported too, and clean SQL produces no finding.
     */
    @Test
    void reportsUnknownCharactersAndAcceptsCleanSql() {
        assertEquals(1, check("SELECT a { b FROM t;").size());
        assertTrue(check("SELECT 1;").isEmpty());
        assertTrue(check("SELECT '{' AS x;").isEmpty());
    }

    /**
     * A lexer error inside a DO block or routine body is found when the body is
     * re-lexed.
     */
    @Test
    void reportsErrorsInsideDoBlocksAndRoutineBodies() {
        assertEquals(1, check("DO $$ BEGIN SELECT 'unterminated; END $$;").size());
        assertEquals(1, check("CREATE FUNCTION f() RETURNS void AS $$ BEGIN SELECT 'x; END; $$"
                + " LANGUAGE plpgsql;").size());
    }

    /**
     * Another database's source is not checked, and the rule is an error and on
     * by default.
     */
    @Test
    void ignoresAnotherDatabaseAndIsAnErrorByDefault() {
        RuleContext context = new RuleContext(
                RuleTestSupport.changeSet(true, false, null, false),
                List.of(RuleTestSupport.unit("SELECT 'x", "oracle")),
                List.of());
        assertTrue(new SqlLexErrorRule().check(context).isEmpty());
        assertEquals(Severity.ERROR, new SqlLexErrorRule().defaultSeverity());
        assertTrue(new SqlLexErrorRule().enabledByDefault());
    }
}
