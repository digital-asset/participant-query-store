// Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package wart

import millbuild.L
import mill._
import mill.scalalib._

trait WartRemoverModule extends ScalaModule {
  def warts: T[Seq[String]] = Task { Seq.empty[String] }

  override def compileMvnDeps      = Task { super.compileMvnDeps() ++ Seq(L.wartRemover) }
  override def scalacPluginMvnDeps = Task { super.scalacPluginMvnDeps() ++ Seq(L.wartRemover) }

  override def scalacOptions = Task {
    super.scalacOptions() ++ warts().map(w => s"-P:wartremover:traverser:org.wartremover.warts.$w")
  }
}
