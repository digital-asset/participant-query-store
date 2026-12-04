# Release of PQS 3.9.0

## Summary

_Write summary of release_

## SQL Migration

This release includes the following SQL migrations:
- [FileName.sql](FileName.sql): _DESCRIPTION_ **[Impact: Instantaneous / ~ 1 min per 1M contracts]**

## What's New

### Security

### Bug fixes

### Minor improvements

- A schema upgrade no longer blocks reads of the SQL API behind a running prune or reset (#181). `prune_archived_to_offset` (and so the `prune` command), its dry run, `prune_to_offset` and `reset_to_offset` fail with SQLSTATE 55P03 while another of them or a schema upgrade runs in the same schema; a prune used to wait for a running prune or reset, and a dry run used to run alongside any of them. A schema upgrade, including one that only re-applies functions, views and triggers, fails while a prune, its dry run, `prune_to_offset` or another upgrade of the same schema runs: the pipeline retries it, and `datastore postgres-document schema apply` exits with the error, so deployment scripts must retry it. `reset_to_offset` still blocks rather than failing fast: it holds `__watermark` exclusively until it commits, so any PQS start, including a schema upgrade, waits until the reset finishes; reads aren't affected. A restart with no schema changes to apply doesn't wait for a prune. The functions of earlier releases don't take part: during the upgrade to this release, make sure no prune or reset runs, e.g. suspend the prune CronJob.

### Helm Chart
