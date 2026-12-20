# Build from source

Vellum builds with Maven. The libraries, server and tests need **Java 17 or later**. The Eclipse workbench and
the SDK's p2 repository build under Tycho and need a **JDK 21** toolchain. The browser tier is npm, with
**Node 20**. Dependencies come from Maven Central, npm and, for the workbench, Eclipse's p2 sites: there is nothing
to install by hand and no token to set.

## Once, on a fresh checkout

```bash
tools/setup.sh      # points git at the repository's hooks; safe to re-run
```

The hook it enables refuses a commit that breaks a falsification-manifest anchor, a check the build also runs,
but only minutes later.

## Build and test

=== "Libraries and server"

    ```bash
    mvn test                                  # compile and run the test suite
    mvn package                               # build every module's jar
    mvn -pl repository-dist -am package       # add the runnable server distribution (tar.gz)
    ```

    Only working on the server, client or tests? `mvn -pl repository-integration-tests -am test` builds and runs
    just that closure.

=== "Whole product (Tycho)"

    ```bash
    mvn -Ptycho clean verify                  # one reactor: libraries, workbench, SDK p2 repository
    ```

    The workbench's UI tests need a display, so on a headless machine run it under `xvfb-run -a`. The SDK's p2
    site lands in `repository-rcp/com.vellum.sdk.repository/target/repository/`.

=== "Browser tier"

    ```bash
    npm --prefix vellum-client-web install
    npm --prefix vellum-client-web run build  # tsc → dist/: the offline engine, sync, realtime, codecs
    npm --prefix vellum-client-web test       # vitest
    ```

    The adapters (`@emf-vellum/react`, `@emf-vellum/svelte`, `@emf-vellum/vue`) link `@emf-vellum/client` through its `dist/`,
    so build it first.

!!! warning "A stale build output is refused, not graded"

    Several checks run against something built earlier: the transpiled engine bundle, the server distribution,
    each adapter's `dist/`. If one is older than its sources, those checks refuse to run and name the command
    that rebuilds it. Run that command. Don't set `VELLUM_SKIP_FRESHNESS`: a green result against a stale build
    describes code that is not in the tree.

## Run what CI runs

The gate is six workflows. The runner reads their checks from the workflow files, so it never drifts from CI:

```bash
node vellum-client-web/run-ci-tiers.mjs --list                    # what would run, and what this machine lacks
node vellum-client-web/run-ci-tiers.mjs --all                     # every check
node vellum-client-web/run-ci-tiers.mjs --workflow=workbench    # one job of ci.yml
```

A check is skipped only when a probe finds the machine lacks what it needs, such as a reachable PostgreSQL, so
read the summary's count: it says what ran.

Next: [share a model and sync it](../guides/share-and-sync.md).
