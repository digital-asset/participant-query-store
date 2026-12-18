---
paths:
  - "modules/postgres/**"
  - "**/*.sql"
---

# SQL, migrations and query performance

PQS exists to make SQL over large ledgers fast, so treat changes to read functions, triggers and the
ingestion path as performance changes: follow the rules below, tell the user which query plans could
change, and never call a change performance-neutral without numbers.

## Flyway migrations (`modules/postgres/document/resources/db/migration/`)

- `V###__*.sql` (three digits: `build.mill` derives the schema version from the file name) holds DDL and
  data fixes only. Functions and procedures live in `R__functions.sql`; views, triggers and trigger
  functions in `R__views_and_triggers.sql`.
- Don't edit a `V` file once it is merged: snapshots are published from every merge and Flyway validates
  checksums. Editing a merged-but-unreleased file has happened (#268 renumbered V045–V053); treat it as
  an exception and say so in the PR.
- `V` files run before any `R__` file, i.e. against the previous release's functions, views and
  triggers. Drop dependents before what they depend on, don't call from a `V` file a function whose
  definition changes in the same release, and keep every name old code reads, such as the
  `scribe.instance` setting. #93 broke upgrades from 3.6 by dropping `__insert_archive_fn()` while
  3.6's trigger still used it; #52 renamed the setting and broke V040.
- To change a function's result columns, drop it in a `V` file and let `R__` recreate it (V050). To
  delete an object, remove it from `R__` and add the `drop` in a `V` file.
- The `__initialize_*` routines re-run on every start: keep them idempotent and cheap (V002, V019).
- Production databases are massive: a migration or startup change must not hold locks across files, redo
  expensive work after a timeout, or add a way for startup to hang. Before adding a lock, check whether
  `__watermark` or `__lock_maintenance` already covers the case, and list which operations it would block.
- Support Postgres 14–18 (the compatibility matrix): no version-specific DDL.
- Never write `public.` or any schema qualifier: PQS runs in the schema chosen by
  `--target-postgres-schema` (V024; catalog queries filter on `current_schema()`). Don't copy DDL from
  `schema-dump.sql`, which pg_dump qualifies with `public.`.
- Data migrations carry redundant `where` guards derived from known invariants, so they provably can't
  touch the wrong rows, with a comment saying why (V042).
- Each new `V` file gets a line in the "SQL Migration" section of `UNRELEASED.md` with an
  **[Impact: …]** estimate: "Metadata-only … Instantaneous", or time per N rows, naming any full-table
  rewrite or index rebuild ("~2 min/10M contracts").
- After any migration change run `make generate-schema-dump` and review the `schema-dump.sql` diff as
  the real schema change. SchemaDumpSpec runs on Postgres 17 only and covers fresh installs only.
- Upgrade bugs only show up when migrating a released schema. `FlywayMigrationSpec` migrates datastores
  created by released PQS images; its 3.4 and 3.5 cases are LF-gated and never run in PR CI, the 3.7
  case does. An old image can't decode newer LF versions: gate a `Pqs34` test to LF 2.2 or older and a
  `Pqs35` test to LF 2.3, as the existing cases do.

## Schema and query performance

- `__contracts` and `__exercises` are LIST-partitioned by `tpe_pk` (one partition per template,
  interface or choice), `__reassignments` by `contract_tpe_pk`, which is always a template pk; there is
  no default partition. Give queries a partition key the planner knows at plan time: that is why the
  `__contract_tpe` lookups are deliberately `immutable` (V027). Join `__contracts` on
  `(contract_id, tpe_pk)`, never `contract_id` alone (V017).
- A new per-template partitioned table needs a `V` backfill of partitions for the existing
  `__contract_tpe` rows and a change to `__initialize_contract_tpe` (V049).
- Declare indexes on the partitioned parent (V032). They can't be built `concurrently` there, so don't
  add or rebuild an index on `__contracts`: at production scale the build blocks ingestion long enough
  to cause outages. Make reads fast with SQL over the existing indexes.
- Point-in-time reads use the GiST index on the generated range `life_ix`, which is partial on
  `not divulged_only`: restate that predicate.
- Wrap per-query values in a scalar subquery so they are evaluated once:
  `life_ix @> (select __nearest_ix_floor(...))` made `active` 10x faster at 1M contracts.
- A performance trick must earn its complexity: name the data you measured it on, and keep the simpler SQL if
  the gain is small.
- The perf-test dumps hide costs that grow with the partition count, reassignments or a large active set.
- Don't force custom plans: planning over hundreds of partitions costs ~20 ms per call, and the plan can
  switch to a full-table anti-join.
- No foreign keys between fact tables and no cascading deletes; prune, reset and cleanup delete
  explicitly (V020, V023). A new table holding an `ix` or event pk must be added to
  `__delete_transactions_after`/`_before`, `prune_archived_to_offset` (and `_dry_run`),
  `prune_to_offset` and `reset_to_offset`.
- Bound every fact-table read by the watermark (V034): batches commit out of order, so rows above it
  exist.

## Semantics that have caused bugs

- Since multi-sync (V047) a contract can have several `__contracts` rows, and "deactivated" means
  archived or unassigned. Audit every use of `archived_*` columns and every query that assumes one row
  per contract.
- `__events.pk`, and so `activate_event_pk` and `deactivate_event_pk`, is not in ledger order: order and
  compare by `*_at_ix`.
- A new read function that parallels an existing one copies its semantics (defaults, pruning checks,
  divulged rows), even where they look wrong. Report a suspected bug separately.
- The SQL API (the `contract` type, read functions, prune results) is public: append new columns at
  the end, never insert or reorder, and mark breaking changes `*BREAKING*` in `UNRELEASED.md`.
- PQS is a single writer, fenced by `__watermark.instance_id` matching the session setting
  `scribe.instance` (V005; rotated by the `ClaimWatermark` Flyway callback in `DocumentPostgres`,
  startup cleanup and `reset_to_offset`). The watermark trigger updates `__contracts` rows by `ctid`,
  which is only safe while nothing else updates them. The deprecated `prune_to_offset` does
  (`__delete_transactions_before`), so it must not run during ingestion.
