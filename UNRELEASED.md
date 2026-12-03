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

- A schema upgrade no longer blocks reads of the SQL API behind a running prune or reset, and re-applying views and triggers no longer waits for a running prune (#181). `prune_archived_to_offset` (and so the `prune` command), its dry run, `prune_to_offset` and `reset_to_offset` fail with SQLSTATE 55P03 ("Cannot run … because a prune, reset or schema migration is in progress") while another of them or a schema upgrade with versioned migrations runs in the same schema; a prune used to wait for a running prune or reset, and a dry run used to run alongside any of them. Such an upgrade fails while one of them or another upgrade of the same schema runs, naming the sessions: the pipeline retries it under its `retry` settings, and `datastore postgres-document schema apply` exits with the error, so deployment scripts must retry it. If `reset_to_offset` is running, the upgrade waits for it instead. The functions of earlier releases don't take part: during the upgrade to this release, make sure no prune or reset runs, e.g. suspend the prune CronJob.

### Helm Chart
