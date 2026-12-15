// Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package com.daml.mill.daml

import millbuild.V
import com.daml.mill.background.BackgroundWorker
import mill._
import mill.scalalib.OfflineSupportModule

trait DamlModule extends Module with OfflineSupportModule {
  def damlcVersion: T[String] = V.damlc

  def deps: T[Seq[String]]
  def sources            = Task.Sources("daml")
  def moduleName: String = moduleSegments.parts.last
  def version: T[String] = "0.0.0"

  def damlYaml = Task {
    s"""|override-components:
        |  damlc:
        |    version: ${damlcVersion()}
        |  daml-script:
        |    version: ${damlcVersion()}
        |name: $moduleName
        |source: daml
        |version: ${version()}
        |dependencies:
        |${deps().map(x => s"  - $x").mkString("\n")}
        |build-options:
        |- --enable-interfaces=yes
        |- -Wno-template-interface-depends-on-daml-script
        |""".stripMargin
  }

  def stage: T[PathRef] = Task {
    val damlDir = Task.dest / "daml"
    sources()
      .filter(_.path.toIO.exists())
      .foreach { source =>
        os.copy(source.path, damlDir, mergeFolders = true, copyAttributes = true, createFolders = true)
      }
    os.write.over(Task.dest / "daml.yaml", damlYaml())
    PathRef(Task.dest)
  }

  def dar: T[PathRef] = Task(persistent = true) {
    os.copy.over(stage().path, Task.dest)
    val darFile = Task.dest / s"$moduleName.dar"
    dpmWorker()
      .env("DAML_PROJECT" -> Task.dest.toIO.getCanonicalPath)
      .run("dpm", "build", "--output", darFile)
    PathRef(darFile)
  }

  override def prepareOffline(all: mainargs.Flag) = Task.Command {
    dpmWorker()
    Seq.empty[PathRef]
  }

  private def dpmWorker = Task.Worker {
    val worker = BackgroundWorker(env = Map("DPM_REGISTRY" -> "europe-docker.pkg.dev/da-images/public-all"))
    os.write.over(
      Task.dest / "daml.yaml",
      s"""|override-components:
          |  damlc:
          |    version: ${damlcVersion()}
          |  daml-script:
          |    version: ${damlcVersion()}
          |""".stripMargin
    )
    worker.run("dpm", "install", "package")
    worker
  }
}
