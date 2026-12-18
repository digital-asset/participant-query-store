// Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package com.digitalasset.pqs.pipeline

import com.daml.ledger.api.v2.value.{Record, RecordField, Value, List as ValueList}
import com.digitalasset.pqs.Dars
import com.digitalasset.pqs.SharedLedgerAndPostgresTest
import com.digitalasset.pqs.docker.{Client, Docker, Service}
import com.digitalasset.pqs.docker.Client.run
import com.digitalasset.pqs.functest.matchers.*
import com.digitalasset.pqs.services.daml.*
import com.digitalasset.pqs.services.postgres.*
import com.digitalasset.pqs.services.pqs.{Pipeline, Pqs}
import com.github.dockerjava.api.DockerClient
import zio.*
import zio.jdbc.*
import zio.test.*

object InterruptedAcsSeedSpec extends SharedLedgerAndPostgresTest:

  def spec = suite("interrupted ACS seed")(
    funcTest("PQS finishes the initial ACS seed after an instance is killed during it") {
      val alice              = Party("Alice")
      val unblockEventWrites = Capture[UIO[Unit]]

      Given:
        DamlSdk.deploy(Dars.pingPong) ++ DamlSdk.parties(alice) ++ Postgres.database
      And:
        Pqs.applySchema
      When:
        createContracts(alice, 3)
      Then:
        blockEventWrites.is(unblockEventWrites.capture)
      And:
        startPqs("a")
      Then:
        transactionIndexes.is(Chunk(0L)).retryUntilTimeout
      And:
        lastProcessedOffset.is(None)
      When:
        killPqs
      When:
        unblockEventWrites.get
      And:
        startPqs("b")
      When:
        createContracts(alice, 1)
      Then:
        activeContractCount(pingFqn).is(4L).retryUntilTimeout(20.seconds)
    },
    funcTest("PQS finishes the initial ACS seed after taking over from an instance that was seeding") {
      val alice              = Party("Alice")
      val unblockEventWrites = Capture[UIO[Unit]]

      Given:
        DamlSdk.deploy(Dars.pingPong) ++ DamlSdk.parties(alice) ++ Postgres.database
      And:
        Pqs.applySchema
      When:
        createContracts(alice, 3)
      Then:
        blockEventWrites.is(unblockEventWrites.capture)
      And:
        startPqs("a")
      Then:
        transactionIndexes.is(Chunk(0L)).retryUntilTimeout
      And:
        lastProcessedOffset.is(None)
      And:
        startPqs("b")
      Then:
        appsWaitingOnWatermark.is(Assertion.contains("pqs-b")).retryUntilTimeout
      When:
        unblockEventWrites.get
      When:
        createContracts(alice, 1)
      Then:
        activeContractCount(pingFqn).is(4L).retryUntilTimeout(20.seconds)
    },
    funcTest("a batch the replaced instance commits after the takeover does not duplicate seeded contracts") {
      val alice              = Party("Alice")
      val unblockEventWrites = Capture[UIO[Unit]]

      Given:
        DamlSdk.deploy(Dars.seedAndBlobs) ++ DamlSdk.parties(alice) ++ Postgres.database
      And:
        Pqs.applySchema
      When:
        createBlobs(alice)
      Then:
        blockEventWrites.is(unblockEventWrites.capture)
      And:
        startPqs("a")
      Then:
        transactionIndexes.is(Chunk(0L)).retryUntilTimeout
      And:
        lastProcessedOffset.is(None)
      And:
        startPqs("b")
      Then:
        appsWaitingOnWatermark.is(Assertion.contains("pqs-b")).retryUntilTimeout
      When:
        unblockEventWrites.get
      Then:
        activeContractCount(blobFqn).is(blobCount).retryUntilTimeout(20.seconds)
    }
  )

  private type LedgerEnv = Docker & Ledger & DarFile

  private val pingFqn = s"${Dars.pingPong.name}:PingPong:Ping"
  private val blobFqn = s"${Dars.seedAndBlobs.name}:Blob:BlobA"

  // Enough contracts for the seed to write more than one batch
  private val blobCount = 6000L

  private def createContracts(alice: Party, count: Int): ZIO[LedgerEnv, Throwable, Unit] =
    val args = Record.defaultInstance.addFields(RecordField("sender", Some(Value(Value.Sum.Party(alice.id)))))
    ZIO.foreachDiscard(1 to count)(_ => Ledger.create("PingPong:Ping", args, alice))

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

  // Logged just before the writer cleanup, which a takeover blocks on
  private def startPqs(label: String) =
    Pqs
      .attemptPipeline(s"--target-postgres-properties-ApplicationName=pqs-$label")
      .tap(_.get.blockUntilStdOut(_.contains("Starting pipeline on behalf of")))

  private val killPqs = ZIO.serviceWithZIO[Service[Pipeline]](pqs =>
    ZIO
      .serviceWithZIO[DockerClient](_.killContainerCmd(pqs.container.containerId).run.unit)
      .provideLayer(Client.live)
  )

  private val blockEventWrites = Database.holdLock(sql"lock table __events in exclusive mode".execute)

  private val appsWaitingOnWatermark = Database.getAll[String](
    sql"""select a.application_name from pg_stat_activity a join pg_locks l on l.pid = a.pid
          where a.datname = current_database() and not l.granted and l.relation = '__watermark'::regclass"""
  )

  private def activeContractCount(fqn: String) = Database.get[Long](sql"select count(*) from active($fqn)")

  private val transactionIndexes = Database.getAll[Long](sql"select ix from __transactions order by ix")

  private val lastProcessedOffset: ZIO[Database, Throwable, Option[Long]] =
    Database.query(sql"""select "offset" from latest_checkpoint()""".query[Long].selectOne)
