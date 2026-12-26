# Working conventions

Things that cost time to re-derive. Not a style guide — each line below is here because getting it wrong
has already produced a wrong result or a wasted run.

## A container you have not used before

**Compare `HEAD` against the remote before anything else.** A fresh clone has three times come up behind the
branch head — by nine commits, by one, and by **seventeen** — and the nine-commit case was only noticed because
the head did not match what had just been pushed. One commit behind looks like nothing. `git fetch && git
rev-parse HEAD origin/<branch>` costs a second and is the only thing that makes any later result about the tree
you think you are testing.

**The instruction file you were handed is part of the clone.** A stale `CLAUDE.md` describes a stale project: the
nine-commit clone's copy had no `mvn -Pbump` section and still led with the `versions:set` trap, so following it
would have walked into a trap this file had already removed. If `HEAD` was behind, re-read this file after
fast-forwarding.

That was written as a prediction and the seventeen-commit clone confirmed it, three ways at once. Its copy of
the provisioning block below named *svelte and vue* and no react build — the omission the dist guard was added
to catch, so following it would have reproduced the bug the current text exists to prevent. Its Timing section
still carried a span claim a later run had withdrawn, in a run that then made a per-class observation. And it
had no dist-guard section at all, so its reader would have concluded that decision was still open. **The
container was fine; what it handed over was a month old.**

**Then provision, or the sweep reports the container and not the code.** Each line below produced failures that
read exactly like a defect:

```
mvn -B -ntp install -DskipTests                      # ~/.m2 + every module's target/classes
mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore clean package -DskipTests
mvn -pl repository-dist -am package -DskipTests       # the SERVER dist — a second freshness guard
npm --prefix vellum-client-web/e2e ci                # NOT vellum-client-web — see below
for p in client react svelte vue testkit sapwood; do npm --prefix vellum-$p-web run build; done   # in THAT order
```

- **No `~/.m2/toolchains.xml`** → both Tycho tiers fail at 10–80 s with `No toolchain found for type jdk`. The
  repo ships none because `actions/setup-java@v4` writes one; a hand-built container gets nothing. Write it by
  hand for jdk 21 at `$JAVA_HOME`. **A Tycho tier dying inside that band is not always this — read the log.**
  One sweep lost both tiers at 10.0 s and 6.8 s with a correct `toolchains.xml` already in place, written two
  days earlier; the cause was the jar guard below, and the band is what made the wrong diagnosis look settled.
- **A `repository-core` (or `-client`, `-server`, `-clientkit`, `-clientkit-emf`, …) jar older than its sources in
  `~/.m2`** → the **partial** workbench build (`-Ptycho -f repository-rcp/pom.xml`, which is what the `workbench` job
  runs after its install) refuses in seconds. This is a **fourth** freshness guard, now in
  `repository-rcp/workbench-sdk-jars`: an `<uptodate>` of each module's sources against the jar Maven *resolved*,
  plus a check that the jar is a bundle. **From the root it cannot fire** — `mvn -Ptycho clean verify` puts those
  modules in the reactor and the bundles take them from there (`pomDependencies=consider`), so the one-command build
  needs no install at all. The partial build still reads `~/.m2`, and `mvn -B -ntp install -DskipTests`, the first
  provisioning line above, is still its remedy. (Until the commit that added `workbench-sdk-jars` this was
  `require-fresh-vellum-jars` in the aggregator, and every workbench build read `~/.m2` through the target
  definition.)

  **`staleArtifacts([])` does not cover it.** That pre-flight returned `[]` in the same minute this guard
  refused: it knows the engine bundle, the server dist and the `file:`-linked JS dists, and nothing about
  `~/.m2`. So the cheap check is two commands, not one — `staleArtifacts` for the three build outputs and an
  `install` for the jars — and an inject-and-revert round in any of those modules owes the `install` as
  well as the dist rebuild, for the same `cp`-updates-mtimes reason recorded below.
- **`playwright` missing** → eight browser tiers fail in under a second. `vellum-client-web/e2e` has its **own**
  `package.json` and is the one that declares playwright; installing in the parent directory succeeds and fixes
  nothing. Never run `playwright install` — the browsers are already at `/opt/pw-browsers`.
- **…and the browser's path inside `/opt/pw-browsers` is not stable across images.** An image bump renamed
  `chromium_headless_shell-*/chrome-linux/headless_shell` to
  `chrome-headless-shell-linux64/chrome-headless-shell` and moved the build from 1234 to 1243. All fifteen
  browser tiers then died in four to seven seconds with `executable doesn't exist at …/chromium-1234/…` — a
  path **nobody configured**: the harness's own lookup failed `existsSync` and fell through to
  `chromium.executablePath()`, which names the build the installed Playwright expects. Two numbers in one
  message, and the message puts neither beside the other. The harness now searches for the binary instead of
  naming its path, so this should not recur; if it does, `ls /opt/pw-browsers/*/` is the whole diagnosis and
  `node -e 'import("./vellum-client-web/e2e/harness.mjs").then(h=>console.log(h.resolveHeadlessShell()))'`
  is the check. **Nothing in that chain is a defect in the code under test.**
- **Postgres up is not Postgres ready.** Eight entries record the cluster down on arrival with a stale pid
  file, and `pg_ctlcluster 16 main start` is the fix for that one. A ninth container had the cluster
  **already running** and the tier still failed — `FATAL: password authentication failed for user "vellum"`,
  because the role and database were absent from that data directory. So check both, and they are one command
  each:

  ```
  pg_isready -h 127.0.0.1 -p 5432 || pg_ctlcluster 16 main start
  PGPASSWORD=vellum psql -h 127.0.0.1 -U vellum -d vellum -tAc 'select 1' \
    || { su postgres -c "psql -c \"CREATE ROLE vellum LOGIN PASSWORD 'vellum' SUPERUSER\""; \
         su postgres -c 'psql -c "CREATE DATABASE vellum OWNER vellum"'; }
  ```

  The credentials are `ci.yml`'s `postgres` job's (`vellum`/`vellum`/`vellum`); the runner supplies a matching default
  URL, so nothing needs exporting by hand. And `--list`'s skip count does **not** catch this one: the port
  probe passes, which is the ci-tiers comment's own warning that a probe and an in-process gate check
  different things.

  **It is not only an arrival condition — the cluster is killed mid-session, so run the two commands
  immediately before the Postgres work and not once per container.** Checked rather than assumed: a session
  that started Postgres for a sweep found it refusing connections an hour later, and
  `/var/log/postgresql/postgresql-16-main.log` has **no shutdown record at all** — the next line after the
  last checkpoint is the restart saying *"database system was interrupted; last known up at …"* and *"was not
  properly shut down"*. So the process is being reaped, and the stale pid file these entries keep mentioning is
  the *symptom* of that, not a cause. A pre-flight check at the top of a session is worth nothing to a tier
  that runs forty minutes later.

  (That sentence first read "every one of these **nine** entries", which conflated the eight down-on-arrival
  containers with the ninth that was *already running* — two different tallies, and the second not about pid
  files at all. Written into a paragraph whose own subject is a count, in a file that warns three times
  against hand-maintained ones. The fix is to carry no number, because nothing here needs one.)

  **And by hand the classes need `-Ppostgres-it`, not just the variable.** Without the profile the driver is
  off the test classpath and all of them fail in the constructor with
  `SchemaMigrationException … No suitable driver found for jdbc:postgresql://…` — which reads like a schema or
  server problem and is neither. `docs/design/verification-map.md` already documents this exact failure; it
  cost a run anyway, because nobody reads the map before a command they think they know.
- **A `dist/` unbuilt** → its consumers fail on `Cannot find module '@emf-vellum/svelte'`. The adapters' own
  typecheck and test pass regardless, because only their *consumers* need the built output. Built, not only
  installed — and the five builds are ordered, because each links the one before it.
- **…and a STALE dist, which used to be the trap the other guards did not have.** Every package above depends
  on `@emf-vellum/client` as `file:../vellum-client-web` and resolves it through `dist`, so **any change under
  `vellum-client-web/src` leaves every dist downstream of it describing the previous version**. There was only
  the *missing*-build failure above, which is loud; a stale-but-present dist let every check that reads one pass
  against yesterday's client and say nothing. **There is now a third freshness guard** and it refuses them,
  naming the source file that aged each dist and the one command that fixes it, deepest dependency first:

  ```
  STALE: @emf-vellum/react's dist is older than its sources
         newer: vellum-client-web/src/endpoint.ts
         rebuild: npm --prefix vellum-react-web run build
  ```

  It covers every check whose working directory links a package by `file:` (sixteen npm tiers), the five
  `run-spa-*` tiers, and the starter-template verify. Derived from the `file:` specs, not listed, so a new
  adapter or example app is covered by existing. Two things about it are worth knowing. It checks what a
  package **links**, never the dist that package builds for itself — otherwise `vellum-client-web`'s own two
  tiers and the `run-spa-*` tiers, which rebuild what they read, would refuse on an edit they handle
  correctly. And staleness **propagates along the links**: one touch of a client source ages the client's dist
  and every adapter's, which is both what CI produces by construction and why one refusal lists every rebuild
  instead of surfacing them a container round at a time.

  It found a real one on its first run: `vellum-react-web/dist` was a month behind, because the provisioning
  line here said *svelte and vue* and no more, and `vellum-example-spa`'s two checks had been green against it
  throughout. Do not set `VELLUM_SKIP_FRESHNESS=1`, for the reason the engine-bundle section gives.
- **A stale `repository-dist`** → **every browser tier that reads the server dist** refuses in under a second
  with `STALE: the server dist is older than its sources`, naming the file that aged it. That was **fourteen**
  when this line was written and **fifteen** at the sweep that found the paragraph below; the number is
  whatever the `browser` job currently holds minus the one tier that builds what it reads, so don't maintain it —
  this is the fourth hand-maintained count on this branch to go stale, after the 51 checks, the `it/torture/`
  files and the typed Windows line. This is a **second** freshness guard, separate from the engine bundle's,
  and it bites a different change: the bundle guard watches `repository-core`/`repository-client`, this one
  watches whatever the server dist is built from — so editing `repository-server` leaves the bundle fresh and
  the dist stale. A screen of red tiers over one edited Java file reads exactly like a defect in that file.
  `mvn -pl repository-dist -am package -DskipTests`, and **never** `VELLUM_SKIP_FRESHNESS=1`, for the reason
  the engine-bundle section gives.

  **And it fires after a falsification cycle even when the tree is byte-identical to the commit, because
  reverting by `cp` updates mtimes.** This cost a full 16-minute sweep: today's injections were reverted from
  backups, `git status` on `src/main` was empty, and fifteen browser tiers refused naming
  `VersioningEngine.java` — a file whose content had not changed at all. The guard compares timestamps and
  cannot tell a content revert from an edit, which is correct and is not going to change. **So rebuild the
  dist after any inject-and-revert round, before any sweep.** Two further things about that run are worth
  knowing: the condition **repaired itself mid-sweep**, because the `java` job's `verify` tier at position 48
  rebuilds the reactor while the browser tiers refuse at positions 9–24 — so one sweep held both states, and
  the refusals were accurate when they happened. And the cheap check beforehand is
  `node -e 'import("./vellum-client-web/e2e/harness.mjs").then(h=>console.log(h.staleArtifacts([])))'`, which
  prints `[]` when all three surfaces are fresh — an **empty array**, not `null`, which is what the function's
  own javadoc promises and what every run of it has printed. This line said `null` for as long as it has
  existed, and a reader who takes it literally reads a fresh tree as a check that did not run.

- **A server dist holding two versions of one jar** → the same guard, `holds more than one version of a jar`. The launchers
  run `lib/*`, whose order the file system decides, and packaging used to add to `lib/` without clearing it. A checkout
  that had seen seven releases held seven servers, and **its browser tiers ran 1.1.2 with a 1.3.0 core** while every date
  was in order and every sweep was green. Packaging clears it now, so the rebuild above is the remedy. GitHub's runners
  start clean and were never affected. **What a local sweep's browser tiers say about the server between 2026-12-20 and
  2026-12-25 is therefore worth nothing**; the pull requests' own runs are what covered it.

## Stale compiled output is a guard now, not a thing to remember

**`DisplayThreadTransportCallsTest` and `SerialVersionUidPinnedTest` refuse before grading anything if a
module's `target/classes` is older than its `src`.** `CompiledOutput.requireFresh` is the check; it names the
module, the offending file and the two rebuild commands. That replaces the rule this file used to state three
separate times and expect a reader to carry.

It exists because the prose version failed on somebody else's machine. A full-reactor `mvn test` graded
month-old workbench bytecode and reported **49 unacknowledged entry points**, naming handlers the inventory
itself records as gone. The reactor summary was the diagnosis: `repository-rcp` is declared **after**
`repository-integration-tests` in the root POM, and the workbench is Tycho-only, so a default-reactor run
reached those scans with whatever the last `-Ptycho verify` left behind.

**The scans that read workbench bytecode no longer run in the default build.** The guard turned a wrong answer
into a refusal, and a Windows checkout then refused eleven times on a plain `mvn install` — correct, and still a
build whose right use depended on knowing the order of two others. `DisplayThreadTransportCallsTest`,
`SessionListenerCallbacksMarshalTest` and the bundles' half of the ghost and missing-auxiliary checks now live in
`repository-rcp/workbench-scan-tests`, the **last** module of the Tycho reactor, after the bundles they read.
So `mvn clean install` checks only what it builds, and **`mvn -Ptycho clean verify` at the root builds and checks
everything in one reactor**, the workbench and its scans last. On their own, after a Tycho compile:
`mvn -Ptycho -f repository-rcp/pom.xml verify -pl workbench-scan-tests`, about nine seconds.

**The guard is narrower than its name.** It compares a module's classes against *its own* sources, so it does
**not** catch a module that is stale relative to a **dependency's** sources. That is a real and separate
failure, measured: changing a signature in `com.vellum.workbench.ui` compiled clean and then failed two tests
with `NoSuchMethodError`, because ECJ had not recompiled `com.vellum.workbench.tests`, whose own sources had
not changed. **After changing any signature a dependent bundle uses, build the workbench with `clean verify`,
not `verify`.**

## Running the checks

**CI is one gate workflow, `.github/workflows/ci.yml`, with seven jobs** (`java`, `postgres`, `checks`,
`workbench`, `windows`, `web`, `browser`), since 2026-12-18; `release`, `central`, `docs-pages`,
`desktop-installers` and `flake-hunt` run on demand and are not gates. It runs on every pull request, every push to
`main`, release tags and by hand. Until then the gate was **6 workflows**, and everything below that names
`supply-chain`, `rcp-resolve`, `browser-e2e`, `web-ci`, `transpiled-engine`, `starter-template` or `windows-build`
means the job it became: `java`/`postgres`/`checks`, `workbench`, `browser`, `web`, `browser`, `browser`,
`windows`. That consolidation replaced checks rather than adding any, so the count below did not move.

The number of checks in the gate is whatever `--list` says — **67 at the commit that added the operator-console browser tier**, from 66 at the commit that added the model-upgrade browser tier, from 65 at the commit that added the npm rehearsal, from 64 at the commit that added the `@emf-vellum/engine` package's tests, from 63 at the commit that added the Sapwood example's three checks, from 60, which
this paragraph had not caught up with (it still said 59), from 59 at the commit that added the testkit's real-engine suite to `browser-e2e`, from 58 at
the commit that removed the in-place merge and its two off-switch runs, from 60
at the commit that added the merge-overlay runs to `supply-chain` and `rcp-resolve`, from 58 at the commit that added
the project-settings browser tier to `browser-e2e`, from 57 at the commit that added
the docs site's build to `supply-chain`, from 56 at the
commit that gave `repository-rcp/emf-codegen` its own job in `rcp-resolve`, from 55 at the commit that made live models the default and added their off-switch run to it, from 54 at the commit that added `DisplayThreadTransportCallsTest` to it, from 53, from 52 at
`6a5c2490`, from 51, from 50 for most of this branch's life. Do not maintain a
list of them by hand; it was wrong in both directions when it was hand-maintained. Treat the 67 as a dated
observation and `--list` as the authority, for the same reason the torture totals below are dated: this
paragraph said 50 while the tree held 51, because a tier was added (`run-parity-conformance.mjs`, in `8d9fe69`)
and the sentence warning against hand-maintained lists was itself a hand-maintained count. **It then did it
again, smaller and faster:** the commit that added `run-declaration.mjs` moved the headline to 52 and left
"treat the 51" standing two lines below, so for one commit this paragraph disagreed with itself about its own
subject. Change both halves or neither. The 53rd was `run-cors-exposure.mjs` and the 54th is a Maven tier
rather than an `.mjs` runner — `DisplayThreadTransportCallsTest`, added to `rcp-resolve` because the workbench
bytecode it reads exists only after that workflow's Tycho compile; both halves moved with each. That tier now
runs the whole `workbench-scan-tests` module with `-pl` instead of one class with `-Dtest`, which replaced a check
rather than adding one, so neither half moved. The 55th is a
second run of the workbench suite with `-Dvellum.structuredSpaces=false`, the switch kept when live models became the
default, because a switch nothing runs stops working. The 56th is the codegen module's tests, the first tier for a
module that is in no reactor: standalone by design, so until then its guards on the Vellum templates ran only by hand.
The 57th is `docs-site/build.py`, the docs site built strict and then built again with each fault its guards exist
for injected, in a job of its own in `supply-chain` rather than a seventh workflow. It needs PyPI on its first run,
for the MkDocs it provisions under `~/.cache/vellum`, and nothing after. Both halves moved. The 58th is
`run-project-settings.mjs`, the reserved settings model in a real browser against the live server, a step in
`browser-e2e` beside the live loop it is shaped like. Both halves moved again. The 59th and 60th came in one commit:
the merging classes of the integration module, and the whole workbench suite, each run again with
`-Dvellum.mergeOverlay=true`, the switch that put the client's merge on a neutral overlay while it was proven — for
the 55th's reason, and with the 55th's catch: the workbench's test JVM receives a `-D` only if its pom forwards it.
Both halves moved. When the overlay became the default the two runs turned into its off-switch's,
`-Dvellum.mergeOverlay=false`, which replaced two checks rather than adding any, so neither half moved. When the
in-place merge was removed the switch went with it, and so did both runs: the first time this count went down, and
both halves moved. The 59th is `run-testkit-engine.mjs`: the testkit's
engine-backed vitest suite, run by a small runner so it has a published count like every other tier in `browser-e2e`,
which is the only workflow with both the Maven-built engine bundle and the npm-installed testkit. Both halves moved. The
61st, 62nd and 63rd are the Sapwood example's (`vellum-example-sapwood`, ADR 0022 phase 5): its typecheck and its tests in
the `web` job, and `run-spa-sapwood.mjs` in `browser`, two Chromium clients editing one project as a Sapwood model. The
paragraph had stood at 59 while `--list` said 60, one more count here gone stale; the 60th was not traced. Both
halves moved. The 64th is `@emf-vellum/engine`'s own tests in the `web` job: the package that carries the engine's bundles and
its Vite plugin, which the example apps and the templates import instead of each holding a copy. Both halves moved. The 65th is
`tools/npm-rehearsal.mjs` in the `browser` job: every publishable package packed and installed from its tarball into an
empty project, imported, typechecked, the engine run, and a starter app built from the tarballs. Both halves moved. The 66th is `run-model-upgrade.mjs` in the
`browser` job: the live server upgrades two projects under browser workspaces. Both halves moved. The 67th is `run-operator-console.mjs` in the `browser` job: the admin web page closing a project and running a model upgrade. Both halves moved. The
anchor is a commit reference rather than a hash because the count changes *in* the commit that adds a
tier, so a hash written here would always name the state before the change it describes. The workflow count is the stable half
— a new *workflow* is a change to what the gate is, a new check inside one is Tuesday.

The runner derives the list from the workflow YAML:

```
node vellum-client-web/run-ci-tiers.mjs --list
node vellum-client-web/run-ci-tiers.mjs --all
node vellum-client-web/run-ci-tiers.mjs --workflow=browser    # one job of ci.yml
```

A check is skipped only when a **probe** says the machine lacks what it needs — a TCP connect, not a flag
read and not an inference about the environment. Three checks were once skipped by reasoning about the
machine and two of the three were wrong. The flag says what a check wants; only a probe says whether this
machine has it.

**So `--all`'s summary line counts what RAN, not what exists, and provisioning moves the denominator.**
Measured in one sitting: `--list` before starting Postgres said *"54 checks across 6 workflows; 1 skipped"*,
and after `pg_ctlcluster 16 main start` said **0 skipped** — the probe is live, which is the paragraph above
confirming itself from a direction nobody had written down. A sweep run before provisioning would have
printed `all 53 check(s) pass` with the Postgres tier never running, and "all pass" is exactly what a reader
takes away. **Provision first, then sweep, and read the count.**

## The gated torture tiers

Not part of `--all`, so the sweep never covers them. **Seven** gated test classes, about fifteen minutes:

```
mvn -B -ntp install -DskipTests          # first, and not optional — see below
mvn -pl repository-integration-tests -am test -Dvellum.torture=true
```

**The install is the part that bites.** The documented command on its own builds fourteen modules, and
`repository-integration-tests` also holds the `it.build` scans that read compiled output across the *whole*
reactor. With a partial build `SerialVersionUidPinnedTest` fails — correctly — on its own floor: *"only 12
modules have compiled output; this reactor has more, so the scan is looking in the wrong place and its clean
result means nothing."* A second assertion fails with it, because a narrower classpath makes an acknowledged
unresolvable supertype resolve.

It passes in a container where some earlier full build left `target/classes` behind, and fails in a fresh one,
which makes a red here easy to misread as a torture failure. It is not: no torture test runs before `it.build`
fails. Check the module count against the reactor's before believing either verdict.

**The run is confirmed real by its skip count, not by its exit code.** The invariant is the *difference*: the
flag turns exactly **18** skips into runs, because there are exactly 18 `@EnabledIfSystemProperty(named =
"vellum.torture")` methods in the tree. Equal skip counts mean the gate did not open, whatever the totals are.

Measured at `799122a`: **1300 tests / 38 skipped** with the flag, 1300 / 56 without. **Those absolutes have
since drifted about 15% — a 2026-11-05 run read 1491 / 41 and 1491 / 59 — and the 18 held exactly.** That is
this paragraph working rather than rotting: the totals move whenever anyone adds a test, the delta does not,
and the drift is left in place because refreshing it buys one accurate reading and restarts the clock on a
hand-maintained number. Treat those two as a dated observation and the 18 as the rule — the totals move whenever anyone adds a test, and this paragraph said
`1247 / 33` vs `1247 / 51` for long enough that the documented pair matched neither run. If the absolutes
disagree with what you see, count the annotation (`grep -rc '@EnabledIfSystemProperty(named = "vellum.torture"'
repository-integration-tests/src/test`) and compare the delta instead of trusting the numbers here.

**Count the gate annotation, not the class names.** "How many torture classes" has four plausible answers and
only one of them is the question: **7** gated test classes, **18** gated methods, **44** tests living in those
classes (26 of them ungated), and **13** test classes in the `it.torture` package — the 7 plus six ungated ones
(five `*ConvergenceTest`s and `TortureShrinkerTest`), which is also how many surefire reports that package
produces. A `torture|convergence` grep matches 15 reports, because two more `*ConvergenceTest`s live outside the
package; all seven, and `TortureShrinkerTest`, are **not gated** and run in the ordinary sweep too. Every one of
those proxies has been reported as the answer at least once in this repository's history.

The 13 and the 15 are dated: they are the counts at the commit that added `FineGrainedGateConvergenceTest`. This
paragraph said 11 and 13 until then, and had been wrong since slice 1 of the shared-model work added
`StructuredEmfConvergenceTest` without touching it, which is this file's own warning about hand-maintained counts
coming true one more time. The 7 and the 18 did not move, because neither test is gated; they are the rule, and
the two package counts are an observation. Count before quoting either.

**And `-Dtest='*TortureTest'` does not select them all.** `TortureContentionTest` ends in `ContentionTest`,
so the obvious glob runs **six** of the seven and 38 of the 44 tests — quietly, with a green build. It cost a
second run to notice, on a probe whose whole point was to say which classes reach a changed line. If you are
selecting a subset, name the seven or match `*Torture*Test`, and check the test total against the 44 above.

That 11 was wrong here until a run checked it: this file said "**11** files in `it/torture/` — the 7 plus three
`*TortureRunner`s and `TortureHarness`". The directory holds **25** files (the runners and harness are three of
them, alongside `Backend`, `EditGenerator`, `LogicalScheduler`, `LyingEndpoint` and the rest), so the number was
right and its derivation was not — which is the worse failure in a paragraph whose entire job is to say which
count answers which question. Count it, do not re-derive it from this sentence.

## Changing only documents

Don't run the integration module for a markdown edit. The tests that read `docs/` carry `@Tag("docs")`, and
they are not one package or one module:

```
mvn -o -pl repository-core,repository-clientkit-jsonld,repository-integration-tests test -Dgroups=docs
```

Measured back to back on one container: 122 tests in 40 s against the module's 1245 in 417 s — and the tagged
pass is *not* a subset, because two doc readers live outside `repository-integration-tests`. The tag is
derived, not listed: `DocReadingTestsAreTaggedTest` fails if a test names a `docs/` path without the tag or
carries the tag without naming one. So add the tag when the guard asks for it and never by hand-picking.

It covers documents and nothing else. A commit that touches source still owes the module.

## The `main` branch

**`main` moves only by fast-forward, and only to a commit a full sweep passed on.** Work happens on the
development branch. After `--all` reports every check passing with the count read (see above), fast-forward `main`
to **the commit the sweep ran on**, not to whatever the branch holds by then:

```
grep -q '^all [0-9]* check(s) pass' <sweep-log> \
  && git fetch origin main && git merge-base --is-ancestor origin/main <swept-commit> \
  && git push origin <swept-commit>:refs/heads/main
```

**The first line is the rule, not a nicety.** Without it this command moved `main` to `544b2c03` over a sweep that
reported one failure: the push ran after the sweep *finished*, and a finished sweep is not a passed one. That failure
was a single wait in `run-spa-server-ui.mjs`, which three reruns passed, so the commit was sound. The rule had still
been broken, and it is recorded in the ledger as broken. The summary line is the runner's own verdict: gate the push on it,
every time.

**Review comes before the fast-forward (2026-12-11, by decision; CI on every pull request since 2026-12-12).** Once
the sweep passes, push the branch and open a pull request from it, saying which commit the sweep ran on and its
summary line. Every pull request, draft or not, runs the pull-request workflows: the repository is public, so they
cost no Actions minutes. The sweep still comes first, because it covers more than they do. `main` moves only when the
owner says so, by merging the pull request or by asking for the fast-forward above.

**Then publish the docs from it.** The `docs-pages` workflow publishes `docs-site/` to
https://sdybiec.github.io/Vellum/, on dispatch only and from `main` only, so the site shows only swept commits.
Dispatch it on `main` after each fast-forward. It is dispatch-only by design, unlike `ci.yml`, which runs on every
push to `main`: see the workflow's own header.

A ledger or document commit made after the sweep waits for the next one. That is the rule working: `main` holds
only what a sweep has seen. If the ancestry check fails, `main` has moved some other way. Stop and ask; never force
it. `main` was created at `42a43aaa` and is the default branch.

## Releasing

The gate refuses a tag unless every stated version already says what the tag says, so the **bump commit comes
first** and the tag names it. `java tools/ReleaseGate.java --tag vX.Y.Z` is the check; it lists every surface,
including ones its own docstring does not mention (the JS bundle-directory references, a jar-name fixture in a
test). Believe the list, not the docstring.

**The bump itself is one command, on any OS:**

    mvn -Pbump -Dnewversion=X.Y.Z validate

Cambium's shape, so both projects are bumped the same way. `tycho-versions-plugin` does the 62 structural files
(every pom, 13 `MANIFEST.MF`, 6 `feature.xml`/`.product`) and Ant does the 16 the gate lists and no plugin owns
(this project's own coordinates in the IDE's target definition, the engine-bundle directory in the scripts, the
server jar's name in `ChildProcessLauncherTest`), plus the publishable npm packages' versions and every lockfile
entry that links them, which move in lockstep with Maven since 2026-12-20 (the gate's rule 7 holds every `package.json`
not marked `private` to the Maven version, so a new package missing from the profile's list of names is a bump the
gate refuses). Ant runs inside Maven, so no `sed`, no `sh`, no second `mvn`. It
refuses a missing `-Dnewversion` and a version this project already states, both before anything is rewritten.
Then run the gate: it is the check that the bump was complete, and this is what makes it complete.

Two things about it are worth knowing before editing the profile. The `.target` replacement **skips `emodel` and
`partitioning`** — `com.humanfactor.emf` is not only this project's groupId, and matching by groupId alone (which
is what Cambium does, safely, because there it *is*) silently renumbered both siblings to this project's version.
The round trip caught it: a bump out and back has to leave the tree byte-identical. And **Ant is declared before
the setter**, because two executions in one phase run in declaration order and a refused bump must not have
rewritten 62 files already.

**Writing a jar name or bundle directory anywhere makes that file a release surface, and the gate cannot tell
you so until the version moves.** The gate asks whether every stated version *agrees now*, so a literal joining
one of this project's artifact ids to the current version passes — and breaks at the next release, because the
Ant half rewrites only two patterns: the engine bundle's own directory across `**/*.mjs,**/*.ts,**/*.js`, and
the server jar's name across `**/*.java`. Anything else — a core jar in a `.ts` fixture, a bundle path in a new
script — is a surface nothing maintains. **The only check that sees it is a bump round trip**, and it is cheap:
`mvn -Pbump -Dnewversion=<next> validate`, run the gate, bump back, run the gate again, confirm `git status` is
clean. Two of the four `0.2.3` literals this caught were in **doc comments**, one of them in the sentence
explaining the literal it had just replaced — a scanner's needle has to stay out of the prose about the needle,
which is the note `InvocationInventoryTest` already carries. Prefer `<module>-<version>` placeholders, or a name
that is not one of ours; a surface removed needs no tooling to maintain it. Then rebuild the engine bundle: the
round trip churns 72 poms' mtimes and the bundle guard will refuse on `vellum-engine-mergecore/pom.xml`.

Three things bite in order:

- `mvn versions:set` also rewrites `project.build.outputTimestamp` to the moment it runs. That is a
  reproducible-build input, not a version number. The `bump` profile above does not use `versions:set` at all, so
  this bites only if you bump some other way. Keeping the new value is fine; not noticing is not.
- **Stale artifacts survive a version bump.** Renaming an artifact leaves the old file behind, and
  `mvn clean install` does not reach `repository-rcp` — the Tycho modules are outside the default reactor (a root
  `mvn -Ptycho clean install` does). Clear
  those `target/` directories by hand or `ContainerBuildTest` fails on the *previous* version's jars.
- Rehearse with `workflow_dispatch` (`DRY_RUN`) before tagging. It cannot cover `mvn deploy` or
  `gh release create` — a rehearsal cannot prove a publish without publishing — but it covers everything else.

**Maven Central is a second, separate publish.** After a release, `.github/workflows/central.yml`, dispatched on the
release *tag*, uploads the libraries the root POM's `central` profile does not exclude; `RELEASING.md` has the setup
and a rehearsal that needs no upload. A module added to the reactor is published there unless it is added to that
profile's `excludeArtifacts`, and Central versions can never be withdrawn.

**A tag cannot be pushed from the agent sandbox.** The proxy answers `git push` of a tag with HTTP 403 while
branch pushes work normally, and refuses the REST API's tag endpoint too. So a release from here is a dispatch:
the release workflow, on `main`, with **publish** ticked, creates the tag itself (see `RELEASING.md`). Ask the
owner before starting one, because its deploy cannot be undone. And when any push fails, run
`git push --verbose` immediately: the default output says `send-pack: unexpected disconnect` and never mentions
the 403, which turns a refusal into four pointless retries.

## The transpiled engine bundle

Five parity harnesses, the engine-soak tier and most browser tiers run against a prebuilt bundle. A
freshness guard refuses them when it is older than its sources. Rebuild it:

```
mvn -Pweb-engine-mergecore -pl vellum-engine-mergecore clean package -DskipTests
```

**Never set `VELLUM_SKIP_FRESHNESS=1`.** A green tier against a stale bundle is a result about code that is
not in the tree, which is the entire failure the guard exists for.

The guard scans the whole `repository-core` / `repository-client` source roots, not the narrower transpile
closure the pom declares, so it over-refuses on files that are not transpiled at all. That is deliberate:
the alternative is a second copy of the pom's include/exclude rules in JavaScript, which can drift silently.
Over-refusing costs one ~18-second rebuild.

## Timing

Compare **ratios inside one run**, never absolutes across runs. The machine is not a controlled variable:
a CPU-bound tier once appeared to regress by 1.85× across commits and bisected to no commit at all — the
container had become slower, and every tier dominated by fixed waits had not moved. A tier that doubles
while its neighbours hold is a signal; a tier that doubles while everything doubles is a datacentre.

**And a third case, which looks the most like a finding of the three: check the tier's position in run
order before believing it.** A fresh container pays a cold-start cost once per *kind* of work — the first
node script, the first Chromium launch, the first Maven/p2 resolve — so the first tier of each kind can
more than double while every later tier of that same kind is flat or faster. That is the first reading's
shape exactly (neighbours held) and it is not a signal. One sweep had `run-parity` at 6.6×,
`run-browser-storage` at 2.8× and the first Tycho tier at 1.5×, with the later node, Chromium and Maven
tiers at 0.80, 0.99 and 1.12. The cheap discriminator is the *later sibling of the same kind*, not the
neighbour in the list.

**And a fourth, which is about the control rather than the suspect: "neighbours held" means nothing unless
the neighbours are sensitive to what you are controlling for.** A tier dominated by *fixed waits* holds
through a CPU slowdown — the first reading above says so in passing — so a wait-bound tier is not evidence
the machine is steady, and using one as the control makes the first reading fire on every slow container.
The two biggest torture classes are exactly this trap: `TortureContentionTest` (~211 s) and
`HttpTortureTest` (~176 s) are 44% of that run and barely move whatever happens, and two ledger entries
reasoned from their flatness that a moving total "is the machine" — the right conclusion by an argument
that could not have reached a different one. On the run that caught it, those two sat at 1.01 and 1.02
while every CPU-bound class rose 1.09–1.18 together, and four identical reactor builds across the same day
went 7:19 → 7:23 → 7:59 → 8:11. **The control has to be a tier that would have moved.** Better still,
when the question is whether a *commit* caused it: check whether the rise is largest in the tiers the
change cannot reach. On that run the one class touching the changed code rose least of all the movers.

**A ratio on a sub-second tier is noise wearing a decimal point.** One sweep's most dramatic number was
`check-split-packages.py` at **6.00×** — 0.4 s to 2.4 s, two seconds absolute, on a tier short enough that
whatever else the container was doing dominates it. Read the absolute before the ratio, and ignore both
below a second or so.

**And compute the spread before saying "everything moved".** The same sweep was reported as uniformly
slower from its three slowest tiers; across the 50 tiers it shared with its predecessor the median ratio was
1.07 with **28 slower, 16 flat and 6 faster**, and every large ratio was a first-of-kind tier with a flat or
faster later sibling. Two commands — a per-tier ratio table and a run-order lookup — separate the third
reading from a real regression, and eyeballing the top of the list does not.

**A fifth reading, and the only one that interrogates the suspect instead of a proxy: when a tier prints its
own timing, compare that, not the runner's wall clock.** Two sweeps whose entire interval was two markdown
files — provably zero signal, so all 52 tiers are controls — came out at median **1.000** and 1.017× in total,
with `vellum-testkit-web: test` at **2.24×** (4.6 s → 10.3 s) at the top of the list. Its vitest run printed a
duration both times: **3.12 s → 2.98 s**, i.e. **0.955×**, on identical work — 14 files, 175 tests, and the
suite's slowest test within two milliseconds of itself. **The measured work got faster while the wall clock
more than doubled**; all 5.7 s was process spawn and module resolution, which the runner's clock includes and
vitest's does not. The later-sibling check also passed here (`vellum-client-web: test` held at 6.3 → 6.2 s),
but a sibling is a proxy and the internal timer is the suspect's own statement. It covers nearly the whole
gate — every vitest tier prints a `Duration`, every Maven tier prints per-class surefire times — and it is one
`grep` of a log the runner already saved under `/tmp/vellum-tiers-*`. **Take that directory from the line the
runner printed, not from the glob:** `ls -d /tmp/vellum-tiers-* | tail -1` sorts lexically, not by time, and a
container with several sweeps in it hands you an older run's logs — which read exactly like the current one's.
That cost a wrong answer about which tests a sweep had executed, noticed only because the run's own summary
names its directory and the two did not match.

**And the same trap one layer down, for a single test rather than a tier: `-Dtest=X` is not what X costs.**
`TheBinaryPortServesTlsWhenConfiguredTest` reads **0.061 s** in the module run and **1.66 s** run on its own —
**27×**, all of it cold class loading of Jetty, Hessian and TLS that the suite has already paid for by the time
it reaches test 1,400. The standalone number nearly got reported as the test's cost, and it would have been
wrong by more than an order of magnitude. Judge a test's weight from the module run's per-class surefire time,
never from the targeted run used to write it. The exception is a test that **spawns a process**: the one here
that calls `keytool` twice costs 1.871 s warm, because a process spawn does not get cheaper in a warm JVM, and
it is the only one of eight new tests above half a second.

Read that 2.24× as an **existence claim and not a floor**: a ratio that large has been *observed* on a
few-second tier with no possible cause, which licenses "a 2.24× on a 5-second tier is not evidence" and does
not license any statement about where the noise floor sits. One sample cannot establish a bound — that is what
the withdrawn `~1.20×` and the three salvaged spans were all made of — and the ~7% below is a figure about one
40-second class at that length, never a gate-wide constant.

**The noise floor here is about 7%, and it is monotone — which is why none of the above can be settled from
one sample per run.** Measured, finally, instead of assumed: `PowerCutTortureTest` three times back to back
in one container, nothing changing, gave **37.4 s → 39.0 s → 39.9 s**. Two things follow and both matter.
A **step-to-step ratio below ~1.15 in a per-run series is uninformative**, which covers nearly every ratio
this file and the ledger have discussed. And a **monotone rise is not evidence of a trend**: that series
climbed every step inside three minutes with no commit, which is the exact shape that got
`PowerCutTortureTest` flagged across four runs (26.6 → 29.2 → 30.2 → 35.6) as "the one number not to wave
through" before three repeats retired it. If a single tier's ratio looks like a finding, **run it three
times before saying so**; it costs two minutes and it is the only thing that distinguishes the two.

**The *span* of a per-class series is no better than its steps, which took a sixth sample to establish.**
This paragraph used to end by salvaging the series — "worth keeping for its span, PowerCut's five-point
1.37× does exceed the floor" — and that was the same error one level up. The sixth run came back down:
`PowerCutTortureTest` 26.6 → 29.2 → 30.2 → 35.6 → 36.4 → **28.5**, a six-point range of ±20% with the
latest value within 7% of the lowest. `TierATortureTest`, `JdbcTortureTest` and `LostAnswerTortureTest` all
fell with it, in the same run whose ungated baseline went 7:56 → 7:18 and whose total went 17:38 → 15:30.

**So the model that fits all seven runs is: container speed wanders, CPU-bound tiers track it, wait-bound
tiers do not.** `TortureContentionTest` has stayed inside **209.2–213.5 s** across seven runs (a **1.02×**
spread) and `HttpTortureTest` inside **174.2–180.3 s** (**1.035×**) — two bands, because one band cannot
describe both classes and this sentence stated only the first for both until a run had to re-derive the
second to use it. That pair is the only durable observation the series has produced.
`PowerCutTortureTest` over the same seven ran **24.2–36.4 s**, a **1.50×** spread, with no change to that
class in any of them. The seventh run came in at its series minimum and the whole run at 14:25, its fastest.

**And the pair held on a machine that had never run them.** An eighth run, in a different container, put
`TortureContentionTest` at 211.9 s and `HttpTortureTest` at 176.1 s — inside both bands above. That is the
model's one real prediction checked across machines instead of within one. The CPU-bound classes also landed
inside their ranges in that run and it means nothing: those bands are 1.20× to 1.55× wide. **Do not add an
eighth column to the per-class series** — it was declared finished as an instrument, and a number from
another container is not the next point in it.

**A thirteenth sample then crossed one band's floor, which is the band's problem and not the model's.**
`TortureContentionTest` read **208.7 s** — 0.5 s, **0.24%**, under the 209.2 above — on a commit whose diff the
suite cannot reach, in the second container's sixth run. Nothing in the model is withdrawn: flat to ~1–2%
across two machines and thirteen samples is precisely what it claims, and `HttpTortureTest` sat at 175.3 s,
inside its band. What is withdrawn is **quoting the pair as endpoints**. An interval restated from a series
that was declared finished is a hand-maintained number like any other, and this branch has had three of those
drift and four timing claims withdrawn; the endpoints invite a future run to report a 0.24% miss as news. Read
the two bands as *these two classes hold to ~1–2% while CPU-bound classes move 1.2–1.5×*, and treat neither
endpoint as a floor a later run can fail. The same run also grew `PowerCutTortureTest`'s second-container
range from 1.28× to **1.35×** on its sixth point, which is the withdrawn threshold being confirmed rather than
merely unrefuted — the rule two paragraphs down was right to refuse the 1.28×.

**The next run put that class back inside the band, and that restores nothing.** `TortureContentionTest` read
**212.9 s** one run after the 208.7 — comfortably within 209.2–213.5. The temptation is to read the excursion
as noise and the band as vindicated, and it is the same error in the other direction: **a point returning
inside is exactly as uninformative as the point that fell outside.** Neither sample bears on whether an
interval drawn from a finished series is a bound, which is why the withdrawal above is of *endpoint-quoting*
and not of a particular pair of numbers. Quote the tolerance, never the endpoints, whichever way the latest
sample fell.

**The ~1.15 step threshold above is too low for `PowerCutTortureTest`, and that is now provable from a diff
rather than argued.** A ninth run, same container, twenty minutes after the eighth, stepped it 30.4 s → 35.4 s
(**1.16×**) on a commit whose diff is two documents, seven `.mjs` runners and one `.ts` test — **zero `.java`**,
so the suite cannot reach anything that changed. Everything else moved 1.01–1.10 and the wait-bound pair sat at
1.01. The durable half of that reading is the cheap first move: **check the diff before the stopwatch**, because
a commit the suite cannot reach needs no repeats — there is no hypothesis for them to test.

**The other half was a number, and the number did not survive.** That entry put this class's uninformative-step
bound at ~1.20×, called it "measured, not estimated", and derived it from a three-point range of 1.16× over
documents-only intervals. The fourth sample came in at **27.6 s**, making the four-point range
**27.6–35.4 s = 1.28×** — larger than the threshold the three points produced. 1.16× from three, 1.28× from
four, and nothing suggesting five would stop. **So the threshold is withdrawn, not raised**, which is the
fourth timing claim withdrawn here; the rule two paragraphs below already covers the case and a per-class
number was in tension with it from the moment it was written. Quote no per-class threshold.

**What the fourth run did confirm**, in the same table: `TierATortureTest` read 56.7 → 59.7 → 61.8 and was
recorded as monotone-but-not-a-finding; the fourth point is **50.0 s**, below its first-ever sample, so the
shape broke in one run rather than three. And `TortureContentionTest`/`HttpTortureTest` sat at 0.98 and 1.00
while every CPU-bound class fell 9–19% together — the model holding over four runs, which remains the only
thing in this series worth predicting.

**No cross-run comparison of a CPU-bound tier is informative at one sample per run — not a step, not a span,
not a trend.** A 1.5× spread swallows any regression anyone would plausibly be looking for. **Four** timing
claims in this project have been withdrawn on this point. Three were spans or trends that a later sample
exceeded — the clearest a 1.37× "span" that the full seven-point range then overtook. The fourth was a
*threshold* derived from a short range, which is the same error wearing a more respectable hat: a bound of
~1.20× computed from three points, exceeded by the fourth at 1.28×. The cheap habit that would have prevented
all four is repeats before words; the cheaper one is not minting a number from a series this paragraph already
says is uninformative.

## Don't disturb a running build

No edits and no `mvn install` while a reactor build or a measurement is in flight. Both read the tree as
they go and will report on something that was never a commit.

## The falsification manifest

**Commit the fix before you falsify it.** The revert is then `git checkout HEAD -- <file>`, which is exact.
Falsifying uncommitted work means restoring it by hand or from a `cp` — and a stale `cp` backup once silently
deleted 23 committed lines here, which is why the rule elsewhere in this file is to revert from `HEAD` and not
from a backup. When the order cannot be helped (the fix and its test are one change), take the backup
*immediately* before injecting and prove the restore with `cmp`; `git status` is not enough, because a content
revert by copy still moves mtimes and the freshness guards will refuse on the next run.

`docs/design/falsification-manifest.tsv` — each row is an injection that must break a named guard, replayed
by `docs/design/tools/replay-falsifications.py`. A guard whose falsification is not in the manifest is
unproven. The manifest is budgeted in wall-clock minutes, not rows, and a budget guard enforces it; raising
the ceiling is meant to be uncomfortable, so an expensive injection (anything needing a Tycho build) is
guarded in its own test and recorded in the ledger rather than added as a row.

## The design ledger

`docs/design/design-note-audit-ledger.md` is append-only and carries the reasoning, including the wrong
turns. Record what a run **cannot** say as well as what it can — a table of passes under a commit message
about something those checks never reach invites exactly the wrong inference.

**Each entry closes with the Windows status line, and its count is derived — don't type one.**
`WindowsGapIsDerivedTest` computes it from this document (entries since the one headed *"Windows green at
`<LAST_GREEN>`"*, where `LAST_GREEN` is that test's constant) and fails until the newest line agrees, so write
the line and let the guard tell you the number. Moving the anchor is two edits: that constant, and a new entry
headed with it. This sentence used to name the anchor itself, and was two anchors stale before anyone noticed,
which is why it now names the constant instead.

The form it replaced — *"for the Nth entry running"* — was typed, restarted at eleventh after fourteenth, and
ran four low for eight entries while forty-eight other docs guards stayed green. That is the **third**
hand-maintained count on this branch to drift, after the 51 checks and the `it/torture/` file count, and the
one that took longest to notice precisely because no check was looking. The sixteen wrong lines stay as
written: this file is append-only and a wrong number that has been explained beats a silently corrected one.

**And a green means whatever the reported build ran.** `48ac6d4` was recorded as green when it can only have
been a build: a test in the tree at that commit failed on every Windows machine. "Green with tests" and
"green, built" are different anchors, so the entry that moves the anchor says which one it is.

## Infrastructure defects found in passing

Fix them rather than filing them. Anything that changes what a check *asserts* is a decision to raise
first, not a fix to apply.
