// Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package com.digitalasset.pqs.postgres.document

import com.digitalasset.canonical
import com.digitalasset.canonical.{AcsContract, ContractId, Offset, Party, SynchronizerId}
import com.digitalasset.pqs.backend.Datastore
import com.digitalasset.pqs.o11y.metrics.latency
import com.digitalasset.pqs.o11y.traces
import com.digitalasset.pqs.o11y.traces.given
import com.digitalasset.pqs.postgres.backend.*
import com.digitalasset.pqs.utils.safeequals.===
import com.digitalasset.transcode.Codec
import com.digitalasset.transcode.schema.*
import com.digitalasset.zio.daml.{DamlSchema, JsonCodecs}
import io.github.classgraph.ClassGraph
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.ResourceProvider
import org.flywaydb.core.api.callback.{BaseCallback, Context as FlywayContext, Event as FlywayEvent}
import org.flywaydb.core.api.resource.LoadableResource
import org.flywaydb.core.internal.jdbc.DriverDataSource
import ujson.Value
import zio.*
import zio.ZIO.{logDebug, logInfo, logTrace}
import zio.jdbc.*
import zio.jdbc.SqlFragment.{Segment, Setter}
import zio.metrics.Metric
import zio.metrics.MetricKeyType.Histogram.Boundaries
import zio.stream.{ZChannel, ZPipeline, ZSink}

import java.io.{Reader, StringReader}
import java.sql.{SQLException, Statement}
import java.time.Instant
import java.util
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.language.implicitConversions
import scala.util.{Failure, Success, Try, Using}

final case class DocumentPostgres(
    poolConfig: PostgresConfig,
    pool: ZConnectionPool,
    schema: SqlSchema,
    codec: Dictionary[Codec[Value]],
    entityPkMap: Map[Identifier, EntityTypePk],
    exercisePkMap: Map[(Identifier, ChoiceName), EntityTypePk],
    implementsPkMap: Map[Identifier, Chunk[EntityTypePk]],
    packageMap: Map[PackageId, PackagePk],
    placeholders: IdPlaceholder.Factory
) extends Datastore:
  private given JdbcDecoder[Offset] = (ix, rs) => (ix, Offset.Absolute(rs.getLong(ix)))

  private val Genesis: Datastore.Checkpoint = (Offset.Genesis, 0L)
  private val env                           = ZEnvironment(pool) ++ ZEnvironment(poolConfig)
  private val BatchEntitiesThreshold        = 10_000
  private val BatchReleaseWindow            = 200.millis
  // Force ANALYZE when the watermark has grown by this factor since the previous ANALYZE.
  private val AnalyzeGrowthFactor = 4L

  override def registerActiveWriterAndCleanupTransactions = tx(
    sql"call __cleanup_transactions_after_watermark()".execute
  )

  override def getFirstCheckpoint = tx(
    sql"""select "offset", ix from oldest_checkpoint()""".query[Datastore.Checkpoint].selectOne.someOrElse(Genesis)
  )

  override def getLastCheckpoint = tx(
    sql"""select "offset", ix from latest_checkpoint()""".query[Datastore.Checkpoint].selectOne.someOrElse(Genesis)
  )

  override def processAcs = (
    waitPoint("pipeline_wp_acs_events", poolConfig.bufferSize, 1024 min poolConfig.bufferSize)
      >>> convertAcsEventsToStatements
      >>> waitPoint("pipeline_wp_acs_statements", poolConfig.bufferSize, 1024 min poolConfig.bufferSize)
      >>> batchStatements
      >>> waitPoint("pipeline_wp_acs_batched_statements")
      >>> prepareStatements
      >>> waitPoint("pipeline_wp_acs_prepared_statements")
      >>> executePar(16)
      >>> ZPipeline.flattenChunks
      >>> updateAcsOffsets
      >>> handleWatermarks(0L)
      >>> ZSink.drain
  ).provideEnvironment(env)

  override def processTransactions(initialIx: Long, insertWatermark: Boolean) = (
    waitPoint("pipeline_wp_events", poolConfig.bufferSize, 1024 min poolConfig.bufferSize)
      >>> convertTransactionEventsToStatements(8)
      >>> waitPoint("pipeline_wp_statements", poolConfig.bufferSize, 1024 min poolConfig.bufferSize)
      >>> batchStatements
      >>> waitPoint("pipeline_wp_batched_statements")
      >>> prepareStatements
      >>> waitPoint("pipeline_wp_prepared_statements")
      >>> executeParUnordered(poolConfig.maxConnections)
      >>> waitPoint("pipeline_wp_watermarks", 1024)
      >>> reorderCheckpoints
      >>> (if insertWatermark then handleWatermarks(initialIx) else ZPipeline.map[Watermark, Unit](_ => ()))
      >>> ZSink.drain
  ).provideEnvironment(env)

  // privates

  /** Process ACS events */
  private def convertAcsEventsToStatements =
    val trackConvert = latency("pipeline_convert_acs_event", "Latency of converting ACS events")
    ZPipeline[canonical.AcsContract | Offset]
      .mapChunksZIO(chunk =>
        ZIO.whenCase(chunk.headOption) {
          case Some(Offset.Genesis) =>
            tx(Model.prepareStatement(Chunk(Transaction(Genesis._2, Genesis._1))))
              .as(Chunk.empty)
        } *> ZIO.attempt {
          chunk.collect {
            case evt: canonical.AcsContract => insertAcsContract(Genesis._2, evt)
            case offset: Offset.Absolute    => Chunk(Watermark(Genesis._2, offset, Seq.empty))
          }
        } @@ trackConvert
      )
      .tap(x => logDebug(s"Converted ${x.length} ACS events to SQL fragments"))

  /** Process transaction stream events */
  private def convertTransactionEventsToStatements(n: Int) =
    val trackConvert = latency("pipeline_convert_transaction", "Latency of converting transactions")
    type TX = (
        canonical.Update[canonical.Event],
        Datastore.TransactionIndex
    )
    ZPipeline
      .fromChannel(
        ZChannel
          .identity[Throwable, Chunk[TX], Any]
          .mapOutZIOPar(n)(chunk =>
            chunk.mapZIO {
              case (tx: canonical.Transaction[canonical.Event], ix) =>
                for
                  _      <- tx.span.addEvent("converting canonical transaction to domain model")
                  result <- ZIO.attempt { convertTransactionToSqlStatements(tx, ix) } @@ trackConvert
                  _      <- tx.span.addEvent("converted canonical transaction to domain model")
                yield result
              case (cp: canonical.OffsetCheckpoint, ix) =>
                ZIO.succeed(Chunk[Model](checkpointWatermark(cp, ix)))
            }
          )
      )
      .tap(x => logDebug(s"Converted ${x.length} transaction events to SQL fragments"))

  /** Groups multiple SQL actions into large batches of SQL IO to be executed in single transactions unordered. */
  private def batchStatements =
    ZPipeline[Chunk[Model]]
      .aggregateAsyncWithin(
        ZSink.foldChunks( // start with:
          ChunkBuilder.make[Model]() -> 0
        ) { // continue while:
          (acc, size) => size < BatchEntitiesThreshold
        } { // accumulate:
          case ((acc, size), in) =>
            var s = size
            for chunk <- in; elem <- chunk do { acc.addOne(elem); s += 1 }
            (acc, s)
        },
        Schedule.spaced(BatchReleaseWindow) // release batch regularly even if not full
      )
      .map(_._1.result())
      .tap { models =>
        ZIO.foreachDiscard(models.onlyTransactions())(_.ifTraced(_.addEvent("released transaction model into batch")))
      }
      .tap(x => logDebug(s"Aggregated ${x.length} SQL fragments into single batch"))

  private def prepareStatements =
    val trackPrepare = latency("pipeline_prepare_batch_latency", "Latency of preparing batches of statements")
    val trackExecute = latency("pipeline_execute_batch_latency", "Latency of executing batches of statements")
    ZPipeline[Chunk[Model]].mapChunksZIO { chunk =>
      ZIO.foreach(chunk) { models =>
        val onlyTxs = models.onlyTransactions()
        ZIO.attempt {
          traces.span("execute batch") {
            Model.prepareStatement(models)
              @@ trackExecute
              @@ traces.attributes("pqs.batch.models_count" -> models.length.toLong)
              <* ZIO.foreachDiscard(onlyTxs) { tx =>
                tx.ifTraced(
                  _.linkFromCurrentSpan(
                    "target" -> "↥ incoming transaction",
                    "offset" -> (tx.offset.toLong)
                  )
                )
              }
          }
        } <* ZIO.foreachDiscard(onlyTxs)(_.ifTraced(_.addEvent("prepared SQL statements for transaction model")))
      } @@ trackPrepare
    }

  /** Upstream statements were executed out of order, this pipeline restores the consecutive order of indexes */
  private def reorderCheckpoints =
    type AccumulatorChannel =
      ZChannel[Any, Nothing, Chunk[Chunk[Watermark]], Any, Nothing, Chunk[Watermark], Unit]
    def accumulator(state: mutable.ArrayBuffer[Watermark]): AccumulatorChannel = ZChannel.readWithCause(
      in =>
        Watermark.advance(state, in.flatten) match
          case Some(watermark) => ZChannel.write(Chunk(watermark)) *> accumulator(state)
          case None            => accumulator(state)
      ,
      err => ZChannel.refailCause(err),
      _ => ZChannel.unit
    )
    ZPipeline.unwrap(
      getLastCheckpoint
        .map(cp => Watermark(cp._2, cp._1, Seq.empty))
        .map(start =>
          ZPipeline.fromChannel[Any, Nothing, Chunk[Watermark], Watermark](
            accumulator(mutable.ArrayBuffer(start))
          )
        )
    )

  /** Update watermarks */
  private def handleWatermarks(initialIx: Long) =
    val trackWatermark = latency("pipeline_progress_watermark", "Latency of watermark progression")
    val watermarkIx = Metric
      .gauge("watermark_ix", "Current watermark index (transaction ordinal number for consistent reads)")
      .contramap[Long](_.toDouble)
    val watermarkOffset = Metric
      .gauge("watermark_offset", "Current watermark offset (ledger offset up to which the datastore is consistent)")
      .contramap[Long](_.toDouble)
    val synchronizerRecordTime = Metric
      .gauge("synchronizer_record_time", "Last record time seen per synchronizer (seconds since epoch)")
      .contramap[Instant](_.toEpochMilli / 1000.0)
    def updateSynchronizerRecordTimes(times: Iterable[(String, Instant)]) =
      ZIO.foreachDiscard(times)((id, time) => synchronizerRecordTime.tagged("synchronizer_id", id).update(time))
    val txProcessingLatency = Metric
      .histogram(
        "total_tx_handling_latency",
        "Total transaction handling latency in pqs",
        Boundaries.exponential(0.001, math.pow(10, 1.0 / 3), 13)
      )
      .contramap[Long](_.toDouble / 1e9)
    ZPipeline.unwrap(
      zio.Ref.make(initialIx).map { lastAnalyzedIx =>
        ZPipeline[Watermark].mapZIO(wm =>
          // Without accurate stats, __update_watermark_fn plans a nested-loop cross-product that can take minutes.
          // Force an ANALYZE when the watermark has grown significantly since the previous ANALYZE.
          lastAnalyzedIx.get.flatMap(last =>
            ZIO.when(!wm.checkpoint && wm.ix >= last * AnalyzeGrowthFactor)(
              analyzeContractTables(wm.ix) *> lastAnalyzedIx.set(wm.ix)
            )
          )
            *> traces.span("advance datastore watermark") {
              trackWatermark(updateWatermark(wm)) @@ traces
                .attributes("pqs.watermark.offset" -> wm.offset.toLong, "pqs.watermark.ix" -> wm.ix)
                *> ZIO.foreachDiscard(wm.txSpans) { s =>
                  s.linkToCurrentSpan("target" -> "↧ advance watermark")
                    *> s.addEvent(
                      "advanced datastore watermark",
                      "offset" -> wm.offset.toLong,
                      "index"  -> wm.ix
                    )
                    *> s.end()
                }
                *> ZIO.foreachDiscard(wm.persistSpans) { s =>
                  ZIO.unit @@ traces.link(s, "target" -> "↥ persist to datastore")
                }
                *> zio.Clock.nanoTime
                  .flatMap(now => ZIO.foreachDiscard(wm.seenAts) { seenAt => txProcessingLatency.update(now - seenAt) })
                *> watermarkIx.update(wm.ix)
                *> watermarkOffset.update(wm.offset.toLong)
                *> updateSynchronizerRecordTimes(wm.synchronizerTimes)
            }
        )
      }
    )

  private def analyzeContractTables(nextIx: Long) =
    traces.span("analyze contracts tables") {
      for
        _ <- logInfo(s"Running ANALYZE on __contracts and __tmp_deactivated_contracts before advance to ix = $nextIx")
        (duration, _) <- tx(sql"analyze __contracts".execute *> sql"analyze __tmp_deactivated_contracts".execute).timed
        _ <- logInfo(s"ANALYZE on __contracts and __tmp_deactivated_contracts complete in ${duration.toMillis}ms")
      yield ()
    }

  private def updateWatermark(wm: Watermark) =
    tx(
      sql"""update __watermark set "offset" = ${wm.offset.toLong}, ix = ${wm.ix};""".update
        <* ZIO.foreachDiscard(wm.synchronizerTimes)((id, time) => raiseSynchronizerTime(id, time, wm.offset))
    )
      .filterOrFail(_ == 1)(RuntimeException("Failed to update watermark."))
      .timed
      .flatMap((duration, _) =>
        logInfo(s"Advanced watermark: ix = ${wm.ix}, offset = ${wm.offset.toLong} in ${duration.toMillis}ms")
      )

  private def raiseSynchronizerTime(id: SynchronizerId, time: Instant, offset: Offset) =
    sql"""insert into __synchronizer_times (synchronizer_id, record_time, "offset")
          values ($id, $time, ${offset.toLong})
          on conflict (synchronizer_id) do update
              set record_time = excluded.record_time, "offset" = excluded."offset"
              where __synchronizer_times.record_time < excluded.record_time""".update

  private def updateAcsOffsets =
    ZPipeline[Watermark].tap(wm =>
      tx(sql"""update __transactions set "offset" = ${wm.offset.toLong} where ix = ${Genesis._2};""".update)
    )

  private implicit def stringSetter[T <: String | Offset]: Setter[T] =
    Setter(
      (stmt, ix, value) => stmt.setObject(ix, value.toString),
      (stmt, ix) => stmt.setNull(ix, java.sql.Types.VARCHAR)
    )

  private implicit def idSetter: Setter[IdPlaceholder] = Setter(
    (stmt, ix, value) => stmt.setLong(ix, value.id),
    (stmt, ix) => stmt.setNull(ix, java.sql.Types.BIGINT)
  )

  private def convertTransactionToSqlStatements(
      tx: canonical.Transaction[canonical.Event],
      txIx: Long
  ): Chunk[Model] =
    val insertTx = Transaction(
      txIx,
      tx.offset,
      Some(tx.transactionId),
      tx.effectiveAt,
      Some(tx.recordTime),
      Some(tx.synchronizerId),
      Some(tx.workflowId),
      tx.remoteSpan,
      tx.externalTransactionHash,
      tx.paidTrafficCost,
      Some(tx.span)
    )
    val insertEvents = tx.events.flatMap(evt => insertEvent(txIx, tx.recordTime, evt))
    val insertWatermark =
      Watermark(txIx, tx.offset, Seq(tx.seenAt), synchronizerTimes = Map(tx.synchronizerId -> tx.recordTime))
    insertTx +: insertEvents :+ insertWatermark

  private def checkpointWatermark(cp: canonical.OffsetCheckpoint, ix: Long) =
    Watermark(ix, cp.offset, Seq.empty, synchronizerTimes = cp.synchronizerTimes, checkpoint = true)

  private def insertAcsContract(txIx: Long, acsContract: AcsContract): Chunk[Model] = {
    val pk = placeholders.mk
    val metrics =
      MetricsContext(acsContract.contract.templateId.qualifiedName, acsContract.synchronizerId, fromAcs = true)

    // A non-zero reassignmentCounter means the contract was reassigned onto this synchronizer after its creation
    if acsContract.reassignmentCounter == 0 then
      val evt = Event(pk, txIx, acsContract.eventId, EventType.Create, acsContract.witnesses, metrics)
      val contracts = mkContracts(
        pk,
        txIx,
        acsContract.recordTime,
        acsContract.contract,
        acsContract.synchronizerId,
        ActivationType.Create,
        metrics
      )
      contracts :+ evt
    else
      val evt = Event(pk, txIx, acsContract.eventId, EventType.Assign, acsContract.witnesses, metrics)
      val contracts = mkContracts(
        pk,
        txIx,
        acsContract.recordTime,
        acsContract.contract,
        acsContract.synchronizerId,
        ActivationType.Assign,
        metrics
      )
      contracts :+ evt
  }

  private def insertEvent(
      txIx: Long,
      txRecordTime: Instant,
      event: canonical.Event
  ): Chunk[Model] = {
    val pk = placeholders.mk

    event match
      case c: canonical.Event.Created =>
        val metrics = MetricsContext(c.contract.templateId.qualifiedName, c.synchronizerId)
        val evt     = Event(pk, txIx, c.eventId, EventType.Create, c.witnesses, metrics)
        val contracts = mkContracts(
          eventPk = pk,
          txIx,
          txRecordTime,
          c.contract,
          c.synchronizerId,
          ActivationType.Create,
          metrics
        )
        contracts :+ evt

      case a: canonical.Event.Archived =>
        val metrics = MetricsContext(a.templateId.qualifiedName, a.synchronizerId)
        val evt     = Event(pk, txIx, a.eventId, EventType.Archive, a.witnesses, metrics)
        val archives =
          mkDeactivatedContracts(
            pk,
            txIx,
            a.contractId,
            a.templateId,
            a.synchronizerId,
            DeactivationType.Archive,
            metrics
          )
        archives :+ evt

      case e: canonical.Event.Exercised =>
        val metrics = MetricsContext(e.templateId.qualifiedName, e.synchronizerId, consuming = e.consuming)
        val event   = Event(pk, txIx, e.eventId, EventType.Exercise, e.witnesses, metrics)
        val exercise = Exercise(
          entityType = exercisePkMap(e.entityId, e.choice),
          contractEntityType = entityPkMap(e.entityId),
          exerciseEventPk = pk,
          exercisedAt = txIx,
          contractId = e.contractId,
          choiceName = e.choice,
          argument = codec.choiceArgument(e.entityId, e.choice).fromDynamicValue(e.arg),
          result = codec.choiceResult(e.entityId, e.choice).fromDynamicValue(e.result),
          controllers = e.controllers,
          lastDescendant = e.lastDescendant,
          packagePk = packageMap(e.templateId.packageId),
          synchronizerId = e.synchronizerId,
          metrics = metrics
        )
        val archives =
          if e.consuming then
            mkDeactivatedContracts(
              pk,
              txIx,
              e.contractId,
              e.templateId,
              e.synchronizerId,
              DeactivationType.Archive,
              metrics
            )
          else Chunk.empty
        archives :+ exercise :+ event

      case u: canonical.Event.Unassigned =>
        val metrics = MetricsContext(u.templateId.qualifiedName, u.synchronizerId)
        val event   = Event(pk, txIx, u.eventId, EventType.Unassign, u.witnesses, metrics)
        val unassignedContracts =
          mkDeactivatedContracts(
            pk,
            txIx,
            u.contractId,
            u.templateId,
            u.synchronizerId,
            DeactivationType.Unassign,
            metrics
          )
        val reassignment = mkReassignment(
          eventPk = pk,
          txIx = txIx,
          reassignmentType = ReassignmentType.Unassign,
          templateId = u.templateId,
          contractId = u.contractId,
          reassignmentId = u.reassignmentId,
          source = u.source,
          target = u.target,
          submitter = u.submitter,
          reassignmentCounter = u.reassignmentCounter,
          assignmentExclusivity = u.assignmentExclusivity,
          metrics = metrics
        )
        unassignedContracts :+ reassignment :+ event

      case e: canonical.Event.Assigned =>
        val metrics = MetricsContext(e.contract.templateId.qualifiedName, e.synchronizerId)
        val event   = Event(pk, txIx, e.eventId, EventType.Assign, e.witnesses, metrics)
        val contracts =
          mkContracts(pk, txIx, txRecordTime, e.contract, e.synchronizerId, ActivationType.Assign, metrics)
        val reassignment = mkReassignment(
          eventPk = pk,
          txIx = txIx,
          reassignmentType = ReassignmentType.Assign,
          templateId = e.contract.templateId,
          contractId = e.contract.contractId,
          reassignmentId = e.reassignmentId,
          source = e.source,
          target = e.target,
          submitter = e.submitter,
          reassignmentCounter = e.reassignmentCounter,
          assignmentExclusivity = None,
          metrics = metrics
        )
        contracts :+ reassignment :+ event
  }

  private def mkContracts(
      eventPk: IdPlaceholder,
      txIx: Long,
      recordTime: Instant,
      contract: canonical.Contract,
      synchronizerId: SynchronizerId,
      activationType: ActivationType,
      metrics: MetricsContext
  ): Chunk[Contract] =
    contract.payloads.map {
      case canonical.Payload(entityId, value, implementationPackageId) =>
        Contract(
          entityType = entityPkMap(entityId),
          activateEventPk = eventPk,
          activatedAtIx = txIx,
          activatedAtRecordTime = recordTime,
          activationType = activationType,
          contractId = contract.contractId,
          synchronizerId = synchronizerId,
          signatories = contract.signatories,
          observers = contract.observers,
          payload = codec.template(entityId).fromDynamicValue(value),
          // A create yields a row per payload: one for the template, one per interface view. Only a keyed
          // template has a key codec, so checking templateKey codec drops both contractKey and contractKeyHash.
          contractKey = codec.getTemplateKey(entityId).zip(contract.contractKey).map(_.fromDynamicValue(_)),
          contractKeyHash = codec.getTemplateKey(entityId).flatMap(_ => contract.contractKeyHash),
          metadata = contract.metadata,
          acsDelta = contract.acsDelta,
          packagePk = packageMap(contract.representativePackageId),
          creationPackageId = contract.creationPackageId,
          implementationPackagePk = implementationPackageId.map(packageMap),
          createdEffectiveAt = contract.createdAt,
          deactivateEventPk = None,
          deactivatedAtIx = None,
          deactivationType = None,
          metrics = metrics
        )
    }

  private def mkDeactivatedContracts(
      eventPk: IdPlaceholder,
      txIx: Long,
      contractId: ContractId,
      templateId: Identifier,
      synchronizerId: SynchronizerId,
      deactivationType: DeactivationType,
      metrics: MetricsContext
  ) =
    val templateType = entityPkMap(templateId)
    val interfaces   = implementsPkMap.getOrElse(templateId, Chunk.empty)
    (interfaces :+ templateType).map { entityType =>
      DeactivatedContract(
        entityType,
        contractId,
        eventPk,
        txIx,
        deactivationType,
        synchronizerId,
        metrics
      )
    }

  private def mkReassignment(
      eventPk: IdPlaceholder,
      txIx: Long,
      reassignmentType: ReassignmentType,
      templateId: Identifier,
      contractId: ContractId,
      reassignmentId: String,
      source: SynchronizerId,
      target: SynchronizerId,
      submitter: Option[Party],
      reassignmentCounter: Long,
      assignmentExclusivity: Option[Instant],
      metrics: MetricsContext
  ) =
    Reassignment(
      entityType = entityPkMap(templateId),
      reassignmentEventPk = eventPk,
      reassignedAtIx = txIx,
      reassignmentType = reassignmentType,
      contractId = contractId,
      reassignmentId = reassignmentId,
      source = source,
      target = target,
      submitter = submitter,
      reassignmentCounter = reassignmentCounter,
      assignmentExclusivity = assignmentExclusivity,
      metrics = metrics
    )

  private def tx[A](call: ZIO[ZConnection, Throwable, A]): Task[A] =
    executeTransaction(call).provideEnvironment(env)
end DocumentPostgres

object DocumentPostgres:
  def applySchema(
      pgCfg: PostgresConfig,
      doBaseline: Boolean
  ): ZIO[InstanceId & ZConnectionPool & SqlSchema, Throwable, Unit] =
    traces.span("apply schema") {
      for
        _          <- logInfo("Applying schema")
        instanceId <- ZIO.service[InstanceId]
        _          <- ZIO.attemptBlocking(migrateSchema(pgCfg, instanceId, doBaseline))
      yield ()
    } *> traces.span("apply mappings") {
      logInfo("Applying mappings") *>
        ZIO.serviceWithZIO[SqlSchema] { schema =>
          logTrace(schema.mappings) *> executeTransaction(schema.mappings.execute)
        }
    } <* logInfo("Schema and mappings applied")

  val live = ZLayer.scoped {
    traces.root("process metadata and schema") {
      for
        damlSchema <- ZIO.service[DamlSchema]
        config     <- ZIO.service[SchemaConfig]
        poolConfig <- ZIO.service[PostgresConfig]
        pool       <- ZIO.service[ZConnectionPool]
        schema     <- ZIO.service[SqlSchema]
        codec      <- ZIO.service[JsonCodecs]

        _ <- applySchema(poolConfig, config.baseline) when config.autoApply // initialize schema if needed

        entities <- executeTransaction {
          sql"""select p.id, ct.module_name, ct.entity_name, ct.pk as pk
              from __contract_tpe ct, __packages p
              where ct.package_name = p.name"""
            .query[(String, String, String, EntityTypePk)]
            .selectAll
        }
        entityPks <- ZIO
          .foreach(entities) { (pkg, m, e, pk) =>
            // Skip invalid rows silently: Joining on package_name may pair a template with a packageId that doesn't define it
            damlSchema.toIdentifier(pkg, m, e).option.map(_.map(_ -> pk))
          }
          .map(_.flatten)
        entityPkMap: Map[Identifier, EntityTypePk] = entityPks.toMap
        _ <- logInfo(s"Initialised ${entities.size} entity types")
        _ <- logDebug(pprint(entities, height = Int.MaxValue).toString)

        exercises <- executeTransaction {
          sql"""select p.id, et.module_name, et.entity_name, et.choice, et.pk as pk
              from __exercise_tpe et, __packages p
              where et.package_name = p.name"""
            .query[(String, String, String, String, EntityTypePk)]
            .selectAll
        }
        exercisePks <-
          ZIO
            .foreach(exercises) { (pkg, m, e, c, pk) =>
              // Skip invalid rows silently: Joining on package_name may pair a choice with a packageId that doesn't define it
              damlSchema
                .toIdentifier(pkg, m, e)
                .option
                .map(_.map(id => (id, ChoiceName(c)) -> pk))
            }
            .map(_.flatten)
        _ <- logInfo(s"Initialised ${exercises.size} exercise types")
        _ <- logDebug(pprint(exercises, height = Int.MaxValue).toString)

        implementsRelations <- executeTransaction {
          sql"select template_pk, interface_pk from __contract_implements"
            .query[(EntityTypePk, EntityTypePk)]
            .selectAll
        }
        implementsMap = implementsRelations
          .groupMap((template, _) => template)((_, interface) => interface)
        _ <- logInfo(s"Initialised ${implementsMap.size} contract<->interface mappings")
        _ <- logDebug(pprint(implementsMap, height = Int.MaxValue).toString)

        packages <- executeTransaction {
          sql"select id, pk from __packages"
            .query[(String, PackagePk)]
            .selectAll
        }
        packageMap = packages.map((id, pk) => PackageId(id) -> pk).toMap
        _ <- logInfo(s"Initialised ${packages.size} packages")
        _ <- logDebug(pprint(packages).toString)

        lastId <- executeTransaction {
          sql"""select max(pk) pk from __events"""
            .query[Long]
            .selectOne
            .someOrElse(0L)
        }
        _ <- logDebug(s"Initialised last PK in `__events` table: $lastId")
        placeholders = IdPlaceholder.factory(lastId + 1)
      yield DocumentPostgres(
        poolConfig,
        pool,
        schema,
        codec,
        entityPkMap,
        exercisePks.toMap,
        entityPkMap.flatMap((id, pk) => implementsMap.get(pk).map(id -> _)),
        packageMap,
        placeholders
      )
    }
  }

  // Must match __lock_maintenance in R__functions.sql
  val MaintenanceLockKey = 5263699

  private def migrateSchema(pgCfg: PostgresConfig, instanceId: InstanceId, doBaseline: Boolean): Unit =
    Flyway
      .configure()
      .dataSource(
        DriverDataSource(
          Thread.currentThread().getContextClassLoader,
          "org.postgresql.Driver",
          s"jdbc:postgresql://${pgCfg.host}:${pgCfg.port}/${pgCfg.database}?currentSchema=${pgCfg.schema}",
          pgCfg.username,
          pgCfg.password.value,
          (sslprops(pgCfg.tls) ++ instanceIdProp(instanceId) ++ pgCfg.properties.view.mapValues(_.value)).asJava
        )
      )
      .baselineOnMigrate(doBaseline)
      .baselineVersion("001")
      .baselineDescription("Baseline initial schema")
      .resourceProvider(new ResourceProvider {
        @SuppressWarnings(Array("org.wartremover.warts.Null"))
        def getResource(name: String): LoadableResource = null
        @SuppressWarnings(Array("org.wartremover.warts.TryPartial"))
        def getResources(prefix: String, suffixes: Array[String]): util.Collection[LoadableResource] =
          Using
            .Manager { use =>
              val pathPrefix = "db/migration"
              val scanResult = use(ClassGraph().acceptPaths(pathPrefix).scan())
              Seq(suffixes*)
                .flatMap(suffix => scanResult.getResourcesWithExtension(suffix).asScala)
                .sortBy(_.getPath)
                .map(x =>
                  new LoadableResource {
                    private val contents              = use(x).getContentAsString
                    def read(): Reader                = StringReader(contents)
                    def getAbsolutePath: String       = x.getURL.toString
                    def getAbsolutePathOnDisk: String = x.getClasspathElementFile.getAbsolutePath
                    def getFilename: String           = x.getPath.split('/').last
                    def getRelativePath: String       = x.getPath.drop(pathPrefix.length + 1)
                  }
                )
            }
            .get
            .asJava
      })
      .callbacks(ClaimWatermark, MaintenanceLock)
      .load()
      .migrate()

  private object ClaimWatermark extends BaseCallback:
    override def supports(event: FlywayEvent, context: FlywayContext): Boolean =
      event === FlywayEvent.BEFORE_MIGRATE
    def handle(event: FlywayEvent, context: FlywayContext): Unit =
      // Runs on every start, even with nothing to migrate, so the maintenance lock here would fail restarts during a prune
      Using.resource(context.getConnection.createStatement())(claimWatermark)

  private object MaintenanceLock extends BaseCallback:
    override def supports(event: FlywayEvent, context: FlywayContext): Boolean =
      event === FlywayEvent.BEFORE_EACH_MIGRATE
    def handle(event: FlywayEvent, context: FlywayContext): Unit =
      Using.resource(context.getConnection.createStatement())(lockMaintenance)

  private def claimWatermark(statement: Statement): Unit =
    val hasInstanceId = selectBoolean(
      statement,
      """select exists (select 1 from information_schema.columns
         where table_name = '__watermark' and column_name = 'instance_id' and table_schema = current_schema())"""
    )
    if hasInstanceId then
      if !tryLockWatermark(statement) then
        throw SchemaMigrationNotStartedException("a reset or another process is locking __watermark")
      statement.execute("update __watermark set instance_id = current_setting('scribe.instance')")

  private val LockNotAvailable = "55P03"

  private def tryLockWatermark(statement: Statement): Boolean =
    Try(statement.execute("lock table __watermark in row exclusive mode nowait")) match
      case Success(_)                                                       => true
      case Failure(ex: SQLException) if ex.getSQLState === LockNotAvailable => false
      case Failure(ex)                                                      => throw ex

  private def lockMaintenance(statement: Statement): Unit =
    if !tryLockMaintenance(statement) then
      throw SchemaMigrationNotStartedException("a prune, reset or another schema migration is in progress")

  private def tryLockMaintenance(statement: Statement): Boolean =
    val key = s"$MaintenanceLockKey, (select oid::int from pg_namespace where nspname = current_schema())"
    selectBoolean(statement, s"select pg_try_advisory_lock($key)")

  private def selectBoolean(statement: Statement, query: String): Boolean =
    Using.resource(statement.executeQuery(query))(result => result.next() && result.getBoolean(1))
end DocumentPostgres

final class SchemaMigrationNotStartedException(reason: String)
    extends Exception(s"Schema migration not started because $reason")
