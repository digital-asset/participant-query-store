# Release of PQS 3.9.0

## Summary

_Write summary of release_

## SQL Migration

This release includes the following SQL migrations:
- [V054__Add_implementation_package.sql](https://github.com/digital-asset/participant-query-store/blob/main/modules/postgres/document/resources/db/migration/V054__Add_implementation_package.sql): adds the `implementation_package_pk` column to `__contracts` and the `implementation_package_name`, `implementation_package_version` and `implementation_package_id` attributes to the `contract`, `activation` and `deactivation` types. Metadata-only, no table is scanned or rewritten; briefly locks `__contracts` and its partitions. **[Impact: Instantaneous]**
- [V055__Add_synchronizer_times.sql](https://github.com/digital-asset/participant-query-store/blob/main/modules/postgres/document/resources/db/migration/V055__Add_synchronizer_times.sql): adds the `__synchronizer_times` table. Metadata-only, no existing table is touched. **[Impact: Instantaneous]**

## What's New

### Security

### Bug fixes

### Minor improvements

- Schema migrations no longer make SQL API reads wait for a running prune or reset (#181).
- `prune_archived_to_offset` (and so the `prune` command), `prune_archived_to_offset_dry_run`, `prune_to_offset` and `reset_to_offset` fail with SQLSTATE 55P03 when one of them or a schema migration is already running in the same schema. Previously a prune waited for a running prune or reset, and a dry run ran alongside any of them (#181).
- A schema migration, including one that only re-applies functions, views and triggers, fails when a prune, a dry run, `prune_to_offset` or another migration is already running in the same schema. The pipeline retries it, but `datastore postgres-document schema apply` exits with an error, so deployment scripts must retry it (#181).
- Starting the pipeline or running `datastore postgres-document schema apply` fails while `reset_to_offset` runs, whether or not there is a schema migration to apply. Both used to wait until the reset committed. The pipeline retries the start; `schema apply` exits with an error (#181).
- Restarting PQS with no schema migration to apply isn't affected by a running prune (#181).
- The prune and reset functions of earlier releases don't take the new lock, so during the upgrade to this release make sure no prune or reset runs, e.g. suspend the prune CronJob (#181).
- `creates`, `archives`, `active`, `contracts`, `lookup_contract`, `activations` and `deactivations` return `implementation_package_name`, `implementation_package_version` and `implementation_package_id`: the package whose interface instance computed an interface row's payload, which can differ from `package_id` after a package upgrade. They are NULL on template rows and on rows written by PQS 3.8 or older (#304).
- The watermark offset now also advances on Ledger API offset checkpoints, so `latest_offset()` and the restart position move on a ledger with no activity visible to PQS's parties. `latest_offset()` and `latest_checkpoint()` can therefore return an offset that is not a transaction's: a lookup in `transactions` by that offset can find no row. The `ix` returned by `latest_checkpoint()` is still the last transaction's (#206).
- New metrics: `watermark_offset` (the watermark's ledger offset) and `synchronizer_record_time` (last record time seen per synchronizer, seconds since epoch, label `synchronizer_id`). `pipeline_events` has a new `type="checkpoint"` value, which counts offset checkpoints; queries that sum the metric without a `type` filter include it (#206).
- Every watermark advance now also upserts `__synchronizer_times` (#206).
- An offset checkpoint logs "Received update responses at offsets" and, when it moves the watermark, "Advanced watermark" at INFO. With Canton's default intervals that is about once a minute on an idle ledger and up to once per 15 s when the ledger is busy but the party filter matches nothing (#206).
- Pruning at an offset between the last transaction and the watermark is refused with the same error as pruning at the latest offset (#206).

### Helm Chart
