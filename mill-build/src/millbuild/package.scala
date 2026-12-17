// Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

import mill._
import mill.scalalib._

package object millbuild {

  /** Versions */
  object V {
    val jdk   = "17"
    val scala = "3.7.1"

    // Latest snapshot: https://console.cloud.google.com/artifacts/docker/da-images/europe/public-unstable/components%2Fdamlc
    // Latest stable: https://console.cloud.google.com/artifacts/docker/da-images/europe/public/components%2Fdamlc
    val damlc = "3.9.0-snapshot.20261215.14988.0.v79ba8a48"

    // Latest snapshot: https://console.cloud.google.com/artifacts/docker/da-images/europe/public-unstable/docker%2Fcanton-base
    // Latest stable: https://console.cloud.google.com/artifacts/docker/da-images/europe/public/docker%2Fcanton-base
    val canton = "3.9.0-snapshot.20261214.21903.0.v799f8289"

    val bouncyCastle = "1.87"
    val dockerClient = "3.4.0"
    val flyway = "13.4.0"

    // Think twice before changing this version, check with Canton's dependencies for a particular release line
    // for compatibility: https://github.com/DACH-NY/canton/blob/main/shared_dependencies.json
    val grpc  = "1.85.0"

    // Pulled transitively by Flyway
    // Force specific version to address vulnerabilities
    val jackson3 = "3.3.1"

    // Pulled transitively by azure-identity
    // Force specific version to address vulnerabilities
    val jackson2 = "2.23.1"

    // Pulled transitively by STTP okhttp-backend
    // Force specific version to address vulnerabilities
    val kotlin = "2.4.20"

    // Pulled transitively by ZIO HTTP and azure-identity
    // Force specific version to address vulnerabilities
    val netty = "4.2.22.Final"

    // Pulled transitively by azure-identity
    // Force specific version to address vulnerabilities
    val reactorNetty = "1.4.0"

    val openTelemetryAgent = "2.28.1"
    val scalaPB = "0.11.19"

    val zio                  = "2.1.26"
    val zioConfig            = "3.0.7"
    val zioLogging           = "2.3.0"
    val zioMetricsConnectors = "2.5.7"
    val zioHttp              = "3.11.4"
    val zioMock              = "1.0.0-RC12"
    val sttpClient           = "4.0.26"
  }

  /** Library dependencies */
  object L {
    object scalapb {
      val compiler = mvn"com.thesamet.scalapb::compilerplugin:${V.scalaPB}"
    }

    val protoJava = mvn"com.google.protobuf:protobuf-java:4.35.1"

    
    val nettyAll = Seq(
      "netty-codec",
      "netty-codec-dns",
      "netty-codec-http",
      "netty-codec-http2",
      "netty-handler-proxy",
      "netty-pkitesting",
      "netty-resolver-dns",
      "netty-transport-native-epoll",
      "netty-transport-native-kqueue"
    ).map(name => mvn"io.netty:$name:${V.netty}")

    // transitive dependency of azure-identity-extensions
    object reactorNetty {
      val core = mvn"io.projectreactor.netty:reactor-netty-core:${V.reactorNetty}".excludeOrg("io.netty")
      val http = mvn"io.projectreactor.netty:reactor-netty-http:${V.reactorNetty}".excludeOrg("io.netty")
    }

    object canton {
      val ledgerApiProto = mvn"com.daml:ledger-api-proto:${V.canton}"
      val ledgerApi      = mvn"com.daml::ledger-api-scala:${V.canton}".withDottyCompat(V.scala)
      val archiveReader = mvn"com.daml::daml-lf-archive:${V.canton}".withDottyCompat(V.scala)
    }

    val fastparse  = mvn"com.lihaoyi::fastparse:3.1.1"
    val pprint     = mvn"com.lihaoyi::pprint:0.9.0"
    val oslib      = mvn"com.lihaoyi::os-lib:0.10.3"
    val ujson      = mvn"com.lihaoyi::ujson:3.3.1"
    val upickle    = mvn"com.lihaoyi::upickle:3.3.1"
    val sourceCode = mvn"com.lihaoyi::sourcecode:0.4.2"
    val jwt        = mvn"com.nimbusds:nimbus-jose-jwt:9.40"
    val semver     = mvn"org.semver4j:semver4j:5.3.0"

    object dockerClient {
      val core             = mvn"com.github.docker-java:docker-java-core:${V.dockerClient}"
      val zerodepTransport = mvn"com.github.docker-java:docker-java-transport-zerodep:${V.dockerClient}"
    }

    object jackson3 {
      val core = mvn"tools.jackson.core:jackson-core:${V.jackson3}"
      val databind = mvn"tools.jackson.core:jackson-databind:${V.jackson3}"
    }

    object jackson2 {
      val core = mvn"com.fasterxml.jackson.core:jackson-core:${V.jackson2}"
      val databind = mvn"com.fasterxml.jackson.core:jackson-databind:${V.jackson2}"
    }

    object grpc {
      val api   = mvn"io.grpc:grpc-api:${V.grpc}".forceVersion()
      val netty = mvn"io.grpc:grpc-netty-shaded:${V.grpc}"
    }

    object transcode {
      def schema = mvn"com.daml::transcode-schema:${V.canton}"
      def json   = mvn"com.daml::transcode-codec-json:${V.canton}"
      def proto  = mvn"com.daml::transcode-codec-proto-scala:${V.canton}"
      def daml   = mvn"com.daml::transcode-daml-lf:${V.canton}"
    }

    object zio {
      val zio           = mvn"dev.zio::zio:${V.zio}"
      val streams       = mvn"dev.zio::zio-streams:${V.zio}"
      val http          = mvn"dev.zio::zio-http:${V.zioHttp}".excludeOrg("io.netty")
      val jdbc          = mvn"dev.zio::zio-jdbc:0.1.2"
      val opentelemetry = mvn"dev.zio::zio-opentelemetry:3.1.18"
      val process       = mvn"dev.zio::zio-process:0.8.0"

      object config {
        val core     = mvn"dev.zio::zio-config:${V.zioConfig}"
        val typesafe = mvn"dev.zio::zio-config-typesafe:${V.zioConfig}" // HOCON config support
        val magnolia = mvn"dev.zio::zio-config-magnolia:${V.zioConfig}" // automatic derivation
      }

      object logging {
        val logging     = mvn"dev.zio::zio-logging:${V.zioLogging}"
        val slf4jBridge = mvn"dev.zio::zio-logging-slf4j2-bridge:${V.zioLogging}"
      }

      object metrics {
        val connectors          = mvn"dev.zio::zio-metrics-connectors:${V.zioMetricsConnectors}"
        val micrometerConnector = mvn"dev.zio::zio-metrics-connectors-micrometer:${V.zioMetricsConnectors}"
      }

      object test {
        val test     = mvn"dev.zio::zio-test:${V.zio}"
        val sbt      = mvn"dev.zio::zio-test-sbt:${V.zio}"
        val magnolia = mvn"dev.zio::zio-test-magnolia:${V.zio}"
        val http     = mvn"dev.zio::zio-http-testkit:${V.zioHttp}".excludeOrg("io.netty")
        val mock     = mvn"dev.zio::zio-mock:${V.zioMock}"
      }
    }

    object sttp {
      val zio    = mvn"com.softwaremill.sttp.client4::zio:${V.sttpClient}"
      val okhttp = mvn"com.softwaremill.sttp.client4::okhttp-backend:${V.sttpClient}"
        .excludeOrg("org.jetbrains.kotlin")
    }

    val kotlinStdLib = mvn"org.jetbrains.kotlin:kotlin-stdlib:${V.kotlin}"

    val sbtTestInterface = mvn"org.scala-sbt:test-interface:1.0"

    object jdbc {
      val postgres = mvn"org.postgresql:postgresql:42.7.15"
    }

    object bouncyCastle {
      val prov = mvn"org.bouncycastle:bcprov-jdk18on:${V.bouncyCastle}"
      val pkix = mvn"org.bouncycastle:bcpkix-jdk18on:${V.bouncyCastle}"
    }

    val wartRemover = mvn"org.wartremover::wartremover:3.2.0"

    object flyway {
      val core           = mvn"org.flywaydb:flyway-core:${V.flyway}".excludeOrg("tools.jackson.core")
      val driverPostgres =
        mvn"org.flywaydb:flyway-database-postgresql:${V.flyway}".excludeOrg("tools.jackson.core")
    }

    val classgraph = mvn"io.github.classgraph:classgraph:4.8.174"

    object commons {
      val text  = mvn"org.apache.commons:commons-text:1.15.0"
      val lang3 = mvn"org.apache.commons:commons-lang3:3.18.0"
    }

    object openTelemetry {
      val api = mvn"io.opentelemetry:opentelemetry-api:1.62.0"
    }

    object metrics {
      // Keep in sync with the version shipped with `zio-metrics-connectors-micrometer`
      val micrometerCore = mvn"io.micrometer:micrometer-core:1.17.1"
    }

    val azureIdentity = mvn"com.azure:azure-identity:1.19.0"
      .excludeOrg("io.netty")
      .excludeOrg("io.projectreactor.netty")
    val azureIdentityExtensions = mvn"com.azure:azure-identity-extensions:1.3.1"
      .excludeOrg("io.netty")
      .excludeOrg("io.projectreactor.netty")
  }
}
