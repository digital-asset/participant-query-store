// Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package com.digitalasset.pqs.perftest

import com.digitalasset.pqs.pipeline.pipeline.Config.Datasource
import com.digitalasset.pqs.services.postgres.Database
import zio.jdbc.*
import zio.ZIO

object ExercisesPerfSpec extends SharedHydratedLedgerTest with QueryPerfSpec[Int]:

  def spec = suite("ExercisesPerfSpec")(
    perfTest("exercises", source = Datasource.TransactionTreeStream) {
      for
        lastIx <- Database.getLastIx
        from   <- Database.getOffset((lastIx * 0.4).toLong)
        to     <- Database.getOffset((lastIx * 0.6).toLong)
      yield Benchmark(
        Query("select_star_from_all", sql"select * from exercises()", repeat = 4),
        Query(
          "select_star_from_createmany",
          sql"select * from exercises('Blob:Seed:CreateMany')",
          repeat = 200
        ),
        Query("select_cid_from_all", sql"select contract_id from exercises()", repeat = 4, expectedDiff = 0.09),
        Query(
          "select_cid_from_createmany",
          sql"select contract_id from exercises('Blob:Seed:CreateMany')",
          repeat = 200,
          expectedDiff = 0.08
        ),
        Query(
          "select_star_from_all_between_40_60",
          sql"select * from exercises(null, $from, $to)",
          repeat = 4,
          expectedDiff = 0.05
        ),
        Query(
          "select_star_from_createmany_between_40_60",
          sql"select * from exercises('Blob:Seed:CreateMany', $from, $to)",
          repeat = 200
        )
      )
    },
    perfTest("lookup_exercises", source = Datasource.TransactionTreeStream) {
      for seedId <- Database.get[String](
          sql"select contract_id from exercises('Blob:Seed:ArchiveMany') order by contract_id limit 1"
        )
      yield Benchmark(
        Query(
          "select_star_from_all",
          sql"select * from lookup_exercises($seedId)",
          repeat = 200
        ),
        Query(
          "select_star_from_archivemany",
          sql"select * from lookup_exercises($seedId, 'Blob:Seed:ArchiveMany')",
          repeat = 1000
        )
      )
    }
  )

  override protected def executeQuery(sql: SqlFragment): ZIO[Database, Throwable, Int] =
    Database.query(sql).map(_.rows.size)
