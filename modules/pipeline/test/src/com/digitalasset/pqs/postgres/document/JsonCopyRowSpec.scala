// Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package com.digitalasset.pqs.postgres.document

import com.digitalasset.canonical.{ContractId, SynchronizerId}
import io.circe.Json
import zio.test.*

import java.time.Instant

object JsonCopyRowSpec extends ZIOSpecDefault:
  override def spec = suite("json copy row encoding")(
    test("nested JSON payload and contract key are serialized in compact form") {
      val payload = Json.obj(
        "nested" -> Json.obj(
          "a" -> Json.fromInt(1),
          "b" -> Json.arr(Json.fromString("x"), Json.fromBoolean(true))
        )
      )
      val key  = Json.obj("k" -> Json.fromLong(42L))
      val c    = contract(payload, Some(key))
      val cols = c.row.split('\t').toList
      assertTrue(
        Contract.copyQuery.contains("synchronizer_id, payload, contract_key,"),
        cols.slice(7, 9) == List("""{"nested":{"a":1,"b":["x",true]}}""", """{"k":42}"""),
        !c.row.contains("\n")
      )
    },
    test("JSON backslash escapes are doubled for PostgreSQL COPY text format") {
      val payload = Json.obj("text" -> Json.fromString("a\nb\\c"))
      val c       = contract(payload, None)
      val cols    = c.row.split('\t').toList
      assertTrue(
        cols.slice(7, 9) == List("""{"text":"a\\nb\\\\c"}""", "\\N")
      )
    }
  )

  private val ids    = IdPlaceholder.factory(1)
  private val sync   = SynchronizerId("sync1")
  private val metric = MetricsContext("M:T", sync)
  private val now    = Instant.EPOCH

  private def contract(payload: Json, key: Option[Json]) =
    Contract(
      entityType = EntityTypePk(1),
      activateEventPk = ids.mk,
      activatedAtIx = 1L,
      activatedAtRecordTime = now,
      activationType = ActivationType.Create,
      contractId = ContractId("cid"),
      synchronizerId = sync,
      signatories = Seq.empty,
      observers = Seq.empty,
      payload = payload,
      contractKey = key,
      contractKeyHash = None,
      metadata = None,
      acsDelta = true,
      packagePk = 1L,
      creationPackageId = None,
      createdEffectiveAt = None,
      deactivateEventPk = None,
      deactivatedAtIx = None,
      deactivationType = None,
      metrics = metric
    )
