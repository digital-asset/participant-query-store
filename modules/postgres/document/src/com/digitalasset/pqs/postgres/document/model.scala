// Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package com.digitalasset.pqs.postgres.document

import com.digitalasset.canonical.*
import com.digitalasset.canonical.{EventId, NodeId}
import com.digitalasset.transcode.schema.ChoiceName
import com.digitalasset.pqs.o11y.traces
import com.digitalasset.pqs.o11y.traces.{DetachedSpan, given}
import io.opentelemetry.api.trace.SpanContext
import org.apache.commons.text.translate.LookupTranslator
import org.postgresql.PGConnection
import zio.ZIO.logTrace
import zio.jdbc.{JdbcDecoder, ZConnection}
import zio.jdbc.shims.postgres.PGRestorableConnection
import zio.metrics.{Metric, MetricLabel}
import zio.{Chunk, ZIO}

import java.io.StringReader
import java.lang.System.lineSeparator
import java.time.format.DateTimeFormatter
import java.time.{Instant, ZoneOffset}
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.language.implicitConversions

enum EventType:
  case Create, Archive, Exercise, Assign, Unassign
  override def toString = this match
    case Create             => "create"
    case Archive            => "archive"
    case EventType.Exercise => "exercise"
    case Assign             => "assign"
    case Unassign           => "unassign"

enum ReassignmentType:
  case Assign, Unassign
  override def toString = this match
    case Assign   => "assign"
    case Unassign => "unassign"

enum ActivationType:
  case Create, Assign
  override def toString = this match
    case Create => "create"
    case Assign => "assign"

enum DeactivationType:
  case Archive, Unassign
  override def toString = this match
    case Archive  => "archive"
    case Unassign => "unassign"

sealed trait Model:
  def eventLabels: Set[MetricLabel]    = Set.empty
  def contractLabels: Set[MetricLabel] = Set.empty

sealed trait Copy extends Model:
  def table: Table
  def row: String

final case class Watermark(
    ix: Long,
    offset: Offset,
    seenAts: Seq[Long],
    txSpans: Seq[DetachedSpan] = Seq.empty,
    persistSpans: Seq[SpanContext] = Seq.empty,
    synchronizerTimes: Map[SynchronizerId, Instant] = Map.empty,
    checkpoint: Boolean = false
) extends Model:
  override val eventLabels: Set[MetricLabel] = l("type" -> (if checkpoint then "checkpoint" else "watermark"))

object Watermark:
  /** `state` is sorted and its head is the applied watermark. Adds `incoming`, returns the watermark to apply. */
  def advance(state: mutable.ArrayBuffer[Watermark], incoming: Iterable[Watermark]): Option[Watermark] =
    val appliedOffset        = state.headOption.map(_.offset)
    def passed(w: Watermark) = w.checkpoint && appliedOffset.exists(w.offset <= _)
    state.addAll(incoming.filterNot(passed))
    state.sortInPlace()
    val consecutive = (state.view zip state.view.drop(1)).takeWhile { (prev, next) =>
      if next.checkpoint then prev.ix == next.ix else prev.ix + 1 == next.ix
    }
    consecutive.lastOption.map { (_, value) =>
      // Gather all span refs (to individual txs & batches) up to advancing watermark
      // ignoring head of `state` since it had already advanced by now
      val advancing = state.view.slice(1, consecutive.size + 1)
      val seenAts   = advancing.map(_.seenAts).fold(Seq.empty)(_ ++ _)
      val txs       = advancing.map(_.txSpans).fold(Seq.empty)(_ ++ _)
      val batches   = advancing.map(_.persistSpans).fold(Seq.empty)(_ ++ _).distinct
      // Defensive: the stream orders offsets, but the watermark must never go back
      val offset = state.view.take(consecutive.size).map(_.offset).foldLeft(value.offset)(Ordering[Offset].max)
      val times  = advancing.flatMap(_.synchronizerTimes).groupMapReduce(_._1)(_._2)(Ordering[Instant].max)
      val effectiveWatermark = value.copy(
        offset = offset,
        seenAts = seenAts,
        txSpans = txs,
        persistSpans = batches,
        synchronizerTimes = times,
        checkpoint = advancing.forall(_.checkpoint)
      )
      // `effectiveWatermark` becomes the new head of `state` :)
      state.remove(0, consecutive.size)
      state(0) = effectiveWatermark
      effectiveWatermark
    }

given watermarkOrdering: Ordering[Watermark] = Ordering.by(w => (w.ix, w.checkpoint, w.offset.toLong))
private def l(kv: (String, Any)*)            = kv.map((k, v) => MetricLabel(k, v.toString)).toSet

// What the metrics of a ledger event's rows need to know about it, beyond the rows' columns
final case class MetricsContext(
    qualifiedName: String,
    synchronizerId: SynchronizerId,
    fromAcs: Boolean = false,
    consuming: Boolean = false
):
  private lazy val base: Set[MetricLabel] = l("template" -> qualifiedName, "synchronizer_id" -> synchronizerId)

  def labels(tpe: String): Set[MetricLabel] = base + MetricLabel("type", tpe)

object Model {
  private val eventCounter =
    Metric.counter("pipeline_events", "Processed ledger events, each counted once regardless of interface views")
  private val contractCounter =
    Metric.counter(
      "pipeline_contracts_per_template",
      "Processed contract activations and deactivations, counted once per template and interface view"
    )

  def prepareStatement(all: Iterable[Model]): ZIO[ZConnection, Throwable, Chunk[Watermark]] = {

    val txs                     = all.onlyTransactions()
    val rowsToCopy              = mergeInBatchDeactivations(all)
    val batchContents           = rowsToCopy.groupMapReduce(_.table)(_ => 1L)(_ + _)
    def statAttribute(t: Table) = s"pqs.${t.name}.rows_count" -> batchContents.getOrElse(t, 0L)
    val copies                  = rowsToCopy.groupMap(_.table)(_.row)
    val watermarks = all.collect {
      case w: Watermark if w.checkpoint => w
      case w: Watermark                 => w.copy(txSpans = txs.find(_.ix == w.ix).flatMap(_.span).toList)
    }

    val forcedCopies = copies
      .map { (table, rows) => (table, rows.mkString(lineSeparator())) }
      .toSeq
      .sortBy(_._1.insertOrder)
    val copyIO = ZIO.serviceWithZIO[ZConnection](
      _.access { conn =>
        @SuppressWarnings(Array("org.wartremover.warts.AsInstanceOf"))
        val api = conn.asInstanceOf[PGRestorableConnection].underlying.asInstanceOf[PGConnection].getCopyAPI
        forcedCopies.foreach { (table, rows) => api.copyIn(table.copyQuery, StringReader(rows)) }
      } <* logTrace(
        s"SQL:$lineSeparator" +
          forcedCopies.map((table, rows) => s"${table.copyQuery}$lineSeparator$rows").mkString(lineSeparator)
      )
    )

    def count(metric: Metric.Counter[Long], labels: Iterable[Set[MetricLabel]]) =
      ZIO.foreachDiscard(labels.filter(_.nonEmpty).groupMapReduce(identity)(_ => 1)(_ + _))(metric.tagged(_).update(_))
    val metricsIO =
      count(eventCounter, all.view.map(_.eventLabels)) *> count(contractCounter, all.view.map(_.contractLabels))

    traces.span("execute SQL") {
      copyIO @@ traces.attributes(
        statAttribute(Transaction),
        statAttribute(Event),
        statAttribute(Contract),
        statAttribute(Exercise),
        statAttribute(DeactivatedContract),
        statAttribute(Reassignment)
      )
    } *>
      metricsIO *>
      ZIO.foreachDiscard(txs.flatMap(_.span)) { s =>
        s.linkToCurrentSpan("target" -> "↧ persist to datastore") *>
          s.addEvent("flushed transaction model SQL to datastore")
      } *>
      traces.currentSpan().map { s => Chunk.fromIterable(watermarks.map(_.copy(persistSpans = Seq(s.getSpanContext)))) }
  }

  def mergeInBatchDeactivations(all: Iterable[Model]): Chunk[Copy] =
    val activations = all.collect { case c: Contract => c }.groupBy(_.key)
    val deactivationOf: Map[Contract, DeactivatedContract] =
      (for
        d <- all.collect { case d: DeactivatedContract => d }
        a <- activations.getOrElse(d.key, Nil).filter(_.activatedAtIx <= d.deactivatedAtIx).maxByOption(_.activatedAtIx)
      yield a -> d).toMap
    val mergedDeactivations = deactivationOf.values.toSet
    Chunk.fromIterable(all.view.flatMap {
      case c: Contract            => Some(deactivationOf.get(c).fold(c)(c.deactivatedBy))
      case d: DeactivatedContract => Option.unless(mergedDeactivations.contains(d))(d)
      case c: Copy                => Some(c)
      case _: Watermark           => None
    })
}

private type ContractKey = (EntityTypePk, ContractId, SynchronizerId)

opaque type EntityTypePk <: Long = Long
object EntityTypePk:
  inline def apply(value: Long): EntityTypePk = value
  given JdbcDecoder[EntityTypePk]             = JdbcDecoder.longDecoder.map(apply)

type PackagePk = Long

sealed trait Table(val name: String, columns: Seq[String], val insertOrder: Int):
  val copyQuery = s"copy $name (${columns.mkString(", ")}) from stdin"

final class Transaction(
    val ix: Long,
    val offset: Offset,
    transactionId: Option[String] = None,
    effectiveAt: Option[Instant] = None,
    recordTime: Option[Instant] = None,
    synchronizerId: Option[SynchronizerId] = None,
    workflowId: Option[String] = None,
    remoteSpan: Option[(String, String)] = None,
    externalTransactionHash: Option[Array[Byte]] = None,
    paidTrafficCost: Option[Long] = None,
    val span: Option[DetachedSpan] = None
) extends Copy:
  def table = Transaction
  val row = buildRow(
    ix,
    offset.toLong,
    transactionId,
    effectiveAt,
    recordTime,
    synchronizerId,
    workflowId,
    remoteSpan,
    externalTransactionHash,
    paidTrafficCost
  )
  override val eventLabels: Set[MetricLabel] =
    l("type" -> "transaction", "synchronizer_id" -> synchronizerId.getOrElse("unknown"))

object Transaction
    extends Table(
      "__transactions",
      Seq(
        "ix",
        "\"offset\"",
        "transaction_id",
        "effective_at",
        "record_time",
        "synchronizer_id",
        "workflow_id",
        "trace_context",
        "external_transaction_hash",
        "paid_traffic_cost"
      ),
      insertOrder = 0
    )

final class Event(
    pk: IdPlaceholder,
    txIx: Long,
    eventId: EventId,
    eventType: EventType,
    witnesses: Seq[Party],
    metrics: MetricsContext
) extends Copy:
  def table = Event
  val row   = buildRow(pk, txIx, eventId, eventType, witnesses)

  override val eventLabels: Set[MetricLabel] = eventType match
    // Exercise and Reassignment rows count the other event types, with the choice and the synchronizers.
    case EventType.Create  => metrics.labels("create")
    case EventType.Archive => metrics.labels("archive")
    // The ACS gives a contract's reassignment counter but not the reassignment that brought it here, so the
    // ACS import writes no Reassignment row for an assigned contract. Its Event counts the assign, with no
    // source or target.
    case EventType.Assign if metrics.fromAcs => metrics.labels("assign")
    case _                                   => Set.empty

object Event
    extends Table(
      "__events",
      Seq("pk", "tx_ix", "event_id", "type", "witnesses"),
      insertOrder = 1
    )

final class Contract(
    entityType: EntityTypePk,
    activateEventPk: IdPlaceholder,
    val activatedAtIx: Long,
    activatedAtRecordTime: Instant,
    activationType: ActivationType,
    contractId: ContractId,
    synchronizerId: SynchronizerId,
    signatories: Seq[Party],
    observers: Seq[Party],
    payload: ujson.Value,
    contractKey: Option[ujson.Value],
    contractKeyHash: Option[Array[Byte]],
    metadata: Option[Array[Byte]],
    acsDelta: Boolean,
    packagePk: PackagePk,
    creationPackageId: Option[String],
    implementationPackagePk: Option[PackagePk],
    createdEffectiveAt: Option[Instant],
    deactivateEventPk: Option[IdPlaceholder],
    deactivatedAtIx: Option[Long],
    deactivationType: Option[DeactivationType],
    metrics: MetricsContext
) extends Copy:
  def table = Contract
  def key   = (entityType, contractId, synchronizerId)
  val row = buildRow(
    entityType,
    activateEventPk,
    activatedAtIx,
    activatedAtRecordTime,
    activationType,
    contractId,
    synchronizerId,
    payload,
    contractKey,
    contractKeyHash,
    metadata,
    packagePk,
    creationPackageId,
    implementationPackagePk,
    signatories,
    observers,
    !acsDelta,
    createdEffectiveAt,
    deactivateEventPk,
    deactivatedAtIx,
    deactivationType
  )
  override def contractLabels: Set[MetricLabel] = metrics.labels(activationType.toString)
  def deactivatedBy(d: DeactivatedContract): Contract =
    new Contract(
      entityType,
      activateEventPk,
      activatedAtIx,
      activatedAtRecordTime,
      activationType,
      contractId,
      synchronizerId,
      signatories,
      observers,
      payload,
      contractKey,
      contractKeyHash,
      metadata,
      acsDelta,
      packagePk,
      creationPackageId,
      implementationPackagePk,
      createdEffectiveAt,
      Some(d.deactivateEventPk),
      Some(d.deactivatedAtIx),
      Some(d.deactivationType),
      metrics
    )

object Contract
    extends Table(
      "__contracts",
      Seq(
        "tpe_pk",
        "activate_event_pk",
        "activated_at_ix",
        "activated_at_record_time",
        "activation_type",
        "contract_id",
        "synchronizer_id",
        "payload",
        "contract_key",
        "contract_key_hash",
        "metadata",
        "package_pk",
        "creation_package_id",
        "implementation_package_pk",
        "signatories",
        "observers",
        "divulged_only",
        "created_effective_at",
        "deactivate_event_pk",
        "deactivated_at_ix",
        "deactivation_type"
      ),
      insertOrder = 2
    )

final class Exercise(
    entityType: EntityTypePk,
    contractEntityType: EntityTypePk,
    exerciseEventPk: IdPlaceholder,
    exercisedAt: Long,
    contractId: ContractId,
    choiceName: ChoiceName,
    argument: ujson.Value,
    result: ujson.Value,
    controllers: Seq[Party],
    lastDescendant: NodeId,
    packagePk: PackagePk,
    synchronizerId: SynchronizerId,
    metrics: MetricsContext
) extends Copy:
  def table = Exercise
  val row = buildRow(
    entityType,
    contractEntityType,
    exerciseEventPk,
    exercisedAt,
    contractId,
    argument,
    result,
    controllers,
    lastDescendant,
    packagePk,
    synchronizerId
  )
  // A consuming exercise counts once, as the archive it is: TransactionTreeStream reports archives only this way
  override val eventLabels: Set[MetricLabel] =
    metrics.labels(if metrics.consuming then "archive" else "exercise") ++ l("choice" -> choiceName)

object Exercise
    extends Table(
      "__exercises",
      Seq(
        "tpe_pk",
        "contract_tpe_pk",
        "exercise_event_pk",
        "exercised_at_ix",
        "contract_id",
        "argument",
        "result",
        "controllers",
        "last_descendant_node_id",
        "package_pk",
        "synchronizer_id"
      ),
      insertOrder = 3
    )

// Represents a contract deactivation: either an archive or an unassign.
final class DeactivatedContract(
    entityType: EntityTypePk,
    contractId: ContractId,
    val deactivateEventPk: IdPlaceholder,
    val deactivatedAtIx: Long,
    val deactivationType: DeactivationType,
    synchronizerId: SynchronizerId,
    metrics: MetricsContext
) extends Copy:
  def table = DeactivatedContract
  val row = buildRow(
    entityType,
    contractId,
    deactivateEventPk,
    deactivatedAtIx,
    deactivationType,
    synchronizerId
  )
  override val contractLabels: Set[MetricLabel] =
    metrics.labels(deactivationType.toString)
  def key: ContractKey = (entityType, contractId, synchronizerId)

// As opposed to the other tables, __tmp_deactivated_contracts is a staging table
// the underlying __contracts is updated sequentially by __update_watermark_fn SQL function
object DeactivatedContract
    extends Table(
      "__tmp_deactivated_contracts",
      Seq(
        "tpe_pk",
        "contract_id",
        "deactivate_event_pk",
        "deactivated_at_ix",
        "deactivation_type",
        "synchronizer_id"
      ),
      insertOrder = 4
    )

final class Reassignment(
    entityType: EntityTypePk,
    reassignmentEventPk: IdPlaceholder,
    reassignedAtIx: Long,
    reassignmentType: ReassignmentType,
    contractId: ContractId,
    reassignmentId: String,
    source: SynchronizerId,
    target: SynchronizerId,
    submitter: Option[Party],
    reassignmentCounter: Long,
    assignmentExclusivity: Option[Instant],
    metrics: MetricsContext
) extends Copy:
  def table = Reassignment
  val row = buildRow(
    entityType,
    reassignmentEventPk,
    reassignedAtIx,
    reassignmentType,
    contractId,
    reassignmentId,
    source,
    target,
    submitter,
    reassignmentCounter,
    assignmentExclusivity
  )
  override val eventLabels: Set[MetricLabel] =
    val sourceAndTarget = l("source_synchronizer_id" -> source, "target_synchronizer_id" -> target)
    metrics.labels(reassignmentType.toString) ++ sourceAndTarget

object Reassignment
    extends Table(
      "__reassignments",
      Seq(
        "contract_tpe_pk",
        "reassign_event_pk",
        "reassigned_at_ix",
        "type",
        "contract_id",
        "reassignment_id",
        "source_synchronizer_id",
        "target_synchronizer_id",
        "submitter",
        "reassignment_counter",
        "assignment_exclusivity"
      ),
      insertOrder = 5
    )

extension (models: Iterable[Model])
  def onlyTransactions(): Iterable[Transaction] = models.view.collect { case t: Transaction => t }

extension (tx: Transaction)
  def ifTraced[R, E, A](zio: DetachedSpan => ZIO[R, E, A]) = ZIO.whenCase(tx.span) { case Some(s) => zio(s) }

// utils
private opaque type RowValue <: String = String
private object RowValue:
  inline def apply(value: String): RowValue = value

  // https://www.postgresql.org/docs/current/sql-copy.html
  private val escaper = new LookupTranslator(
    Map(
      "\b"     -> "\\b",
      "\f"     -> "\\f",
      "\n"     -> "\\n",
      "\r"     -> "\\r",
      "\t"     -> "\\t",
      "\u000b" -> "\\v",
      "\\"     -> "\\\\"
    ).asJava
  )

  type Converter[A] = Conversion[A, RowValue]

  given Converter[EntityTypePk]    = value => RowValue(value.toString)
  given Converter[EventId]         = value => RowValue(value.toString)
  given Converter[Boolean]         = value => RowValue(value.toString)
  given [A: Numeric]: Converter[A] = value => RowValue(value.toString)
  given Converter[String]          = value => RowValue(escaper.translate(value))
  given Converter[ContractId]      = value => RowValue(value)
  given Converter[SynchronizerId]  = value => RowValue(value)
  given Converter[Party]           = value => RowValue(value)
  given Converter[IdPlaceholder]   = value => RowValue(value.id.toString)
  given Converter[ujson.Value]     = value => RowValue(escaper.translate(value.toString))
  given [A]: Converter[(A, A)]     = value => RowValue(s"(\"${value._1}\",\"${value._2}\")")

  given Converter[Array[Byte]] =
    val HEX_DIGITS = Array('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'A', 'B', 'C', 'D', 'E', 'F')
    value =>
      if value.isEmpty then ""
      else
        val sb = StringBuilder()
        sb.append("\\\\x")
        value.foreach(b => sb.append(HEX_DIGITS(b >> 4 & 15)).append(HEX_DIGITS(b & 15)))
        RowValue(sb.result())

  given Converter[Instant] =
    val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSSXX")
    value => RowValue(value.atZone(ZoneOffset.UTC).format(fmt))

  given [A: Converter]: Converter[Option[A]] =
    case Some(value) => value: RowValue
    case None        => "\\N"

  given [A: Converter]: Converter[Seq[A]] =
    value => value.map(v => v: RowValue).mkString("{", ",", "}")

  given Converter[EventType]        = tpe => RowValue(tpe.toString)
  given Converter[ReassignmentType] = tpe => RowValue(tpe.toString)
  given Converter[ActivationType]   = tpe => RowValue(tpe.toString)
  given Converter[DeactivationType] = tpe => RowValue(tpe.toString)

private def buildRow(values: RowValue*): String = values.mkString("\t")
