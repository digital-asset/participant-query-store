// Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package com.digitalasset.pqs.pipeline

import com.daml.ledger.api.v2.value.{Record, RecordField, Value}
import com.digitalasset.canonical.{Event, Transaction}
import com.digitalasset.pqs.functest.matchers.*
import com.digitalasset.pqs.postgres.document.SqlSchema
import com.digitalasset.pqs.services.daml.*
import com.digitalasset.pqs.services.postgres.*
import com.digitalasset.pqs.services.pqs.Pqs
import com.digitalasset.pqs.{Dars, SharedLedgerAndPostgresTest}
import com.digitalasset.transcode.codec.json.JsonCodec
import com.digitalasset.transcode.schema.DynamicValue
import com.digitalasset.zio.daml.DamlSchema
import zio.Chunk
import zio.test.Assertion.*
import scala.language.implicitConversions

object DamlDecodingSpec extends SharedLedgerAndPostgresTest:

  private val void = DamlSource(
    "Void" -> """|module Void where
                 |
                 |import Daml.Script
                 |
                 |-- non-serializable type
                 |data Void
                 |
                 |template T1
                 |  with
                 |    owner: Party
                 |  where
                 |    signatory owner
                 |
                 |template T2
                 |  with
                 |    owner: Party
                 |    cid: ContractId Void
                 |  where
                 |    signatory owner
                 |
                 |setup: Party -> Script ()
                 |setup alice = do
                 |  c1 <- submit alice $ createCmd T1 with owner = alice
                 |  submit alice $ createCmd T2 with owner = alice, cid = coerceContractId c1
                 |  return ()
                 |""".stripMargin
  )
  private val packageName = void.name

  def spec = suite("DamlDecodingSpec")(
    funcTest("Decode payload of ContractId Void") {
      val alice = Party("Alice")
      val cid   = Capture[String]
      Given:
        DamlSdk.deploy(void)
          ++ DamlSdk.parties(alice)
          ++ Postgres.database
      And:
        DamlSdk.runScript("Void:setup", alice.id)
      And:
        Pqs.runPipeline(
          "--pipeline-datasource=TransactionStream",
          "--pipeline-ledger-start=Genesis",
          "--pipeline-ledger-stop=Latest"
        )
      Expect:
        Database
          .active(Some(s"$packageName:Void:T1"))
          .returns(
            Table {
              anything | s"$packageName:Void:T1" | "template" | cid.capture
            }
          )
      Expect:
        Database
          .active(Some(s"$packageName:Void:T2"), extraColumns = Seq("payload->>'cid'"))
          .returns(
            Table {
              anything | s"$packageName:Void:T2" | "template" | anything | cid.get
            }
          )
    } @@ DamlSdk.onlyCantonVersion(">=3.5.2"),
    funcTest("Ingest a contract with a NUL character in Text") {
      val alice        = Party("Alice")
      val cid          = Capture[String]
      val transactions = Capture[Chunk[Transaction[Event]]]
      val label        = s"${Dars.label.name}:Label:Label"
      Given:
        DamlSdk.parties(alice) >+> DamlSdk.deploy(Dars.label)
      Then:
        Ledger
          .create(
            "Label:Label",
            Record.defaultInstance.addFields(
              RecordField("owner", Some(Value(Value.Sum.Party(alice.id)))),
              RecordField("label", Some(Value(Value.Sum.Text("abc"))))
            ),
            alice
          )
          .map(_.getTransaction.events(0).getCreated.contractId)
          .is(cid.capture)
      And:
        Ledger.damlSchema()
          >+> DamlSchema.protobufCodecs
          >+> Ledger.updateService ++ Ledger.stateService
      Then:
        Ledger.recordTransactionStream().is(hasSize(equalTo(1)) && transactions.capture)
      When:
        Postgres.database
          >+> DamlSchema.produce(JsonCodec())
          >+> DamlSchema.produce(SqlSchema)
          >+> InProcessPipeline.destinationLayer()
      When:
        // Canton 3.x rejects a NUL in Text, so patch it in as a ledger that accepted it would stream it
        InProcessPipeline.processTransactions(transactions.get.map(withLabel(alice, "abc\u0000")))
      Expect:
        Database
          .active(Some(label))
          .returns(
            Table {
              anything | label | "template" | cid.get
            }
          )
    }
  )

  private def withLabel(owner: Party, label: String)(tx: Transaction[Event]): Transaction[Event] =
    val payload = DynamicValue.Record(DynamicValue.Party(owner.id), DynamicValue.Text(label))
    tx.copy(events = tx.events.map {
      case created: Event.Created =>
        created.copy(contract =
          created.contract.copy(payloads = created.contract.payloads.map((id, _) => id -> payload))
        )
      case other => other
    })
