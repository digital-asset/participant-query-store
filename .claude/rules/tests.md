---
paths:
  - "modules/pqs/functest/**"
  - "modules/utils/func-test/**"
  - "modules/**/test/**"
---

# Tests

- Extend `SharedMultiSyncLedgerSpec` only for behaviour that needs several synchronizers, and
  `SharedLedgerAndPostgresTest` otherwise. `FuncTestDefault` starts no infrastructure;
  `FuncTestStandalone` gives each test its own. Keep additions to `services/daml/Ledger.scala` to thin
  passthroughs.
- Before writing a helper, look for one in sibling specs and the `services/` objects (`Database.get`, `getAll`,
  `holdLock`; `Pqs.stderr`, `exitCode`), use it without wrapping it, and follow their naming. Start the same
  PQS one way: a single `startPqs(label, ...)` that sets the application name serves every instance.
- In new specs, a suite label is a short noun phrase ("Commit failure"), and a test label states the checked
  behaviour in the present tense.
- Asked to extend or simplify a spec, change only the code you are adding. Leave its existing tests and helpers
  alone, and suggest cleanups in your reply.
- A functest has no comments, except on a magic number or a non-obvious SQL trick.
- Wait for a container to be ready in its layer, which gets 5 minutes, not in a step, which gets 30
  seconds: `.tap(_.get.blockUntilStdOut(_.contains(...)))`, as `Pqs.pipeline` does with "Continuing from
  offset".
- Give a new SQL function one dedicated test for its correctness instead of assertions spread over
  existing specs. Test the behaviour the issue promises, not design decisions, and drop any new
  test or assertion that an existing one already covers.
- When behaviour changes, rewrite the test that asserts it in place; don't delete it or move it to another spec.
- Write every `funcTest` label as a literal; pass a variant flag to a helper that builds the body.
- `When:` replaces its effect's result with `assertCompletes`, so an assertion or `Capture.capture`
  inside it is never checked: assert and capture in `Then:`, `And:` or `Expect:`.
- Contracts seeded from the active contract set all share one `ix`, so their order is random: compare
  several such rows with `hasSameElements`, not an ordered `returns`.
- The functest table reader turns a NULL number or boolean into `0` or `false`: select the column as `::text`
  to tell them apart (see `ReassignmentSeedingSpec`), and don't change the shared reader.
- Use `retryUntilTimeout` only for state still settling when the step returns, e.g. data written by a
  running `Pqs.pipeline`; after `Pqs.runPipeline`, which waits for PQS to exit, assert directly.
- Never override `instructionTimeout` in a spec or change its default in `FuncTest`. If a step really
  needs more than the default 30 seconds, give that step its own timeout (`When(timeout = ...)`,
  `Expect(timeout = ...)`, `And(timeout = ...)` for a layer), so the slow step is visible in the test.
  `retryUntilTimeout(d)` is cut off at its step's timeout, however long `d` is.
- In new code, call named methods with dot syntax (`x.is(y)`), not infix as older specs do; symbolic
  operators such as `===` stay infix.
- A version-gated test (`DamlSdk.onlyDamlLfVersion`, ...) may never run before merge, because PR CI runs one
  fixed combination: #93 shipped an upgrade bug that way. Keep at least one ungated test on every critical
  path.
