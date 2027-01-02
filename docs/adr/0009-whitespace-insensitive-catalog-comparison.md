# ADR 0009: Ignore formatting-only SQL differences in CatalogSnapshot comparisons

- **Status:** Accepted
- **Date:** 2027-01-01
- **Bead:** lv-99m.1 (epic lv-99m, tracked in `liquibase_validation`)

## Context

Liquibase computes SQL change checksums from whitespace-normalised text. A
formatting-only edit to a `runOnChange` routine therefore keeps the same
checksum: an upgraded database keeps the released routine body while a
from-scratch build installs the formatted body. `CatalogSnapshot` used exact
string comparison on the JSON documents captured with `pg_get_functiondef`, so
the formatting drift was reported as a schema difference even though the
upgraded schema was semantically identical.

This was observed on `dml_utils` `coordinate_migration_chunks.sql`, where an
indentation change made `BaselineUpgradeTest` fail in
`function/dml_utils_lib.coordinate_migration_chunks(...)` while only whitespace
differed. A schema-equivalence check must compare SQL definitions by lexical
meaning, not source formatting, without hiding semantic, literal or
token-boundary changes.

## Decision

### Placement and API

Normalisation happens at **compare time**, only for documents whose raw JSON
strings differ:

- `CatalogSnapshot.capture`, `dump` and `Report.Change` keep the exact raw
  PostgreSQL output, preserving diagnostic fidelity and the raw dump tree under
  `target/catalog-snapshot`.
- `CatalogSnapshot.compare(Map<String, String>, Map<String, String>)` and every
  public type/signature stay unchanged. No public API, dependency or Liquibase
  extension is added.
- A package-private dependency-free JSON reader (`CatalogDocument`) parses the
  two raw documents, normalises the explicitly selected SQL-definition fields,
  and compares the resulting value trees. A compact JSON document and its pretty
  form with the same parsed values compare equal; normal cases take the raw
  equality fast path before parsing.

### Scope: which fields are SQL definitions

Only these JSON fields are normalised; names, owners, comments, ACLs, settings,
types and all other fields stay exact:

| Catalog kind                          | Normalised fields                                                      |
|---------------------------------------|------------------------------------------------------------------------|
| `relation`                            | `view_definition` (array of lines), `partition_key`, `partition_bound` |
| `column`                              | `default`                                                              |
| `constraint`                          | `definition`                                                           |
| `index`                               | `definition`                                                           |
| `domain`                              | `default`, `constraints[].definition`                                  |
| `function` (functions and procedures) | `definition` (language-aware, below)                                   |
| `trigger`                             | `definition`                                                           |
| `policy`                              | `using`, `check`                                                       |

The explicit list mirrors the fields produced by `pg_get_*` definition
functions in `CatalogSnapshot`'s capture queries. Non-SQL fields are compared
verbatim; JSON object key order is not significant.

### Token equivalence

A SQL field is tokenised with the existing PostgreSQL `SqlLexer` and compared
as a sequence of tokens:

- `WHITESPACE` tokens (spaces, tabs, newlines, form feeds, vertical tabs and a
  leading BOM) are ignored.
- Every remaining token keeps its lexical kind and exact text: words, numbers,
  operators, punctuation, standard/E/dollar string literals (including all
  whitespace inside them), quoted identifiers and parameters. No case folding
  or literal decoding is applied.
- Token boundaries are preserved by comparing the token sequence, never by
  concatenating text. `- -` is two operators while `--` is a comment; `/ *` is
  two operators while `/*` starts a block comment; `a b` is two words while
  `ab` is one; `1 2` is two numbers while `12` is one.
- **Comments are content, not whitespace.** Line comments (including a
  Liquibase directive token, which is treated as a line comment for comparison)
  and block comments keep their kind and their non-whitespace text, but
  whitespace *inside* a comment token is ignored. Reflowing `-- a b` to `--ab`
  or `/* a\n b */` to `/*ab*/` is formatting; changing `-- a` to `-- b` or
  converting a line comment to a block comment is still a difference.
- The PL/pgSQL range separator `..` is one punctuation token, so spacing around
  it (`1..10` vs `1 .. 10`) does not change adjacent numeric tokens. The
  PostgreSQL backtick operator character is part of an operator token.

### Routine languages and bodies

`pg_get_functiondef` wraps a string or PL/pgSQL body in a dollar-quoted literal (`AS $function$...$function$` or
`AS $procedure$...$procedure$`). For the
SQL-family languages `sql` and `plpgsql`:

- The outer `CREATE OR REPLACE FUNCTION`/`PROCEDURE` statement is tokenised as
  SQL, and the `AS` body literal is decoded and re-lexed with the existing
  `SqlStringLiterals.tokens(Token)` helper (the same helper used by
  `RoutineBodies`), then normalised with the same token rules.
- Nested string literals inside the body stay opaque exact tokens: whitespace
  inside a PL/pgSQL `RETURN 'a b'` or a nested `$q$...$q$` literal is
  significant.
- SQL-standard bodies (`BEGIN ATOMIC ... END`) and `RETURN expression` bodies
  are emitted by `pg_get_functiondef` as SQL tokens rather than a string literal,
  so the outer lexer already covers them; their string literals remain exact.
- For every other language (for example `plpython3u`, `plperl`, `c`, `internal`),
  only the outer routine statement's whitespace is normalised. The `AS` string
  literal or literals are kept verbatim, so indentation in a non-SQL body is
  significant. The `language` field itself is compared exactly, so a language
  change is always reported.

### Malformed input and fail-closed behavior

- A malformed JSON document (including duplicate object keys, non-ASCII
  hexadecimal digits in unicode escapes, or nesting beyond the parser's depth
  bound) cannot be normalised: two differing malformed documents are reported as
  changed. Two byte-identical documents still compare equal through the raw fast
  path.
- An `SqlLexer` `ERROR` token anywhere in the outer SQL or re-lexed body, a
  malformed body string literal, or an unexpected JSON shape for a normalised
  field leaves that field raw. Differing raw text is therefore still reported
  changed; malformed SQL never produces a false equivalence.
- A lexer error or malformed JSON on one side and a normally formatted document
  on the other remains changed because the normalised and raw values do not
  compare equal.

### Dumps and failure reports

Captures are dumped raw under `target/catalog-snapshot/{fresh,upgrade}`. A
formatting-only difference that the comparison accepts can therefore still show
up in `diff -r` of the two dump trees; the dump is the stored text for diagnosis,
while `CatalogSnapshot.compare`/`Report` is the equivalence verdict. When a
semantic difference is reported, `Report.Change` still shows the raw
from-scratch and upgraded documents.

### Test matrix

| Level                      | Test                                                                                       | Positive / negative cases                                                                                                                                                                                                                                                                                                                                          |
|----------------------------|--------------------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| JSON reader unit           | `CatalogDocumentTest`                                                                      | parses objects, arrays, all value kinds and string escapes; keeps value kinds distinct; rejects malformed JSON, duplicate keys, excessive nesting, non-ASCII unicode-escape digits and null input                                                                                                                                                                    |
| Comparison unit            | `CatalogSnapshotNormalizationTest`                                                         | ignores PL/pgSQL (including `..` range spacing), SQL dollar/single-quoted, `BEGIN ATOMIC` and `RETURN` formatting, backtick operators and comment whitespace; normalises all table fields; normalises non-SQL outer statement while preserving its body literal                                                                                                        |
| Comparison unit (negative) | `CatalogSnapshotNormalizationTest`                                                         | reports semantic token changes, string/quoted-identifier/nested-dollar-literal whitespace changes, `- -` vs `--`, `/ *` vs `/*`, adjacent word/number boundary changes, comment content/kind changes, non-SQL body formatting changes, non-SQL field changes, lexer errors, malformed JSON and unexpected field shapes; preserves raw documents in `Report.Change` |
| Live PostgreSQL            | `CatalogSnapshotTest`                                                                      | PL/pgSQL function and procedure reformat compare equivalent while raw `$function$`/`$procedure$` definitions differ; two databases with formatting-only routine drift compare equivalent; semantic routine, literal whitespace and view-definition changes are reported                                                                                            |
| Upgrade fixture            | `UpgradeTestBaseTest.FormattingOnlyUpgrade`                                                | previous-release jar and current classpath changelog differ only by routine formatting; Liquibase skips the whitespace-only `runOnChange` edit and the catalog comparison passes                                                                                                                                                                                   |
| Existing contracts         | `CatalogSnapshotCompareTest`, `CatalogSnapshotDumpTest`, upgrade/round-trip/re-apply tests | missing/unexpected objects, overloads, raw dumps and genuine schema differences remain covered                                                                                                                                                                                                                                                                     |

## Alternatives considered

- **Strip all whitespace bytes before comparison (mirroring Liquibase's
  `NormalizingStream`).** Rejected: it hides whitespace inside string literals
  and can merge token boundaries such as `- -` into `--`.
- **Canonicalise at capture time.** Rejected: it would lose the raw stored
  definition in dumps and failure reports. Compare-time normalisation keeps the
  documented public `Map<String, String>` contract and diagnostic fidelity.
- **Change Liquibase checksums so whitespace-only edits redeploy.** Rejected:
  Liquibase has no supported 5.x setting for this and a custom extension is
  disproportionate; semantic edits still redeploy normally.
- **Add a JSON runtime dependency.** Rejected: a small internal reader covers
  the fixed `jsonb_pretty` document shape without changing the dependency set.
- **Ignore comments entirely or strip all body text for non-SQL languages.**
  Rejected: comment text is content and PL/Python and other languages treat
  indentation as syntax; only comment whitespace is ignored and non-SQL body
  literals remain verbatim.
- **Normalise SQL case/keywords or parse a full SQL AST.** Rejected: the
  problem is whitespace only, and a full parser is unnecessary; preserving token
  text also keeps literal and identifier semantics exact.

## Consequences

Positive:

- Formatting-only edits to released `runOnChange` routines no longer fail the
  upgrade and round-trip catalog comparisons.
- Real SQL, literal, quoted-identifier, comment-content, token-boundary and
  non-SQL body changes still fail.
- Raw captures, dumps, reports and the public API remain unchanged, and no
  runtime dependency is added.

Limits:

- Only the explicit SQL-definition fields listed above are normalised; a
  formatting difference in another JSON field is still reported.
- SQL is compared by tokens, not parsed or evaluated; a semantically
  equivalent rewrite with different tokens (for example extra parentheses or a
  reordered expression) is still reported.
- Formatting inside non-SQL routine languages is not ignored, and SQL lexer
  errors deliberately fail closed rather than guessing.
- The raw dump trees can contain formatting-only differences even when the
  comparison passes; use `Report`/the test verdict for equivalence and the dump
  tree for inspection.

## References

- Beads: `lv-99m`, `lv-99m.1` (this decision), `lv-99m.2`–`lv-99m.5`.
- [ADR 0008](0008-catalog-snapshot-scope.md) — CatalogSnapshot scope and gaps.
- [ADR 0005](0005-previous-release-upgrade-test.md) — previous-release upgrade
  test and from-scratch catalog comparison.
- Liquibase whitespace-normalised SQL checksum behavior that causes the drift.
