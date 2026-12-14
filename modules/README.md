# Participant Query Store (PQS)

## Connectivity test

Test dev loop is working properly:

```text
mill experiments.connectivity.testConnection
```

This will deploy `experiments/ping-pong` dar into local sandbox server and run `experiments/connectivity` application against it.

## Start/stop daml sandbox in a daml module

To start a sandbox with daml package deployed:

```text
mill experiments.ping-pong.start
```

To execute an init-script:
```text
mill experiments.ping-pong.run "PingPong:setup"
```

To stop sandbox:
```text
mill experiments.ping-pong.stop
```

To run sandbox in a watch mode, i.e. when package is redeployed on source changes automatically:
```text
mill -w experiments.ping-pong.run "PingPong:setup"
```

## Scalafmt

Check and reformat:

```text
mill mill.scalalib.scalafmt.ScalafmtModule/checkFormatAll
mill mill.scalalib.scalafmt.ScalafmtModule/reformatAll
```

## Functional tests

Functional tests run against the whole environment (canton, postgres, PQS) running in docker containers, JVM test does this job roughly:

1. Start canton in docker (+ another container with postgres as a backing store)
2. Start postgres for PQS
3. Start PQS with options specific to the test
4. Analyse PQS output and/or query postgres to verify results

Before starting the tests, a docker image with PQS is built. The tests are ran against:
 - a just built PQS image
 - canton, postgres -- specified either by 
   - the daml and Canton versions defined in object `V` in `mill-build/src/millbuild/package.scala`, and `forkEnv` function in `build.mill`
   - or by the environment variables
     - `PQS_POSTGRESVERSION`
     - `PQS_DAMLSDKVERSION`
     - `PQS_CANTONVERSION`
     - `PQS_CANTONPROTOCOLVERSION`
     - `PQS_DAMLLFTARGET`
   - It should be also possible to select version using commandline options, but it is not used anywhere. Parsing env vars/commandline options is generated using zio-config-magnolia: https://zio.dev/zio-config/
   
The tests use custom test runner FTFramework. This test runner splits tests into groups that use the same environment (`def shared` in test class). For each group
 - test environment is set up once,
 - all the tests from the group are run on this environment.
 
Tests are run in parallel, there are two parameters:
 - `PQS_FT_POOLS` -- a number of groups (as defined above) of the tests that are ran concurrently,
 - `PQS_FT_LANES` -- a number of tests that are run in parallel within a group.
 
It looks like the initial idea was that number of pools controls the memory usage as most tests set up some docker containers within the shared context.
The number of lanes intended to control CPU usage without much impact on memory. 
This is not true though, as there are tests that set up ad-hoc docker containers within run, so increasing number of lanes may exhaust memory as well.

To specify those parameters for the tests

- `PQS_FT_POOLS=2 PQS_FT_LANES=4 mill pqs.functest.testForked`
- `PQS_FT_POOLS=2 PQS_FT_LANES=4 mill pqs.functest.testOnly com.digitalasset.pqs.features.filtering.ContractFilteringSpec`

The defaults are computed from Docker's CPUs and memory. See [utils/func-test/src/com/digitalasset/pqs/functest/sbt/FTSpec.scala](utils/func-test/src/com/digitalasset/pqs/functest/sbt/FTSpec.scala).

### Debugging Functional Tests FAQ

#### Q: How do I inspect the temp directory?

Set the `PQS_FT_KEEP_TEMP=true` env var before running tests. This prevents the temp directory from being deleted after the test run, allowing you to inspect its contents.

#### Q: How do I enable Canton logging for functional tests?

By default, functional tests do not output Canton container logs.
Set `PQS_FT_CANTON_LOG=true` to enable Canton log output in the console.

#### Q: How do I see the logs of tests that pass?

By default, a test's logs are buffered and printed only if it fails.
Set `PQS_FT_SHOW_LOGS=true` to print them as they happen.
This is the default when a single spec runs, e.g. with `testOnly`.

#### Q: How do I observe the full gRPC error messages within a ZIO layer?

```shell
val layer: ZIO.ZLayer = ???

layer.tapError {
  case exn: io.grpc.StatusException =>
    ZIO.succeed(println(s"StatusException: $exn [${exn.getTrailers()}]"))
    
  case exn =>
    ZIO.succeed(println(s"Unknown: $exn"))
}
```
This code will console log the base64 encoded bytes for the full protobuf error message. A base64 decode allows the error
message string based details to be observed.

### Compatibility test matrix

In `modules/compatibility` there are scripts to run a series of functional tests against different versions of canton, defined in `compatibility/parameters.csv`. This script is runned in CI.

