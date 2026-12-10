// Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package com.digitalasset.pqs.pipeline

import com.daml.ledger.api.v2.value.{Record, RecordField, Value, List as ValueList}
import com.digitalasset.pqs.Dars
import com.digitalasset.pqs.SharedLedgerAndPostgresTest
import com.digitalasset.pqs.docker.{Docker, Service}
import com.digitalasset.pqs.functest.matchers.*
import com.digitalasset.pqs.services.daml.*
import com.digitalasset.pqs.services.postgres.*
import com.digitalasset.pqs.services.pqs.{Pipeline, Pqs}
import zio.*
import zio.jdbc.*
import zio.test.*
import zio.test.Assertion.*

object InterruptedAcsSeedSpec extends SharedLedgerAndPostgresTest:

  def spec = suite("interrupted ACS seed")(
    funcTest("PQS finishes the initial ACS seed after a recoverable error interrupts it") {
      val alice         = Party("Alice")
      val acs           = Capture[Set[String]]
      val created       = Capture[Set[String]]
      val unblockEvents = Capture[UIO[Unit]]
      val pqs           = Capture[Service[Pipeline]]

      Given:
        DamlSdk.deploy(Dars.pingPong) ++ DamlSdk.parties(alice) ++ Postgres.database
      And:
        Pqs.applySchema
      Then:
        createContracts(alice, 3).is(acs.capture)
      And:
        blockEventWrites.is(unblockEvents.capture)
      And:
        startSeedingPqs.is(pqs.capture)
      And:
        transactionIndexes.is(Chunk(0L)).retryUntilTimeout
      And:
        lastProcessedOffset.is(None)
      And:
        terminateBlockedWrites.is(isNonEmpty).retryUntilTimeout
      When:
        pqs.get.blockUntilStdOut(_.contains("Recoverable JDBC exception"))
      When:
        unblockEvents.get
      Then:
        activeContracts.is(sorted(acs.get)).retryUntilTimeout(20.seconds)
      And:
        createContracts(alice, 1).is(created.capture)
      And:
        activeContracts.is(sorted(acs.get ++ created.get)).retryUntilTimeout
    },
    funcTest("PQS finishes the initial ACS seed after taking over from an instance that was seeding") {
      val alice         = Party("Alice")
      val acs           = Capture[Set[String]]
      val created       = Capture[Set[String]]
      val unblockEvents = Capture[UIO[Unit]]
      val a             = Capture[Service[Pipeline]]
      val b             = Capture[Service[Pipeline]]

      Given:
        DamlSdk.deploy(Dars.pingPong) ++ DamlSdk.parties(alice) ++ Postgres.database
      And:
        Pqs.applySchema
      Then:
        createContracts(alice, 3).is(acs.capture)
      And:
        blockEventWrites.is(unblockEvents.capture)
      And:
        startSeedingPqs.is(a.capture)
      And:
        transactionIndexes.is(Chunk(0L)).retryUntilTimeout
      And:
        lastProcessedOffset.is(None)
      And:
        startSeedingPqs.is(b.capture)
      And:
        takeoverWaitsForSeedWrite.is(true).retryUntilTimeout
      When:
        unblockEvents.get
      Then:
        exitOf(a.get).is(replacedByNewerWriter)
      And:
        activeContracts.is(sorted(acs.get)).retryUntilTimeout(20.seconds)
      And:
        createContracts(alice, 1).is(created.capture)
      And:
        activeContracts.is(sorted(acs.get ++ created.get)).retryUntilTimeout
    },
    funcTest("a batch the replaced instance commits after the takeover does not duplicate seeded contracts") {
      val alice        = Party("Alice")
      val unstallBatch = Capture[UIO[Unit]]
      val a            = Capture[Service[Pipeline]]
      val b            = Capture[Service[Pipeline]]

      Given:
        DamlSdk.deploy(Dars.seedAndBlobs) ++ DamlSdk.parties(alice) ++ Postgres.database
      And:
        Pqs.applySchema
      When:
        createBlobs(alice)
      Then:
        stallFirstEventBatch.is(unstallBatch.capture)
      And:
        startSeedingPqs.is(a.capture)
      And:
        committedEventCount.is(Assertion.isPositive[Long]).retryUntilTimeout
      And:
        lastProcessedOffset.is(None)
      And:
        startSeedingPqs.is(b.capture)
      And:
        takeoverWaitsForSeedWrite.is(true).retryUntilTimeout
      When:
        unstallBatch.get
      Then:
        exitOf(a.get).is(replacedByNewerWriter)
      And:
        activeBlobCounts.is((blobCount, blobCount)).retryUntilTimeout(20.seconds)
    }
  )

  private type LedgerEnv = Docker & Ledger & DarFile
  private type PqsEnv    = LedgerEnv & Parties & Postgres & Database & Scope

  private val pingFqn = s"${Dars.pingPong.name}:PingPong:Ping"
  private val blobFqn = s"${Dars.seedAndBlobs.name}:Blob:BlobA"

  // Enough contracts for the seed to write more than one batch
  private val blobCount = 6000L

  private def createContracts(alice: Party, count: Int): ZIO[LedgerEnv, Throwable, Set[String]] =
    val args = Record.defaultInstance.addFields(RecordField("sender", Some(Value(Value.Sum.Party(alice.id)))))
    ZIO.foreach((1 to count).toSet)(_ =>
      Ledger.create("PingPong:Ping", args, alice).map(_.getTransaction.events(0).getCreated.contractId)
    )

  private def createBlobs(alice: Party): ZIO[LedgerEnv, Throwable, Unit] =
    val owner = Record.defaultInstance.addFields(RecordField("owner", Some(Value(Value.Sum.Party(alice.id)))))
    def ints(values: Seq[Long]) = Some(Value(Value.Sum.List(ValueList(values.map(v => Value(Value.Sum.Int64(v)))))))
    val createMany = Value(
      Value.Sum.Record(
        Record().addFields(
          RecordField("as", ints(1L to blobCount / 6)),
          RecordField("bs", ints(Nil)),
          RecordField("cs", ints(Nil))
        )
      )
    )
    for
      seed <- Ledger.create("Blob:Seed", owner, alice).map(_.getTransaction.events(0).getCreated.contractId)
      _    <- ZIO.foreachParDiscard(1 to 6)(_ => Ledger.exercise("Blob:Seed", seed, "CreateMany", createMany, alice))
    yield ()

  // A short backoff cap lets an instance that keeps retrying recover within a step
  private val startSeedingPqs: ZIO[PqsEnv, Throwable, Service[Pipeline]] =
    Pqs
      .attemptPipeline("--pipeline-ledger-start=Latest", "--retry-backoff-cap=PT2S")
      .build
      .map(_.get[Service[Pipeline]])

  // The seed commits the snapshot transaction (ix 0) first, then blocks on its first batch of events
  private val blockEventWrites = holdLock(sql"lock table __events in exclusive mode".execute)

  // Takes the lock in a transaction left open until the returned release action closes it
  private def holdLock(lock: ZIO[ZConnection, Throwable, Any]): ZIO[Database & Scope, Throwable, UIO[Unit]] =
    for
      tx   <- ZIO.scopeWith(_.fork)
      conn <- tx.extend[Database](Database.transaction.build)
      _    <- lock.provideEnvironment(conn)
    yield tx.close(Exit.unit)

  // Uncommitted rows on the first event pks: the seed's first batch waits until the returned action rolls them back
  private val stallFirstEventBatch: ZIO[Database & Scope, Throwable, UIO[Unit]] =
    for
      tx   <- ZIO.scopeWith(_.fork)
      conn <- tx.extend[Database](Database.transaction.build)
      _ <- sql"""insert into __events (pk, tx_ix, event_id, type)
                 select pk, -1, row(0, 0)::event_id, 'create' from generate_series(1, 10) pk""".execute
        .provideEnvironment(conn)
    yield conn.get.rollback.orDie *> tx.close(Exit.unit)

  private val terminateBlockedWrites: ZIO[Database, Throwable, Chunk[Boolean]] =
    Database.query(
      sql"""select pg_terminate_backend(pid) from pg_stat_activity
            where datname = current_database() and wait_event_type = 'Lock'""".query[Boolean].selectAll
    )

  private final case class Exited(code: ExitCode, stderr: String)

  private def exitOf(pqs: Service[Pipeline]): Task[Exited] =
    for
      code   <- pqs.exitCode
      stderr <- Pqs.stderr.provideEnvironment(ZEnvironment(pqs))
    yield Exited(code, stderr)

  private val takeoverWaitsForSeedWrite: ZIO[Database, Throwable, Boolean] =
    Database
      .query(
        sql"""select exists(
                select from pg_locks
                where relation = '__watermark'::regclass and not granted
                  and database = (select oid from pg_database where datname = current_database()))"""
          .query[Boolean]
          .selectOne
      )
      .someOrFail(Throwable("No result"))

  private val committedEventCount: ZIO[Database, Throwable, Long] =
    Database.query(sql"select count(*) from __events".query[Long].selectOne).someOrFail(Throwable("No count"))

  private val activeBlobCounts: ZIO[Database, Throwable, (Long, Long)] =
    Database
      .query(sql"select count(*), count(distinct contract_id) from active($blobFqn)".query[(Long, Long)].selectOne)
      .someOrFail(Throwable("No count"))

  private val transactionIndexes: ZIO[Database, Throwable, Chunk[Long]] =
    Database.query(sql"select ix from __transactions order by ix".query[Long].selectAll)

  private val lastProcessedOffset: ZIO[Database, Throwable, Option[Long]] =
    Database.query(sql"""select "offset" from latest_checkpoint()""".query[Long].selectOne)

  // A list, not a set, so that a contract stored twice fails the comparison
  private val activeContracts: ZIO[Database, Throwable, Chunk[String]] =
    Database.query(sql"select contract_id from active($pingFqn)".query[String].selectAll).map(_.sorted)

  private def sorted(contractIds: Set[String]): Chunk[String] = Chunk.fromIterable(contractIds).sorted

  private val replacedByNewerWriter: Assertion[Exited] =
    hasField("exit code", (_: Exited).code, equalTo(ExitCode.failure)) &&
      hasField("stderr", (_: Exited).stderr, containsString("PQS writer instance has changed"))
