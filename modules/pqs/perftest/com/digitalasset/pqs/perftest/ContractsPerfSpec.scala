// Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package com.digitalasset.pqs.perftest

import com.digitalasset.pqs.services.postgres.Database
import zio.jdbc.*
import zio.ZIO

object ContractsPerfSpec extends SharedHydratedLedgerTest with QueryPerfSpec[Int]:

  def spec = suite("ContractsPerfSpec")(
    perfTest("active") {
      for
        lastIx    <- Database.getLastIx // 29767
        offset100 <- Database.getOffset(lastIx)
        offset50  <- Database.getOffset((lastIx * 0.5).toLong)
        offset10  <- Database.getOffset((lastIx * 0.1).toLong)
        blobA = "Blob:BlobA"
      yield Benchmark(
        // The dedup anti-join adds a extra scan of active contracts
        // and activates JIT, a fixed cost that dominates at small offsets.
        Query(
          "select_star_from_all_at_100",
          sql"select * from active(null, $offset100)",
          repeat = 2,
          expectedDiff = 0.65,
          tolerance = 0.6
        ),
        Query(
          "select_star_from_all_at_50",
          sql"select * from active(null, $offset50)",
          repeat = 2,
          expectedDiff = 0.7,
          tolerance = 0.6
        ),
        Query(
          "select_star_from_all_at_10",
          sql"select * from active(null, $offset10)",
          repeat = 8,
          expectedDiff = 1.0,
          tolerance = 0.7
        ),

        // Nested loop anti-join: one extra scan of the active contracts, no JIT.
        Query(
          "select_star_from_bloba_at_100",
          sql"select * from active($blobA, $offset100)",
          repeat = 4,
          expectedDiff = 0.37
        ),
        Query(
          "select_star_from_bloba_at_50",
          sql"select * from active($blobA, $offset50)",
          repeat = 4,
          expectedDiff = 0.36
        ),
        Query(
          "select_star_from_bloba_at_10",
          sql"select * from active($blobA, $offset10)",
          repeat = 16,
          expectedDiff = 0.34
        ),

        // Baseline is a bare scan with no joins, so the anti-join weighs more
        Query(
          "select_cid_from_all_at_100",
          sql"select contract_id from active(null, $offset100)",
          repeat = 2,
          expectedDiff = 0.68,
          tolerance = 0.4
        ),
        Query(
          "select_cid_from_bloba_at_100",
          sql"select contract_id from active($blobA, $offset100)",
          repeat = 4,
          expectedDiff = 0.5
        ),

        // Candidate filters in a parallel scan (baseline is serial)
        Query(
          "select_star_from_all_at_100_filter_on_payload",
          sql"select * from active(null, $offset100) where payload ->> 'value' = '42'",
          repeat = 4,
          expectedDiff = -0.48
        ),
        Query(
          "select_star_from_bloba_at_100_filter_on_payload",
          sql"select * from active($blobA, $offset100) where payload ->> 'value' = '42'",
          repeat = 8,
          expectedDiff = -0.03
        )
      )
    },
    perfTest("contracts") {
      for
        lastIx    <- Database.getLastIx
        offset100 <- Database.getOffset(lastIx)
        offset50  <- Database.getOffset((lastIx * 0.5).toLong)
        offset10  <- Database.getOffset((lastIx * 0.1).toLong)
        blobA = "Blob:BlobA"
        blobB = "Blob:BlobB"
        blobC = "Blob:BlobC"
      yield Benchmark(
        // Serial per-row probe: Postgres never runs a LATERAL subquery with LIMIT in a parallel worker
        Query(
          "select_star_from_all_at_10",
          sql"select * from contracts(null, $offset10)",
          baselineSql = Some(sql"select * from creates(null, oldest_offset(), $offset10)"),
          repeat = 8,
          expectedDiff = 2.40,
          tolerance = 0.4
        ),
        Query(
          "select_star_from_bloba_at_100",
          sql"select * from contracts($blobA, $offset100)",
          baselineSql = Some(sql"select * from creates($blobA, oldest_offset(), $offset100)"),
          repeat = 4,
          expectedDiff = 0.38
        ),
        Query(
          "select_star_from_bloba_at_50",
          sql"select * from contracts($blobA, $offset50)",
          baselineSql = Some(sql"select * from creates($blobA, oldest_offset(), $offset50)"),
          repeat = 4,
          expectedDiff = 0.47
        ),
        Query(
          "select_star_from_bloba_at_10",
          sql"select * from contracts($blobA, $offset10)",
          baselineSql = Some(sql"select * from creates($blobA, oldest_offset(), $offset10)"),
          repeat = 16,
          expectedDiff = 1.94,
          tolerance = 0.4
        ),

        // Baseline is a bare scan with no joins, so the probe weighs more
        Query(
          "select_cid_from_bloba_at_100",
          sql"select contract_id from contracts($blobA, $offset100)",
          baselineSql = Some(sql"select contract_id from creates($blobA, oldest_offset(), $offset100)"),
          repeat = 4,
          expectedDiff = 1.26,
          tolerance = 0.4
        ),

        // The filter runs before the probe, so only the matching rows are probed
        Query(
          "select_star_from_bloba_at_100_filter_on_payload",
          sql"select * from contracts($blobA, $offset100) where payload ->> 'value' = '42'",
          baselineSql =
            Some(sql"select * from creates($blobA, oldest_offset(), $offset100) where payload ->> 'value' = '42'"),
          repeat = 8,
          expectedDiff = -0.51
        ),

        // Two contracts() calls joined on payload
        Query(
          "select_star_from_blobc_join_blobb_on_payload",
          sql"""select * from contracts($blobC, $offset100) c
                join contracts($blobB, $offset100) b on b.payload ->> 'value' = c.payload ->> 'value'
                where c.payload ->> 'value' = '42'""",
          baselineSql = Some(sql"""select * from creates($blobC, oldest_offset(), $offset100) c
                join creates($blobB, oldest_offset(), $offset100) b on b.payload ->> 'value' = c.payload ->> 'value'
                where c.payload ->> 'value' = '42'"""),
          repeat = 8,
          expectedDiff = -0.51,
          tolerance = 0.4
        ),

        // Planning dominates this 20-row query, and the probe plans a second scan of every partition
        Query(
          "select_star_from_all_limit_20",
          sql"select * from contracts() limit 20",
          baselineSql = Some(sql"select * from creates() limit 20"),
          repeat = 50,
          expectedDiff = 0.72
        ),

        // Daml Shell's completion: only contract_id is selected, so the joins are removed and only matching rows are probed
        Query(
          "daml_shell_completion",
          sql"select contract_id from contracts() where contract_id like '%' limit 20",
          baselineSql = Some(sql"select contract_id from creates() where contract_id like '%' limit 20"),
          repeat = 100,
          expectedDiff = 0.34
        ),
        Query(
          "daml_shell_completion_no_match",
          sql"select contract_id from contracts() where contract_id like 'nonexistent%' limit 20",
          baselineSql = Some(sql"select contract_id from creates() where contract_id like 'nonexistent%' limit 20"),
          repeat = 4,
          expectedDiff = -0.45,
          tolerance = 0.7
        )
      )
    },
    perfTest("activations")(
      for
        lastIx     <- Database.getLastIx
        offset100  <- Database.getOffset(lastIx)
        offset10   <- Database.getOffset((lastIx * 0.1).toLong)
        archivedId <- Database.get[String](sql"select min(contract_id) from archives('Blob:BlobA')")
      yield Benchmark(
        Query(
          "select_star_from_all_at_10",
          sql"select * from activations(null, oldest_offset(), $offset10)",
          repeat = 8,
          expectedDiff = -0.22,
          baselineSql = Some(sql"select * from creates(null, oldest_offset(), $offset10)")
        ),
        Query(
          "select_star_from_bloba_at_100",
          sql"select * from activations('Blob:BlobA', oldest_offset(), $offset100)",
          repeat = 4,
          expectedDiff = -0.37,
          baselineSql = Some(sql"select * from creates('Blob:BlobA', oldest_offset(), $offset100)")
        ),
        Query(
          "select_star_from_bloba_at_10",
          sql"select * from activations('Blob:BlobA', oldest_offset(), $offset10)",
          repeat = 16,
          expectedDiff = -0.38,
          baselineSql = Some(sql"select * from creates('Blob:BlobA', oldest_offset(), $offset10)")
        ),
        Query(
          "select_cid_from_bloba_at_100",
          sql"select contract_id from activations('Blob:BlobA', oldest_offset(), $offset100)",
          repeat = 4,
          expectedDiff = 0.11,
          baselineSql = Some(sql"select contract_id from creates('Blob:BlobA', oldest_offset(), $offset100)")
        ),
        Query(
          "select_star_from_bloba_at_100_filter_on_cid",
          sql"select * from activations('Blob:BlobA', oldest_offset(), $offset100) where contract_id = $archivedId",
          repeat = 1000,
          expectedDiff = -0.2,
          baselineSql =
            Some(sql"select * from creates('Blob:BlobA', oldest_offset(), $offset100) where contract_id = $archivedId")
        ),
        Query(
          "select_star_from_bloba_at_100_limit_10",
          sql"select * from activations('Blob:BlobA', oldest_offset(), $offset100) limit 10",
          repeat = 200,
          expectedDiff = -0.49,
          baselineSql = Some(sql"select * from creates('Blob:BlobA', oldest_offset(), $offset100) limit 10")
        )
      )
    ),
    perfTest("deactivations")(
      for
        lastIx     <- Database.getLastIx
        offset100  <- Database.getOffset(lastIx)
        offset10   <- Database.getOffset((lastIx * 0.1).toLong)
        archivedId <- Database.get[String](sql"select min(contract_id) from archives('Blob:BlobA')")
      yield Benchmark(
        Query(
          "select_star_from_all_at_10",
          sql"select * from deactivations(null, oldest_offset(), $offset10)",
          repeat = 8,
          expectedDiff = 0.07,
          baselineSql = Some(sql"select * from archives(null, oldest_offset(), $offset10)")
        ),
        Query(
          "select_star_from_bloba_at_100",
          sql"select * from deactivations('Blob:BlobA', oldest_offset(), $offset100)",
          repeat = 4,
          expectedDiff = -0.11,
          baselineSql = Some(sql"select * from archives('Blob:BlobA', oldest_offset(), $offset100)")
        ),
        Query(
          "select_star_from_bloba_at_10",
          sql"select * from deactivations('Blob:BlobA', oldest_offset(), $offset10)",
          repeat = 16,
          expectedDiff = -0.04,
          baselineSql = Some(sql"select * from archives('Blob:BlobA', oldest_offset(), $offset10)")
        ),
        Query(
          "select_cid_from_bloba_at_100",
          sql"select contract_id from deactivations('Blob:BlobA', oldest_offset(), $offset100)",
          repeat = 4,
          expectedDiff = 0.08,
          baselineSql = Some(sql"select contract_id from archives('Blob:BlobA', oldest_offset(), $offset100)")
        ),
        Query(
          "select_star_from_bloba_at_100_filter_on_cid",
          sql"select * from deactivations('Blob:BlobA', oldest_offset(), $offset100) where contract_id = $archivedId",
          repeat = 1000,
          expectedDiff = 0.09,
          baselineSql =
            Some(sql"select * from archives('Blob:BlobA', oldest_offset(), $offset100) where contract_id = $archivedId")
        ),
        Query(
          "select_star_from_bloba_at_100_limit_10",
          sql"select * from deactivations('Blob:BlobA', oldest_offset(), $offset100) limit 10",
          repeat = 200,
          expectedDiff = -0.02,
          baselineSql = Some(sql"select * from archives('Blob:BlobA', oldest_offset(), $offset100) limit 10")
        )
      )
    )
  )

  override protected def executeQuery(sql: SqlFragment): ZIO[Database, Throwable, Int] =
    Database.query(sql).map(_.rows.size)
