// Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package com.digitalasset.pqs.o11y

import com.daml.ledger.api.v2.value.{Record, RecordField, Value}
import com.digitalasset.pqs.SharedMultiSyncLedgerSpec
import com.digitalasset.pqs.functest.matchers.*
import com.digitalasset.pqs.pipeline.pipeline.Config.Datasource
import com.digitalasset.pqs.services.daml.*
import com.digitalasset.pqs.services.o11y.*
import com.digitalasset.pqs.services.postgres.{Database, Postgres}
import com.digitalasset.pqs.services.pqs.{Pipeline, Pqs}
import zio.jdbc.sqlInterpolator
import zio.test.Assertion.{approximatelyEquals, equalTo, exists, forall, hasLast}

object GrafanaReassignmentSpec extends SharedMultiSyncLedgerSpec:
  private val assetInterface = DamlSource(
    "AssetInterface" -> """module AssetInterface where
                          |
                          |interface IAsset
                          |  where
                          |    viewtype VAsset
                          |
                          |data VAsset = VAsset with owner: Party
                          |  deriving (Eq, Ord, Show)
                          |""".stripMargin
  )

  // PQS stores every Asset event as two rows: the template's and IAsset's.
  private val asset = DamlSource(
    "Asset" -> """module Asset where
                 |
                 |import AssetInterface
                 |
                 |template Asset
                 |  with
                 |    owner: Party
                 |  where
                 |    signatory owner
                 |
                 |    nonconsuming choice Touch : ()
                 |      controller owner
                 |      do pure ()
                 |
                 |    interface instance IAsset for Asset where
                 |      view = VAsset with owner = owner
                 |""".stripMargin
  ).dependsOn(assetInterface)

  def spec = suite("observability signals can be queried with Grafana")(
    reassignedContractSpec(Datasource.TransactionStream),
    reassignedContractSpec(Datasource.TransactionTreeStream),
    seededAssignSpec,
    watermarkGaugesSpec
  )

  private def owner(party: Party) =
    Record.defaultInstance.addFields(RecordField("owner", Some(Value(Value.Sum.Party(party.id)))))

  private def reassignedContractSpec(source: Datasource) =
    funcTest(s"[metrics] contract rows and contract events of a reassigned contract ($source)") {
      val alice      = Party("Alice")
      val contractId = Capture[String]
      def reassigned = s"source_synchronizer_id='${sync1.id}', target_synchronizer_id='${sync2.id}'"
      val trees = source match
        case Datasource.TransactionTreeStream => true
        case Datasource.TransactionStream     => false

      Given:
        Loki.instance ++ Prometheus.instance ++ Tempo.instance >>> (Collector.instance ++ Grafana.instance)
      And:
        Postgres.database ++ DamlSdk.allocateParties(alice -> Seq(sync1, sync2))
          ++ DamlSdk.uploadAndVetDar(asset)(sync1, sync2)
      Then:
        Ledger
          .create("Asset:Asset", owner(alice), alice, sync1)
          .map(_.getTransaction.events(0).getCreated.contractId)
          .is(contractId.capture)
      When:
        Ledger.reassign(contractId.get, alice, sync1, sync2)
          *> Ledger.exercise("Asset:Asset", contractId.get, "Touch", alice, sync2)
          *> Ledger.archive("Asset:Asset", contractId.get, alice, sync2)
      When:
        Pqs.runPipeline(
          s"--pipeline-filter-contracts=${Pipeline.allContractsWithoutAdminWorkflows}",
          s"--pipeline-datasource=$source",
          "--pipeline-ledger-start=Genesis",
          "--pipeline-ledger-stop=Latest"
        )

      Then:
        // A row for Asset and one for IAsset
        Grafana
          .getMetrics(
            s"sum(pipeline_contracts_per_template_total{type='unassign', synchronizer_id='${sync1.id}'})"
          )
          .is(exists(equalTo(2)))
          .retryUntilTimeout
      And:
        Grafana
          .getMetrics(
            s"sum(pipeline_contracts_per_template_total{type='assign', synchronizer_id='${sync2.id}'})"
          )
          .is(exists(equalTo(2)))
          .retryUntilTimeout
      And:
        // Reassignments by template takes the max of the assign and unassign rows, so a reassignment seen from both
        // sides counts 2 (Asset and IAsset), not 4
        Grafana
          .getMetrics(
            "max by(template) (sum by(template, type) (pipeline_contracts_per_template_total{type=~'assign|unassign'}))"
          )
          .is(exists(equalTo(2)))
          .retryUntilTimeout
      And:
        // The contract metric has no source or target synchronizer
        Grafana
          .getMetrics("count(pipeline_contracts_per_template_total{source_synchronizer_id!=''}) or vector(0)")
          .is(forall(equalTo(0)))
          .retryUntilTimeout
      And:
        // Each event counts once, whatever interface views Asset has
        Grafana
          .getMetrics("sum(pipeline_events_total{type='create'})")
          .is(exists(equalTo(1)))
          .retryUntilTimeout
      And:
        Grafana
          .getMetrics(s"sum(pipeline_events_total{type='unassign', synchronizer_id='${sync1.id}', $reassigned})")
          .is(exists(equalTo(1)))
          .retryUntilTimeout
      And:
        Grafana
          .getMetrics(s"sum(pipeline_events_total{type='assign', synchronizer_id='${sync2.id}', $reassigned})")
          .is(exists(equalTo(1)))
          .retryUntilTimeout
      And:
        // An archive event, or with TransactionTreeStream the consuming Archive exercise
        Grafana
          .getMetrics("sum(pipeline_events_total{type='archive'})")
          .is(exists(equalTo(1)))
          .retryUntilTimeout
      And:
        // A non-consuming exercise is an exercise on its synchronizer, only seen with TransactionTreeStream
        Grafana
          .getMetrics(
            s"sum(pipeline_events_total{type='exercise', choice='Touch', synchronizer_id='${sync2.id}'}) or vector(0)"
          )
          .is(if trees then exists(equalTo(1)) else forall(equalTo(0)))
          .retryUntilTimeout
      And:
        // The transaction carries its synchronizer: the create and the unassign
        Grafana
          .getMetrics(s"sum(pipeline_events_total{type='transaction', synchronizer_id='${sync1.id}'})")
          .is(exists(equalTo(2)))
          .retryUntilTimeout
      And:
        // One count per Ledger API event: the consuming Archive exercise is not also an exercise
        Grafana
          .getMetrics("sum(pipeline_events_total{type=~'create|archive|exercise|assign|unassign'})")
          .is(exists(equalTo(if trees then 5 else 4)))
          .retryUntilTimeout
      And:
        Grafana
          .getMetrics("sum(pipeline_contracts_per_template_total{type='archive'})")
          .is(exists(equalTo(2)))
          .retryUntilTimeout
    }

  private def seededAssignSpec =
    funcTest("[metrics] contract seeded from the ACS as an assign") {
      val alice      = Party("Alice")
      val contractId = Capture[String]

      Given:
        Loki.instance ++ Prometheus.instance ++ Tempo.instance >>> (Collector.instance ++ Grafana.instance)
      And:
        Postgres.database ++ DamlSdk.allocateParties(alice -> Seq(sync1, sync2))
          ++ DamlSdk.uploadAndVetDar(asset)(sync1, sync2)
      Then:
        Ledger
          .create("Asset:Asset", owner(alice), alice, sync1)
          .map(_.getTransaction.events(0).getCreated.contractId)
          .is(contractId.capture)
      When:
        Ledger.reassign(contractId.get, alice, sync1, sync2)
      When:
        Pqs.runPipeline(
          s"--pipeline-filter-contracts=${Pipeline.allContractsWithoutAdminWorkflows}",
          "--pipeline-ledger-start=Latest",
          "--pipeline-ledger-stop=Latest"
        )

      Then:
        // Counted by its Event row without a source synchronizer, as the ACS import writes no Reassignment row
        Grafana
          .getMetrics(
            s"sum(pipeline_events_total{type='assign', synchronizer_id='${sync2.id}', source_synchronizer_id=''})"
          )
          .is(exists(equalTo(1)))
          .retryUntilTimeout
      And:
        // A row for Asset and one for IAsset; the contract metric counts an ACS-seeded contract like any assign
        Grafana
          .getMetrics(s"sum(pipeline_contracts_per_template_total{type='assign', synchronizer_id='${sync2.id}'})")
          .is(exists(equalTo(2)))
          .retryUntilTimeout
    }

  private def watermarkGaugesSpec =
    funcTest("[metrics] watermark offset and synchronizer record times") {
      val alice      = Party("Alice")
      val contractId = Capture[String]
      val offset     = Capture[Long]
      val recordTime = Capture[Double]

      Given:
        Loki.instance ++ Prometheus.instance ++ Tempo.instance >>> (Collector.instance ++ Grafana.instance)
      And:
        Postgres.database ++ DamlSdk.allocateParties(alice -> Seq(sync1, sync2))
          ++ DamlSdk.uploadAndVetDar(asset)(sync1, sync2)
      Then:
        Ledger
          .create("Asset:Asset", owner(alice), alice, sync1)
          .map(_.getTransaction.events(0).getCreated.contractId)
          .is(contractId.capture)
      When:
        Ledger.reassign(contractId.get, alice, sync1, sync2)
          *> Ledger.archive("Asset:Asset", contractId.get, alice, sync2)
      When:
        Pqs.runPipeline(
          s"--pipeline-filter-contracts=${Pipeline.allContractsWithoutAdminWorkflows}",
          "--pipeline-ledger-start=Genesis",
          "--pipeline-ledger-stop=Latest"
        )

      Then:
        Database
          .get[Long](
            sql"""select count(*) from __synchronizer_times t where t.record_time >=
                    (select max(record_time) from __transactions x where x.synchronizer_id = t.synchronizer_id)"""
          )
          .is(2L)
      And:
        Database.get[Long](sql"""select "offset" from __watermark""").is(offset.capture)
      And:
        Database
          .get[Double](
            sql"""select extract(epoch from record_time)::float8 from __synchronizer_times
                  where synchronizer_id = ${sync1.id}"""
          )
          .is(recordTime.capture)
      And:
        Grafana
          .getMetrics("watermark_offset")
          .is(hasLast(equalTo(offset.get.toDouble)))
          .retryUntilTimeout
      And:
        Grafana
          .getMetrics(s"synchronizer_record_time{synchronizer_id='${sync1.id}'}")
          .is(hasLast(approximatelyEquals(recordTime.get, 0.001)))
          .retryUntilTimeout
    }
