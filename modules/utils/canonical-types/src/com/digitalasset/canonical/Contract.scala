// Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package com.digitalasset.canonical

import com.digitalasset.transcode.schema.*
import zio.Chunk

import java.time.Instant

final case class Contract(
    representativePackageId: PackageId,
    templateId: Identifier,
    contractId: ContractId,
    contractKey: Option[DynamicValue],
    contractKeyHash: Option[Array[Byte]],
    payloads: Chunk[Payload],
    signatories: Chunk[Party],
    observers: Chunk[Party],
    createdAt: Option[Instant],
    metadata: Option[Array[Byte]],
    acsDelta: Boolean,
    creationPackageId: Option[String]
)

final case class Payload(entityId: Identifier, value: DynamicValue, implementationPackageId: Option[PackageId])
