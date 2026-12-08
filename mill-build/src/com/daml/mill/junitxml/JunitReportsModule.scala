// Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package com.daml.mill.junitxml

import mill.scalalib.TestModule
import mill.javalib.testrunner.TestResult
import mill.{T, Task}

trait JunitReportsModule extends TestModule {
  override protected def testTask(
      args: Task[Seq[String]],
      globSelectors: Task[Seq[String]]
  ): Task[(msg: String, results: Seq[TestResult])] = Task.Anon {
    val (msg, results) = super.testTask(args, globSelectors)()
    saveJunitReport(
      moduleSegments.render,
      s"${moduleSegments.parts.last.capitalize}s for ${moduleSegments.parts.dropRight(1).mkString("/")}",
      results,
      Task.dest / "results.xml"
    )
    (msg = msg, results = results)
  }

}
