// Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package com.digitalasset.pqs.pipeline

import com.daml.ledger.api.v2.value.*
import com.digitalasset.canonical.{Event, OffsetCheckpoint, Transaction}
import com.digitalasset.pqs.functest.matchers.*
import com.digitalasset.pqs.postgres.document.SqlSchema
import com.digitalasset.pqs.services.daml.*
import com.digitalasset.pqs.services.postgres.*
import com.digitalasset.pqs.{Dars, SharedLedgerAndPostgresTest}
import com.digitalasset.transcode.codec.json.JsonCodec
import com.digitalasset.zio.daml.DamlSchema
import zio.jdbc.*
import zio.test.*
import zio.test.Assertion.*
import zio.{Chunk, ZIO}

import java.time.Instant
import scala.language.implicitConversions

object OffsetCheckpointSpec extends SharedLedgerAndPostgresTest:
  def spec = suite("OffsetCheckpoint")(
    funcTest("a checkpoint advances the watermark offset without a transaction") {
      val alice        = Party("Alice")
      val transactions = Capture[Chunk[Transaction[Event]]]
      def tx1          = transactions.get(0)
      def tx2          = transactions.get(1)
      def tx3          = transactions.get(2)
      def tx4          = transactions.get(3)
      def tx5          = transactions.get(4)

      Given:
        DamlSdk.parties(alice) >+> DamlSdk.deploy(Dars.pingPong)
      When:
        ZIO.foreachDiscard(1 to 5)(_ => createPing(alice))
      And:
        ledgerServices
      Then:
        Ledger.recordTransactionStream().is(hasSize(equalTo(5)) && transactions.capture)
      When:
        datastore
      When:
        InProcessPipeline.processTransactions(Chunk(checkpoint(tx1, tx1.recordTime)))
      Expect:
        watermark.returns(Table(tx1.offset.toLong <|> 0))
      And:
        Database.query(sql"select count(*) from __transactions").returns(Table(0))
      And:
        synchronizerTimes(tx1.recordTime).returns(Table(tx1.synchronizerId | true | tx1.offset.toLong))
      When:
        InProcessPipeline.processTransactions(Chunk(tx2, checkpoint(tx3, tx3.recordTime), tx4))
      Expect:
        storedTransactions.returns(Table {
          1 <|> tx2.offset.toLong
          2 <|> tx4.offset.toLong
        })
      And:
        watermark.returns(Table(tx4.offset.toLong <|> 2))
      And:
        synchronizerTimes(tx4.recordTime).returns(Table(tx4.synchronizerId | true | tx4.offset.toLong))
      When:
        InProcessPipeline.processTransactions(Chunk(checkpoint(tx5, tx1.recordTime)))
      Expect:
        watermark.returns(Table(tx5.offset.toLong <|> 2))
      And:
        Database.query(sql"select latest_offset()").returns(Table(tx5.offset.toLong))
      And:
        synchronizerTimes(tx4.recordTime).returns(Table(tx4.synchronizerId | true | tx4.offset.toLong))
      When:
        Database
          .query(sql"select new_latest, affected_transactions from reset_to_offset(${tx5.offset.toLong})")
          .returns(Table(tx4.offset.toLong <|> 0))
      Expect:
        watermark.returns(Table(tx4.offset.toLong <|> 2))
      And:
        // Raised at or below the new watermark, so the reset keeps it
        synchronizerTimes(tx4.recordTime).returns(Table(tx4.synchronizerId | true | tx4.offset.toLong))
    },
    funcTest("`summary_transients` from above the last transaction returns no rows") {
      val alice        = Party("Alice")
      val transactions = Capture[Chunk[Transaction[Event]]]
      def tx1          = transactions.get(0)
      def tx2          = transactions.get(1)
      def tx3          = transactions.get(2)

      Given:
        DamlSdk.parties(alice) >+> DamlSdk.deploy(Dars.pingPong)
      When:
        createArchiveAndCreatePing(alice)
      And:
        ledgerServices
      Then:
        Ledger.recordTransactionStream().is(hasSize(equalTo(3)) && transactions.capture)
      When:
        datastore
      When:
        InProcessPipeline.processTransactions(Chunk(tx1, tx2, checkpoint(tx3, tx3.recordTime)))
      Expect:
        Database
          .query(sql"select count(*) from summary_transients(from_offset => ${tx3.offset.toLong})")
          .returns(Table(0))
    },
    funcTest("pruning between the last transaction and the watermark is refused") {
      val alice        = Party("Alice")
      val transactions = Capture[Chunk[Transaction[Event]]]
      def tx1          = transactions.get(0)
      def tx2          = transactions.get(1)
      def tx3          = transactions.get(2)
      def coincides(offset: Long) =
        s"ERROR: Illegal pruning offset $offset coincides with latest consistent checkpoint of contiguous history"

      Given:
        DamlSdk.parties(alice) >+> DamlSdk.deploy(Dars.pingPong)
      When:
        createArchiveAndCreatePing(alice)
      And:
        ledgerServices
      Then:
        Ledger.recordTransactionStream().is(hasSize(equalTo(3)) && transactions.capture)
      When:
        datastore
      When:
        // The transaction above the watermark is as if an earlier batch were still in flight
        InProcessPipeline.processTransactions(Chunk(tx1, checkpoint(tx2, tx2.recordTime)))
          *> InProcessPipeline.processTransactions(Chunk(tx3), insertWatermark = false)
      Expect:
        Database
          .query(sql"select * from prune_archived_to_offset(${tx1.offset.toLong})")
          .failsWithMessage(coincides(tx1.offset.toLong))
      And:
        Database
          .query(sql"select * from prune_archived_to_offset(${tx2.offset.toLong})")
          .failsWithMessage(coincides(tx2.offset.toLong))
      And:
        Database
          .query(sql"select * from prune_archived_to_offset(${tx3.offset.toLong})")
          .failsWithMessage(
            s"ERROR: Illegal pruning offset ${tx3.offset.toLong} is beyond upper bounds of contiguous history"
          )
      And:
        Database
          .query(sql"select * from prune_to_offset(${tx1.offset.toLong})")
          .failsWithMessage(coincides(tx1.offset.toLong))
      And:
        Database
          .query(sql"select * from prune_to_offset(${tx2.offset.toLong})")
          .failsWithMessage(coincides(tx2.offset.toLong))
    }
  )

  private def ledgerServices =
    Ledger.damlSchema()
      >+> DamlSchema.protobufCodecs
      >+> Ledger.updateService ++ Ledger.stateService

  private def datastore =
    Postgres.database
      >+> DamlSchema.produce(JsonCodec())
      >+> DamlSchema.produce(SqlSchema)
      >+> InProcessPipeline.destinationLayer()

  private def createPing(alice: Party) =
    val args = Record.defaultInstance.addFields(RecordField("sender", Some(Value(Value.Sum.Party(alice.id)))))
    Ledger.create("PingPong:Ping", args, alice)

  private def createArchiveAndCreatePing(alice: Party) =
    createPing(alice)
      .map(_.getTransaction.events(0).getCreated.contractId)
      .flatMap(Ledger.archive("PingPong:Ping", _, alice))
      *> createPing(alice)

  // Stands in for `tx` when the filter doesn't match it
  private def checkpoint(tx: Transaction[Event], time: Instant) =
    OffsetCheckpoint(tx.offset, Map(tx.synchronizerId -> time))

  private def watermark = Database.query(sql"""select "offset", ix from __watermark""")

  private def storedTransactions = Database.query(sql"""select ix, "offset" from __transactions order by ix""")

  private def synchronizerTimes(expected: Instant) =
    Database.query(sql"""select synchronizer_id, record_time = $expected, "offset" from __synchronizer_times""")
