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

### Minor improvements

### Helm Chart
