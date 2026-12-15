---
paths:
  - "modules/pqs/functest/**"
  - "modules/utils/func-test/**"
  - "modules/**/test/**"
---

# Tests

- Extend `SharedMultiSyncLedgerSpec` only for behaviour that needs several synchronizers, and
  `SharedLedgerAndPostgresTest` otherwise. `FuncTestDefault` starts no infrastructure;
  `FuncTestStandalone` gives each test its own. Reuse the helpers of sibling specs before writing new
  ones, and keep additions to `services/daml/Ledger.scala` to thin passthroughs.
- Give a new SQL function one dedicated test for its correctness instead of assertions spread over
  existing specs. Test the behaviour the issue promises, not design decisions.
- Write every `funcTest` label as a literal; pass a variant flag to a helper that builds the body.
- `When:` replaces its effect's result with `assertCompletes`, so an assertion or `Capture.capture`
  inside it is never checked: assert and capture in `Then:`, `And:` or `Expect:`.
- Contracts seeded from the active contract set all share one `ix`, so their order is random: compare
  several such rows with `hasSameElements`, not an ordered `returns`.
- Use `retryUntilTimeout` only for state still settling when the step returns, e.g. data written by a
  running `Pqs.pipeline`; after `Pqs.runPipeline`, which waits for PQS to exit, assert directly.
- Never override `instructionTimeout` in a spec or change its default in `FuncTest`. If a step really
  needs more than the default 30 seconds, give that step its own timeout (`When(timeout = ...)`,
  `Expect(timeout = ...)`, `And(timeout = ...)` for a layer), so the slow step is visible in the test.
- In new code, call named methods with dot syntax (`x.is(y)`), not infix as older specs do; symbolic
  operators such as `===` stay infix.
- Version gates (`DamlSdk.onlyDamlLfVersion`, `onlyPostgresVersion`, `onlyCantonVersion`) report a
  non-matching test as ignored, not failed. PR CI runs one fixed combination (`functest.forkEnv` in
  `build.mill`) and the compatibility matrix only runs after merge, so a gated test may never run before
  merge: #93 shipped an upgrade bug that way. Keep at least one ungated test on every critical path.
