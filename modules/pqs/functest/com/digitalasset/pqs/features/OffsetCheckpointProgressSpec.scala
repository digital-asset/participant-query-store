// Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package com.digitalasset.pqs.features

import com.daml.ledger.api.v2.value.{Record, RecordField, Value}
import com.digitalasset.pqs.docker.{Service, StdIO}
import com.digitalasset.pqs.functest.matchers.*
import com.digitalasset.pqs.services.daml.*
import com.digitalasset.pqs.services.postgres.*
import com.digitalasset.pqs.services.pqs.{Pipeline, Pqs}
import com.digitalasset.pqs.{Dars, SharedLedgerAndPostgresTest}
import zio.*
import zio.jdbc.*
import zio.test.*
import zio.test.Assertion.*

import scala.language.implicitConversions

object OffsetCheckpointProgressSpec extends SharedLedgerAndPostgresTest:
  def spec = suite("OffsetCheckpointProgress")(
    funcTest(
      "the watermark offset follows the ledger when only other parties are active, and a restart continues from it"
    ) {
      val alice           = Party("Alice")
      val bob             = Party("Bob")
      val aliceIx         = Capture[Long]
      val bobOffset       = Capture[Long]
      val watermarkOffset = Capture[Long]
      val watermarkIx     = Capture[Long]

      Given:
        DamlSdk.parties(alice, bob) ++ DamlSdk.deploy(Dars.pingPong) ++ Postgres.database
      When:
        createPing(alice)
      And:
        startPqs(alice, "Genesis")
      Then:
        transactionCount.is(1L).retryUntilTimeout
      And:
        latestIx.is(aliceIx.capture)
      And:
        createThreePings(bob).is(bobOffset.capture)
      // With Canton's default intervals a checkpoint can take about 75 s to reach an idle stream
      Expect(timeout = 3.minutes):
        Database
          .get[Boolean](
            sql"""select "offset" >= ${bobOffset.get} and ix = ${aliceIx.get} from __watermark"""
          )
          .is(true)
          .retryUntilTimeout(3.minutes)
      And:
        transactionCount.is(1L)
      And:
        // Only the checkpoint can stamp the row with an offset PQS has no transaction at
        Database
          .get[Long](sql"""select count(*) from __synchronizer_times where "offset" >= ${bobOffset.get}""")
          .is(1L)
      When:
        stopPqs
      Then:
        Database
          .query(sql"""select "offset", ix from __watermark where "offset" >= ${bobOffset.get}""")
          .returns(Table(watermarkOffset.capture <|> watermarkIx.capture))
      And:
        startPqs(alice, "Oldest")
      Then:
        continuedFrom.is(
          hasField("offset", (_: (Long, Long))._1, equalTo(watermarkOffset.get))
            && hasField("ix", (_: (Long, Long))._2, equalTo(watermarkIx.get))
        )
      When:
        createPing(alice)
      Then:
        latestIx.is(aliceIx.get + 1).retryUntilTimeout
    }
  )

  private def startPqs(party: Party, ledgerStart: String) =
    Pqs.pipeline(s"--pipeline-filter-parties=${party.name}::*", s"--pipeline-ledger-start=$ledgerStart")

  // Otherwise the replaced PQS could write the last ping's row
  private val stopPqs = ZIO.serviceWithZIO[Service[Pipeline]](pqs => pqs.exec("kill", "1") *> pqs.exitCode)

  private def createPing(sender: Party) =
    val args = Record.defaultInstance.addFields(RecordField("sender", Some(Value(Value.Sum.Party(sender.id)))))
    Ledger.create("PingPong:Ping", args, sender).map(_.getTransaction.offset)

  private def createThreePings(sender: Party) = createPing(sender) *> createPing(sender) *> createPing(sender)

  private val transactionCount = Database.get[Long](sql"select count(*) from __transactions")

  private val latestIx = Database.get[Long](sql"select ix from __transactions order by ix desc limit 1")

  private val continuingFrom = """Continuing from offset '(\d+)' and index '(\d+)'""".r.unanchored

  // Of the PQS started last
  private val continuedFrom: ZIO[Service[Pipeline], Throwable, (Long, Long)] =
    ZIO.serviceWithZIO[Service[Pipeline]](_.blockUntilOutput {
      case StdIO.Out(continuingFrom(offset, ix)) => (offset.toLong, ix.toLong)
    })
