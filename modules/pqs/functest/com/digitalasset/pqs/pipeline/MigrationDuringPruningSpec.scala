// Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package com.digitalasset.pqs.pipeline

import com.digitalasset.pqs.Dars
import com.digitalasset.pqs.SharedLedgerAndPostgresTest
import com.digitalasset.pqs.docker.Docker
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

  override protected def instructionTimeout = 60.seconds

  def spec = suite("migration during pruning")(
    funcTest("repeatable migration completes while pruning is in progress") {
      val alice         = Party("Alice")
      val offset        = Capture[Long]
      val runs          = Capture[Long]
      val finishPruning = Capture[UIO[Unit]]
      val schemaApply   = Capture[Run]
      Given:
        context(Pqs, alice)
      And:
        prunableOffset.is(offset.capture)
      And:
        repeatableMigrationRuns.is(runs.capture)
      When:
        changeRepeatableMigrationChecksum
      And:
        hold(pruning(offset.get)).is(finishPruning.capture)
      And:
        startSchemaApply.is(schemaApply.capture)
      When:
        untilWaitingOrDone(schemaApply.get)
      Then:
        failedReads.is(isEmpty)
      And:
        outcome(schemaApply.get).is(equalTo(Outcome.Succeeded))
      When:
        finishPruning.get
      Then:
        repeatableMigrationRuns.is(equalTo(runs.get + 1))
    },
    funcTest("prune fails fast while a schema migration holds the maintenance lock") {
      val alice  = Party("Alice")
      val offset = Capture[Long]
      Given:
        context(Pqs, alice)
      And:
        prunableOffset.is(offset.capture)
      When:
        hold(
          sql"select pg_advisory_xact_lock($MaintenanceLockKey, (select oid::int from pg_namespace where nspname = current_schema()))"
        )
      Then:
        exit(pruning(offset.get)).is(failsWith(maintenanceInProgress("prune_archived_to_offset")))
      And:
        exit(sql"select * from prune_archived_to_offset_dry_run(${offset.get})")
          .is(failsWith(maintenanceInProgress("prune_archived_to_offset_dry_run")))
      And:
        exit(sql"select * from prune_to_offset(${offset.get})").is(failsWith(maintenanceInProgress("prune_to_offset")))
      And:
        exit(sql"select * from reset_to_offset(${offset.get})").is(failsWith(maintenanceInProgress("reset_to_offset")))
      When:
        Database.call(sql"create schema elsewhere")
      Then:
        exit(pruning(offset.get), searchPath = "elsewhere, public")
          .is(failsWith(maintenanceInProgress("prune_archived_to_offset")))
    },
    funcTest("schema apply fails fast while a prune holds the maintenance lock") {
      val alice         = Party("Alice")
      val finishPruning = Capture[UIO[Unit]]
      val schemaApply   = Capture[Run]
      Given:
        context(Pqs37, alice)
      And:
        hold(
          sql"select pg_advisory_xact_lock($MaintenanceLockKey, (select oid::int from pg_namespace where nspname = current_schema()))"
        )
          .is(finishPruning.capture)
      And:
        startSchemaApply.is(schemaApply.capture)
      Then:
        outcome(schemaApply.get).is(failedWith("Schema migration not started"))
      When:
        finishPruning.get
      And:
        Pqs.applySchema
    },
    funcTest("restart completes while pruning is in progress") {
      val alice         = Party("Alice")
      val offset        = Capture[Long]
      val finishPruning = Capture[UIO[Unit]]
      val restart       = Capture[Run]
      Given:
        context(Pqs, alice)
      And:
        prunableOffset.is(offset.capture)
      And:
        hold(pruning(offset.get)).is(finishPruning.capture)
      And:
        start(Pqs.runPipeline(pipelineArgs("Oldest")*)).is(restart.capture)
      Then:
        outcome(restart.get).is(equalTo(Outcome.Succeeded))
      And:
        failedReads.is(isEmpty)
    }
  )

  private type PqsEnv = Docker & Parties & Postgres & Database & Ledger

  private type Run = Fiber[Throwable, Any]

  private val bound: Duration = 20.seconds

  private def pipelineArgs(start: String) = Seq(
    "--pipeline-datasource=TransactionTreeStream",
    s"--pipeline-ledger-start=$start",
    "--pipeline-ledger-stop=Latest",
    "--pipeline-filter-contracts=*"
  )

  private def context(ingestWith: Pqs, alice: Party) =
    DamlSdk.parties(alice) ++ Postgres.database
      >+> DamlSdk.deploy(Dars.label)
      >+> DamlSdk.runScript("Label:setup", alice.id)
      >+> ingestWith.runPipeline(pipelineArgs("Genesis")*)

  private val prunableOffset =
    Database.get[Long](sql"""select "offset" from __transactions order by ix offset 3 limit 1""")

  private def pruning(offset: Long) = sql"select * from prune_archived_to_offset($offset)"

  // Runs the statement in a transaction that stays open, holding its locks, until the returned action commits it
  private def hold(statement: SqlFragment): ZIO[Database & Scope, Throwable, UIO[Unit]] =
    for
      tx   <- ZIO.scopeWith(_.fork)
      conn <- tx.extend[Database](Database.transaction.build)
      _    <- statement.query[Row].selectAll.provideEnvironment(conn)
    yield tx.close(Exit.unit)

  private val repeatableMigrationRuns = Database.get[Long](
    sql"select count(*) from flyway_schema_history where script = 'R__views_and_triggers.sql'"
  )

  // Flyway re-applies a repeatable migration whose checksum differs from the last applied one
  private val changeRepeatableMigrationChecksum = Database.call(
    sql"""update flyway_schema_history set checksum = checksum + 1
          where installed_rank = (select max(installed_rank) from flyway_schema_history
                                  where script = 'R__views_and_triggers.sql')"""
  )

  private def start(command: => ZLayer[PqsEnv, Throwable, Any]): ZIO[PqsEnv & Scope, Nothing, Run] =
    ZIO.scoped(command.build).forkScoped

  private val startSchemaApply = start(Pqs.applySchema)

  private def untilWaitingOrDone(run: Run): URIO[Database, Unit] =
    ((run.poll.map(_.isDefined) <&> sessionsWaitingOnLocks.map(_.nonEmpty).orElseSucceed(false)) <* ZIO.sleep(
      200.millis
    ))
      .map(_ || _)
      .repeatUntil(identity)
      .timeout(bound)
      .unit

  private enum Outcome:
    case Succeeded
    case Failed(errors: Chunk[String])
    case Running(waitingOnLocks: Chunk[String])

  // A run still in progress after the bound reports the sessions waiting on a lock
  private def outcome(run: Run): ZIO[Database, Throwable, Outcome] =
    run.await.timeout(bound).flatMap {
      case Some(Exit.Success(_)) => ZIO.succeed(Outcome.Succeeded)
      case Some(Exit.Failure(cause)) =>
        ZIO.succeed(
          Outcome.Failed(
            Chunk.from(
              cause.prettyPrint.linesIterator.filter(l => l.contains("ERROR:") || l.contains("Exception: ")).distinct
            )
          )
        )
      case None => sessionsWaitingOnLocks.map(Outcome.Running(_))
    }

  private def failedWith(message: String) =
    isSubtype[Outcome.Failed](hasField("errors", _.errors, exists(containsString(message))))

  private def exit(statement: SqlFragment, searchPath: String = "public") =
    Database.query(SqlFragment(s"set local search_path = $searchPath").execute *> statement.query[Row].selectAll).exit

  private def failsWith(message: String) = fails(hasMessage(startsWithString(message)))

  private def maintenanceInProgress(function: String) =
    s"ERROR: Cannot run $function because a prune, reset or schema migration is in progress"

  private val sessionsWaitingOnLocks = Database.getAll[String](
    sql"""select concat_ws(' | ', a.application_name, left(regexp_replace(a.query, '--[^\n]*\n\s*', '', 'g'), 80),
                 'blocked by: ' || (select string_agg(left(b.query, 80), '; ') from pg_stat_activity b
                                    where b.pid = any(pg_blocking_pids(a.pid))))
          from pg_stat_activity a
          where a.datname = current_database() and a.wait_event_type = 'Lock' and a.wait_event <> 'advisory'
          order by a.pid"""
  )

  private val reads = Chunk(
    "latest_offset()"            -> sql"select latest_offset()::text",
    "oldest_offset()"            -> sql"select oldest_offset()::text",
    "active()"                   -> sql"select count(*)::text from active()",
    "count(*) from transactions" -> sql"select count(*)::text from transactions"
  )

  private val failedReads: URIO[Database, Chunk[String]] =
    ZIO
      .foreachPar(reads)((label, query) =>
        Database
          .query(sql"set local statement_timeout = '5s'".execute *> query.query[String].selectOne)
          .timeoutFail(RuntimeException("timed out"))(10.seconds)
          .either
          .map(_.left.toOption.map(error => s"$label: ${error.getMessage}"))
      )
      .map(_.flatten)

end MigrationDuringPruningSpec
