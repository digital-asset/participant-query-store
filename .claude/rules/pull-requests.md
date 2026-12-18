# Preparing a change for review

- Before rebasing, amending or reviewing, run `git fetch` and check that you have the current `origin/main` and
  every commit pushed to the branch.
- Every user-visible change gets an `UNRELEASED.md` entry in the matching section, grouped under the
  feature's heading when there is one. Operational changes count too, such as a new `ANALYZE` during
  ingestion. Test- or CI-only PRs take the `no-release-note` label instead of an entry.
- `UNRELEASED.md` is read against the latest release tag; check with
  `git merge-base --is-ancestor <commit> <tag>`. A fix to behaviour no release had gets no entry, and
  removing an entry for a change that already shipped is correct.
- PR CI runs the functests on one combination (`functest.forkEnv` in `build.mill`). The compatibility
  matrix (other Postgres, Canton, LF and Java versions: `modules/compatibility/parameters.csv`) runs only
  after merge, unless an engineer dispatches `matrix-compatibility-test.yml` on the branch; don't dispatch
  it unless asked. If the change could behave differently there (SQL or migrations, Ledger API or gRPC,
  Daml-LF decoding, JVM-specific code, a dependency or Canton/SDK bump, a version-gated test), add a bullet
  to the PR description naming the versions at risk and why, e.g. "Matrix run recommended: the new migration
  rewrites `__contracts`, which only the 3.4 and 3.5 upgrade cases exercise".
- Dropping support for a version is a decision to state in the PR and the docs, not a side effect of
  removing a test.
- A TODO names its tracking issue, in any file: `// TODO #74: …`, `-- TODO #79: …`.
