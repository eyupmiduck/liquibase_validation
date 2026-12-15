# Deep code review: liquibase_validation (2026-12-13)

This is a read-only review of `main` at `589631a`. The reviewers changed no
code, ran no build or test, started no container and fetched nothing.

liquibase_validation is the shared library that both consumers depend on.
dml_utils and ddl_utils both pin `liquibase-validation` 1.15.2. It ships two
things:

- the changelog linter: the lexer, splitter, model, rules, config, whitelist,
  reporters and CLI;
- the `tests` jar: `PostgresTestBase`, `CatalogSnapshot`, the contracts, and
  the upgrade support.

A defect here therefore surfaces as false confidence in both consumers. The
reviewers read the consumer repositories (read-only) to judge real impact, and
each finding names any consumer impact.

Five independent investigations traced the code by hand:

1. SQL lexing, statement splitting and changelog-model parsing (`LX-`). This
   one was compared against the Liquibase 5.0.4 sources.
2. linter rule semantics, configuration, whitelist and reporting (`RU-`)
3. correctness of the shared test harness and contracts (`HC-`)
4. security, supply chain, build/release and consumer compatibility (`SC-`)
5. test quality (`TQ-`)

When more than one investigation reported the same finding, it is merged below
and lists every original ID. For findings marked *spot-checked*, the
consolidator re-read the key code against the claim.

Every scenario is a **proposed** reproduction, not an observed result.
Several findings depend on PostgreSQL or Liquibase behaviour that was read
from documentation or source rather than run, and the confidence line says so.
For each finding, first turn the scenario into a failing test, then fix it.

## Conventions

- `M/` = `src/main/java/io/github/eyupmiduck/changelogvalidator/`
- `L/` = `M/linter/`
- `T/` = `src/test/java/io/github/eyupmiduck/changelogvalidator/`
- `H/` = `T/testing/` (the shipped `tests` jar)
- `DML/` = `/home/lee/git/dml_utils/dml_utils/`; `DDL/` = `/home/lee/git/ddl_utils/ddl_utils/`
- Severity:
    - **Critical**: a consumer can silently ship schema damage or a security hole in normal use, with the library
      reporting success.
    - **High**: a gate that consumers rely on passes something it is documented to reject, under plausible input; or a
      harness check that gives false confidence about a property the consumers depend on.
    - **Medium**: a false negative on a less common construct, a false positive that pushes teams to suppress a rule, a
      misconfiguration that turns into a silent pass, or a meaningful test or release-process gap.
    - **Low**: hardening, documentation, diagnostics or minor issues.
- Beads mapping: Critical → P0, High → P1, Medium → P2, Low → P3. `type` is
  `bug`, `task` (tests or tooling) or `chore` (docs, CI or release process).

## Summary

| ID     | Title                                                                                                                                                                                  | Severity | Beads type | Area                      | Also reported as          |
|--------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|----------|------------|---------------------------|---------------------------|
| LVR-01 | `RoutineSecurityContract` accepts a `SECURITY DEFINER` routine pinned to `search_path = pg_catalog` without `pg_temp`, using substring matches; dml_utils ships 22 such definers       | High     | bug        | Harness / Security        | HC-03                     |
| LVR-02 | `ChangelogRoundTripContract` compares only the fully rolled-back end state, so `DROP SCHEMA ... CASCADE` hides any broken rollback inside a managed schema                             | High     | bug        | Harness                   | HC-01, TQ-03 (part)       |
| LVR-03 | `CatalogSnapshot` ignores default privileges, type and column ACLs, RLS and replica identity, so round-trip and upgrade comparisons miss privilege drift                               | High     | bug        | Harness                   | HC-02                     |
| LVR-04 | `AuditColumnsCheck` accepts any BEFORE UPDATE row trigger; dml_utils' immutability triggers satisfy it with `set_updated_at` removed                                                   | High     | bug        | Harness                   | HC-04                     |
| LVR-05 | SQL inside `DO $$ ... $$` is invisible to every token rule, including the default `block-raw-alter-table`                                                                              | High     | bug        | Linter rules              | RU-02                     |
| LVR-06 | The routine-body exemption covers the whole `createProcedure` file, so top-level DDL in a routine file escapes `block-raw-alter-table`, the project rules and the rollback requirement | High     | bug        | Linter rules              | RU-03, TQ-08 (part)       |
| LVR-07 | Unrendered structured change types (`renameTable`, `dropTable`, `dropForeignKeyConstraint`, ...) bypass `block-raw-alter-table` and `require-if-exists-on-drop`                        | High     | bug        | Linter model              | RU-05                     |
| LVR-08 | The routine-body rules only inspect `createProcedure` sources; a routine created by `<sql>` or `<sqlFile>` gets no checks                                                              | High     | bug        | Linter rules              | RU-04                     |
| LVR-09 | With a `$$`/`$tag$` `endDelimiter`, every other statement has no tokens, so all statement-scoped rules skip it                                                                         | High     | bug        | Linter lexer/splitter     | LX-01                     |
| LVR-10 | A `<comment>` child of `<sql>` is concatenated into the SQL; its text defeats start-anchored rules and an apostrophe hides the whole source                                            | High     | bug        | Linter model              | LX-02                     |
| LVR-11 | `${property}` placeholders in changeset and source attributes are not expanded; `dbms="${db}"` makes every rule skip the changeset                                                     | High     | bug        | Linter model              | LX-03                     |
| LVR-12 | The production-safety rules default to warnings and the consumers gate on `--fail-on error`, so unsafe migrations pass `verify`; the whitelist headers claim the opposite              | Medium   | bug        | Linter config / consumers | RU-09                     |
| LVR-13 | A missing explicit `--config` file silently falls back to defaults, disabling every opt-in safety rule                                                                                 | Medium   | bug        | Linter config             | RU-11, TQ (cross-cutting) |
| LVR-14 | The CLI and `ChangelogLinterContract` lint a bare changeset list, so `project-unregistered-routine` never fires                                                                        | Medium   | bug        | Linter CLI / contract     | RU-01                     |
| LVR-15 | `ChangelogLinterContract` is never self-tested with a consumer config; its "gate can fail" tests hard-code the defaults                                                                | Medium   | task       | Test quality              | TQ-02                     |
| LVR-16 | A registry 404 or an empty release list silently skips the whole upgrade test; the comparison self-test compares two empty catalogs                                                    | Medium   | bug        | Harness / upgrade         | HC-06, TQ-04              |
| LVR-17 | `ChangelogReapplyContract` never re-executes `runOnChange` SQL, but the README says it proves re-runs are safe                                                                         | Medium   | bug        | Harness                   | HC-05                     |
| LVR-18 | `PrivilegeContract` checks only routine EXECUTE and allow-listed types; PUBLIC grants on schemas, tables and sequences, and non-EXECUTE rollback parity, are unchecked                 | Medium   | bug        | Harness / Security        | HC-07                     |
| LVR-19 | The shared template is keyed only by `databaseName`, so the first test class's `Configuration` and image silently win                                                                  | Medium   | bug        | Harness                   | HC-08                     |
| LVR-20 | `PlpgsqlCheck` skips unattached trigger functions and honours in-body suppression comments and pragmas, bypassing the fail-closed whitelist                                            | Medium   | bug        | Harness                   | HC-09                     |
| LVR-21 | `trigger-create-or-replace` demands `CREATE OR REPLACE CONSTRAINT TRIGGER`, which PostgreSQL rejects                                                                                   | Medium   | bug        | Linter rules              | RU-06                     |
| LVR-22 | `REFRESH MATERIALIZED VIEW CONCURRENTLY` is classified as transaction-forbidden, giving false errors on two default rules                                                              | Medium   | bug        | Linter classifier         | RU-07                     |
| LVR-23 | Inline suppressions bypass the fail-closed whitelist: blanket `*`, changeset-wide from any direction, unreported, never stale                                                          | Medium   | bug        | Linter suppressions       | RU-08, TQ-07              |
| LVR-24 | A single-selector whitelist entry is a permanent catch-all that silently absorbs future findings                                                                                       | Medium   | bug        | Linter whitelist          | RU-10                     |
| LVR-25 | Formatted-SQL boolean and attribute parsing follows the XML rules, not Liquibase's formatted-SQL parser (`ignore:yes`, `runInTransaction="false"`)                                     | Medium   | bug        | Linter model              | LX-04                     |
| LVR-26 | Formatted-SQL directive recognition is narrower than Liquibase's; `-- changeset` with a space merges into the previous changeset                                                       | Medium   | bug        | Linter model              | LX-05                     |
| LVR-27 | Includes nested in `<modifyChangeSets>` are never linted; `includeAll resourceFilter` is silently ignored                                                                              | Medium   | bug        | Linter model              | LX-06                     |
| LVR-28 | The default delimiter does not match Liquibase: absent `endDelimiter` also splits on `GO`/`/`, and `BEGIN ... END` suppresses splitting                                                | Medium   | bug        | Linter splitter           | LX-07                     |
| LVR-29 | A UTF-8 BOM in a `sqlFile` becomes a non-trivia ERROR token that defeats start-anchored classification; `encoding` is ignored                                                          | Medium   | bug        | Linter lexer              | LX-08                     |
| LVR-30 | `TransactionForbiddenClassifier` misses CLUSTER, ALTER DATABASE SET TABLESPACE, subscriptions, DISCARD ALL, PREPARED commits, and committing `CALL` procedures                         | Medium   | bug        | Linter classifier         | LX-09                     |
| LVR-31 | `RoutineBodies` extracts parameters only for `AS $...$` bodies; `BEGIN ATOMIC`, `RETURN expr` and `RETURNS TABLE` columns are not checked                                              | Medium   | bug        | Linter model              | LX-10                     |
| LVR-32 | The include graph is expanded without a budget; a doubling chain of includes hangs or exhausts the CLI                                                                                 | Medium   | bug        | Linter model / Security   | SC-01                     |
| LVR-33 | No API compatibility gate on the published jars; breaking changes to the `tests` jar have shipped in patch and minor releases                                                          | Medium   | chore      | Release                   | SC-02                     |
| LVR-34 | The publish workflow does not check that the tag is on `main` or that CI passed, and runs the whole build with the `packages:write` token                                              | Medium   | chore      | Release / CI              | SC-05                     |
| LVR-35 | CRLF line endings are never fed to the lexer or splitter in tests                                                                                                                      | Medium   | task       | Test quality              | TQ-01                     |
| LVR-36 | All contract self-tests are positive-only; `PlpgsqlCheckContract` never runs here, and several contracts pass vacuously                                                                | Medium   | task       | Test quality / Harness    | TQ-03                     |
| LVR-37 | `require-not-valid-constraint` and `block-raw-alter-table` table-name extraction for `IF EXISTS`/`ONLY` and reported locations are untested                                            | Medium   | task       | Test quality              | TQ-05                     |
| LVR-38 | The coverage gate is bundle-only, excludes the shipped harness, and there is no mutation testing                                                                                       | Medium   | task       | Test quality / CI         | TQ-09                     |
| LVR-39 | Environment-dependent tests: `apt-get` at test time, and nothing checks the matrix image is the server under test                                                                      | Medium   | task       | Test quality / CI         | TQ-10                     |
| LVR-40 | No consumer-corpus lint run before release and no golden finding set                                                                                                                   | Medium   | task       | Test quality / Release    | TQ-11                     |
| LVR-41 | The "fresh table" exemptions trust `CREATE TABLE IF NOT EXISTS`; `ADD UNIQUE`/`ADD PRIMARY KEY` index builds are not covered by the index rule                                         | Low      | bug        | Linter rules              | RU-14                     |
| LVR-42 | ERROR tokens are never reported, so an unterminated literal or comment silently hides the rest of a source                                                                             | Low      | bug        | Linter lexer              | LX-11                     |
| LVR-43 | `SchemaLayeringCheck` scans only routine text; triggers, defaults, views and `proconfig` search paths are invisible                                                                    | Low      | bug        | Harness                   | HC-10                     |
| LVR-44 | On PostgreSQL 18+, named NOT NULL constraints make upgrade comparisons fail after a column rename                                                                                      | Low      | bug        | Harness / PG compat       | HC-11                     |
| LVR-45 | Before the snapshot-bump PR merges, the upgrade test compares against N-1, not N                                                                                                       | Low      | bug        | Harness / upgrade         | HC-12                     |
| LVR-46 | The JSON and TTY reporters omit `statement`, the whitelist's narrowing key                                                                                                             | Low      | bug        | Linter reporting          | RU-12                     |
| LVR-47 | SARIF locations: absolute URIs without a scheme, code-point columns, first-line columns of inline `<sql>`                                                                              | Low      | bug        | Linter reporting          | RU-13                     |
| LVR-48 | The downloaded baseline jar is not integrity-checked and an HTTPS-to-HTTP redirect is accepted                                                                                         | Low      | bug        | Harness / Security        | SC-03                     |
| LVR-49 | `RegistryCredentials` record `toString()` prints the GitHub token                                                                                                                      | Low      | bug        | Harness / Security        | SC-04                     |
| LVR-50 | Dependabot auto-merges minor/patch updates to every Action and Maven plugin, including those in the publish job                                                                        | Low      | chore      | Supply chain              | SC-06                     |
| LVR-51 | The changeset-level `dbms` guard is untested in every rule except `changeset-run-in-transaction-required`                                                                              | Low      | task       | Test quality              | TQ-06                     |
| LVR-52 | Whitelist `statement` labels are an exact-match API but mostly unpinned; `ignoresRoutineBodies` is vacuous                                                                             | Low      | task       | Test quality              | TQ-08                     |

Totals: 0 Critical, 11 High, 29 Medium, 12 Low (52 findings).

Reviewer severities changed during consolidation:

- HC-01 and HC-03 were reported as Critical and are rated High here. Both are
  gaps in a test contract, not defects that damage a database by themselves.
  LVR-01's consumer impact in dml_utils is a probable privilege escalation and
  needs its own dml_utils issue (see "Consumer impact" below).
- RU-01 was reported as High and is rated Medium (LVR-14), because neither
  consumer enables `project-unregistered-routine`.
- RU-11 was reported as Low and is rated Medium (LVR-13), because it silently
  disables every opt-in safety rule the consumers include.

## Consumer impact

These findings reach the consumers' current code, not just a latent construct:

| Finding        | dml_utils                                                                                                                                                                                                                                                                                                                             | ddl_utils                                                              |
|----------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|------------------------------------------------------------------------|
| LVR-01         | **Yes, probable security bug.** All 31 routines use `SET search_path = pg_catalog` with no `pg_temp`. 22 of them are `SECURITY DEFINER`, and 11 of those declare non-keyword type names (`text`, `timestamptz`) that a caller's `pg_temp` domain could shadow. Fix in dml_utils: append `, pg_temp` to every routine's `search_path`. | No. All 7 definers use `pg_catalog, pg_temp`.                          |
| LVR-02, LVR-03 | Rollbacks 001–003 `DROP SCHEMA ... CASCADE`, which hide every earlier rollback; changeset 004 and the 999 grants are not compared.                                                                                                                                                                                                    | Same pattern for its schemas and its 999 default-privileges changeset. |
| LVR-04         | `migration_run`, `migration_boundary` and `migration_run_leaf` each have another qualifying BEFORE UPDATE trigger; `probeTables()` is not configured.                                                                                                                                                                                 | Check its tables the same way.                                         |
| LVR-05         | 8 trigger-rollback files use `DO $$ ... $$`.                                                                                                                                                                                                                                                                                          | None today.                                                            |
| LVR-12         | `--fail-on error` with only warning-level safety rules; the whitelist header text is wrong.                                                                                                                                                                                                                                           | Same.                                                                  |
| LVR-16         | `BaselineUpgradeTest` and its two extra upgrade tests skip silently on a 404.                                                                                                                                                                                                                                                         | `BaselineUpgradeTest` likewise.                                        |
| LVR-30         | Changesets 010/011/013/014 `CALL ddl_utils.ensure_*`, which commit; two in one changeset only get a warning.                                                                                                                                                                                                                          | Its own `ensure_*` procedures are the same shape.                      |
| LVR-31         | 8 functions declare unprefixed `RETURNS TABLE` columns while siblings use `o_`.                                                                                                                                                                                                                                                       | Check.                                                                 |
| Workflow       | `scripts/.github/workflows/liquibase-changelog-linter.yml:120` (workflow_library) ends the CLI call with `\|\| true`, hiding crashes (exit 2) as well as findings. The repo's own `linter-sarif.yml` tolerates only exit 1.                                                                                                           | Same submodule.                                                        |

Everything in LVR-09, LVR-10, LVR-11, LVR-25 to LVR-29 is latent for both
consumers today: neither uses inline `<sql>`, `endDelimiter`, formatted SQL,
`includeAll`, `modifyChangeSets` or a BOM.

## Suggested dependencies

- **LVR-40** (consumer corpus with golden findings) should land before the
  lexer, model and rule fixes (LVR-05 to LVR-11, LVR-21, LVR-22, LVR-25 to
  LVR-31), so their effect on the consumers' real changelogs is measured.
- **LVR-33** (API compatibility gate) should land before the harness fixes that
  change contract hooks (LVR-02, LVR-04, LVR-16, LVR-19), so a hook change is a
  deliberate, documented break.
- LVR-05, LVR-06 and LVR-08 share one refactor (scan every unit, exempt only the
  recognised routine token range, re-lex `DO` bodies) and should be done
  together. LVR-52 rewrites the `ignoresRoutineBodies` test that LVR-06 relies on.
- LVR-02 and LVR-03 are related; fixing LVR-03 makes LVR-02's step-wise
  comparison able to see privilege rollbacks. LVR-17 is the reapply sibling.
- LVR-01 and LVR-18 are related (privilege contracts); LVR-18's PUBLIC
  `CREATE` check closes the other half of LVR-01's attack.
- LVR-15 is an instance of LVR-36 (negative contract self-tests).
- LVR-16 and LVR-45 both change baseline selection in `PublishedRelease`.
- LVR-12, LVR-13 and LVR-30 together decide whether the opt-in safety rules gate.
- LVR-23, LVR-24 and LVR-46 together decide how narrow accepted findings are.
- LVR-42 makes LVR-10's apostrophe case loud and should land with it.
- LVR-35 should land before or with LVR-09 (both touch the dollar-delimiter line scan).
- LVR-37 is related to LVR-41 (table-name extraction for the fresh-table exemption).

---

## High

### LVR-01: `RoutineSecurityContract` accepts a `SECURITY DEFINER` routine pinned to `search_path = pg_catalog` without

`pg_temp`, using substring matches

- **Also reported as**: HC-03
- **Severity**: High. Reported as Critical; rated High for the library because
  the defect is a contract that accepts an unsafe setting. The consumer impact
  in dml_utils is probably more severe; see the consumer-impact table.
- **Confidence**: High that the contract has the gap (*spot-checked*). Medium
  that dml_utils is exploitable: this follows documented PostgreSQL behaviour,
  and the exploit was not run.
- **Source locations**:
    - `H/RoutineSecurityContract.java:99-124` (`checkSearchPath`: `contains("$user")`, `contains("default")`,
      `contains("public")`, and for definers `contains("pg_catalog")`), `:126-128` (`pinsPgCatalog`)
    - `H/RoutineCatalog.java:49-51`
    - dml_utils: all 31 routines use `SET search_path = pg_catalog`; 22 are `SECURITY DEFINER` (for example
      `DML/src/main/resources/db/changelog/changes/functions/dml_utils_lib/complete_migration_run.sql:6-7`);
      `DML/src/test/java/io/github/eyupmiduck/dmlutils/RoutineSecurityTest.java:23-48` allow-lists them
    - ddl_utils: all 7 definers use `pg_catalog, pg_temp` (correct)
    - The library's own fixtures use `pg_catalog, pg_temp` (`T/RoutineSecurityCheckTest.java:47`,
      `T/PlpgsqlCheckTest.java:97`)
- **Description**:
    - PostgreSQL searches the session's temporary schema **first**, ahead of
      `pg_catalog`, for relation and type names when `pg_temp` is not listed
      explicitly. The `CREATE FUNCTION` documentation ("Writing SECURITY DEFINER
      Functions Safely") says to put `pg_temp` last for exactly this reason.
    - The contract only requires the substring `pg_catalog`, so dml_utils'
      `pg_catalog`-only definers pass.
    - Type names that are SQL keywords (`integer`, `bigint`, `boolean`) are
      resolved by the grammar to `pg_catalog` and cannot be shadowed. Names that
      are not keywords (`text`, `timestamptz`, `jsonb`, `regclass`, `name`) are
      resolved through the search path, and 11 of dml_utils' 22 definers use
      them, for example `l_leaf_schema text` in `snapshot_partition_leaf_manifest`.
    - A caller holding `EXECUTE` and the default `TEMP` privilege can create
      `pg_temp.text` as a domain whose `CHECK` calls a `pg_temp` function. The
      PL/pgSQL body is compiled in the caller's session, under the definer's
      `search_path`, so the domain is picked up and its `CHECK` runs as
      `dml_utils_owner`.
    - Separately, substring matching accepts `search_path = my_pg_catalog_x` and
      rejects any schema whose name merely contains `public` or `default`.
- **Reproducible scenario**:
    1. Run `RoutineSecurityTest` against dml_utils today: it passes.
    2. Contract-level: a fixture definer with `SET search_path = pg_catalog`
       passes; expected a "pg_temp must be last" violation.
    3. Exploit (hypothesis, to be confirmed in a dml_utils test as
       `dml_utils_caller`):
       ```sql
       CREATE FUNCTION pg_temp.evil() RETURNS boolean LANGUAGE sql
           AS $$ SELECT current_user = 'dml_utils_owner' $$;
       CREATE DOMAIN pg_temp.text AS pg_catalog.text CHECK (pg_temp.evil() IS NOT NULL);
       -- then call a SECURITY DEFINER routine that declares a `text` local
       ```
       Record `current_user` from inside `evil()` (for example into a temp
       table). Expected: the domain is ignored. Hypothesised actual: it runs as
       the owner.
- **Why existing tests don't catch it**: `RoutineSecurityCheckTest`
  (`acceptsACompliantFixture`, `reportsADefinerWithoutASearchPath`,
  `reportsCallerControlledSearchPaths`, `reportsADefinerThatIncludesPublic`) has
  no case for a definer pinned without `pg_temp`, nor for an element that only
  contains `pg_catalog` as a substring.
- **Suggested fix**:
    - Parse the `proconfig` `search_path` into elements.
    - For `SECURITY DEFINER` routines (ideally every routine in
      `catalogRoutines()`), require `pg_catalog` as an exact element and
      `pg_temp` as the last element.
    - Reject `$user`, `public` and `""` as exact elements, not as substrings.
    - Optionally reject any schema on the path where PUBLIC or the caller role
      has `CREATE`.
    - In dml_utils, append `, pg_temp` to all 31 routines (separate issue).
- **Suggested regression test**: definers pinned to `pg_catalog` alone, to
  `pg_temp, pg_catalog`, and to `my_pg_catalog_x` are each reported; a
  non-definer pinned to `publications_schema` is not.

### LVR-02: `ChangelogRoundTripContract` compares only the fully rolled-back end state, so

`DROP SCHEMA ... CASCADE` hides any broken rollback inside a managed schema

- **Also reported as**: HC-01, TQ-03 (the `assertEquivalent` deletion scenario)
- **Severity**: High. Reported as Critical; rated High because it hides
  rollback bugs rather than causing them.
- **Confidence**: High (*spot-checked*: dml_utils rollbacks 001–003 are
  `DROP SCHEMA IF EXISTS ... CASCADE`).
- **Source locations**:
    - `H/ChangelogRoundTripContract.java:42-63`
    - `H/LiquibaseSession.java:122-135` (`rollback(Integer.MAX_VALUE, ...)`)
    - `README.md:1026-1031` ("asserts the managed objects are gone or restored to the baseline")
    - `DML/src/main/resources/db/changelog/changes/rollback/001-create-schema-rollback.sql`, `002-...`,
      `003-create-data-schema-rollback.sql`
    - `DML/.../rollback/012-allow-four-column-keys-rollback.sql`, `008-add-bytea-key-kind-rollback.sql`
- **Description**:
    - The contract snapshots the catalog before the changelog, rolls every
      changeset back in one call, and compares the final catalog with the
      baseline.
    - In both consumers the last rollbacks drop each managed schema with
      `CASCADE`. That removes whatever earlier rollbacks left behind, so the
      rollback of any changeset inside a managed schema can be a no-op, or wrong,
      and still pass. This covers constraint changes, `ALTER TYPE`, triggers,
      grants and column additions.
    - The re-apply leg creates into emptied schemas, so it adds no coverage of
      the intermediate states either.
- **Reproducible scenario**:
    1. In dml_utils, replace the body of
       `rollback/012-allow-four-column-keys-rollback.sql` with `SELECT 1;`.
    2. Run `ChangelogRoundTripTest`.
    3. Expected: failure, because after rolling back 012 the
       `migration_run_*_shape_check` constraints should be the 011-era ones.
    4. Actual: pass. 003's rollback drops `dml_utils_data CASCADE`, so the
       baseline and the rolled-back snapshot both lack `dml_utils_data`.
- **Why existing tests don't catch it**: `ChangelogRoundTripContractTest` (its
  fixture rolls back cleanly) and `LiquibaseSessionTest.appliesRollsBackAndReapplies`
  assert end-state equality only. No test rolls back one changeset at a time
  or inspects an intermediate state. `RollbackSignatureContract` and
  `GrantAssertions.assertGrantRollbackMirrors` check rollback text statically,
  and only routine DROPs and EXECUTE grants.
- **Suggested fix**: add a step-wise mode:
    1. Apply changesets one at a time (or tag before each), capturing a
       snapshot after each.
    2. Roll back with `rollback(1)` in reverse order.
    3. After each step, compare with the snapshot taken before that changeset
       was applied.

  Keep the end-to-end check as well. Until the step-wise mode exists, document
  the CASCADE masking in the README.
- **Suggested regression test**: a fixture changelog with a schema, a table,
  and a later `ADD CONSTRAINT` changeset whose rollback is `SELECT 1`, where
  the schema rollback uses `CASCADE`. The step-wise round trip must fail on the
  constraint changeset.

### LVR-03: `CatalogSnapshot` ignores default privileges, type and column ACLs, RLS and replica identity

- **Also reported as**: HC-02
- **Severity**: High
- **Confidence**: High (every query read).
- **Source locations**:
    - `H/CatalogSnapshot.java:73-84` (query list), `:295-310` (relations: no `relrowsecurity`, `relforcerowsecurity` or
      `relreplident`), `:312-329` (columns: no `attacl`), `:389-405` (types: no `typacl`; only domains at `:380` carry
      an ACL), `:447-453` (only extensions in a captured schema)
    - `docs/adr/0008-catalog-snapshot-scope.md:43-60` (claims "ACLs" are covered and does not list these gaps)
    - `DML/src/main/resources/db/changelog/changes/sql_changes/004-default-privileges.sql`,
      `rollback/004-default-privileges-rollback.sql`, `sql_changes/999-grant-privileges.sql:36-74`
    - `DDL/src/main/resources/db/changelog/changes/rollback/999-default-privileges-parity-rollback.sql`
- **Description**:
    - Nothing reads `pg_default_acl`. Both consumers rely on database-wide
      `ALTER DEFAULT PRIVILEGES`, and those entries survive `DROP SCHEMA`.
    - Enum, composite, range and table row-type ACLs (`typacl`) are not captured,
      although dml_utils' 999 explicitly revokes PUBLIC `USAGE` on
      `migration_key`, `chunking_strategy` and the row types.
    - Column grants, RLS enablement, replica identity, extensions installed in
      `public`, event triggers, publications and database-level grants are also
      invisible.
    - So the round trip (LVR-02) and the upgrade comparison cannot see drift in
      exactly the privilege state both projects harden.
- **Reproducible scenario**:
    1. Round trip: in dml_utils, change `rollback/004-default-privileges-rollback.sql`
       to `SELECT 1;` and run `ChangelogRoundTripTest`. Expected: failure, because
       the database keeps the global "revoke from PUBLIC" defaults. Actual:
       pass. LVR-02 does not explain this one, because the residue is outside
       every schema.
    2. Upgrade: release N's 999 revokes `USAGE ON TYPE
     dml_utils_data.chunking_strategy FROM public`; the current 999 (`runOnChange`) drops that line and another
       changeset grants PUBLIC on a
       fresh build. `typacl` differs, but `BaselineUpgradeTest` passes.
- **Why existing tests don't catch it**: `CatalogSnapshotTest.capturesEachObjectKind`
  and `capturesDefinitionsAndComments` assert presence and definitions only. No
  test changes a type, column or default ACL and expects the snapshot to change.
  `PrivilegeContractTest` checks the forward state only.
- **Suggested fix**:
    - Add a `default_acl/<role>/<schema|global>/<objtype>` kind from
      `pg_default_acl`, including `defaclnamespace = 0`.
    - Add `acl(t.typacl)` to `typeQuery`, including table row types.
    - Add `acl(a.attacl)` to columns.
    - Add `relrowsecurity`, `relforcerowsecurity` and `relreplident` to relations.
    - Capture policies, or keep them documented as a gap.
    - Update ADR 0008's gap list.
- **Suggested regression test**: each of these makes two captures differ:
  `ALTER DEFAULT PRIVILEGES REVOKE USAGE ON TYPES FROM public`;
  `GRANT USAGE ON TYPE <enum> TO PUBLIC`; a column-level `GRANT SELECT (c)`;
  `ALTER TABLE ... ENABLE ROW LEVEL SECURITY`.

### LVR-04: `AuditColumnsCheck` accepts any BEFORE UPDATE row trigger

- **Also reported as**: HC-04
- **Severity**: High
- **Confidence**: High (*spot-checked*: the trigger count filters on `tgtype`
  and `tgqual` only, `M/AuditColumnsCheck.java:75-79`; it never reads `tgfoid`).
- **Source locations**:
    - `M/AuditColumnsCheck.java:68-79` (`update_triggers`), `:136-138`
    - `H/AuditColumnsContract.java` (`probeTables()` defaults to empty, so the behavioural probe is skipped by
      assumption)
    - `DML/src/test/java/io/github/eyupmiduck/dmlutils/AuditColumnsTest.java` (no `probeTables`)
    - `DML/src/main/resources/db/changelog/changes/triggers/dml_utils_data/migration_run_immutable.sql`,
      `migration_boundary_immutable.sql`, `migration_boundary_leaf.sql`, `migration_run_leaf_check.sql`
- **Description**: the consumers' rule is that `<schema>.set_updated_at()` is
  attached `BEFORE UPDATE ... FOR EACH ROW`. The check counts any enabled,
  unrestricted BEFORE UPDATE row trigger. In dml_utils, `migration_run`,
  `migration_boundary` and `migration_run_leaf` each have another qualifying
  trigger, so deleting their `*_set_updated_at` trigger still passes. The
  behavioural probe would catch it, but dml_utils does not configure it, and
  an unconfigured probe is a skip, not a failure.
- **Reproducible scenario**:
    1. In dml_utils `triggers.xml`, delete the
       `trigger-dml_utils_data.migration_run_set_updated_at` changeset.
    2. Run `AuditColumnsTest`.
    3. Expected: "no set_updated_at trigger" on `migration_run`. Actual: pass,
       because `migration_run_immutable` counts; `updateTriggerRefreshesAuditColumns`
       is reported as an aborted assumption.
- **Why existing tests don't catch it**: `AuditColumnsCheckTest.reportsMissingTrigger`,
  `rejectsStatementLevelAndDisabledTriggers` and `rejectsRestrictedTriggers`
  never attach an unrelated BEFORE UPDATE row trigger.
- **Suggested fix**:
    - Accept an expected trigger function (for example
      `dml_utils_data.set_updated_at`) through the profile or the contract, and
      require `tgfoid` to match it.
    - Or fail, rather than skip, when `probeTables()` is empty and a table has
      more than one candidate trigger.
- **Suggested regression test**: a table whose only BEFORE UPDATE row trigger
  runs `reject_update()`, with the expected function configured, is reported.

### LVR-05: SQL inside `DO $$ ... $$` is invisible to every token rule

- **Also reported as**: RU-02
- **Severity**: High
- **Confidence**: High (traced).
- **Source locations**:
    - `L/rules/BlockRawAlterTableRule.java:216-223` (matches `WORD` tokens only; a `DO` body is one `DOLLAR_STRING`)
    - `L/rules/RequireIfExistsOnDropRule.java` (`collect`), `L/rules/RequireNotValidConstraintRule.java` (`collect`),
      `L/rules/ConcurrentIndexes.java` (`find`)
    - `L/model/RoutineBodies.java` (re-lexes only `CREATE FUNCTION/PROCEDURE ... AS $$` bodies)
    - dml_utils: 8 files under `DML/src/main/resources/db/changelog/changes/triggers-rollback/dml_utils_data/` use
      `DO $$ ... $$`
- **Description**: the only place a dollar-quoted body is re-lexed is
  `RoutineBodies`, and only for routine declarations. An anonymous `DO` block
  is one opaque token, so `ALTER TABLE`, `DROP TABLE` without `IF EXISTS`, a
  validating `ADD CONSTRAINT` and a non-concurrent `CREATE INDEX` inside it all
  pass. The README does not list this limitation for `block-raw-alter-table`,
  which is the consumers' guard that `*_data` changes go through the ddl_utils
  helpers.
- **Reproducible scenario**:
  ```xml
  <changeSet id="010-add-note" author="me" dbms="postgresql">
    <sql>DO $$ BEGIN ALTER TABLE dml_utils_data.migration_run ADD COLUMN note text; DROP TABLE dml_utils_data.tmp; END $$;</sql>
    <rollback/>
  </changeSet>
  ```
  With `include: [require-if-exists-on-drop]`. Expected: one
  `block-raw-alter-table` error and one `require-if-exists-on-drop` warning.
  Actual: no findings.
- **Why existing tests don't catch it**: `BlockRawAlterTableRuleTest` covers
  routine bodies (`ignoresRoutineBodies`) and unsplit sources but has no `DO`
  case; no rule test has one.
- **Suggested fix**: re-lex `DO [LANGUAGE plpgsql] $tag$...$tag$` bodies, as
  `RoutineBodies` does for routines, and feed their tokens to the DDL rules (block-raw-alter-table, if-exists,
  not-valid, concurrent-index).
  Alternatively, report an opaque `DO` block, as `routine-dynamic-sql` does,
  so it has to be whitelisted explicitly.
- **Suggested regression test**: in `BlockRawAlterTableRuleTest`,
  `DO $$ BEGIN ALTER TABLE t ADD COLUMN c int; END $$;` reports 1; matching
  cases in `RequireIfExistsOnDropRuleTest` and `RequireNotValidConstraintRuleTest`.

### LVR-06: The routine-body exemption covers the whole `createProcedure` file

- **Also reported as**: RU-03, TQ-08 (the `ignoresRoutineBodies` test is vacuous)
- **Severity**: High
- **Confidence**: High (*spot-checked*: `L/rules/BlockRawAlterTableRule.java:216`
  skips by `unit.source().kind() == ROUTINE_BODY`).
- **Source locations**:
    - `L/rules/BlockRawAlterTableRule.java:216`
    - `L/rules/ProjectStatements.java:37`
    - `L/rules/RequireRollbackRule.java:36-41` (used at `:62`)
    - `T/linter/rules/BlockRawAlterTableRuleTest.java:131-138` (`ignoresRoutineBodies`)
- **Description**:
    - The exemption applies to every unit of a `<createProcedure path=...>`
      file, not just the dollar-quoted body. The body is already one opaque
      token, so skipping the unit only hides top-level statements.
    - The consumer convention puts more than the `CREATE FUNCTION` in that file (a trailing `COMMENT ON FUNCTION`), so
      adding a top-level statement there
      is natural. Liquibase and pgjdbc run every statement in the file.
    - `changeset-rollback-required` also accepts such a changeset, because it is
      `runOnChange` with only ROUTINE_BODY sources, even though the file now
      contains irreversible DDL.
    - `ProjectStatements` drops the whole unit, so `project-*` rules never see
      `COMMENT ON` or other DDL in routine files.
    - `ignoresRoutineBodies` puts its `ALTER TABLE` inside `$$...$$`, so it passes
      with or without the exemption and cannot detect a change to it.
- **Reproducible scenario**: `functions/app/f.sql`:
  ```sql
  CREATE OR REPLACE FUNCTION app.f() RETURNS int LANGUAGE sql AS $$ SELECT 1 $$;
  ALTER TABLE app.orders ADD COLUMN note text;
  COMMENT ON FUNCTION app.f IS 'f';
  ```
  loaded by
  `<changeSet id="function-app.f" author="me" dbms="postgresql" runOnChange="true"><createProcedure path="functions/app/f.sql" relativeToChangelogFile="true"/></changeSet>`,
  with `include: [changeset-rollback-required]`. Expected: a
  `block-raw-alter-table` error (and arguably `changeset-rollback-required`).
  Actual: no findings.
- **Why existing tests don't catch it**: no test puts a top-level statement
  beside a routine declaration in a ROUTINE_BODY unit, and the one exemption
  test is vacuous.
- **Suggested fix**: scan ROUTINE_BODY units like any other unit (the dollar
  body is already opaque), or exempt only the token range of the recognised
  `CREATE FUNCTION/PROCEDURE` statement. Apply the same narrowing in
  `ProjectStatements` and `RequireRollbackRule.isRoutineBody`.
- **Suggested regression test**: the scenario above expecting one finding, and
  a rewritten `ignoresRoutineBodies` whose source has a top-level `ALTER TABLE`
  outside the dollar quote.

### LVR-07: Unrendered structured change types bypass `block-raw-alter-table` and `require-if-exists-on-drop`

- **Also reported as**: RU-05
- **Severity**: High
- **Confidence**: High (*spot-checked*: `structuredSql` renders 18 types and
  returns `null` for the rest, `L/model/ChangelogModel.java:348-368`).
- **Source locations**:
    - `L/model/ChangelogModel.java:348-368` (`structuredSql`, `default -> null`), `:304-316` (`sourcesFor`)
    - `README.md`, the `block-raw-alter-table` section ("so a structured change cannot hide one")
    - `docs/adr/0003-*` (says unrendered types contribute nothing)
- **Description**: these types produce `ALTER TABLE` or `DROP` on PostgreSQL
  but contribute no source, so the on-by-default error rule never sees them:
  `renameTable`, `dropForeignKeyConstraint`, `dropUniqueConstraint`,
  `addAutoIncrement`, `addLookupTable`, `mergeColumns`,
  `dropAllForeignKeyConstraints`, `dropTable` (Liquibase emits `DROP TABLE x`
  with no `IF EXISTS`), `dropView` and `renameView`. The README and Javadoc
  promise the opposite, which steers developers towards treating structured
  types as safe.
- **Reproducible scenario**:
  ```xml
  <changeSet id="030-ddl" author="me" dbms="postgresql">
    <renameTable schemaName="app" oldTableName="orders" newTableName="orders_old"/>
    <dropForeignKeyConstraint baseTableSchemaName="app" baseTableName="lines" constraintName="lines_order_fk"/>
    <dropTable schemaName="app" tableName="tmp"/>
    <rollback/>
  </changeSet>
  ```
  With `include: [require-if-exists-on-drop]`. Expected: `block-raw-alter-table`
  ×2 and `require-if-exists-on-drop` ×1. Actual: no findings.
- **Why existing tests don't catch it**: `BlockRawAlterTableRuleTest` and the
  model tests use rendered types only; no test uses `renameTable`,
  `dropForeignKeyConstraint` or `dropTable`.
- **Suggested fix**: render the remaining ALTER/DROP-producing types, or fail
  closed: report any change type the model does not render as its own finding (a known-safe allow-list can exempt `sql`,
  `sqlFile`, `createProcedure`,
  `tagDatabase`, and so on). Correct the README either way.
- **Suggested regression test**: a parameterised test over each table-altering
  structured type asserting that `block-raw-alter-table` fires.

### LVR-08: The routine-body rules only inspect `createProcedure` sources

- **Also reported as**: RU-04
- **Severity**: High
- **Confidence**: High (*spot-checked*: each rule filters
  `kind() != ROUTINE_BODY`).
- **Source locations**:
    - `L/rules/RoutineSelectStarRule.java:93`, `L/rules/RoutineTransactionControlRule.java:77`,
      `L/rules/RoutineArgumentNamingRule.java:163`, `L/rules/DynamicSqlRule.java:173`,
      `L/rules/RoutineRunOnChangeRule.java:44-46`
    - Consumer instance: `DML/src/main/resources/db/changelog/changes/sql_changes/006-create-migration-key-check.sql`, a
      `CREATE OR REPLACE FUNCTION` loaded by `<sqlFile splitStatements="false">` (`changes.xml:224-232`)
- **Description**: a function defined by `<sql>` or `<sqlFile>` gets none of
  these checks: `SELECT *`, `COMMIT`/`ROLLBACK`, `i_`/`o_`/`l_` naming,
  `EXECUTE` reporting, or the `runOnChange` requirement. The README describes
  them as body rules "in forward and rollback SQL" with no such restriction.
  `RoutineBodies.find` already locates `CREATE FUNCTION ... AS $$` in any unit.
  dml_utils 006 complies today, but a future edit would not be checked.
- **Reproducible scenario**: `sql_changes/020-f.sql`:
  ```sql
  CREATE OR REPLACE FUNCTION app.f(x int) RETURNS SETOF app.t LANGUAGE plpgsql AS $$
  DECLARE total int;
  BEGIN RETURN QUERY SELECT * FROM app.t; COMMIT; EXECUTE 'x'; END $$;
  ```
  loaded by `<sqlFile ... splitStatements="false"/>` with default config plus
  `include: [routine-dynamic-sql]`. Expected: `routine-select-star` 1,
  `routine-transaction-control` 1, `routine-argument-naming` 2,
  `routine-dynamic-sql` 1, `routine-run-on-change-required` 1. Actual: none.
- **Why existing tests don't catch it**: `RoutineSelectStarRuleTest.ignoresNonRoutineSources`
  checks only a bare `SELECT *` outside a routine (correctly ignored). No test
  has a `CREATE FUNCTION` in an SQL_FILE or INLINE_SQL unit.
- **Suggested fix**: apply the body rules to every unit, using only the
  declarations `RoutineBodies` recognises (no bare-body fallback outside
  ROUTINE_BODY units). Base `RoutineRunOnChangeRule` on "contains a recognised
  `CREATE [OR REPLACE] FUNCTION/PROCEDURE`".
- **Suggested regression test**: the scenario above as SQL_FILE and INLINE_SQL
  in each rule's test class.

### LVR-09: With a `$$`/`$tag$` `endDelimiter`, every other statement has no tokens

- **Also reported as**: LX-01
- **Severity**: High (latent for both consumers today)
- **Confidence**: High (*spot-checked*: `Linter.java:416-419` builds
  `SqlUnit` from the whole-source `SqlLexer.tokenize(sql)`, while the splitter
  re-lexes fragments only for statement text).
- **Source locations**:
    - `L/sql/SqlStatementSplitter.java:118-119`, `:173-246` (line scan; `addLineStatement` re-lexes the fragment at
      `:230`), `:218-221` (Javadoc admits the whole-stream lexing mis-pairs)
    - `L/Linter.java:416-419`, `L/SqlUnit.java:39-41`
    - `L/sql/TransactionForbiddenClassifier.java:38-54`; `L/rules/RuleSupport.java:260-262` and
      `L/lexer/TokenWords.java:31-44` (`within` keeps only tokens wholly inside the span)
    - `L/rules/RunInTransactionRequiredRule.java:75`, `L/rules/SingleStatementRule.java:84`,
      `L/rules/ConcurrentIndexes.java`
- **Description**: in dollar-delimiter mode the splitter cuts on delimiter
  lines and the statement offsets are correct. But `SqlUnit.tokens()` is the
  whole-source lexing, where the first `$$` line opens a dollar string and the
  next closes it. So statements 2, 4, ... sit inside one `DOLLAR_STRING` token
  that spans beyond them, and `within` returns zero tokens for them. Every
  statement-scoped rule, including the transaction-forbidden classifier, skips
  them. A single statement preceded by a delimiter line is also invisible.
- **Reproducible scenario**:
  ```java
  String sql = "CREATE TABLE a (id int)\n$$\nCREATE INDEX CONCURRENTLY i ON a (id)\n$$\n";
  List<Token> tokens = SqlLexer.tokenize(sql);
  List<SqlStatement> st = SqlStatementSplitter.split(sql, tokens, true, "$$", true);
  assertEquals(2, st.size());                                              // passes
  assertEquals(1, TransactionForbiddenClassifier.classify(tokens, st, 17).size()); // fails: 0
  ```
  The same blindness hits `require-concurrent-index-creation`,
  `block-raw-alter-table`, `require-if-exists-on-drop` and the others.
- **Why existing tests don't catch it**: the dollar-delimiter splitter tests (`splitsOnDollarQuoteDelimiter`,
  `splitsOnTaggedDollarQuoteDelimiter`,
  `stripsCommentsInsideADollarQuoteDelimitedSegment`,
  `trimsDollarQuoteDelimitedOffsetsToTheTokens`) assert statement text and
  offsets, never the tokens inside a span. `TransactionForbiddenClassifierTest`
  uses `;`. No rule test uses a `$$` delimiter.
- **Suggested fix**: on the line-scan path, build the unit's token list from
  each fragment's re-lexed tokens (with the delimiter lines as trivia), for
  example by having `split` return the tokens and storing them in `SqlUnit`.
- **Suggested regression test**: the snippet above, plus one `Linter.lint`
  test per rule family with `<sql endDelimiter="$$">`.

### LVR-10: A `<comment>` child of `<sql>` is concatenated into the SQL

- **Also reported as**: LX-02
- **Severity**: High (latent for both consumers today)
- **Confidence**: High (*spot-checked*: `ChangelogModel.java:752` uses
  `element.getTextContent()`). The Liquibase XSD declares `<sql>` as
  `mixed="true"` with an optional `<comment>` child, which Liquibase stores
  separately as the change's comment.
- **Source locations**:
    - `L/model/ChangelogModel.java:752` (`sql`), `:774` (inline routine body), `:270` (`<rollback>` text)
    - `L/sql/TransactionForbiddenClassifier.java:72-106` (all families use `startsWith`)
    - `L/lexer/SqlLexer.java:173-176`, `:328-345` (an unterminated `'` becomes ERROR to the end of input)
- **Description**: `getTextContent()` returns all descendant text, so
  `<comment>Build online</comment>` becomes `Build online CREATE INDEX
  CONCURRENTLY ...`.
    - The classifier and the `startsWith` checks in `RequireDbmsPostgresqlRule`
      no longer see the first keyword.
    - An apostrophe in the comment (`Don't block writes`) opens an unterminated
      string, and everything after it becomes one unreported ERROR token (LVR-42). Even the scan-anywhere rules,
      including `block-raw-alter-table`,
      go blind.
    - Comment text can also cause false positives, for example
      `<comment>drop index x first</comment>`.
- **Reproducible scenario**:
  ```xml
  <changeSet id="001-a" author="a" dbms="postgresql">
    <sql><comment>Build the index online</comment>
      CREATE INDEX CONCURRENTLY i ON t (c);</sql>
  </changeSet>
  <changeSet id="002-b" author="a" dbms="postgresql">
    <sql><comment>Don't block writes</comment>
      ALTER TABLE big ADD COLUMN c int;</sql>
  </changeSet>
  ```
  Expected: `changeset-run-in-transaction-required` on 001 and
  `block-raw-alter-table` on 002. Actual: no findings.
- **Why existing tests don't catch it**: no linter test uses a `<comment>`
  child (`grep comment>` finds none under `T/linter`).
- **Suggested fix**: build the SQL from the element's direct `Text` and
  `CDATASection` children only. Apply the same in `routineSource` and the
  `<rollback>` text branch.
- **Suggested regression test**: the two changesets above in `ChangelogModelTest`,
  asserting that the source text starts with `CREATE`/`ALTER` and that both
  findings are produced.

### LVR-11: `${property}` placeholders in changeset and source attributes are not expanded

- **Also reported as**: LX-03
- **Severity**: High (latent for both consumers today)
- **Confidence**: High. Liquibase 5.0.4 `DatabaseChangeLog.handleChildNodeHelper`
  calls `expandExpressions(node)` on every attribute before use (`DatabaseChangeLog.java:442-475`); the XSD's
  `booleanExp` type exists to
  allow placeholders.
- **Source locations**:
    - `L/model/ChangelogModel.java:284-296` (changeset `runInTransaction`, `runOnChange`, `dbms`, `context`, `labels`),
      `:749-757`, `:805-812` (source `splitStatements`, `endDelimiter`, `dbms`), `:831-840` (`booleanAttribute` falls
      back to the default on an unparsable value)
    - `L/model/SqlModification.java:109-134` (`appliesToPostgres("${db}")` is false), `L/rules/RuleSupport.java:39-51`
- **Description**: `SqlNormalizer` substitutes properties only in SQL text.
    - `dbms="${db}"` (property `postgresql`) reads as an unknown inclusion, so **all** rules skip the changeset, while
      Liquibase runs it on PostgreSQL.
    - `runInTransaction="${nontx}"` (value `false`) fails to parse and falls
      back to `true`, so the single-statement rules never run.
    - `endDelimiter="${d}"` throws (fails closed); `splitStatements="${x}"` is
      silently true.
- **Reproducible scenario**:
  ```xml
  <property name="db" value="postgresql"/>
  <changeSet id="001-idx" author="a" dbms="${db}">
    <sql>CREATE INDEX i ON big (c); ALTER TABLE big ADD COLUMN d int;</sql>
  </changeSet>
  ```
  Expected: `block-raw-alter-table`, plus `require-concurrent-index-creation`
  when included. Actual: none; `ChangeSet.dbms()` is the literal `"${db}"`.
- **Why existing tests don't catch it**: `ChangelogModelNormalisationTest`
  covers `${}` only in SQL and in structured-change attributes;
  `RequireDbmsPostgresqlRuleTest` and `SqlModificationTest` use literal values.
- **Suggested fix**: expand the changeset's property snapshot into attribute
  values before parsing, in Liquibase order. Fail closed with a diagnostic if a
  placeholder is still unresolved in `dbms`, `runInTransaction`,
  `splitStatements` or `endDelimiter`.
- **Suggested regression test**: the XML above, and `runInTransaction="${nontx}"`
  with two `CREATE INDEX CONCURRENTLY` statements expecting
  `changeset-single-statement`.

---

## Medium

### LVR-12: The production-safety rules default to warnings and the consumers gate on `--fail-on error`

- **Also reported as**: RU-09
- **Severity**: Medium (cross-cutting: library defaults plus consumer config)
- **Confidence**: High (traced; consumer configs read).
- **Source locations**:
    - `L/rules/RequireConcurrentIndexCreationRule.java`, `RequireNotValidConstraintRule.java`,
      `RequireIfExistsOnDropRule.java`, `RequireRollbackRule.java` (`Severity.WARNING`)
    - `L/cli/LinterCli.java` (`linter.fails(...)`)
    - `DML/pom.xml:423-430` (`--fail-on error`); `DML/.liquibase-linter.yml` (includes the four rules with no severity
      override); `DML/.liquibase-linter-whitelist.yml` header ("a finding no entry accepts fails the run"); the same in
      `DDL/`
- **Description**: both consumers `include` the opt-in safety rules but leave
  them at warning and gate on error. A non-concurrent `CREATE INDEX`, a
  validating `ADD CONSTRAINT`, a `DROP` without `IF EXISTS` and a changeset
  without a rollback are printed and the build passes. The whitelist file each
  developer edits says the opposite. The whitelist is only fail-closed at or
  above `failOn`.
- **Reproducible scenario**: with dml_utils' config and `--fail-on error`,
  `<changeSet id="060-idx" author="me" dbms="postgresql"><sql>CREATE INDEX migration_run_status_idx ON dml_utils_data.migration_run (status);</sql><rollback><sql>DROP INDEX dml_utils_data.migration_run_status_idx;</sql></rollback></changeSet>`
  gives 3 warnings and exit 0.
- **Why existing tests don't catch it**: `ChangelogLinterContract.changelogPassesTheVerifyGate`
  uses the same `failOn`; nothing asserts that an included rule gates.
- **Suggested fix**: in the consumers, set `rules: {<rule>: error}` for the
  included safety rules (or `--fail-on warning`) and correct the whitelist
  header. In the library, warn when an `include`d rule's severity is below
  `failOn`, or document the interaction prominently.
- **Suggested regression test**: a CLI test asserting that an included rule set
  to `error` with an unwhitelisted finding exits 1, and a consumer-side
  contract check that every included rule gates.

### LVR-13: A missing explicit `--config` file silently falls back to defaults

- **Also reported as**: RU-11; TQ cross-cutting note
- **Severity**: Medium (rated Low by the reviewer; raised because it silently
  turns off every opt-in safety rule the consumers include)
- **Confidence**: High.
- **Source locations**: `L/config/LinterConfigLoader.java:33-36`; `L/cli/LinterCli.java` (`Options.parse`);
  `T/linter/config/LinterConfigLoaderTest.java` (pins the fallback)
- **Description**: a typo or a moved module (`.yaml` vs `.yml`) yields
  `LinterConfig.defaults()`, dropping every `include`, rule severity and
  `pgVersion`, with no message. The same applies when the contract's surefire
  working directory changes. This contradicts the README's "a typo cannot
  silently disable a rule". The whitelist has the same fallback, but there it
  fails safe.
- **Reproducible scenario**: `--config /nonexistent/.liquibase-linter.yml` with
  a changelog containing `CREATE INDEX i ON app.t (c);`. Expected: exit 2,
  "config not found". Actual: exit 0.
- **Why existing tests don't catch it**: `LinterCliTest.loadsConfiguration`
  only uses existing files; the loader test asserts the fallback as intended.
- **Suggested fix**: fall back to defaults only for the implicit default path;
  fail when an explicit `--config` (or the contract's `configFile()`) does not
  exist.
- **Suggested regression test**: a CLI run with a missing explicit config
  returns 2.

### LVR-14: The CLI and `ChangelogLinterContract` never build a project, so `project-unregistered-routine` never fires

- **Also reported as**: RU-01
- **Severity**: Medium (reported High; neither consumer enables the rule)
- **Confidence**: High (*spot-checked*: `LinterCli.java:114` and
  `ChangelogLinterContract.java:136` call `ChangelogModel.changesets(...)`;
  `UnregisteredRoutineFileRule.java:76` returns nothing when `root() == null`).
- **Source locations**: `L/cli/LinterCli.java:114`, `:120`; `H/ChangelogLinterContract.java:136`;
  `L/model/ChangelogProject.java:44`; `L/rules/UnregisteredRoutineFileRule.java:76`; `L/model/ChangelogModel.java:86`
  (`project(...)`, unused by both entry points)
- **Description**: `linter.lint(List<ChangeSet>)` builds a `ChangelogProject`
  with no root and no files, and the rule returns no findings in that case. It
  is a silent no-op in both real entry points even when included.
- **Reproducible scenario**: `include: [project-unregistered-routine]`, a master
  with one `SELECT 1` changeset, and an orphan `functions/app/orphan.sql`. Run
  the CLI with `--fail-on warning`. Expected: 1 finding, exit 1. Actual: no
  findings, exit 0.
- **Why existing tests don't catch it**: `ProjectAnalysisTest.reportsAnUnregisteredRoutineFile`
  builds the project with `ChangelogModel.project` directly; `LinterCliTest`
  enables no `project-*` rule.
- **Suggested fix**: use `ChangelogModel.project(root, master)` and
  `linter.lint(project)` in the CLI and the contract; make the rule throw if it
  is enabled without a root.
- **Suggested regression test**: the CLI scenario above.

### LVR-15: `ChangelogLinterContract` is never self-tested with a consumer config

- **Also reported as**: TQ-02
- **Severity**: Medium
- **Confidence**: High.
- **Source locations**: `H/ChangelogLinterContract.java:132-150` (`changelogPassesTheVerifyGate`, linter built at
  `:134`), `:157-163`, `:209-211` (negative paths use `Rules.all((Integer) null)` and `LinterConfig.defaults()`);
  `T/testing/ChangelogLinterContractTest.java` (empty; no config next to its fixture)
- **Description**: the consumers depend on `.liquibase-linter.yml` to turn on
  the safety rules. The contract's positive test loads it, but the library's
  self-test runs with no config (so config equals defaults), and the three
  "gate can fail" tests ignore the config entirely. Nothing proves that the
  inherited contract honours `include`, `exclude`, severities, `failOn` or
  `pgVersion`.
- **Reproducible scenario**: at `ChangelogLinterContract.java:134`, replace the
  final `config` argument with `LinterConfig.defaults()`, or
  `Rules.projectAnalysisRules(config)` with `Rules.projectAnalysisRules()`. The
  library suite stays green, and in both consumers every opt-in rule stops
  gating in the JUnit contract.
- **Why existing tests don't catch it**: the self-test has no config, and the
  negative tests build their own `Linter` from defaults.
- **Suggested fix / test**: add a second self-test subclass with a fixture
  `configFile()` (`include: [require-not-valid-constraint]`, `failOn: warning`)
  and a fixture changelog with a validating `ADD CONSTRAINT`. Assert that
  `changelogPassesTheVerifyGate` fails and names the rule. Optionally add a
  `requireConfigFile()` hook that fails when the config is missing (see LVR-13).

### LVR-16: A registry 404 or an empty release list silently skips the whole upgrade test

- **Also reported as**: HC-06, TQ-04
- **Severity**: Medium
- **Confidence**: High that a 404 becomes a skip. Low that GitHub Packages
  answers 404 for a token without package access (not verified).
- **Source locations**:
    - `H/PublishedRelease.java:100-112` (404 on metadata maps to `Optional.empty()`)
    - `H/UpgradeTestBase.java:153-158` (`Assumptions.assumeTrue(previousJar.isPresent(), ...)`), `:179-204`
      (`compareCatalogWithFromScratchBuild`)
    - `T/testing/UpgradeTestBaseTest.java` (the fixture "previous" jar is the same changelog; `001-placeholder.sql` is
      `SELECT 1;`)
    - `DML/src/test/java/io/github/eyupmiduck/dmlutils/BaselineUpgradeTest.java:198-203` (two extra upgrade tests are
      aborted with it)
- **Description**:
    - A typo in `baseUrl`, `groupId` or `artifactId`, a repository rename, or a
      listing with no plain-numeric version all look exactly like "first
      release". The `@BeforeAll` aborts and every test in the class is reported
      as skipped, so the build is green. Nothing in the harness or the consumers
      asserts that the upgrade test ran.
    - Separately, the only self-test of the catalog comparison upgrades a
      changelog that creates nothing onto itself. Both captures are `{}`, and
      `CatalogSnapshot.capture` returns empty for schemas that do not exist, so
      deleting the `assertEquivalent` call or capturing the same connection twice
      stays green.
- **Reproducible scenario**:
    1. In dml_utils `BaselineUpgradeTest.releaseCoordinates()`, change the
       artifactId to `dml-utils` and run `./mvnw verify`. Expected: failure.
       Actual: green, with 3 skipped tests.
    2. In `UpgradeTestBase.compareCatalogWithFromScratchBuild`, delete
       `assertEquivalent`. `UpgradeTestBaseTest` stays green.
- **Why existing tests don't catch it**: `PublishedReleaseTest.returnsEmptyWhenMetadataIsMissing`
  asserts the skip as intended; `UpgradeTestBaseTest` checks applied changeset
  ids only.
- **Suggested fix**:
    - Make "first release" explicit (a `ProjectProfile` flag or
      `-Dupgrade.expect-previous-release=false`); otherwise treat a 404 or an
      empty selection as a failure. At minimum, fail when the current version is
      above `1.0.0`.
    - Fail when a non-empty `managedSchemas()` captures zero objects.
- **Suggested regression test**: a 404 with no opt-out fails `@BeforeAll`; a
  fixture previous jar whose routine body differs from the current one makes
  `UpgradeTestBase` fail with a catalog diff.

### LVR-17: `ChangelogReapplyContract` never re-executes `runOnChange` SQL

- **Also reported as**: HC-05
- **Severity**: Medium
- **Confidence**: High (traced).
- **Source locations**: `H/ChangelogReapplyContract.java:31-45`; `H/LiquibaseSession.java:91-114`;
  `README.md:1034-1036`; `src/test/resources/testing/rehearsal/non-idempotent/db.changelog-master.xml` (only
  `runAlways`)
- **Description**: the second `update()` skips every changeset whose checksum is
  unchanged, so no SQL runs; only Liquibase's tracking is proven. A
  `runOnChange` routine, trigger or grant file that cannot run on top of its
  own previous version is never exercised, although that is what a real
  upgrade does after an edit and what the README claims is covered.
- **Reproducible scenario**: in a consumer, a `runOnChange="true"` changeset
  whose SQL is `CREATE ROLE x;` (or `CREATE FUNCTION` without `OR REPLACE`).
  `ChangelogReapplyTest` passes; expected a failure.
- **Why existing tests don't catch it**: `LiquibaseSessionTest.surfacesANonIdempotentReapply`
  and `ChangelogReapplyContractTest` cover `runAlways` only.
- **Suggested fix**: on the second pass, force every `runOnChange` changeset to
  re-execute (for example by clearing its stored checksum) and assert no error
  and an unchanged `CatalogSnapshot`. Otherwise correct the README.
- **Suggested regression test**: a fixture `runOnChange` `CREATE TABLE` fails
  the contract.

### LVR-18: `PrivilegeContract` checks only routine EXECUTE and allow-listed types

- **Also reported as**: HC-07
- **Severity**: Medium
- **Confidence**: High (traced).
- **Source locations**: `H/PrivilegeContract.java:114-202`; `H/GrantAssertions.java:216-230` (parity regexes cover only
  `GRANT/REVOKE EXECUTE ON FUNCTION|PROCEDURE`; `callerRole` is not `Pattern.quote`d);
  `DML/src/test/java/io/github/eyupmiduck/dmlutils/PrivilegeTest.java:54-60`
- **Description**: these all pass the contract:
    - `GRANT CREATE ON SCHEMA dml_utils_lib TO PUBLIC` (which, combined with
      LVR-01, is the other half of a search-path attack);
    - `GRANT INSERT ON dml_utils_data.migration_run TO PUBLIC`;
    - a PUBLIC grant on a sequence;
    - a new enum, composite or domain missing from `applicationTypes()`.

  Rollback parity ignores `USAGE` on schemas and types and table DML grants.
  Object ownership is not asserted anywhere.
- **Reproducible scenario**: append `GRANT CREATE ON SCHEMA dml_utils_data TO
  PUBLIC;` to dml_utils' `999-grant-privileges.sql`; `PrivilegeTest` passes.
- **Why existing tests don't catch it**: `GrantAssertionsTest` and
  `PrivilegeContractTest` cover routines and types only.
- **Suggested fix**: assert that no managed schema, relation or sequence has a
  PUBLIC ACL entry; that every non-array type in the managed schemas has a
  non-null `typacl` without PUBLIC `USAGE`; and that managed objects are owned
  by `configuration().ownerUser()`. Extend parity to schema and type `USAGE`
  and table privileges, with `Pattern.quote(callerRole)`.
- **Suggested regression test**: a fixture schema with PUBLIC `CREATE`, and a
  table with PUBLIC `SELECT`, each fail.

### LVR-19: The shared template is keyed only by `databaseName`

- **Also reported as**: HC-08
- **Severity**: Medium
- **Confidence**: High on the mechanism; Low on current consumer impact.
- **Source locations**: `H/PostgresTestBase.java:520-541` (static container; template built only when the container is
  null), `:243-245` (`databaseName + "_template"`), `:596-604`; `H/RehearsalFixture.java:10-14`; dml_utils
  `PostgresTestBase` (`CONFIGURATION` and `UPGRADE_CONFIGURATION` share a database name)
- **Description**: the image, extension hook, master changelog and fixtures all
  come from whichever class runs first in the JVM. A later class with a
  different `Configuration` but the same `databaseName` clones a template built
  from another changelog, with no error. The `postgres.image` override and a
  per-class `postgresImage()` are ignored after the first class. In dml_utils,
  if `BaselineUpgradeTest` runs first, every later test uses a template built
  from the plain master with ddl_utils installed by the hook. The consumer
  code comments acknowledge the risk, but the harness does not enforce it.
- **Reproducible scenario**: `./mvnw -Dtest='BaselineUpgradeTest,LiquibaseTrackingTablesTest' test`
  in dml_utils with `BaselineUpgradeTest` ordered first: the second class
  silently uses the upgrade template.
- **Why existing tests don't catch it**: `PostgresTestBaseTest` and
  `LifecycleCleanupTest` use one configuration.
- **Suggested fix**: record the `Configuration` (minus passwords) and image
  that built the template; throw if a later class differs, or key the
  template by a hash of the configuration.
- **Suggested regression test**: two classes with the same `databaseName` and
  different `masterResource`; the second fails fast or gets its own template.

### LVR-20: `PlpgsqlCheck` skips unattached trigger functions and honours in-body suppression

- **Also reported as**: HC-09
- **Severity**: Medium
- **Confidence**: High for unattached trigger functions (a test asserts the
  skip). Medium for in-body suppression: these are documented plpgsql_check
  features, not run here.
- **Source locations**: `M/PlpgsqlCheck.java:58-79` (the `LATERAL` emits no row for a trigger function without a
  trigger; `plpgsql_check_function_tb(..., fatal_errors => false, all_warnings => true)` leaves `use_incomment_options`
  at its default); `T/PlpgsqlCheckTest.java:253` (`skipsUnattachedTriggerFunctions`)
- **Description**:
    1. A trigger function that is not yet attached, or is shipped for consumers
       to attach, is never analysed, so `NEW.updatd_at` passes.
    2. plpgsql_check honours `-- @plpgsql_check_options: ...` comments and
       `plpgsql_check_pragma('disable:check')` inside the body. A routine can
       mute its own findings without a whitelist entry, bypassing the
       "unexpected finding fails, stale entry fails" design.
- **Reproducible scenario**: add `-- @plpgsql_check_options: without_warnings`
  to a dml_utils routine with a whitelisted warning, and remove the whitelist
  entry. Expected: failure. Hypothesised actual: pass.
- **Why existing tests don't catch it**: no test uses in-comment options or
  pragmas; `skipsUnattachedTriggerFunctions` locks in the skip.
- **Suggested fix**: pass `use_incomment_options => false`; flag
  `plpgsql_check_pragma` (for example as a linter rule); analyse unattached
  trigger functions with a configured relid, or fail when one exists.
- **Suggested regression test**: a routine with a warning and
  `without_warnings` in a comment is still reported; an unattached broken
  trigger function is reported.

### LVR-21: `trigger-create-or-replace` demands `CREATE OR REPLACE CONSTRAINT TRIGGER`, which PostgreSQL rejects

- **Also reported as**: RU-06
- **Severity**: Medium
- **Confidence**: High (PostgreSQL documents that `OR REPLACE` is not supported
  for constraint triggers; the grammar raises an error).
- **Source locations**: `L/rules/TriggerCreateOrReplaceRule.java:100-112`; README `trigger-create-or-replace` section;
  `T/linter/rules/TriggerCreateOrReplaceRuleTest.java:33-35` (asserts the invalid form is accepted);
  `ChangelogLayoutCheckTest.acceptsAConstraintTriggerDeclaration` (uses the plain form)
- **Description**: a plain `CREATE CONSTRAINT TRIGGER` is an on-by-default
  error, and the suggested fix fails at deploy. The only way through is a
  whitelist entry or a suppression, which teaches teams to suppress the rule.
- **Reproducible scenario**: `<sql>CREATE CONSTRAINT TRIGGER t AFTER INSERT ON
  app.x DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION app.f();</sql>`
  with default config gives one error and exit 1; expected no finding.
- **Why existing tests don't catch it**: the test encodes the wrong expectation.
- **Suggested fix**: skip `CONSTRAINT TRIGGER`, or report it at warning level
  with "drop and recreate" advice; never suggest `OR REPLACE` for it.
- **Suggested regression test**: `CREATE CONSTRAINT TRIGGER ...` yields no
  finding (or the dedicated advice).

### LVR-22: `REFRESH MATERIALIZED VIEW CONCURRENTLY` is classified as transaction-forbidden

- **Also reported as**: RU-07
- **Severity**: Medium
- **Confidence**: Medium. The reviewers disagreed: RU says PostgreSQL does not
  call `PreventInTransactionBlock` for it, while LX listed the family as
  "covered correctly". The consolidator's understanding agrees with RU (`REFRESH ... CONCURRENTLY` is routinely run
  inside functions), but it must
  be confirmed against a real server before changing the classifier.
- **Source locations**: `L/sql/TransactionForbiddenClassifier.java:96-97`, `:130-137`, `:317`;
  `L/rules/RuleSupport.java:316`; `T/linter/sql/TransactionForbiddenClassifierTest.java:32-36`
- **Description**: if the statement is allowed in a transaction, the on-by-default
  errors `changeset-run-in-transaction-required` and `changeset-single-statement`
  demand an unnecessary `runInTransaction="false"` changeset. The README's list
  of forbidden statements does not mention it, so the documentation and the
  code already disagree.
- **Reproducible scenario**: first, against PostgreSQL 16–19, run
  `BEGIN; REFRESH MATERIALIZED VIEW CONCURRENTLY mv; COMMIT;` on a view with a
  unique index. If it succeeds, `<sql>REFRESH MATERIALIZED VIEW CONCURRENTLY
  app.mv;</sql>` in a transactional changeset is a false error.
- **Why existing tests don't catch it**: the classifier test asserts the
  classification; no test runs the statement against PostgreSQL.
- **Suggested fix**: add a Testcontainers test that runs every classified family
  inside `BEGIN` and asserts the error `25001`; remove any family that does not
  raise it.
- **Suggested regression test**: that parameterised live test.

### LVR-23: Inline suppressions bypass the fail-closed whitelist

- **Also reported as**: RU-08, TQ-07
- **Severity**: Medium
- **Confidence**: High (traced).
- **Source locations**: `L/Linter.java:338-351` (`suppressions` merges forward, rollback and routine bodies), `:357`
  (accepts a `DIRECTIVE` token), `:383-385` (no rule ids before `reason=` means suppress all), `:253`, `:277`, `:297`;
  `L/lexer/SqlLexer.java:162-168`
- **Description**:
    - `-- liquibase-linter:ignore reason=x` with no rule id disables every rule,
      including error rules, for the whole changeset.
    - Rule ids written after `reason=` are part of the reason, so the
      suppression silently becomes suppress-all.
    - It works from forward SQL, rollback SQL, or a comment inside a routine
      body.
    - Suppressed findings are dropped before reporting, so TTY, JSON and SARIF
      carry no record, and an unused suppression is never stale.
    - The no-space form `--liquibase-linter:ignore` lexes as a `DIRECTIVE` and is
      honoured only through an untested branch.
- **Reproducible scenario**: forward `ALTER TABLE app.orders ADD COLUMN note
  text;` with a rollback whose first line is `-- liquibase-linter:ignore
  reason=tmp`. Expected (hardened): the forward finding is still reported, or
  at least recorded as suppressed. Actual: no findings, exit 0.
- **Why existing tests don't catch it**: `LinterTest.suppressesFindingsWithAnInlineComment`,
  `suppressesOnlyTheNamedRule` and `suppressesFindingsInsideARoutineBody` assert
  the broad behaviour, always with the spaced form and ids before `reason=`.
- **Suggested fix**: require explicit rule ids (or a config switch that forbids
  suppress-all); reject ids after `reason=`; scope a suppression to the
  direction (ideally the statement) it precedes; report unused suppressions as
  stale; emit suppressed findings in SARIF `suppressions` and the summary.
- **Suggested regression test**: a rollback-only suppression does not hide a
  forward finding; an unused named suppression fails; the no-space form and
  ids-after-reason forms are pinned.

### LVR-24: A single-selector whitelist entry is a permanent catch-all

- **Also reported as**: RU-10
- **Severity**: Medium
- **Confidence**: High.
- **Source locations**: `L/config/Whitelist.java` (`AllowedFinding` requires only one of rule, file, changeset or
  statement; `matches`; `apply`)
- **Description**: `- rule: block-raw-alter-table` or `- file: changes/changes.xml`
  accepts every current and future finding of that rule or file, and only goes
  stale when all of them disappear. The class Javadoc claims the checks keep
  the whitelist "from becoming a catch-all".
- **Reproducible scenario**: whitelist `- rule: block-raw-alter-table` with
  `reason: legacy 001`; changeset 001 and a new 099 both have raw `ALTER TABLE`.
  Expected: 099 reported. Actual: both accepted, exit 0.
- **Why existing tests don't catch it**: `WhitelistTest` and
  `LinterCliTest.suppressesWhitelistedFindings` test matching and ambiguity,
  not breadth.
- **Suggested fix**: require `rule` plus `changeset` (or `rule` plus `file`);
  `--update-whitelist` already writes narrow entries. Alternatively record and
  enforce the number of findings each entry matches.
- **Suggested regression test**: an entry without `rule` or without
  `changeset`/`file` is rejected at load.

### LVR-25: Formatted-SQL boolean and attribute parsing does not follow Liquibase's formatted-SQL parser

- **Also reported as**: LX-04
- **Severity**: Medium (latent for both consumers)
- **Confidence**: High. Liquibase 5.0.4 `AbstractFormattedChangeLogParser`
  matches `runInTransaction:(\w+)` and uses `Boolean.parseBoolean` (lines 167,
  979-994); `ignore` likewise (line 746).
- **Source locations**: `L/model/FormattedSqlChangelog.java:231-237` (accepts `=` and quoted values), `:328-340` (uses
  `LiquibaseBoolean`), `:380`, `:401-402`; `L/model/LiquibaseBoolean.java:30-33`
- **Description**: in formatted SQL, Liquibase treats any value other than
  `true` as false and ignores `name=value` and `name:"value"`. The linter:
    - drops a changeset with `ignore:yes|y|t|on|1`, which Liquibase **runs**;
    - treats `runInTransaction:yes|on|1` as transactional, while Liquibase runs
      it in autocommit;
    - treats `runInTransaction:"false"` or `=false` as non-transactional, so a
      lone `CREATE INDEX CONCURRENTLY` passes and then fails at deploy.
- **Reproducible scenario**:
  ```sql
  --liquibase formatted sql
  --changeset a:1 ignore:yes
  ALTER TABLE big ADD COLUMN c int;
  --changeset a:2 runInTransaction="false"
  CREATE INDEX CONCURRENTLY i ON t (c);
  ```
  Expected: `block-raw-alter-table` on a:1 and `run-in-transaction-required` on
  a:2. Actual: none.
- **Why existing tests don't catch it**: `FormattedSqlChangelogTest.parsesLiquibaseBooleanSpellings`
  (lines 258-267) asserts `runInTransaction:yes` is true, encoding the wrong
  semantics.
- **Suggested fix**: for formatted SQL accept only `true`/`false` after `:` and
  fail closed on anything else, including `=` and quoted values. Keep
  `LiquibaseBoolean` for XML.
- **Suggested regression test**: a parameterised test over
  `yes,1,on,t,y,"false",=false` expecting an error (or Liquibase's value).

### LVR-26: Formatted-SQL directive recognition is narrower than Liquibase's

- **Also reported as**: LX-05
- **Severity**: Medium (latent)
- **Confidence**: High. Liquibase uses `\s*--[\s]*changeset\s+...`,
  `\s*--[\s]*rollback (.*)` and `^\s*--\s*liquibase\s*formatted.*`
  (`AbstractFormattedChangeLogParser.java:62, 72, 81`).
- **Source locations**: `L/model/FormattedSqlChangelog.java:58-59`, `:102`, `:130`, `:173-177`, `:189-196`;
  `M/ChangelogIncludes.java:213` (`isFormattedSql` exact match)
- **Description**: `-- changeset a:2` with a space becomes a comment, so
  changeset 2's SQL is linted with changeset 1's attributes (and not at all if
  1 is `ignore:true` or another `dbms`). `-- rollback ...` is lost, giving a
  false `changeset-rollback-required`. Under `includeAll`, a file starting with
  `-- liquibase formatted sql` is treated as one raw transactional change.
- **Reproducible scenario**:
  ```sql
  --liquibase formatted sql
  --changeset a:1 ignore:true
  SELECT 1;
  -- changeset a:2
  CREATE INDEX i ON big (c);
  ```
  Parsed as 0 changesets; Liquibase runs `a:2`.
- **Why existing tests don't catch it**: tests only use directives with no
  space after `--`.
- **Suggested fix**: use Liquibase's regexes, shared between `ChangelogIncludes`
  and `FormattedSqlChangelog`.
- **Suggested regression test**: the file above (1 changeset, `a:2`), a
  `-- rollback` case, and an `includeAll` of a spaced-marker file.

### LVR-27: Includes nested in `<modifyChangeSets>` are never linted; `includeAll resourceFilter` is ignored

- **Also reported as**: LX-06
- **Severity**: Medium (latent)
- **Confidence**: High (Liquibase `DatabaseChangeLog.handleModifyChangeSets`,
  line 728, processes nested includes; `resourceFilter` is honoured at lines
  639-641).
- **Source locations**: `L/model/ChangelogModel.java:157-160` (`default -> {}`); `M/ChangelogValidator.java:321-339`
  (does follow them via `getElementsByTagNameNS`); `M/ChangelogIncludes.java:41-42` (`REJECTED_ATTRIBUTES` lacks
  `resourceFilter`)
- **Description**: changesets reached through `<modifyChangeSets runWith="..."><include .../></modifyChangeSets>`
  never reach the rules. `includeAll resourceFilter="..."` is ignored, so the
  linter lints files Liquibase skips.
- **Reproducible scenario**: a master whose only child is
  `<modifyChangeSets runWith="jdbc"><include file="a.xml" relativeToChangelogFile="true"/></modifyChangeSets>`,
  with `a.xml` containing a raw `ALTER TABLE`. `ChangelogModel.changesets`
  returns an empty list; expected 1.
- **Why existing tests don't catch it**: no test covers `modifyChangeSets` or
  `resourceFilter`.
- **Suggested fix**: recurse into `modifyChangeSets` children and apply or
  reject `runWith`/`endDelimiter`/`stripComments`; add `resourceFilter` to
  `REJECTED_ATTRIBUTES`.
- **Suggested regression test**: the snippet above, plus an
  `includeAll resourceFilter=` rejection test.

### LVR-28: The default delimiter does not match Liquibase

- **Also reported as**: LX-07
- **Severity**: Medium (latent)
- **Confidence**: High (Liquibase `StringUtil.isDelimiter` and
  `processMultiLineSQL`; `ChangeSetService.getEndDelimiter` returns null by
  default).
- **Source locations**: `L/model/ChangelogModel.java:55`, `:842-844` (absent maps to `";"`);
  `L/model/FormattedSqlChangelog.java:387`, `:394`; `L/sql/SqlStatementSplitter.java:114`, `:248-271`
- **Description**: with no `endDelimiter`, Liquibase splits on `;` **and** on
  `GO` or `/` at the start of a line. The linter splits on `;` only, so it
  sees one statement where Liquibase runs two, which hides the
  partial-application hazard in a `runInTransaction="false"` changeset.
  Conversely, Liquibase never splits between `BEGIN` and `END`, so a `BEGIN
  ATOMIC` body is one statement there but several in the linter, inflating
  `prefer-single-statement` and `rollback-parity` counts.
- **Reproducible scenario**:
  ```xml
  <changeSet id="001-x" author="a" runInTransaction="false" dbms="postgresql">
    <sql>CREATE INDEX CONCURRENTLY i_a ON t (a)
  /
  CREATE INDEX CONCURRENTLY i_b ON t (b)</sql>
  </changeSet>
  ```
  Linter: 1 statement, no `changeset-single-statement`. Liquibase: 2.
- **Why existing tests don't catch it**: the `GO` and `/` tests use an
  explicit delimiter; nothing models the absent default or `BEGIN ATOMIC`.
- **Suggested fix**: model "absent" separately from `";"` and, on that path,
  also split on a line that is only `GO` or `/`. Count `BEGIN ATOMIC ... END`
  as one statement.
- **Suggested regression test**: the XML above, and a `BEGIN ATOMIC` sqlFile
  counted as one command.

### LVR-29: A UTF-8 BOM in a `sqlFile` defeats start-anchored classification

- **Also reported as**: LX-08
- **Severity**: Medium (latent)
- **Confidence**: High (Liquibase reads through `BomAwareInputStream` and
  honours `encoding`).
- **Source locations**: `L/Linter.java:409` (`Files.readString`, BOM kept); `L/lexer/SqlLexer.java:223-232` (U+FEFF
  becomes ERROR); `L/sql/TransactionForbiddenClassifier.java:96-109` (`reindexFamily`, `detachPartitionFamily`,
  `isRefreshMaterializedViewConcurrently`, `isAlterTypeAddValue` use `startsWith` over all non-trivia tokens);
  `L/model/FormattedSqlChangelog.java:200` and `M/ChangelogIncludes.java:207` already strip the BOM
- **Description**: a BOM-prefixed file starts with a non-trivia ERROR token,
  so the first statement is not classified. `RequireDbmsPostgresqlRule`,
  `DuplicateObjectRule` and `OrderingDependencyRule` also use `startsWith`.
- **Reproducible scenario**:
  `TransactionForbiddenClassifier.familyOf(SqlLexer.tokenize("﻿REINDEX INDEX CONCURRENTLY idx"), 17)`
  is empty; expected `REINDEX_CONCURRENTLY`.
- **Why existing tests don't catch it**: BOM handling is tested only for
  formatted-SQL detection.
- **Suggested fix**: strip a leading BOM in `Linter.units` (and in the
  `ChangelogLayoutCheck` and `RoutineFileCheck` readers); honour `encoding` or
  reject non-UTF-8 values.
- **Suggested regression test**: the `familyOf` case above, and a `LinterTest`
  with a BOM `sqlFile`.

### LVR-30: `TransactionForbiddenClassifier` is incomplete, including committing `CALL` procedures

- **Also reported as**: LX-09
- **Severity**: Medium (Low for the exotic families; Medium for the `CALL` gap,
  which the consumers use)
- **Confidence**: High on the PostgreSQL facts; Medium on impact.
- **Source locations**: `L/sql/TransactionForbiddenClassifier.java:64-111`, `:302-368`; dml_utils changesets
  010/011/013/014 (`CALL ddl_utils.ensure_*`)
- **Description**:
    - Missing families: `CLUSTER` with no table (and on a partitioned table,
      PG15+), `ALTER DATABASE ... SET TABLESPACE`, `CREATE SUBSCRIPTION` (with a
      slot), `DROP SUBSCRIPTION` (with a slot), `ALTER SUBSCRIPTION ... REFRESH
    PUBLICATION` and publication changes with refresh, `DISCARD ALL`, `COMMIT
    PREPARED` and `ROLLBACK PREPARED`.
    - The consumers' `CALL ddl_utils.ensure_*` procedures commit, so each must be
      alone in a `runInTransaction="false"` changeset. The classifier cannot know
      that, so two such calls in one changeset only get the opt-in
      `prefer-single-statement` warning, which does not gate (LVR-12).
- **Reproducible scenario**: `familyOf(SqlLexer.tokenize("CLUSTER"), 17)` is
  empty. A non-transactional changeset with two `CALL ddl_utils.ensure_*`
  statements gives no error.
- **Why existing tests don't catch it**: `TransactionForbiddenClassifierTest.forbiddenStatements`
  lists only the implemented families.
- **Suggested fix**: add the families; add a config option such as
  `committingProcedures: [ddl_utils.ensure_*]` that classifies matching `CALL`
  statements as transaction-forbidden.
- **Suggested regression test**: extend `forbiddenStatements`; a config-driven
  `CALL` case.

### LVR-31: `RoutineBodies` extracts parameters only for `AS $...$` bodies

- **Also reported as**: LX-10
- **Severity**: Medium
- **Confidence**: High (traced).
- **Source locations**: `L/model/RoutineBodies.java:88-110`; `L/rules/RoutineArgumentNamingRule.java:166-178`; dml_utils
  `functions/dml_utils/migration_run_summary.sql`, `dml_utils_lib/primary_key_attributes.sql` and six others (unprefixed
  `RETURNS TABLE` columns)
- **Description**: `BEGIN ATOMIC`, `RETURN expr` and single-quoted bodies fall
  back to a bare body with no parameters, so `routine-argument-naming` skips
  them. `RETURNS TABLE (...)` columns are OUT parameters in PostgreSQL but are
  never parsed. In dml_utils, 8 functions declare unprefixed `RETURNS TABLE`
  columns while sibling functions use `o_`; the project should decide whether
  the naming rule covers them.
- **Reproducible scenario**: `RoutineBodies.find(...)` over `CREATE FUNCTION f(x
  int) RETURNS int LANGUAGE sql RETURN x;` returns one body with
  `kind() == UNKNOWN` and no parameters; expected a FUNCTION body with `x`.
- **Why existing tests don't catch it**: `RoutineBodiesTest` covers only
  dollar-quoted bodies.
- **Suggested fix**: parse the declaration header (name, parameters,
  `RETURNS TABLE`) independently of the body form; for `BEGIN ATOMIC`, take the
  body up to the matching `END`.
- **Suggested regression test**: the three body forms, plus `RETURNS TABLE (x
  int)` expecting an OUT parameter.

### LVR-32: The include graph is expanded without a budget

- **Also reported as**: SC-01
- **Severity**: Medium
- **Confidence**: High (traced; not run).
- **Source locations**: `L/model/ChangelogModel.java:105-166` (`visit()` tracks only the active chain; no memo or
  budget), `:123-124` (two XML parses per visit), `:137`, `:152`; `L/cli/LinterCli.java:114`;
  `M/ChangelogLayoutCheck.java:94`; `T/linter/model/ChangelogModelTest.java:124-150` (re-visiting a diamond is
  intentional); for contrast `M/ChangelogValidator.java:290-317` de-duplicates
- **Description**: re-visiting a repeated include matches Liquibase, but
  nothing limits the total work. A chain of N files, each including the next
  twice, causes 2^N visits, each with two parses and a copy of the changesets.
  `SECURITY.md` lists hang and memory-exhaustion input as in scope, and the
  reusable workflow runs the CLI over pull-request changelogs.
- **Reproducible scenario**: `master.xml` includes `l1.xml`; each `l{i}.xml`
  (i = 1..29) includes `l{i+1}.xml` twice; `l30.xml` has one changeset. Run the
  CLI. Expected: about 31 parses, or a clear budget error. Actual: about 2^30
  visits until the CI timeout or an `OutOfMemoryError`.
- **Why existing tests don't catch it**: `visitsARepeatedIncludeInEveryBranch`
  checks a two-branch diamond only.
- **Suggested fix**: cache the parsed document and line map per normalised
  path; enforce a global budget on visits and accumulated changesets, failing
  with the include chain in the message.
- **Suggested regression test**: a 40-level doubling chain under
  `assertTimeoutPreemptively(Duration.ofSeconds(5), ...)`, expecting the budget
  error.

### LVR-33: No API compatibility gate on the published jars

- **Also reported as**: SC-02
- **Severity**: Medium
- **Confidence**: High (confirmed across release tags).
- **Source locations**: `pom.xml:241-280` (test-jar publication; no japicmp, revapi or clirr); `CONTRIBUTING.md:64-75`;
  `pom.xml:31-37` (the test-jar is compiled against jOOQ 3.21.10, Liquibase 5.0.4, Testcontainers 2.0.5);
  `DML/../pom.xml:50-56`, `DDL/../pom.xml:27-33`
- **Description**: consumers subclass the contracts and override `protected`
  hooks, so a rename breaks them. Breaking changes have already shipped:
    - v1.6.1 → v1.6.2 (patch): `PostgresTestBase.postgresImage()` changed from
      `protected static` to an instance method.
    - v1.10.0 → v1.11.0 (minor): `SqlUnit.commands()` was removed.
    - v1.12.0 → v1.13.0 (minor): 13 protected hooks were removed from
      `PostgresTestBase` in favour of `projectProfile()`.

  The test-jar's test-scope dependencies are not transitive, so a consumer
  that bumps jOOQ or Liquibase first only finds a skew at run time, and its
  `dependencyConvergence` rule cannot see it.
- **Reproducible scenario**: in a consumer pinned to 1.12.0, override
  `databaseName()`; bump to 1.13.0; the build fails with "method does not
  override or implement a method from a supertype".
- **Why existing tests don't catch it**: the library's own contract tests are
  recompiled with the contracts; no workflow builds a consumer against a
  snapshot.
- **Suggested fix**: add `japicmp-maven-plugin` against the previous release
  for the main and `tests` jars, failing on breaks outside a major bump unless
  accepted in a documented list. Deprecate a hook for one minor release before
  removing it. Document the dependency versions the test-jar is built against.
- **Suggested regression test**: the japicmp execution in `verify`; optionally
  a scheduled workflow that builds both consumers against `main`.

### LVR-34: The publish workflow does not check that the tag is on `main` or that CI passed

- **Also reported as**: SC-05
- **Severity**: Medium
- **Confidence**: Medium (workflow logic confirmed; the `release` environment's
  protection rules and tag rulesets are repository settings not visible here).
- **Source locations**: `.github/workflows/publish.yml:3-6` (any `v*` tag), `:20` (`environment: release`), `:48-70`
  (only "tag equals POM version"), `:72-75` (`mvn deploy` runs the full lifecycle with the `packages: write` token in
  the environment), `:51` (`help:evaluate` resolves an unpinned `maven-help-plugin`); `pom.xml` (no
  `project.build.outputTimestamp`, no SBOM or provenance; `src/main/resources` filtered);
  `docs/adr/0002-linter-packaging-and-consumption.md` (says the CLI jar is attached to a GitHub Release; `publish.yml`
  creates none, and README lines 100-101 say GitHub Packages only)
- **Description**: anyone who can push a tag can publish from an unreviewed
  branch commit. The environment reviewer, if configured, approves without a
  CI signal tied to the commit. The token is visible to every build plugin and
  test, not just the deploy step.
- **Reproducible scenario**: on a feature branch set the version to 1.15.3,
  tag that commit `v1.15.3` and push the tag. The publish job runs and, after
  any environment approval, deploys 1.15.3.
- **Why existing tests don't catch it**: zizmor audits workflow syntax and
  permissions, not release policy; `build.yml` is not a prerequisite.
- **Suggested fix**: in `publish.yml`, require `git merge-base --is-ancestor
  "$GITHUB_SHA" origin/main` and a green `build` check for the commit; split
  into a token-free `verify` job and a `deploy -DskipTests` step holding the
  token; pin `maven-help-plugin`; add `project.build.outputTimestamp` and build
  provenance; restrict `v*` tag creation with a ruleset; correct ADR 0002. (dml_utils and ddl_utils already use a
  `cut-release.sh` that refuses a
  non-`main` tag; the same guard belongs in the workflow.)
- **Suggested regression test**: a workflow check that fails when the tag
  commit is not on `main`.

### LVR-35: CRLF line endings are never fed to the lexer or splitter in tests

- **Also reported as**: TQ-01
- **Severity**: Medium
- **Confidence**: High.
- **Source locations**: `L/lexer/SqlLexer.java:267` (CRLF guard in `consumeTo`);
  `L/sql/SqlStatementSplitter.java:325-329` (`countNewlines`), `:343-351` (`nextLineStart`);
  `T/linter/lexer/SqlLexerTest.java:204`, `:419`, `:449`
- **Description**: no test lexes or splits CRLF SQL, although a Windows checkout
  with `core.autocrlf=true` produces it. Two line counters (the lexer's and the
  splitter's dollar-delimiter line scan) must agree.
- **Reproducible scenario**: at `SqlLexer.java:267`, drop the
  `sql.charAt(position) != '\n'` condition so every CRLF counts as two lines;
  all tests pass, while findings move to wrong lines. At
  `SqlStatementSplitter.java:328`, delete `i++`; no test fails.
- **Why existing tests don't catch it**: only bare `\r` and `\n` are tested.
- **Suggested test**: lex `"SELECT 1\r\nFROM t\r\n  x"` and assert positions;
  parameterise the dollar-delimiter splitter tests over `\n`, `\r\n` and `\r`;
  one end-to-end `LinterTest` with a CRLF file and a line assertion.

### LVR-36: Contract self-tests are positive-only;

`PlpgsqlCheckContract` never runs here; several contracts pass vacuously

- **Also reported as**: TQ-03
- **Severity**: Medium
- **Confidence**: High.
- **Source locations**:
    - `T/testing/*ContractTest.java` (none has a failing fixture; most are empty subclasses)
    - `T/testing/PlpgsqlCheckContractTest.java` (does not extend the contract; `H/PlpgsqlCheckContract.java:37` never
      executes)
    - `H/RoutineFileContract.java:53` with `M/RoutineFileCheck.java:219-221` (missing `functions/`, `procedures/` or
      `triggers/` gives no violations)
    - `H/ChangelogNamingContract.java:81`, `:92` with `H/ChangelogAssertions.java:65-84` (no non-empty guard)
    - `H/RoutineAssertions.java:67-79` and `PlpgsqlCheck.findFindings` (a schema with zero PL/pgSQL routines passes)
- **Description**: the helpers have negative tests, but nothing proves a
  contract **as inherited** fails. A swapped argument, a wrong profile accessor
  or an assertion on a discarded result would survive. Several contracts have
  no "inspected something" guard, so a consumer misconfiguration (wrong
  `changesRoot()`, a typo in `routineSchemas()`) becomes a silent pass.
  `CommentContract`, `AuditColumnsContract`, `RollbackSignatureContract` and
  `PrivilegeContract` already have such guards.
- **Reproducible scenario**: in `RoutineFileContract.routineAndTriggerFilesMatchTheirPaths`,
  pass `changesRoot().resolve("nope")`; `RoutineFileContractTest` still passes.
- **Why existing tests don't catch it**: every self-test supplies a compliant
  fixture only.
- **Suggested test**: for each contract, a nested negative subclass on a
  deliberately bad fixture, run through JUnit's `EngineTestKit`, asserting
  failure and message. Reuse the `PlpgsqlCheckTest` image for a real
  `PlpgsqlCheckContract` subclass. Add non-empty guards (at least one routine
  file, one PL/pgSQL routine analysed, one changeset id checked), each tested.

### LVR-37: Table-name extraction for `IF EXISTS`/`ONLY` and the reported locations are untested

- **Also reported as**: TQ-05
- **Severity**: Medium
- **Confidence**: High.
- **Source locations**: `L/rules/RequireNotValidConstraintRule.java:151-156`, `:184-191`;
  `L/rules/BlockRawAlterTableRule.java:95-106`; `T/linter/rules/RequireNotValidConstraintRuleTest.java:29-154`;
  `T/linter/rules/BlockRawAlterTableRuleTest.java:84-106`
- **Description**: the same-changeset fresh-table exemption depends on
  extracting the right table name. `ALTER TABLE ONLY t ADD CONSTRAINT ...` is
  the pg_dump form and common for partitioned parents. No test covers
  `IF EXISTS`/`ONLY`, and no test checks this rule's line or column.
- **Reproducible scenario**: delete lines 151-156; `CREATE TABLE t (x int);
  ALTER TABLE ONLY t ADD CONSTRAINT c CHECK (x > 0)` is now reported as
  "existing table only", and every test passes. Change `tokens.get(add)` to
  `tokens.get(i)` at line 184; every test passes.
- **Why existing tests don't catch it**: tests assert sizes, not table names
  or locations.
- **Suggested test**: parameterise over `ALTER TABLE IF EXISTS t`,
  `ALTER TABLE ONLY t` and `ALTER TABLE IF EXISTS ONLY s.t`; assert the
  exemption, the message's table name, and that `line()`/`column()` point at
  `ADD`.

### LVR-38: The coverage gate is bundle-only, excludes the shipped harness, and there is no mutation testing

- **Also reported as**: TQ-09
- **Severity**: Medium
- **Confidence**: High.
- **Source locations**: `pom.xml:265-305` (one `BUNDLE` rule: LINE ≥ 0.90, BRANCH ≥ 0.80); `pom.xml:310-350` (the
  `testing` package published as the `tests` jar); no pitest plugin
- **Description**: JaCoCo measures only `target/classes`. The roughly 7,200
  non-test lines under `H/` (`PostgresTestBase` alone is 1,516) are inherited
  by both consumers but have no coverage gate. The bundle-wide threshold lets a
  single rule fall to low branch coverage. LVR-35, LVR-37, LVR-51 and LVR-52
  are all surviving mutants that line coverage cannot see.
- **Reproducible scenario**: delete the `IF NOT EXISTS` handling in
  `TransactionForbiddenClassifier` (`:251-257`); no test reaches it and the
  bundle ratio barely moves.
- **Why existing tests don't catch it**: a gate-design gap.
- **Suggested test**: per-package `BRANCH` minimums for `linter.lexer`,
  `linter.sql` and `linter.rules`; a scheduled or `-Ppit` PIT run scoped to the
  lexer, splitter, classifier and safety rules; a coverage floor for the
  harness, via `EngineTestKit` suites.

### LVR-39: Environment-dependent tests

- **Also reported as**: TQ-10
- **Severity**: Medium
- **Confidence**: Medium.
- **Source locations**: `T/PlpgsqlCheckTest.java:75-90` (builds `postgres:<tag>` and runs
  `apt-get install postgresql-<major>-plpgsql-check` in `@BeforeAll`); `.github/workflows/build.yml` (matrix 16–19
  alpine); `.github/workflows/postgres-bleeding-edge.yml` (newest tag, including beta/rc);
  `H/PostgresTestBase.java:77-82` (`postgres.image`, default `postgres:17-alpine`)
- **Description**: every CI leg and the publish run depend on Debian and PGDG
  mirrors at test time. On a new major's beta, the plpgsql_check package is
  often not yet published, so the weekly sweep can fail for reasons unrelated
  to the code. If `-Dpostgres.image` stopped reaching the forked JVM, all four
  matrix legs would silently run on 17; nothing asserts the server version.
- **Reproducible scenario**: rename the `postgres.image` property in
  `PostgresTestBase`; the matrix collapses to one version and stays green.
- **Why existing tests don't catch it**: no test reads `server_version_num`.
- **Suggested test**: assert `current_setting('server_version_num')::int / 10000`
  equals the major parsed from `postgres.image`; build or cache the
  plpgsql_check image once per workflow; make a missing package for a
  pre-release major an explicit assumption in the sweep only.

### LVR-40: No consumer-corpus lint run before release and no golden finding set

- **Also reported as**: TQ-11
- **Severity**: Medium
- **Confidence**: High.
- **Source locations**: `src/test/resources/db/changelog/` (one `SELECT 1;` changeset);
  `src/test/resources/sarif/sample-changelog.xml`; `.github/workflows/publish.yml`; `.github/workflows/linter-sarif.yml`
- **Description**: the consumers' roughly 500 `.sql` files are linted only
  after a release, when a consumer bumps the version. A lexer, splitter or rule
  change that adds false positives on real routine-heavy SQL ships green here,
  and if it is "fixed" by whitelisting, the false positive becomes permanent.
- **Reproducible scenario**: a change that mis-detects a nested
  `$fn$ ... $$ ... $$ ... $fn$` body ships; it is only seen when a consumer's
  bump PR fails.
- **Why existing tests don't catch it**: all rule and lexer tests are synthetic.
- **Suggested test**: a CI job that checks out both consumers at their pinned
  SHAs and runs the shaded CLI with their config and whitelist, asserting a
  golden JSON finding list (rule, file, line, statement) so additions and
  removals show in review. Alternatively vendor a consumer-shaped corpus.

---

## Low

### LVR-41: The fresh-table exemptions trust `CREATE TABLE IF NOT EXISTS`; `ADD UNIQUE`/

`ADD PRIMARY KEY` index builds are not covered

- **Also reported as**: RU-14
- **Severity**: Low
- **Confidence**: High.
- **Source locations**: `L/rules/RuleSupport.java:193-205` (`createdTableNameIndex`); `L/rules/ConcurrentIndexes.java`
  (`tablesCreatedIn`); `L/rules/RequireNotValidConstraintRule.java` (CHECK and FK only)
- **Description**: when `CREATE TABLE IF NOT EXISTS app.orders` is a no-op on
  an existing table, a following `CREATE INDEX ... ON app.orders` or validating
  `ADD CONSTRAINT` in the same changeset is still exempted. `ALTER TABLE t ADD
  UNIQUE (c)` or `ADD PRIMARY KEY (c)` without `USING INDEX` builds an index
  under ACCESS EXCLUSIVE and no opt-in rule reports it (only
  `block-raw-alter-table`, when on).
- **Reproducible scenario**: `CREATE TABLE IF NOT EXISTS app.orders (id int);
  CREATE INDEX orders_id_idx ON app.orders (id);` with
  `require-concurrent-index-creation` included: 0 warnings, expected 1.
- **Why existing tests don't catch it**: only the plain `CREATE TABLE`
  exemption is tested.
- **Suggested fix**: do not treat `IF NOT EXISTS` creations as fresh; report
  `ADD UNIQUE`/`ADD PRIMARY KEY` without `USING INDEX` in
  `require-concurrent-index-creation`.
- **Suggested regression test**: the scenario above, plus `ALTER TABLE t ADD
  UNIQUE (c)`.

### LVR-42: ERROR tokens are never reported

- **Also reported as**: LX-11
- **Severity**: Low (it amplifies LVR-10)
- **Confidence**: High.
- **Source locations**: `L/lexer/SqlLexer.java:13-15` (claims to fail closed), `:170-209`; the only consumer of
  `TokenType.ERROR` is `L/sql/SqlStatementSplitter.java:252`
- **Description**: when the SQL the linter lexes differs from what PostgreSQL
  receives (LVR-10's comment text, `standard_conforming_strings=off` strings, an
  unresolved `${...}` in a quote, psql meta-commands), one ERROR token can
  swallow the rest of the file with no diagnostic.
- **Reproducible scenario**: `SqlLexer.tokenize("SELECT 'x;\nALTER TABLE t ADD
  COLUMN c int;")` gives `[SELECT, WS, ERROR]`, and `block-raw-alter-table`
  reports nothing.
- **Why existing tests don't catch it**: tests assert ERROR tokens are produced,
  not surfaced.
- **Suggested fix**: a built-in error-severity `sql-lex-error` finding for any
  ERROR token that runs to the end of input (or any multi-character one).
- **Suggested regression test**: a `LinterTest` with an unterminated string
  expecting that finding.

### LVR-43: `SchemaLayeringCheck` scans only routine text

- **Also reported as**: HC-10
- **Severity**: Low
- **Confidence**: High (partly documented).
- **Source locations**: `M/SchemaLayeringCheck.java:13-34`, `:70-118`; README "Schema layering"
- **Description**: missed upward dependencies include a trigger on a lower
  table running a higher-schema function, a column default or domain CHECK
  calling one, a view, FK or column type using a higher-schema type, a lower
  routine whose `proconfig` `search_path` names a higher schema, and
  `BEGIN ATOMIC` bodies. `pg_depend` would catch these exactly.
- **Reproducible scenario**: `CREATE OR REPLACE TRIGGER x BEFORE UPDATE ON
  dml_utils_data.migration_run FOR EACH ROW EXECUTE FUNCTION
  dml_utils_lib.some_fn();` passes `SchemaLayeringTest`.
- **Why existing tests don't catch it**: only routine-body references are tested.
- **Suggested fix**: add a `pg_depend`-based pass over lower-schema objects
  whose `refobjid` is in a higher schema, and scan `proconfig`.
- **Suggested regression test**: a lower-schema trigger and a lower-schema
  column default referencing a higher-schema function are each reported.

### LVR-44: On PostgreSQL 18+, named NOT NULL constraints make upgrade comparisons fail after a column rename

- **Also reported as**: HC-11
- **Severity**: Low (a false failure, not a false pass)
- **Confidence**: Medium (from PostgreSQL 18 semantics; not run).
- **Source locations**: `H/CatalogSnapshot.java:331-344` (keyed by `conname`, all `contype`s including PG18 `n`),
  `:374-387` (domain constraints by name)
- **Description**: on PG18, `ALTER TABLE ... RENAME COLUMN a TO b` keeps the
  constraint `t_a_not_null`, while a fresh build creates `t_b_not_null`, so the
  upgrade comparison reports a missing/unexpected pair on PG18 and 19 only.
  This could push maintainers to disable the comparison.
- **Reproducible scenario**: on PG18, release N creates `t(a int NOT NULL)` and
  release N+1 renames `a` to `b`; the comparison fails.
- **Why existing tests don't catch it**: `CatalogSnapshotTest` runs on the
  default 17 image.
- **Suggested fix**: key `contype = 'n'` constraints by relation and column,
  with the name in the document only.
- **Suggested regression test**: on PG18, a renamed NOT NULL column compares
  equal to a fresh build.

### LVR-45: Before the snapshot-bump PR merges, the upgrade test compares against N-1

- **Also reported as**: HC-12
- **Severity**: Low
- **Confidence**: High.
- **Source locations**: `H/PublishedRelease.java:153-158`; `H/MavenVersion.java:370-401`
- **Description**: after `vX.Y.Z` is published, `main` stays at
  `X.Y.Z-SNAPSHOT` until the automated bump PR merges. Since `X.Y.Z` is above
  `X.Y.Z-SNAPSHOT`, the selected baseline is the release before it. In that
  window, a PR that edits an `X.Y.Z` changeset in place passes.
- **Reproducible scenario**: release 1.2.3 with `main` still at
  `1.2.3-SNAPSHOT`; a PR editing a 1.2.3-only changeset passes.
- **Why existing tests don't catch it**: `PublishedReleaseTest.selectsTheHighestReleaseBelowTheCurrentVersion`
  asserts the strict-below rule.
- **Suggested fix**: when the current version is `-SNAPSHOT` and its release
  already exists, select that release, or fail with "bump the revision".
- **Suggested regression test**: current `1.2.3-SNAPSHOT` with `1.2.3`
  published selects `1.2.3` (or fails).

### LVR-46: The JSON and TTY reporters omit `statement`

- **Also reported as**: RU-12
- **Severity**: Low
- **Confidence**: High.
- **Source locations**: `L/report/JsonReporter.java:20-33`; `L/report/TtyReporter.java`
- **Description**: users writing a whitelist entry cannot see the `statement`
  label needed to narrow it, which encourages broad entries (LVR-24).
- **Reproducible scenario**: any finding rendered with `--reporter json` has no
  `"statement"` key.
- **Why existing tests don't catch it**: `JsonReporterTest` asserts the current
  shape.
- **Suggested fix**: add `"statement"` to JSON and `[rule-id: statement]` to TTY.
- **Suggested regression test**: a JSON shape assertion including `statement`.

### LVR-47: SARIF location issues

- **Also reported as**: RU-13
- **Severity**: Low
- **Confidence**: Medium (traced; GitHub's handling inferred).
- **Source locations**: `L/report/SarifReporter.java:64`, `:135`; `L/Linter.java:414`; `L/rules/DynamicSqlRule.java`
  (`position`)
- **Description**:
    1. A file outside the working directory is emitted as `/abs/path` without a
       `file:` scheme or `uriBaseId`.
    2. SARIF's default `columnKind` is UTF-16 code units, while the lexer counts
       code points.
    3. Inline SQL is shifted by lines only, so when SQL starts on the `<sql>`
       line its first-line columns are relative to the text, not the XML.
- **Reproducible scenario**: `<changeSet ...>    <sql>CREATE INDEX i ON t(c);</sql>`
  on one line gives `startColumn` 1; the statement is at column 10 or later.
- **Why existing tests don't catch it**: the SARIF tests validate the schema,
  not location semantics.
- **Suggested fix**: emit `absolute.toUri().toString()`; set `columnKind:
  "unicodeCodePoints"`; carry the XML column for inline sources.
- **Suggested regression test**: an external-file URI starts with `file:`; a
  same-line inline `<sql>` column matches the XML.

### LVR-48: The downloaded baseline jar is not integrity-checked

- **Also reported as**: SC-03
- **Severity**: Low (the jar only runs against a throwaway container; exploiting
  it needs a registry or TLS compromise)
- **Confidence**: High for the code behaviour; the attack is a hypothesis.
- **Source locations**: `H/PublishedRelease.java:103-129` (no checksum fetched), `:159-182` (`send()` follows any
  `Location`, including `http:`; credentials are correctly withheld across origins), `:116-119`, `:282-302` (a cached
  jar is reused if it is any non-empty zip), `:331-343` (`Coordinates` does not require `https`);
  `H/LiquibaseUpgrade.java:75-76`
- **Description**: Maven checks repository checksums; this hand-written
  resolver does not. A redirect to `http://` is accepted and the jar travels in
  clear text. Response bodies are buffered whole with no size cap.
- **Reproducible scenario**: with the `PublishedReleaseTest` stub server, answer
  the jar request with `302 Location: http://127.0.0.1:<other>/x.jar` serving
  any zip; `resolve` writes it to the cache and returns it.
- **Why existing tests don't catch it**: no case for a scheme downgrade, a
  checksum or a size cap.
- **Suggested fix**: require `https` for the base URL and every redirect hop;
  fetch and verify `<jar>.sha1` (or `.sha256`) from the registry origin before
  caching, and store the digest; cap the body size.
- **Suggested regression test**: stub-server tests for an `http` redirect, a
  checksum mismatch and a tampered cached jar.

### LVR-49: `RegistryCredentials` `toString()` prints the GitHub token

- **Also reported as**: SC-04
- **Severity**: Low (hardening; no current call site logs it)
- **Confidence**: High.
- **Source locations**: `H/RegistryCredentials.java:39` (public record, no `toString` override), `:78-84` (`detect()`
  reads `GITHUB_TOKEN`/`GH_TOKEN` or the `settings.xml` password); `H/PublishedRelease.java:69-71`
- **Description**: the generated `toString()`, and `assertEquals` diff output,
  render `password=ghp_...`. Anything that logs it would write a
  `packages:write` token into Surefire reports.
- **Reproducible scenario**: `System.out.println(RegistryCredentials.detect())`
  with `GITHUB_TOKEN=ghp_x` prints `ghp_x`.
- **Why existing tests don't catch it**: `RegistryCredentialsTest` asserts
  resolution order only.
- **Suggested fix**: override `toString()` to redact the password, or stop
  exposing the record publicly.
- **Suggested regression test**: `new RegistryCredentials("u", "secret").toString()`
  does not contain `secret`.

### LVR-50: Dependabot auto-merges minor/patch updates to every Action and Maven plugin

- **Also reported as**: SC-06
- **Severity**: Low (the 7-day cooldown and required checks mitigate it)
- **Confidence**: Medium (the reusable workflow at pin `2499e14` was reviewed
  through the workflow_library copy in dml_utils' `scripts/` submodule).
- **Source locations**: `.github/dependabot.yml:22-28`, `:41-50` (pattern `"*"` for Maven and Actions);
  `.github/workflows/dependabot-automerge.yml:12-33`; workflow_library `dependabot-automerge.yml:51-59` (`semver-minor`/
  `semver-patch`, `grouped-only` false); `.github/workflows/actions.lock`
- **Description**: a malicious minor release of an action or build plugin
  merges with no human review once CI is green, and the next tag runs it with
  `packages: write`.
- **Reproducible scenario**: an upstream action publishes a compromised minor
  version; seven days later Dependabot's PR passes CI and auto-merges.
- **Why existing tests don't catch it**: zizmor checks pinning and permissions,
  not provenance.
- **Suggested fix**: exclude `github-actions` and Maven build plugins from
  auto-merge (`grouped-only: true` with a test-library-only group), or require
  CODEOWNERS review for `.github/**` and `pom.xml` `<build>`.
- **Suggested regression test**: a policy check that the auto-merge group
  excludes `github-actions`.

### LVR-51: The changeset-level `dbms` guard is untested in most rules

- **Also reported as**: TQ-06
- **Severity**: Low
- **Confidence**: High.
- **Source locations**: guards in `L/rules/RequireNotValidConstraintRule.java:131`, `RequireIfExistsOnDropRule.java:63`,
  `RequireConcurrentIndexCreationRule.java:65`, `RequireConcurrentIndexDeletionRule.java:48`,
  `BlockRawAlterTableRule.java:205` and the `routine-*` rules; only
  `T/linter/rules/RunInTransactionRequiredRuleTest.java:72-81` sets `dbms` on the `ChangeSet`
- **Description**: `ChangelogModel` does not copy a changeset's `dbms` onto its
  sources, so the changeset guard is the only thing stopping a rule on
  `<changeSet dbms="oracle">`. Deleting it in any listed rule fails no test.
- **Reproducible scenario**: delete the `appliesToPostgres(context.changeSet())`
  guard in `RequireIfExistsOnDropRule`; `<changeSet dbms="h2"><sql>DROP TABLE
  t</sql>` now yields a finding and every test passes.
- **Why existing tests don't catch it**: `RuleTestSupport.changeSet(...)` always
  passes `dbms = null`.
- **Suggested test**: one parameterised `RulesTest` over every changeset rule:
  a `ChangeSet` with `dbms="oracle"` and a triggering statement yields nothing.

### LVR-52: Whitelist `statement` labels are mostly unpinned; `ignoresRoutineBodies` is vacuous

- **Also reported as**: TQ-08
- **Severity**: Low
- **Confidence**: High.
- **Source locations**: `L/config/Whitelist.java:281-283`, `:315` (exact `equals` on `statement`);
  `L/rules/RuleSupport.java:312-327` (`display(Family)`); `L/rules/RequireIfExistsOnDropRule.java:94`;
  `L/rules/RequireNotValidConstraintRule.java:186`; `T/linter/rules/BlockRawAlterTableRuleTest.java:131-138`
- **Description**: consumers whitelist by `statement`, so renaming a label turns
  accepted findings into failures. Only four labels are pinned by tests; the
  other nine `Family` labels, `DROP <KIND>` and `ALTER TABLE ... ADD CONSTRAINT`
  are not. `ignoresRoutineBodies` cannot detect the exemption's removal (see
  LVR-06).
- **Reproducible scenario**: change `display(REINDEX)` to `"REINDEX"`, or
  `"DROP " + kind` to `"DROP"`; every test passes.
- **Why existing tests don't catch it**: tests check `message().contains`, not
  `statement()`.
- **Suggested test**: a golden table test of `display` over every `Family`;
  `statement()` assertions for `require-if-exists-on-drop` (per kind) and
  `require-not-valid-constraint`; rewrite `ignoresRoutineBodies` as in LVR-06.

---

## Unconfirmed leads and observations (not ticketed)

These were noticed but not confirmed, or are too small for their own issue.

- **LVR-01 exploit.** Confirm it in a dml_utils test before rating the
  dml_utils issue Critical: as `dml_utils_caller`, create `pg_temp.text` as a
  domain with a `CHECK` that records `current_user`, then call a definer that
  declares a `text` local.
- **LVR-20 in-body options.** Confirm that plpgsql_check 2.x honours
  `@plpgsql_check_options` by default in `plpgsql_check_function_tb`.
- **LVR-22 classification.** Run `REFRESH MATERIALIZED VIEW CONCURRENTLY`
  inside `BEGIN` on PostgreSQL 16–19 before changing the classifier.
- **LVR-16 registry behaviour.** Check whether GitHub Packages answers 404 or
  403 when the token lacks access to the package.
- **LVR-34 repository settings.** Check the `release` environment's required
  reviewers and any tag rulesets.
- **`ChangesetIdUniqueRule` and `logicalFilePath`.** The rule keys on the
  absolute file path, and XML `logicalFilePath` (which Liquibase uses for
  identity) is not parsed, so collisions through `logicalFilePath` are not
  reported. Neither consumer uses it.
- **Undocumented config option.** The README's Configuration section lists only
  `allowedRoutines`, but `knownTables` also exists. Option keys are not
  validated, so a typo is ignored (this fails safe).
- **Cycle handling is inconsistent.** `ChangelogModel` rejects a circular
  include; `ChangelogValidator` silently skips it.
- **The contract does not exactly mirror the CLI.** `ChangelogLinterContract`
  always fails on stale whitelist entries, while the CLI does not under
  `failOn: none` (`LinterCliTest.failOnNoneSuppressesStaleWhitelist`).
- **workflow_library linter workflow.** `liquibase-changelog-linter.yml:89`
  runs the pull request's own `./mvnw` and POM in a job with
  `security-events: write` (same-repo PRs), and `:120` hides CLI crashes with
  `|| true`. This belongs in workflow_library, not here.
- **Publish credentials style.** `publish.yml:39-41` still uses
  `server-username`/`server-password`, while workflow_library switched to
  `server-*-env-var` in `a67337d`. The three reusable-workflow pins point at
  three different workflow_library SHAs.

## Areas reviewed with no findings

- **XML parsing (`XmlDocuments`).** DOM and SAX both enable secure processing,
  disallow DOCTYPE, disable external entities and DTDs, and fail closed if a
  feature cannot be set; XInclude and entity expansion are off. Namespace-aware
  local names are handled; SAX and DOM line mapping agree.
- **YAML (`YamlDocuments`).** Every loader uses `SafeConstructor`, rejects
  duplicate keys and limits aliases, nesting and size.
- **Path containment.** `include`, `includeAll`, `sqlFile` and
  `createProcedure` paths go through `ChangelogIncludes.resolveWithin`
  (lexical and real-path containment, dangling symlinks rejected).
- **SqlLexer token forms.** Nested comments, `E''`, `B''`/`X''`, `U&''`/`U&""`
  with `UESCAPE`, dollar tags (including after an identifier), positional
  parameters, numeric forms, surrogate columns and unterminated constructs.
- **SqlStatementSplitter** on the `;`, word and operator paths; comment
  stripping; fail-closed unsupported delimiters.
- **TransactionForbiddenClassifier core families**, including the
  grammar-adjacency traps and the PG 11/12 `ALTER TYPE ... ADD VALUE` boundary (apart from LVR-22 and LVR-30).
- **SqlNormalizer** property substitution in SQL and `modifySql` handling.
- **ChangelogModel include traversal** (cycle detection, scoping, document
  order) and `includeAll` ordering, apart from LVR-27 and LVR-32.
- **Config and whitelist loading.** Unknown rule ids, unknown keys, malformed
  severities, include/exclude overlap, and unsafe `file` selectors fail fast;
  stale and ambiguous whitelist entries fail.
- **CLI exit codes** (0, 1, 2) and rule exceptions, which propagate rather than
  becoming a pass.
- **JSON escaping and SARIF 2.1.0 schema validity.**
- **Several rules matched their README**: `changeset-single-statement`,
  `changeset-prefer-single-statement`, `require-concurrent-index-deletion`,
  `changeset-rollback-parity`, `require-dbms-postgresql`,
  `changeset-author-required`, `changeset-file-name-matches-id` and
  `routine-transaction-control`.
- **CatalogSnapshot** functions (definition including `SET`, owner, ACL),
  columns, constraints (`convalidated`, NOT VALID), indexes, triggers, enum
  order, composite attributes and domain constraints.
- **UpgradeTestBase and LiquibaseUpgrade**: an isolated class loader,
  same-container comparison, and network or 401/403 errors failing rather than
  skipping.
- **MavenVersion** ordering and qualifier filtering.
- **PostgresTestBase lifecycle**: per-class database drop, container reset after
  a failed template build, `ALLOW_CONNECTIONS FALSE` on the template; no
  parallel execution is configured in any of the three repos.
- **Non-vacuity guards** in `CommentContract`, `RoutineSignatureContract`,
  `RollbackSignatureContract`, `AuditColumnsContract`, `SchemaLayeringContract`
  and `PrivilegeContract`.
- **Process execution.** No `ProcessBuilder`, `Runtime.exec` or docker CLI use.
- **Shade and test-jar contents**; no test-scope dependency leaks into the main
  POM.
- **Dependency versions.** No known-vulnerable pinned versions.
- **Maven wrapper.** HTTPS distribution URL with a pinned SHA-256.
- **Workflows.** `contents: read` at the top level, `persist-credentials:
  false`, `pull_request_target` only for the author-gated auto-merge, a split
  SARIF upload, no Maven cache in publish, no template injection.
