// Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package com.digitalasset.pqs.postgres.document

import com.digitalasset.canonical.{Offset, SynchronizerId}
import com.digitalasset.pqs.o11y.traces
import zio.metrics.MetricLabel
import zio.test.*

import java.time.Instant
import scala.collection.mutable

object WatermarkAdvanceSpec extends ZIOSpecDefault:
  override def spec = suite("watermark advance")(
    test("a checkpoint advances the offset only") {
      val state            = mutable.ArrayBuffer(t(5, 50))
      val (result, buffer) = advance(state)(c(5, 55))
      assertTrue(result.contains((5L, 55L, true, Map.empty)), buffer == List(5L -> 55L))
    },
    test("a checkpoint waits for the transaction before it") {
      val state           = mutable.ArrayBuffer(t(5, 50))
      val (waiting, _)    = advance(state)(c(6, 65))
      val (result, after) = advance(state)(t(6, 60))
      assertTrue(waiting.isEmpty, result.contains((6L, 65L, false, Map.empty)), after == List(6L -> 65L))
    },
    test("a checkpoint with a lower offset does not lower the watermark") {
      val state        = mutable.ArrayBuffer(t(5, 50))
      val (afterTx, _) = advance(state)(t(6, 60), c(6, 55))
      assertTrue(afterTx.contains((6L, 60L, false, Map.empty)))
    },
    test("a checkpoint the watermark has passed is dropped") {
      val state           = mutable.ArrayBuffer(t(5, 50))
      val (_, _)          = advance(state)(t(6, 60), c(6, 70))
      val (older, _)      = advance(state)(c(5, 55))
      val (lower, buffer) = advance(state)(c(6, 65))
      assertTrue(older.isEmpty, lower.isEmpty, buffer == List(6L -> 70L))
    },
    test("times merge to the greatest per synchronizer") {
      val (s1, s2)    = (SynchronizerId("sync1"), SynchronizerId("sync2"))
      val state       = mutable.ArrayBuffer(t(5, 50))
      val (result, _) = advance(state)(t(6, 60, s1 -> at(10)), c(6, 60, s1 -> at(8), s2 -> at(7)))
      assertTrue(result.contains((6L, 60L, false, Map(s1 -> at(10), s2 -> at(7)))))
    },
    test("seenAts and spans come only from advanced elements") {
      for
        span6 <- traces.currentSpan().map(_.getSpanContext)
        tx6   <- traces.makeDetachedSpan("6")
        result = Watermark.advance(
          mutable.ArrayBuffer(t(5, 50).copy(seenAts = Seq(0))),
          Seq(
            t(6, 60).copy(seenAts = Seq(1), txSpans = Seq(tx6), persistSpans = Seq(span6)),
            t(7, 70).copy(seenAts = Seq(2), persistSpans = Seq(span6)),
            t(9, 90).copy(seenAts = Seq(3), txSpans = Seq(tx6))
          )
        )
      yield assertTrue(
        result.map(_.seenAts).contains(Seq(1L, 2L)),
        result.map(_.txSpans.size).contains(1),
        result.map(_.persistSpans.size).contains(1)
      )
    },
    test("a checkpoint is counted apart from a transaction's watermark") {
      assertTrue(
        c(5, 55).eventLabels == Set(MetricLabel("type", "checkpoint")),
        t(5, 55).eventLabels == Set(MetricLabel("type", "watermark"))
      )
    }
  )

  private def at(second: Long) = Instant.ofEpochSecond(second)

  private def t(ix: Long, offset: Long, times: (SynchronizerId, Instant)*) =
    Watermark(ix, Offset.Absolute(offset), Seq.empty, synchronizerTimes = times.toMap)

  private def c(ix: Long, offset: Long, times: (SynchronizerId, Instant)*) =
    t(ix, offset, times*).copy(checkpoint = true)

  private def advance(state: mutable.ArrayBuffer[Watermark])(incoming: Watermark*) =
    val result = Watermark.advance(state, incoming)
    (
      result.map(w => (w.ix, w.offset.toLong, w.checkpoint, w.synchronizerTimes)),
      state.map(w => w.ix -> w.offset.toLong).toList
    )
end WatermarkAdvanceSpec
