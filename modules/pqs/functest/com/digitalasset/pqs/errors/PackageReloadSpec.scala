// Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package com.digitalasset.pqs.errors

import com.daml.ledger.api.v2.value.*
import com.digitalasset.pqs.Dars
import com.digitalasset.pqs.SharedLedgerAndPostgresTest
import com.digitalasset.pqs.functest.matchers.*
import com.digitalasset.pqs.health.HealthEndpoint.responseStatus
import com.digitalasset.pqs.services.daml.*
import com.digitalasset.pqs.services.postgres.*
import com.digitalasset.pqs.services.pqs.Pqs
import zio.http.Status
import zio.internal.stacktracer.SourceLocation

import scala.language.{implicitConversions, postfixOps}

object PackageReloadSpec extends SharedLedgerAndPostgresTest:
  // Use SourceLocation to create a unique name for the package
  private def createInterfaces(using location: SourceLocation) =
    Dars.pingableInterfaces.withNameSuffix(s"v${location.line}")

  private def createPing(interfaces: DamlSource)(using location: SourceLocation) = DamlSource(
    "Ping" -> """module Ping where
                |
                |import Daml.Script
                |import DA.Functor (void)
                |import Interfaces
                |
                |template Ping
                |  with
                |    sender: Party
                |    receiver: Party
                |  where
                |    signatory sender
                |    observer receiver
                |
                |    interface instance IPingable for Ping where
                |      view = VPingable with sender = sender
                |
                |transact: Party -> Script ()
                |transact alice = void do
                |  submit alice $ createCmd Ping with sender = alice, receiver = alice
                |""".stripMargin
  ).withNameSuffix(s"v${location.line}").dependsOn(interfaces)

  private def createPong(using location: SourceLocation) = DamlSource(
    "Pong" -> """module Pong where
                |
                |import Daml.Script
                |import DA.Functor (void)
                |
                |template Pong
                |  with
                |    sender: Party
                |    receiver: Party
                |  where
                |    signatory sender
                |    observer receiver
                |
                |transact: Party -> Script ()
                |transact alice = void do
                |  submit alice $ createCmd Pong with sender = alice, receiver = alice
                |""".stripMargin
  ).withNameSuffix(s"v${location.line}")

  // An upgrade of Pong (same package-name, different package-id) used to verify reload
  // stability after the template→template+interface subscription transition in
  // "Discover new packages after interfaces are introduced mid-stream".
  private def createPongUpgrade(basePong: DamlSource) = DamlSource(
    "Pong" -> """module Pong where
                |
                |import Daml.Script
                |import DA.Functor (void)
                |
                |template Pong
                |  with
                |    sender: Party
                |    receiver: Party
                |    label: Optional Text
                |  where
                |    signatory sender
                |    observer receiver
                |
                |transact: Party -> Script ()
                |transact alice = void do
                |  submit alice $ createCmd Pong with sender = alice, receiver = alice, label = Some "upgraded"
                |""".stripMargin
  ).upgrades(basePong)

  private def createPingUpgrade(basePing: DamlSource, interfaces: DamlSource) = DamlSource(
    "Ping" -> """module Ping where
                |
                |import Daml.Script
                |import DA.Functor (void)
                |import Interfaces
                |
                |template Ping
                |  with
                |    sender: Party
                |    receiver: Party
                |    label: Optional Text
                |  where
                |    signatory sender
                |    observer receiver
                |
                |    interface instance IPingable for Ping where
                |      view = VPingable with sender = sender
                |
                |transact: Party -> Script ()
                |transact alice = void do
                |  submit alice $ createCmd Ping with sender = alice, receiver = alice, label = None
                |""".stripMargin
  ).upgrades(basePing).dependsOn(interfaces)

  def spec = suite("Package reload")(
    // Earlier, deploying a new package while the pipeline was running caused Pqs
    // to shut down. A fix introduced dynamic package reload: the open subscription
    // (WildcardFilter) delivers unknown-package events, triggering recovery.
    // This variant also tests selective metadata (includesAllMetadata=false), where
    // mkEventFormat appends TemplateFilter(blob=true) entries alongside WildcardFilter
    // (blob=false). Previously, selective metadata forced the else branch (closed
    // subscription), silently preventing new package discovery.
    // Also verifies /readyz stays Ok through the reload.
    funcTest("Recover when a new dar is deployed with selective metadata filter") {
      val alice      = Party("Alice")
      val interfaces = createInterfaces
      val ping       = createPing(interfaces)
      val pong       = createPong
      Given:
        DamlSdk.deploy(ping) ++ DamlSdk.parties(alice) ++ Postgres.database
      And:
        DamlSdk.runScript("Ping:transact", alice.id)
      And:
        Pqs.pipeline(
          "--health-address=0.0.0.0",
          "--pipeline-datasource=TransactionTreeStream",
          "--pipeline-ledger-start=Oldest",
          "--pipeline-filter-contracts=*",
          "--pipeline-filter-metadata=Ping.Ping"
        )
      And:
        Pqs `hasProcessedAtLeastTransactions` 1
      And:
        responseStatus("/readyz") `is` Some(Status.Ok) retryUntilTimeout

      lazy val pongDar = Capture[DarFile]
      When:
        DamlSdk.deploy(pong) >+> DamlSdk.runScript("Pong:transact", alice.id)
      And:
        pongDar.captureFromService
      Then:
        Pqs.stdoutContainsPackageReload(
          s"${pongDar.get.packageId}:Pong:Pong"
        )
      And:
        Pqs `hasProcessedAtLeastTransactions` 2
      And:
        responseStatus("/readyz") `is` Some(Status.Ok) retryUntilTimeout
    },
    // Regression: when interfaces were present on the ledger, mkEventFormat fell through
    // to the else branch (closed subscription with explicit TemplateFilter/InterfaceFilter
    // entries only). A closed subscription never delivers events for unknown packages, so
    // Pqs would silently miss new packages entirely — no error, no reload, just lost updates.
    // This verifies that WildcardFilter is emitted alongside InterfaceFilters when
    // includesAll=true, keeping the subscription open for new package discovery.
    funcTest("Discover new packages when interfaces are present at startup") {
      val alice      = Party("Alice")
      val interfaces = createInterfaces
      val ping       = createPing(interfaces)
      val pong       = createPong

      val pingDar = Capture[DarFile]
      val pongDar = Capture[DarFile]

      Given:
        DamlSdk.deploy(ping) ++ DamlSdk.parties(alice) ++ Postgres.database
      And:
        pingDar.captureFromService
      And:
        DamlSdk.runScript("Ping:transact", alice.id)
      And:
        Pqs.pipeline(
          "--pipeline-datasource=TransactionTreeStream",
          "--pipeline-ledger-start=Oldest",
          "--pipeline-filter-contracts=*"
        )
      And:
        Pqs `hasProcessedAtLeastTransactions` 1

      When:
        DamlSdk.deploy(pong) >+> DamlSdk.runScript("Pong:transact", alice.id)
      And:
        pongDar.captureFromService
      Then:
        Pqs.stdoutContainsPackageReload(
          s"${pongDar.get.packageId}:Pong:Pong"
        )
      And:
        Pqs.hasProcessedAtLeastTransactions(2)
    },
    // Unlike the test above, no interfaces exist at startup — the pipeline begins with
    // a pure WildcardFilter subscription. A package introducing interfaces triggers a
    // reload, and the rebuilt subscription must switch to WildcardFilter+InterfaceFilter
    // mode. A second reload (pongUpgrade — same package-name, different package-id)
    // verifies that new package discovery remains stable after the transition from
    // template-only to template+interface subscriptions.
    funcTest("Discover new packages after interfaces are introduced mid-stream") {
      val alice       = Party("Alice")
      val interfaces  = createInterfaces
      val ping        = createPing(interfaces)
      val pong        = createPong
      val pongUpgrade = createPongUpgrade(pong)

      val pongDar        = Capture[DarFile]
      val pingDar        = Capture[DarFile]
      val pongUpgradeDar = Capture[DarFile]

      Given:
        DamlSdk.deploy(pong) ++ DamlSdk.parties(alice) ++ Postgres.database
      And:
        pongDar.captureFromService
      And:
        DamlSdk.runScript("Pong:transact", alice.id)
      And:
        Pqs.pipeline(
          "--pipeline-datasource=TransactionTreeStream",
          "--pipeline-ledger-start=Oldest",
          "--pipeline-filter-contracts=*"
        )
      And:
        Pqs.hasProcessedAtLeastTransactions(1)

      When:
        DamlSdk.deploy(ping) >+> DamlSdk.runScript("Ping:transact", alice.id)
      And:
        pingDar.captureFromService
      Then:
        Pqs.stdoutContainsPackageReload(
          s"${pingDar.get.packageId}:Ping:Ping"
        )
      And:
        Pqs.hasProcessedAtLeastTransactions(2)

      When:
        DamlSdk.deploy(pongUpgrade) >+> DamlSdk.runScript("Pong:transact", alice.id)
      And:
        pongUpgradeDar.captureFromService
      Then:
        Pqs.stdoutContainsPackageReload(
          s"${pongUpgradeDar.get.packageId}:Pong:Pong"
        )
      And:
        Pqs.hasProcessedAtLeastTransactions(3)
    },
    funcTest("Discover the implementation package of an interface view uploaded mid-stream") {
      val alice       = Party("Alice")
      val interfaces  = createInterfaces
      val ping        = createPing(interfaces)
      val pingUpgrade = createPingUpgrade(ping, interfaces)

      val pingV1Dar = Capture[DarFile]
      val pingV2Dar = Capture[DarFile]
      val cId       = Capture[String]

      lazy val v1       = pingV1Dar.get.packageId
      lazy val v2       = pingV2Dar.get.packageId
      lazy val ifaceFqn = s"${interfaces.name}:Interfaces:IPingable"

      Given:
        DamlSdk.deploy(ping) ++ DamlSdk.parties(alice) ++ Postgres.database
      And:
        pingV1Dar.captureFromService
      And:
        Pqs.pipeline(
          "--health-address=0.0.0.0",
          "--pipeline-datasource=TransactionTreeStream",
          "--pipeline-ledger-start=Oldest",
          "--pipeline-filter-contracts=*"
        )
      And:
        responseStatus("/readyz").is(Some(Status.Ok)).retryUntilTimeout

      When:
        DamlSdk.deploy(pingUpgrade)
      And:
        pingV2Dar.captureFromService
      Then:
        val args = Record.defaultInstance
          .addFields(RecordField("sender", Some(Value(Value.Sum.Party(alice.id)))))
          .addFields(RecordField("receiver", Some(Value(Value.Sum.Party(alice.id)))))
        Ledger
          .create("Ping:Ping", args, alice)
          .updateService[DarFile](_ => pingV1Dar.get)
          .map(_.getTransaction.events(0).getCreated.contractId)
          .is(cId.capture)
      And:
        Pqs.stdoutContainsPackageReload(s"$v2:Ping:Ping")
      And:
        Database
          .creates(Some(ifaceFqn), Seq("creation_package_id", "implementation_package_id"))
          .returns(Table {
            v1 | ifaceFqn | "interface" | cId | v1 | v2
          })
          .retryUntilTimeout
    }
  )
