# Release of PQS 3.9.0

## Summary

_Write summary of release_

## SQL Migration

This release includes the following SQL migrations:
- [FileName.sql](FileName.sql): _DESCRIPTION_ **[Impact: Instantaneous / ~ 1 min per 1M contracts]**

## What's New

### Security

### Bug fixes

- Re-applying views and triggers during a schema upgrade no longer waits for a running prune, so it doesn't block reads of the SQL API (#181).
- A schema upgrade with versioned migrations doesn't start while `prune_archived_to_offset`, its dry run, `prune_to_offset` or `reset_to_offset` is running in the same schema, so it no longer blocks reads of the SQL API behind them. It fails instead, naming the sessions. The pipeline retries it under its `retry` settings, and gives up once a bounded `retry.counter` runs out; `datastore postgres-document schema apply` exits with the error, so deployment scripts must retry it. A second migration of the same schema running at the same time now fails the same way instead of waiting for the first. The functions of earlier releases don't take part: during the upgrade to this release, make sure no prune or reset runs, e.g. suspend the prune CronJob. One already running blocks the upgrade, and one started during it can block a later migration file (#181).

### Minor improvements

- `prune_archived_to_offset`, `prune_archived_to_offset_dry_run`, `prune_to_offset` and `reset_to_offset`, and so the `prune` command and the Helm chart's prune CronJob, fail with SQLSTATE 55P03 ("Cannot run … because a schema migration is in progress") while a schema upgrade with versioned migrations is running. Retry them once it has finished (#181).

### Helm Chart
