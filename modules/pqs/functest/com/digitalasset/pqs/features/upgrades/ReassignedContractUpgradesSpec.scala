// Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package com.digitalasset.pqs.features.upgrades

import com.daml.ledger.api.v2.value.*
import com.digitalasset.pqs.functest.matchers.*
import com.digitalasset.pqs.services.daml.*
import com.digitalasset.pqs.services.postgres.*
import com.digitalasset.pqs.services.pqs.Pqs
import com.digitalasset.pqs.SharedMultiSyncLedgerSpec
import zio.jdbc.*

import scala.language.{implicitConversions, postfixOps}

object ReassignedContractUpgradesSpec extends SharedMultiSyncLedgerSpec:
  val pingIface = DamlSource(
    "Interfaces" -> """module Interfaces where
                      |
                      |interface Labelable
                      |  where
                      |    viewtype LabelableView
                      |
                      |data LabelableView = LabelableView with label: Text
                      |  deriving (Eq, Ord, Show)
                      |
                      |""".stripMargin
  )

  val pingV1 = DamlSource(
    "Ping" -> """module Ping where
                |
                |import Daml.Script
                |import DA.Functor (void)
                |
                |import Interfaces
                |
                |template Ping
                |  with
                |    owner: Party
                |    label: Text
                |  where
                |    signatory owner
                |
                |    interface instance Labelable for Ping where
                |        view = LabelableView with label = label <> "V1"
                |""".stripMargin
  ).dependsOn(pingIface)

  val pingV2 = DamlSource(
    "Ping" -> """|module Ping where
                 |
                 |import Daml.Script
                 |import DA.Functor (void)
                 |
                 |import Interfaces
                 |
                 |template Ping
                 |  with
                 |    owner: Party
                 |    label: Text
                 |  where
                 |    signatory owner
                 |
                 |    interface instance Labelable for Ping where
                 |        view = LabelableView with label = label <> "V2"
                 |""".stripMargin
  ).upgrades(pingV1).dependsOn(pingIface)

  def spec = suite("Multi-Sync Upgrade")(
    funcTest("Contract with interface is reassigned to synchronizer with upgraded package") {
      val alice      = Party("Alice")
      val pingV1Dar  = Capture[DarFile]
      val pingV2Dar  = Capture[DarFile]
      val contractId = Capture[String]
      Given:
        DamlSdk.allocateParties(alice -> Seq(sync1, sync2))
          ++ DamlSdk.uploadAndVetDar(pingV1)(sync1, sync2)
      And:
        pingV1Dar.captureFromService
      Then:
        val args = Record.defaultInstance
          .addFields(RecordField("owner", Some(Value(Value.Sum.Party(alice.id)))))
          .addFields(RecordField("label", Some(Value(Value.Sum.Text("someLabel")))))
        Ledger
          .create("Ping:Ping", args, alice, sync1)
          .map(_.getTransaction.events(0).getCreated.contractId)
          .is(contractId.capture)
      When:
        // vet pingV2 only on sync2
        DamlSdk.uploadAndVetDar(pingV2)(sync2)
      And:
        pingV2Dar.captureFromService
      When:
        Ledger.reassign(contractId.get, alice, sync1, sync2)
      When:
        Postgres.database
          >+> Pqs.runPipeline("--pipeline-ledger-start=Genesis", "--pipeline-ledger-stop=Latest")

      Expect:
        Database
          .active(extraColumns = Seq("payload ->> 'label'", "synchronizer_id"))
          .returns(
            Table {
              // Canton uses pingV1 to compute the interface view because TAPS require a package to be vetted on all synchronizers hosting the submitting party
              pingV2Dar.get.packageId | s"${pingIface.name}:Interfaces:Labelable" | "interface" | contractId | "someLabelV1" | sync2.id
              pingV2Dar.get.packageId | s"${pingV1.name}:Ping:Ping" | "template" | contractId | "someLabel" | sync2.id
            }
          )

      When:
        // vet pingV2 on sync1 and reassign contract to sync 1
        Ledger.vetDar(pingV2Dar.get, sync1)
          *> Ledger.reassign(contractId.get, alice, sync2, sync1)

      And:
        Pqs.runPipeline("--pipeline-ledger-start=Oldest", "--pipeline-ledger-stop=Latest")

      Expect:
        Database
          .active(extraColumns = Seq("payload ->> 'label'", "synchronizer_id"))
          .returns(
            Table {
              // Canton uses pingV2 to compute the interface view since it is vetted by all synchronizers hosting Alice
              pingV2Dar.get.packageId | s"${pingIface.name}:Interfaces:Labelable" | "interface" | contractId | "someLabelV2" | sync1.id
              pingV2Dar.get.packageId | s"${pingV1.name}:Ping:Ping" | "template" | contractId | "someLabel" | sync1.id
            }
          )
      Expect:
        Database
          .activations(
            Some(s"${pingIface.name}:Interfaces:Labelable"),
            Seq("activation_type", "source_synchronizer_id", "synchronizer_id", "implementation_package_id")
          )
          .returns(
            Table {
              pingV1Dar.get.packageId | s"${pingIface.name}:Interfaces:Labelable" | "interface" | contractId | "create" | null | sync1.id | pingV1Dar.get.packageId
              pingV2Dar.get.packageId | s"${pingIface.name}:Interfaces:Labelable" | "interface" | contractId | "assign" | sync1.id | sync2.id | pingV1Dar.get.packageId
              pingV2Dar.get.packageId | s"${pingIface.name}:Interfaces:Labelable" | "interface" | contractId | "assign" | sync2.id | sync1.id | pingV2Dar.get.packageId
            }
          )
      Expect:
        Database
          .deactivations(
            Some(s"${pingIface.name}:Interfaces:Labelable"),
            Seq("deactivation_type", "synchronizer_id", "target_synchronizer_id", "implementation_package_id")
          )
          .returns(
            Table {
              pingV1Dar.get.packageId | s"${pingIface.name}:Interfaces:Labelable" | "interface" | contractId | "unassign" | sync1.id | sync2.id | pingV1Dar.get.packageId
              pingV2Dar.get.packageId | s"${pingIface.name}:Interfaces:Labelable" | "interface" | contractId | "unassign" | sync2.id | sync1.id | pingV1Dar.get.packageId
            }
          )
      Expect:
        Database
          .query(sql"select * from summary_updates() order by payload_type::text")
          .returns(
            Table {
              s"${pingIface.name}:Interfaces:Labelable" | "interface" | 1 | 0 | 2 | 2
              s"${pingV1.name}:Ping:Ping"               | "template"  | 1 | 0 | 2 | 2
            }
          )
    } @@ DamlSdk.onlyCantonVersion(">=3.8.0") // Canton 3.7 does not upgrade packages upon reassignment
  )
