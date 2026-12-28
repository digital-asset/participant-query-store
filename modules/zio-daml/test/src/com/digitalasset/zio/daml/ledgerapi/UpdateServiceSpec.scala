// Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package com.digitalasset.zio.daml.ledgerapi

import com.daml.ledger.api.v2.offset_checkpoint.{OffsetCheckpoint as ProtoOffsetCheckpoint, SynchronizerTime}
import com.daml.ledger.api.v2.reassignment.{Reassignment, ReassignmentEvent as ProtoReassignmentEvent, UnassignedEvent}
import com.daml.ledger.api.v2.transaction.Transaction
import com.daml.ledger.api.v2.transaction_filter.TransactionShape
import com.daml.ledger.api.v2.update_service.GetUpdatesResponse
import com.daml.ledger.api.v2.update_service.ZioUpdateService.UpdateServiceClient
import com.digitalasset.canonical.*
import com.digitalasset.transcode.schema.*
import com.digitalasset.zio.daml.{DamlSchema, ProtobufCodecs}
import com.digitalasset.zio.daml.ledgerapi.UpdateServiceClientMock.GetUpdates
import com.google.protobuf.timestamp.Timestamp
import io.grpc.{Status, StatusException}
import scalapb.TimestampConverters
import zio.*
import zio.mock.Expectation.value
import zio.stream.{Take, ZStream}
import zio.test.*
import zio.test.Assertion.{anything, assertion, equalTo, fails}

object UpdateServiceSpec extends ZIOSpecDefault:
  private val first  = 10L
  private val second = 11L
  private val third  = 12L

  private def offset(l: Long) = Offset.Absolute(l)

  private def response(offset: Long): GetUpdatesResponse =
    GetUpdatesResponse.defaultInstance.withTransaction(
      Transaction.defaultInstance
        .withOffset(offset)
        .withRecordTime(recordTime)
    )

  private def checkpointResponse(offset: Long, times: (String, Timestamp)*): GetUpdatesResponse =
    GetUpdatesResponse.defaultInstance.withOffsetCheckpoint(
      ProtoOffsetCheckpoint.defaultInstance
        .withOffset(offset)
        .withSynchronizerTimes(
          times.map((id, t) => SynchronizerTime.defaultInstance.withSynchronizerId(id).withRecordTime(t))
        )
    )

  private val emptyDictionaryLayer: ULayer[ProtobufCodecs] = ZLayer.succeed(Dictionary(Seq.empty))

  private val emptyKnownIdsLayer: ULayer[DamlSchema] = ZLayer.succeed {
    new DamlSchema(
      schema = Dictionary(Seq.empty),
      contractFilter = ContractFilter(IdentifierFilter.AcceptAll),
      metadataFilter = MetadataFilter(IdentifierFilter.AcceptAll)
    )
  }

  private val pingId =
    Identifier(
      PackageId("pkg1"),
      PackageName("PingPong"),
      PackageVersion("1.0.0"),
      ModuleName("PingPong"),
      EntityName("Ping")
    )

  private val protoPingId =
    com.daml.ledger.api.v2.value.Identifier("pkg1", "PingPong", "Ping")

  private val pingKnownIdsLayer: ULayer[DamlSchema] = ZLayer.succeed {
    new DamlSchema(
      schema = Dictionary(
        Seq(
          Template[Descriptor](
            templateId = pingId,
            payload = Descriptor.unit,
            key = None,
            isInterface = false,
            implements = Seq.empty,
            choices = Seq.empty
          )
        )
      ),
      contractFilter = ContractFilter(IdentifierFilter.AcceptAll),
      metadataFilter = MetadataFilter(IdentifierFilter.AcceptAll)
    )
  }

  private val recordTime = Timestamp.of(1_700_000_000L, 0)

  private def unassignedEvent(nodeId: Int) =
    ProtoReassignmentEvent.defaultInstance.withUnassigned(
      UnassignedEvent.defaultInstance
        .withReassignmentId("reassignment-1")
        .withContractId("contract-1")
        .withTemplateId(protoPingId)
        .withSource("sync1")
        .withTarget("sync2")
        .withSubmitter("Alice")
        .withReassignmentCounter(1L)
        .withWitnessParties(Seq("Alice"))
        .withNodeId(nodeId)
    )

  private def reassignmentResponse(offset: Long, events: ProtoReassignmentEvent*): GetUpdatesResponse =
    GetUpdatesResponse.defaultInstance.withReassignment(
      Reassignment.defaultInstance
        .withUpdateId("update-1")
        .withCommandId("command-1")
        .withWorkflowId("workflow-1")
        .withOffset(offset)
        .withRecordTime(recordTime)
        .withSynchronizerId("sync2")
        .withEvents(events)
    )

  private val dummyRight = UserRight.AsAnyParty

  private def serviceLayer(
      updateServiceClientLayer: ULayer[UpdateServiceClient],
      knownIdsLayer: ULayer[DamlSchema] = emptyKnownIdsLayer
  ) =
    (updateServiceClientLayer ++ emptyDictionaryLayer ++ knownIdsLayer)
      >>> ZLayer.fromFunction(UpdateService.apply)

  private def transactions[E](updates: Chunk[Update[E]]) =
    updates.collect { case tx: com.digitalasset.canonical.Transaction[E] => tx }

  def spec = suite("UpdateService")(
    suite("retry logic")(
      test("restarts from the last offset after token expiry"):
        val failingWithTokenExpired = ZStream(
          Take.single(response(first)),
          Take.single(response(second)),
          Take.fail(new StatusException(Status.ABORTED.withDescription("ACCESS_TOKEN_EXPIRED")))
        ).flattenTake
        val retryStream = ZStream.succeed(response(third))

        val expectationToRetry =
          GetUpdates(
            assertion(s"first call starts at ${Offset.Genesis.toLong}")(
              _.beginExclusive == Offset.Genesis.toLong
            ),
            value(failingWithTokenExpired)
          ) ++
            GetUpdates(assertion(s"second call starts at $second")(_.beginExclusive == second), value(retryStream))
        ZIO.provideLayer(serviceLayer(expectationToRetry.toLayer))(
          for
            service <- ZIO.service[UpdateService]
            result <- service
              .getTransactions(dummyRight, Offset.Genesis, offset(999L))
              .map(_.offset) // keep just the offsets
              .runCollect
          yield assertTrue(
            result == Chunk(offset(first), offset(second), offset(third))
          )
        )
      ,
      test("emits a checkpoint in stream order and restarts from its offset after token expiry"):
        val failingWithTokenExpired = ZStream(
          Take.single(response(first)),
          Take.single(checkpointResponse(second, "sync1" -> recordTime)),
          Take.fail(new StatusException(Status.ABORTED.withDescription("ACCESS_TOKEN_EXPIRED")))
        ).flattenTake

        val expectationToRetry =
          GetUpdates(anything, value(failingWithTokenExpired)) ++
            GetUpdates(
              assertion(s"second call starts at $second")(_.beginExclusive == second),
              value(ZStream.succeed(response(third)))
            )
        ZIO.provideLayer(serviceLayer(expectationToRetry.toLayer))(
          for
            service <- ZIO.service[UpdateService]
            result  <- service.getTransactions(dummyRight, Offset.Genesis, offset(999L)).runCollect
          yield assertTrue(
            result.map(_.offset) == Chunk(offset(first), offset(second), offset(third)),
            result
              .lift(1)
              .contains(
                OffsetCheckpoint(
                  offset(second),
                  Map(SynchronizerId("sync1") -> TimestampConverters.asJavaInstant(recordTime))
                )
              )
          )
        )
      ,
      test("does not retry on different error rather than token expired - Status.INTERNAL"):
        val internalError = new StatusException(Status.INTERNAL.withDescription("SOME_ERROR"))
        val failingWithInternalError =
          ZStream.succeed(response(first)) ++ ZStream.succeed(response(second)) ++ ZStream.fail(internalError)

        val expectationDONTRetry =
          GetUpdates(anything, value(failingWithInternalError))
        ZIO.provideLayer(serviceLayer(expectationDONTRetry.toLayer))(for
          svc <- ZIO.service[UpdateService]
          exit <- svc
            .getTransactions(dummyRight, offset(1), offset(999))
            .runDrain
            .exit
        yield assert(exit)(fails(equalTo(internalError))))
    ),
    suite("happy path case")(
      test("getTransactions - end-inclusive terminates the stream - shape is SHAPE_ACS_DELTA"):
        val streamResponse = ZStream.succeed(response(first)) ++ ZStream.succeed(response(second))

        val expectations = GetUpdates(
          assertion("request uses SHAPE_ACS_DELTA")(
            _.updateFormat
              .flatMap(_.includeTransactions)
              .exists(_.transactionShape == TransactionShape.TRANSACTION_SHAPE_ACS_DELTA)
          ),
          value(streamResponse)
        ).twice
        ZIO.provideLayer(serviceLayer(expectations.toLayer))(
          for
            service <- ZIO.service[UpdateService]
            result <- service
              .getTransactions(dummyRight, offset(first), offset(second))
              .runCollect
            completed <- service
              .getTransactions(dummyRight, offset(first), offset(second))
              .runDrain
              .timeout(1.second)
          yield assertTrue(
            result.map(_.offset) == Chunk(offset(first), offset(second)),
            transactions(result).forall(_.recordTime == TimestampConverters.asJavaInstant(recordTime)),
            completed.isDefined
          )
        )
      ,
      test("getTransactionTrees - works with the same offsets - shape is LEDGER_EFFECTS"):
        val streamResponse = ZStream.succeed(response(first)) ++ ZStream.succeed(response(second))

        val expectations = GetUpdates(
          assertion("request uses LEDGER_EFFECTS")(
            _.updateFormat
              .flatMap(_.includeTransactions)
              .exists(_.transactionShape == TransactionShape.TRANSACTION_SHAPE_LEDGER_EFFECTS)
          ),
          value(streamResponse)
        )
        ZIO.provideLayer(serviceLayer(expectations.toLayer))(
          for
            service <- ZIO.service[UpdateService]
            result <- service
              .getTransactionTrees(dummyRight, offset(first), offset(second))
              .runCollect
          yield assertTrue(
            result.map(_.offset) == Chunk(offset(first), offset(second)),
            transactions(result).forall(_.recordTime == TimestampConverters.asJavaInstant(recordTime))
          )
        )
    ),
    suite("reassignments")(
      test("request subscribes to reassignments alongside transactions"):
        val expectations = GetUpdates(
          assertion("request includes reassignments and transactions")(req =>
            req.updateFormat.exists(f => f.includeReassignments.isDefined && f.includeTransactions.isDefined)
          ),
          value(ZStream.succeed(response(first)))
        )
        ZIO.provideLayer(serviceLayer(expectations.toLayer, pingKnownIdsLayer))(for
          service <- ZIO.service[UpdateService]
          _       <- service.getTransactions(dummyRight, offset(first), offset(first)).runDrain
        yield assertCompletes)
      ,
      test("a reassignment is represented identically in both stream modes"):
        val expectations = GetUpdates(
          anything,
          value(ZStream.succeed(reassignmentResponse(first, unassignedEvent(0))))
        ).twice
        ZIO.provideLayer(serviceLayer(expectations.toLayer, pingKnownIdsLayer))(
          for
            service  <- ZIO.service[UpdateService]
            acsDelta <- service.getTransactions(dummyRight, offset(first), offset(first)).runCollect.map(transactions)
            ledgerFx <- service
              .getTransactionTrees(dummyRight, offset(first), offset(first))
              .runCollect
              .map(transactions)
          yield assertTrue(
            acsDelta.map(_.events) == ledgerFx.map(_.events),
            acsDelta.map(_.effectiveAt) == ledgerFx.map(_.effectiveAt),
            acsDelta.map(_.recordTime) == Chunk(TimestampConverters.asJavaInstant(recordTime)),
            acsDelta.map(_.recordTime) == ledgerFx.map(_.recordTime)
          )
        )
      ,
      test("a transaction still carries its ledger effective time"):
        // Guards the widening to Option[Instant]: it must not silently drop the time for the
        // update kind that does have one.
        val effectiveAt = Timestamp.of(1_700_000_500L, 0)
        val expectations = GetUpdates(
          anything,
          value(
            ZStream.succeed(
              GetUpdatesResponse.defaultInstance.withTransaction(
                Transaction.defaultInstance.withOffset(first).withEffectiveAt(effectiveAt)
              )
            )
          )
        )
        ZIO.provideLayer(serviceLayer(expectations.toLayer, pingKnownIdsLayer))(
          for
            service <- ZIO.service[UpdateService]
            result  <- service.getTransactions(dummyRight, offset(first), offset(first)).runCollect.map(transactions)
          yield assertTrue(
            result.head.effectiveAt.contains(TimestampConverters.asJavaInstant(effectiveAt))
          )
        )
    )
  )
