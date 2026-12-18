---
paths:
  - "modules/pqs/perftest/**"
---

# Perf tests

- Calibrate `expectedDiff` and its band on CI perf-run logs. Local ratios don't transfer: one change
  measured -4% against 3.7.0 locally and +33% on CI.
- Check `git merge-base --is-ancestor <commit> v3.7.0` before saying the baseline contains a change.
- The dumps (`GenerateCantonDumpSpec`) come from one party on one synchronizer using a few templates:
  no reassignments, no divulgence, few partitions. A passing perf spec says nothing about query plans
  on MainNet-shaped data.
- Batches commit out of order, so event pks, row order and index sizes differ between two ingestions of the
  same ledger: compare table contents without the pk columns.
