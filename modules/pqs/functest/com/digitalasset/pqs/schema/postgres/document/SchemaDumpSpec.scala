// Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package com.digitalasset.pqs.schema.postgres.document

import com.digitalasset.pqs.services.daml.DamlSdk.onlyPostgresVersion
import com.digitalasset.pqs.{Dars, SharedLedgerAndPostgresTest}
import com.digitalasset.pqs.services.daml.{DamlSdk, Party}
import com.digitalasset.pqs.services.postgres.Postgres
import com.digitalasset.pqs.services.pqs.Pqs
import zio.ZIO
import zio.test.*

import scala.language.implicitConversions

/** The purpose of this test is to generate and keep up-to-date a SQL dump mirroring how would a fresh PQS database look
  * like after all Flyway migrations are applied to it. The SQL dump can then be inspected for eased development or
  * debugging purposes.
  *
  * To ensure the SQL dump is kept up to date, this test compares the current SQL dump against the checked-in snapshot
  * at `modules/postgres/document/resources/db/schema-dump.sql`. The test fails if the snapshot has drifted out of sync
  * with the migrations.
  *
  * Whenever changes are effected to the SQL migrations in `postgres/document/resources/db/migration` , the reference
  * SQL dump must be regenerated, by setting the `REGENERATE_SCHEMA_DUMP` env var when running this spec:
  * {{{
  * REGENERATE_SCHEMA_DUMP=true mill pqs.functest.testOnly com.digitalasset.pqs.schema.postgres.document.SchemaDumpSpec
  * }}}
  */
object SchemaDumpSpec extends SharedLedgerAndPostgresTest:
  private val alice = Party("Alice")

  // Mill forks test JVMs with a sandboxed working directory, so `os.pwd` does *not* point at the repo checkout.
  // Mill sets `MILL_WORKSPACE_ROOT` on forked processes precisely to work around this; fall back to `os.pwd` when
  // running outside of Mill (e.g. directly from an IDE).
  private val workspaceRoot = sys.env.get("MILL_WORKSPACE_ROOT").fold(os.pwd)(os.Path(_))
  private val target     = workspaceRoot / "modules" / "postgres" / "document" / "resources" / "db" / "schema-dump.sql"
  private val regenerate = sys.env.get("REGENERATE_SCHEMA_DUMP").flatMap(_.toBooleanOption).exists(identity)

  private val staleMessage =
    s"The reference SQL dump ($target) is stale: regenerate it with `REGENERATE_SCHEMA_DUMP=true mill pqs.functest.testOnly " +
      s"${getClass.getName}` and commit it"

  // We need to drop the copyright header of the checked-in schema before comparing the schema dumps
  private val copyrightHeaderRegex = """-- Copyright \(c\) \d{4} [^\n]*\n-- SPDX-License-Identifier: [^\n]*\n\n""".r

  def spec = suite("SchemaDumpSpec")(
    funcTest(s"$target matches the schema produced by the current Flyway migrations"):
      Given:
        DamlSdk.parties(alice) ++ Postgres.database ++ DamlSdk.deploy(Dars.pingPong)
      When:
        // Running the pipeline once triggers PQS's normal schema auto-apply (Flyway migrate + mappings)
        // against a brand-new, empty database.
        Pqs.runPipeline("--pipeline-ledger-stop=Latest", "--retry-counter-attempts=0")
      Then:
        if regenerate then
          for
            exists    <- ZIO.attemptBlocking(os.exists(target))
            checkedIn <- ZIO.attemptBlocking(if exists then os.read(target) else "")
            content   <- Postgres.dumpSchema
            header = copyrightHeaderRegex.findFirstIn(checkedIn).getOrElse("")
            _ <- ZIO.attemptBlocking(os.write.over(target, header + content, createFolders = true))
          yield assertCompletes
        else
          for
            current   <- Postgres.dumpSchema
            exists    <- ZIO.attemptBlocking(os.exists(target))
            checkedIn <- ZIO.attemptBlocking(if exists then os.read(target) else "")
          yield assertTrue(exists) && (assert(current)(
            Assertion.equalTo(copyrightHeaderRegex.replaceFirstIn(checkedIn, ""))
          ) ?? staleMessage)
  ) @@ {
    // Only run the test against the PG version the schema is generated with (for convenience, the default Postgres version in the build.mill)
    // to ensure determinism in comparison of with the checked-in schema dump.
    //
    // NOTE: Update this range when the default Postgres version in the build.mill changes
    onlyPostgresVersion(
      ">=17.0 <18.0.0"
    )
  }
