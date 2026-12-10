# Release of PQS 3.9.0

## Summary

_Write summary of release_

## SQL Migration

This release includes the following SQL migrations:
- [FileName.sql](FileName.sql): _DESCRIPTION_ **[Impact: Instantaneous / ~ 1 min per 1M contracts]**

## What's New

### Security

### Bug fixes

- PQS recovers when the initial ACS import is interrupted, by a restart, a recoverable error or another instance taking over: it discards the partial import and imports again, instead of failing on `__transactions_pkey` on every retry. An instance that takes over waits for the replaced instance's open import writes and discards them, so no contract is stored twice. An instance of an earlier version that is still importing doesn't take part in this, so stop it before starting this version on the same database.

### Minor improvements

### Helm Chart
