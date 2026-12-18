---
name: pqs-review
description: Use when asked to review code in the PQS repository, such as your own branch before a PR is published or a teammate's PR fetched locally, at any effort level, including requests to check simplicity, tests or performance.
argument-hint: "[medium|high|xhigh] [ref] [focus…]"
---

# PQS review

Reviews `git diff BASE..REF`, where `BASE = merge-base(origin/main, REF)`. Everything runs locally: nothing reads
GitHub, nothing is posted. Arguments: `$ARGUMENTS`.

| Level | Runs | Lenses |
|---|---|---|
| `medium` | nothing | all that apply, read-only |
| `high` (default) | strict compile, format, copyright, static checks | same |
| `xhigh` | `high` + affected functests + perf-spec A/B against BASE | same; the performance lens reads the A/B |

## 1. Set up

- Parse the arguments. The first word is LEVEL if it is `medium`, `high` or `xhigh`; otherwise LEVEL is `high`. The
  next word is REF if `git rev-parse --verify` accepts it; otherwise REF is `HEAD`. The rest is FOCUS.
- `git fetch origin main`, then BASE is `git merge-base origin/main REF`.
- WT is the worktree to review in. If REF is checked out in the current worktree, WT is the current worktree; tell the
  user that uncommitted changes are not reviewed. Otherwise use the sibling worktree `<repo>-pqs-review-head`, created
  once with `git worktree add --detach` and moved with `git -C <it> checkout --detach REF`.
- INTENT is the output of `git log --format='%s%n%b' BASE..REF`, plus FOCUS.
- CHANGED is the output of `git diff --name-only BASE..REF`.

## 2. Lenses

Spawn every lens that applies in one message, so they run in parallel, all with `model: opus`. At `xhigh`, spawn
the performance lens only after the A/B in step 3 finishes, and append its table to the lens's prompt.

| Lens | Runs when | Effort |
|---|---|---|
| General + conventions | always | default |
| Simplicity | always | medium |
| Tests | CHANGED has a `.scala` or `.sql` file | high |
| Performance | CHANGED touches `modules/postgres/`, `modules/pipeline/`, `modules/zio-daml/`, `modules/pqs/perftest/` or a `.sql` file | high |

**General + conventions** prompt: "In `WT`, use the Skill tool to run the `code-review` skill with args
`LEVEL REF`. Return its findings verbatim, with severities and `file:line`." The bundled review reads AGENTS.md
and `.claude/rules/`.

**Simplicity, tests and performance** prompts: the header below, then the lens's questions, then the footer.

> You are the **LENS** reviewer for a PQS change. Read-only: don't edit files, and don't run mill, Docker or
> tests. Worktree: WT. The change: `git diff BASE..REF` and `git log BASE..REF`. Intent: INTENT. Focus: FOCUS.
> Before judging, read AGENTS.md and the `.claude/rules/` files whose `paths:` match the changed files.

- **Simplicity**
  - Is every changed line needed for the intent?
  - Is there a smaller diff, or an existing helper or pattern that already does this?
  - Is anything speculative, generalised or over-engineered?
  - Do comments restate the code? Rationale belongs in the PR description.
- **Tests**
  - Do the new or changed tests check the behaviour the intent promises, through the real data path?
  - Is changed behaviour left untested?
  - Is every added test and assertion needed, or is some of it duplicated or verbose?
  - Do they follow `tests.md` and the neighbouring specs? For each new helper, name the existing one that does
    the same, or say there is none.
  - Will a version gate stop them running in PR CI?
  - End with the line `specs: <fully qualified class, …>`, listing the functest specs that exercise the change.
- **Performance**
  - Query plans: partition pruning, index use, the watermark bound, and plans that only change on MainNet-shaped
    data.
  - Migrations: duration, locks and backfill on a large database, and upgrade from released schemas. Does the
    change need a compatibility-matrix run?
  - Ingestion: throughput and memory.
  - Perf tests: validity and robustness of any perf test the change adds or edits.
  - At `xhigh`, explain every `WORSE` row in the A/B table.

> Before asking for something, check whether the codebase already does it elsewhere. If it doesn't, don't ask
> for it. Return only findings, most important first, one per line:
> `severity | file:line | problem | evidence | fix`. Severity is `blocker` (demonstrated wrong behaviour or a
> failing check), `should-fix` or `nit`. Evidence is what demonstrates the problem (a code path, a query plan,
> numbers with the method used to get them), or `risk: <the exact check that would confirm it>`. A `risk:`
> finding is never a blocker. Return `none` if you have no findings.

## 3. Runs

Start these in the background while the lenses work, and wait for every run to exit before reporting.

### `high` and `xhigh`

- **Strict compile.** Compile a fresh export: `git -C WT archive REF | tar -x -C "$(mktemp -d)"`, then in that
  directory `CI=true mill __.compile`. An existing `out/` caches `isCI=false`, and then `-Xfatal-warnings` is skipped.
- **Format and copyright.** In WT, run `mill __.checkFormat` and `make copyright-check`.
- **Static checks.** Report a changed `db/migration/` file without a changed `schema-dump.sql`, and an unchanged
  `UNRELEASED.md`. A test- or CI-only change takes the `no-release-note` label instead of an entry.

### `xhigh` only

Run Docker work one job at a time. Save `docker ps` before each job. If other PQS, Canton or Postgres containers were
running, say so next to that job's results.

**Perf A/B.** Run it only when the performance lens applies. Judge performance from the perf specs' own output and
the code only.

1. Pick the specs in `modules/pqs/perftest/`: every spec whose file changed, `IngestionPerfSpec` when ingestion code,
   a migration or a trigger changed, and every spec whose queries call a changed SQL function.
2. Check out BASE in the sibling worktree `<repo>-pqs-review-base`. Keep that path fixed so its `pqs-<hash>` image
   is reused.
3. `modules/pqs/perftest/dumps/*.dump` must be real files in both worktrees, which `git lfs pull` provides. If they
   are LFS pointers (a few hundred bytes), skip the A/B and say why.
4. Run each spec once in the BASE worktree and once in WT:
   `mill pqs.perftest.testOnly com.digitalasset.pqs.perftest.<Spec> > <run>.log 2>&1`. Each spec repeats its own
   measurements and logs one `Candidate: … | Baseline: … | Diff: …` line per query or ingestion. `Candidate` is that
   worktree's `pqs-<hash>` build, and `Baseline` is 3.7.0 measured in the same run.
5. Mark a row `WORSE` when WT fails and BASE doesn't for a reason other than a band, such as an
   `OutOfMemoryError` or an output mismatch. Also mark it when its `Diff` in WT is more than 10 points above its
   `Diff` in BASE.

The A/B table has one row per spec and query: the result and `Diff` in BASE and in WT, and the flag. The bands in the
specs are calibrated on CI, so a local pass or fail against them is for information only.

**Functests.** For every spec whose file changed, and every spec on the tests lens's `specs:` line, run
`mill pqs.functest.testOnly <fully qualified class>`. `-t` matches suite labels, not class names, so don't use it
for this. Report tests that were ignored by a version gate separately from passes.

## 4. Report

Before listing a finding, open the lines it cites and check that it holds. Drop the ones that don't, and say how
many you dropped. Merge findings that more than one lens reported. Then reply with the following:

1. **Verdict.** One line.
2. **Findings.** Ranked blocker, should-fix, nit. Each has `file:line`, the problem, the evidence or
   `risk: <check>`, the fix, and the lens or lenses that found it. A `risk:` finding is never a blocker.
3. **Runs.** Each check with pass or fail. Functests as passed, failed and gate-ignored. The A/B table, with every
   `WORSE` row explained.
4. **Not checked.** For example the compatibility-matrix versions, CI-only behaviour, or anything skipped and why.

Draft GitHub comments only if the user asks for them.
