// Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package com.digitalasset.pqs.pipeline

import com.digitalasset.pqs.Dars
import com.digitalasset.pqs.SharedLedgerAndPostgresTest
import com.digitalasset.pqs.functest.matchers.*
import com.digitalasset.pqs.postgres.document.DocumentPostgres.MaintenanceLockKey
import com.digitalasset.pqs.services.daml.*
import com.digitalasset.pqs.services.postgres.*
import com.digitalasset.pqs.services.pqs.{Pqs, Pqs37}
import zio.*
import zio.jdbc.*
import zio.test.*
import zio.test.Assertion.*

import scala.language.implicitConversions

object MigrationDuringPruningSpec extends SharedLedgerAndPostgresTest:

  def spec = suite("migration during pruning")(
    funcTest("repeatable migration fails fast while pruning is in progress") {
      val alice                = Party("Alice")
      val offset               = Capture[Long]
      val repeatableMigrations = Capture[Long]
      val finishPruning        = Capture[UIO[Unit]]
      Given:
        context(Pqs, alice)
      And:
        prunableOffset.is(offset.capture)
      And:
        countRepeatableMigrations.is(repeatableMigrations.capture)
      When:
        changeRepeatableMigrationChecksum
      And:
        startPruning(offset.get).is(finishPruning.capture)
      And:
        Pqs.attemptApplySchema
      Then:
        Pqs.exitCode.is(ExitCode.failure)
      And:
        Pqs.stderr.is(stringContaining(migrationNotStarted))
      When:
        finishPruning.get
      And:
        Pqs.applySchema
      Then:
        countRepeatableMigrations.is(equalTo(repeatableMigrations.get + 1))
    },
    funcTest("prune fails fast while a schema migration holds the maintenance lock") {
      val alice  = Party("Alice")
      val offset = Capture[Long]
      Given:
        context(Pqs, alice)
      And:
        prunableOffset.is(offset.capture)
      When:
        holdMaintenanceLock
      Then:
        Database.query(pruning(offset.get)).failsWithMessage(maintenanceInProgress("prune_archived_to_offset"))
      And:
        Database
          .query(sql"select * from prune_archived_to_offset_dry_run(${offset.get})")
          .failsWithMessage(maintenanceInProgress("prune_archived_to_offset_dry_run"))
      And:
        Database
          .query(sql"select * from prune_to_offset(${offset.get})")
          .failsWithMessage(maintenanceInProgress("prune_to_offset"))
      And:
        Database
          .query(sql"select * from reset_to_offset(${offset.get})")
          .failsWithMessage(maintenanceInProgress("reset_to_offset"))
      When:
        Database.call(sql"create schema elsewhere")
      Then:
        Database
          .query(sql"set local search_path = elsewhere, public".execute *> pruning(offset.get).query[Row].selectAll)
          .failsWithMessage(maintenanceInProgress("prune_archived_to_offset"))
    },
    funcTest("schema apply fails fast while a prune holds the maintenance lock") {
      val alice                  = Party("Alice")
      val releaseMaintenanceLock = Capture[UIO[Unit]]
      Given:
        context(Pqs37, alice)
      And:
        holdMaintenanceLock.is(releaseMaintenanceLock.capture)
      And:
        Pqs.attemptApplySchema
      Then:
        Pqs.exitCode.is(ExitCode.failure)
      And:
        Pqs.stderr.is(stringContaining(migrationNotStarted))
      When:
        releaseMaintenanceLock.get
      And:
        Pqs.applySchema
    },
    funcTest("restart completes while pruning is in progress") {
      val alice  = Party("Alice")
      val offset = Capture[Long]
      Given:
        context(Pqs, alice)
      And:
        prunableOffset.is(offset.capture)
      When:
        startPruning(offset.get)
      And:
        Pqs.runPipeline((pipelineArgs("Oldest") :+ "--retry-counter-attempts=0")*)
    },
    funcTest("pipeline retries the repeatable migration after pruning ends") {
      val alice                = Party("Alice")
      val offset               = Capture[Long]
      val repeatableMigrations = Capture[Long]
      val finishPruning        = Capture[UIO[Unit]]
      Given:
        context(Pqs, alice)
      And:
        prunableOffset.is(offset.capture)
      And:
        countRepeatableMigrations.is(repeatableMigrations.capture)
      When:
        changeRepeatableMigrationChecksum
      And:
        startPruning(offset.get).is(finishPruning.capture)
      And:
        Pqs.attemptPipeline(pipelineArgs("Oldest")*)
      Expect(timeout = 1.minute):
        Pqs.stdoutContainsWithin("Recoverable: schema migration not started", 1.minute)
      When:
        finishPruning.get
      Then:
        Pqs.exitCode.is(ExitCode.success)
      And:
        countRepeatableMigrations.is(equalTo(repeatableMigrations.get + 1))
    },
    funcTest("prune succeeds while the pipeline that applied a migration keeps running") {
      val alice                = Party("Alice")
      val offset               = Capture[Long]
      val repeatableMigrations = Capture[Long]
      Given:
        context(Pqs, alice)
      And:
        prunableOffset.is(offset.capture)
      And:
        countRepeatableMigrations.is(repeatableMigrations.capture)
      When:
        changeRepeatableMigrationChecksum
      And:
        Pqs.pipeline(pipelineArgs("Oldest", stopAtLatest = false)*)
      Then:
        countRepeatableMigrations.is(equalTo(repeatableMigrations.get + 1))
      And:
        Database.query(pruning(offset.get)).exit.is(succeeds(anything))
    },
    funcTest("pipeline retries the repeatable migration after a reset ends") {
      val alice                = Party("Alice")
      val offset               = Capture[Long]
      val repeatableMigrations = Capture[Long]
      val finishReset          = Capture[UIO[Unit]]
      Given:
        context(Pqs, alice)
      And:
        prunableOffset.is(offset.capture)
      And:
        countRepeatableMigrations.is(repeatableMigrations.capture)
      When:
        changeRepeatableMigrationChecksum
      And:
        Database
          .holdLock(sql"select * from reset_to_offset(${offset.get})".query[Row].selectAll)
          .is(finishReset.capture)
      And:
        Pqs.attemptPipeline(pipelineArgs("Oldest")*)
      Expect(timeout = 1.minute):
        Pqs.stdoutContainsWithin(watermarkLocked, 1.minute)
      When:
        finishReset.get
      Then:
        Pqs.exitCode.is(ExitCode.success)
      And:
        countRepeatableMigrations.is(equalTo(repeatableMigrations.get + 1))
    }
  )

  private def pipelineArgs(start: String, stopAtLatest: Boolean = true) = Seq(
    "--pipeline-datasource=TransactionTreeStream",
    s"--pipeline-ledger-start=$start"
  ) ++ Option.when(stopAtLatest)("--pipeline-ledger-stop=Latest")

  private def context(ingestWith: Pqs, alice: Party) =
    DamlSdk.parties(alice) ++ Postgres.database
      >+> DamlSdk.deploy(Dars.label)
      >+> DamlSdk.runScript("Label:setup", alice.id)
      >+> ingestWith.runPipeline(pipelineArgs("Genesis")*)

  private val prunableOffset =
    Database.get[Long](sql"""select "offset" from __transactions order by ix offset 3 limit 1""")

  private def pruning(offset: Long) = sql"select * from prune_archived_to_offset($offset)"

  private def startPruning(offset: Long) = Database.holdLock(pruning(offset).query[Row].selectAll)

  private val holdMaintenanceLock = Database.holdLock(
    sql"select pg_advisory_xact_lock($MaintenanceLockKey, (select oid::int from pg_namespace where nspname = current_schema()))"
      .query[Row]
      .selectAll
  )

  private val countRepeatableMigrations = Database.get[Long](
    sql"select count(*) from flyway_schema_history where script = 'R__views_and_triggers.sql'"
  )

  // Flyway re-applies a repeatable migration whose checksum differs from the last applied one
  private val changeRepeatableMigrationChecksum = Database.call(
    sql"""update flyway_schema_history set checksum = checksum + 1
          where installed_rank = (select max(installed_rank) from flyway_schema_history
                                  where script = 'R__views_and_triggers.sql')"""
  )

  private val migrationNotStarted =
    "Schema migration not started because a prune, reset or another schema migration is in progress"

  private val watermarkLocked = "Schema migration not started because a reset or another process is locking __watermark"

  private def maintenanceInProgress(function: String) =
    s"ERROR: Cannot run $function because a prune, reset or schema migration is in progress"

end MigrationDuringPruningSpec
