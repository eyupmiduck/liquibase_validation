# Consumer corpus

Representative real changelogs vendored from the two consumer repositories so
`./mvnw verify` lints consumer-shaped SQL before a release. The trees and linter
configuration are copied verbatim from these pinned commits:

- `dml_utils` @ `262d1f795ad542002892bb113db9c3efa05b443a`
  (`dml_utils/src/main/resources/db/changelog`,
  `dml_utils/.liquibase-linter.yml`,
  `dml_utils/.liquibase-linter-whitelist.yml`)
- `ddl_utils` @ `7d45bb4ae1504b12528a97b13d7791d028a4f668`
  (`ddl_utils/src/main/resources/db/changelog`,
  `ddl_utils/.liquibase-linter.yml`,
  `ddl_utils/.liquibase-linter-whitelist.yml`)

The original config/whitelist files are stored as `linter.yml` and
`whitelist.yml` under each consumer directory.

`golden-findings.json` is the expected finding list keyed by consumer, with
`rule`, `file`, `line` and `statement` for each finding after the consumer
whitelist is applied. `ConsumerCorpusGoldenTest` asserts the current linter
produces exactly this list; any addition or removal shows up as a test diff so a
false positive or a changed real finding is reviewed before release.

To refresh a corpus, copy the new changelog tree/config/whitelist and update the
pinned commit above. Then regenerate the golden file and review its diff:

```sh
./mvnw test -Dtest=ConsumerCorpusGoldenTest -DupdateConsumerCorpusGolden=true
```
