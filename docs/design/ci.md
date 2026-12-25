# Why the CI workflows are shaped as they are

**Status:** reference. The reasoning that used to live in comments inside `.github/workflows/*.yml`, moved here so the
workflow files can be read for what they run. Each section is one comment block, word for word, under the file and
number its `# Why:` pointer names, followed by the line it was written above. Nothing here is executed; the
workflows are the authority on what CI does, and this note on why.

**The file names below are the workflows these comments were written in.** On 2026-12-18 (CI simplification, phase
2) the six gate workflows became the jobs of one, `.github/workflows/ci.yml`, and the pointers moved with their
steps, so a `# Why:` in `ci.yml` can name `supply-chain.yml`. The mapping: `supply-chain.yml` → the `java`,
`postgres` and `checks` jobs; `rcp-resolve.yml` → `workbench`; `windows-build.yml` → `windows`; `web-ci.yml` →
`web`; `transpiled-engine.yml`, `browser-e2e.yml` and `starter-template.yml` → `browser`. The comments are kept as
written, so some describe a workflow-level trigger or concurrency setting that now belongs to `ci.yml` as a whole.

## browser-e2e.yml

### browser-e2e.yml §1

Above: `name: browser-e2e`

The live-server browser tiers, run on every PR: the two real-browser torture tiers, the four conformance
contract bindings (ADR 0015 phase 2; ADR 0004 for the TCK), four live-server exercises, and the five SPA
exercises that drive the built example app through its own UI.

All six were gated on a person choosing to run them, and the reason on record was cost. Nobody had measured it.
Timed on a warm tree: browser-storage soak 8s, multi-process soak 6s, endpoint contract 15s, gateway 6s, blob 5s, realtime 5s — 45
seconds of tiers, behind ~34s of prerequisite artifact builds (server dist 13s, J2CL engine bundle 21s from a
clean module). That is cheaper than several of the vitest packages `web-ci` already gates on, so what kept these
out was a false premise rather than a trade-off. See docs/design/verification-map.md.

What this covers that `web-ci` cannot — it is Node + vitest over fakes:

  * Tiers browser-storage and multi-process run the *transpiled* J2CL engine in real Chromium against a real Vellum server. browser-storage across
    isolated browser contexts (OPFS pending log, IndexedDB snapshot slot, Web Locks single-writer, two branches
    side by side); multi-process across separate browser *processes* — genuine OS-level concurrency, attachments, presence
    over real WebSockets, and contention on a non-default branch.
  * The four contract bindings are the **live half** of each conformance TCK. The fake half runs under vitest in
    `@emf-vellum/testkit`; a contract is only worth something when both halves are held to the same list, and until
    now only one half was gated. The realtime binding in particular is the only place the server's named SSE
    events and the presence WebSocket frames are exercised as real bytes — a frame the server sends and the
    client never reads reached nobody until that binding existed.

The SPA-through-the-UI exercises join them here: five runners that drive the example SPA's actual interface in
Chromium rather than the engine or the client directly, so they need a Vite build of the SPA on top of
everything above. Measured 57 s for all five (the conflict exercise is the long pole at 34 s).

the engine-soak tier and the merge-parity gates live in `transpiled-engine` — Node-only, no browser, no server.

### browser-e2e.yml §2

Above: `name: browser-e2e`

ON NOT RUNNING PER COMMIT. The `push:` trigger was removed on 2026-09-16, by decision, to stop spending
included Actions minutes on every commit. NOTE that this repository's default branch IS the working
branch and pull requests are not currently used, so "it still runs on PRs" means it does not run at all
until one exists. Dispatch it by hand, or open a pull request, before trusting a change.

### browser-e2e.yml §3

Above: `- name: Set up JDK 21`

JDK 21 because this job's whole purpose is the J2CL bundle below, and
org.kie.j2cl.tools:j2cl-maven-plugin:0.23.8 refuses to run on anything older:

    Required Java version 21 is not met by current version: 17.0.20.1

This said 17 and had never been executed, because the workflow's branch filter matched no branch here.
The first run after that was fixed failed on this line, then failed seven more times downstream with
"transpiled bundle not found" -- one cause wearing eight hats. Invisible locally, where the default JDK
is 21 and nothing ever sets JAVA_HOME to 17; release.yml already pinned '21' and was the counter-example
sitting in the tree the whole time.

Only the TOOLCHAIN moves. maven.compiler.release stays 17, so the bytecode is unchanged and still loads
on a 17 runtime -- the same arrangement repository-rcp documents for Tycho. The gates that exist to
prove 17 compatibility (supply-chain, windows-build) deliberately keep their JDK 17 and both pass on it.

### browser-e2e.yml §4

Above: `- name: Build the server dist`

The two Maven artifacts every tier below consumes. The harness has a freshness guard that FAILS (not skips)
when an artifact is older than the sources it was built from, so building them here is not bootstrap
bookkeeping — it is what makes the run describe this commit. Tests are skipped: the reactor's own suite is
the `supply-chain` workflow's job, and duplicating it here would be the slow part.

### browser-e2e.yml §5

Above: `- name: '@emf-vellum/testkit — install'`

The testkit holds the contract lists themselves. Each contract runner rebuilds it (`tsc`) before running,
deliberately — a stale testkit dist carrying a shorter list is one of the ways these tiers can report a
smaller green — so this step only has to supply its node_modules.

### browser-e2e.yml §6

Above: `- name: '@emf-vellum/client — the suites that need built artifacts'`

The two vellum-client-web suites that need the built server dist, the engine bundle and a JDK; web-ci, which
has none of them, excludes them. They come after both builds and the e2e install above (freshness.test.ts
checks the order).

### browser-e2e.yml §7

Above: `- name: '@emf-vellum/react + @emf-vellum/svelte + @emf-vellum/vue — install + build'`

The adapter exercises check for these trees and exit 2 (a CI failure) if any is absent, so the install and
the check are a pair that has to be kept together — the rcp-resolve defect in this repository's ledger was
exactly this pair drifting apart, with the guard naming five modules and the install step two.

AND THEY ARE BUILT, NOT ONLY INSTALLED — which is the same distinction the @emf-vellum/client step above calls
out in its own comment, applied one step too narrowly. `vellum-example-spa` depends on `@emf-vellum/react`
through a `file:` link, so its `npm ci` creates the link and nothing produces the dist/ behind it:

    [commonjs--resolver] Failed to resolve entry for package "@emf-vellum/react".
    The package may have incorrect main/module/exports specified in its package.json.

That is not a broken package.json. It is an unbuilt package, and it took down all five SPA tiers below.
`vellum-react-web` was not named here AT ALL, while svelte and vue were installed and left unbuilt — three
adapters, three different states, none of them the one the SPA needs. Invisible on any machine that has
ever run `npm run build` in those directories, which is every developer machine and was never a runner.
`starter-template` builds all three and its `vite build` passes, which is the counter-example that was
already in the tree.

### browser-e2e.yml §8

Above: `- name: Browser-storage — real-browser multi-actor soak`

Every tier below self-skips with exit code 2 when a prerequisite is missing, which in CI is a FAILURE and
deliberately so: everything they need was built above, so a skip means the build did not produce it —
precisely the state a green must not describe.

`if: ${{ !cancelled() }}` on each: with six tiers in one job, stopping at the first failure would hide the
other five results behind one red step, and "which tiers are broken" is the question a failed run has to
answer. Each step still fails the job.

Every runner enforces its own anti-vacuity floor — the torture tiers on their check count (keyed on the
command line, not on the parsed --soak flag), the contract bindings on the contract's own declared length
against the number that ran. An unattended run has nobody to notice a shorter green.

### browser-e2e.yml §9

Above: `- name: 'Conformance: CORS exposure (cross-origin reads, real browser)'`

The one tier that is NOT same-origin. Every other exercise here reaches the API through the harness
proxy, which makes the browser same-origin and CORS inapplicable — so none of them can see whether
Access-Control-Expose-Headers is honoured. That blind spot is how the list came to advertise a header
no server sent.

### browser-e2e.yml §10

Above: `- name: 'Testkit: a test workspace on the real engine'`

The testkit's engine-backed suite: an app's test workspace merging with the transpiled engine, and the
in-memory server judging commits with the server's own rules. Here because this workflow is the only one with
both the Maven-built bundle and the npm-installed testkit; no browser and no server involved.

### browser-e2e.yml §11

Above: `- name: 'Live loop: the transpiled engine against a real server'`

The four below were in no workflow at all until the tier-3 probe went looking for them. They are not new
and not gated on anything — `npm test`, `test:tags`, `test:adapters`, `test:adapters:online` simply had no
step, so they ran when a person remembered. Timed here: 4s, 21s, 5s, 4s. The two adapter exercises are the
only real-browser coverage the Svelte and Vue bindings have — React's equivalent is the SPA set below — so
their absence meant two of the three shipped framework bindings were proven in Node against fakes only.

### browser-e2e.yml §12

Above: `- name: 'example SPA — install'`

The SPA exercises go through all three example apps (React, Svelte, Vue) and need each one's dependency tree;
each runner then builds them (vite) itself,
deliberately, so a stale dist cannot be mistaken for a fresh one.

## central.yml

### central.yml §1

Above: `name: central`

Publish a released version's libraries to Maven Central, where anyone resolves them with no repository entry and
no token (RELEASING.md, "Publish to Maven Central").

Run it on a release TAG (Actions -> central -> Run workflow -> Use workflow from: Tags -> vX.Y.Z), after the
release workflow has created that tag. It publishes exactly what the tag holds: it refuses any other ref, runs the
same gate as the release, skips a version Central already has, and builds the root POM's `central` profile, which
signs the libraries with sources and javadoc jars and uploads them through the Central Portal. Which modules go is
decided by that profile's `excludeArtifacts`, not here.

Dispatch only, like Tessera's, because CENTRAL VERSIONS ARE PERMANENT: a published version can never be changed,
deleted or re-published, and the sources jar makes the source public. The validated deployment then waits in the
Portal for someone to press Publish, unless `auto_publish` is ticked.

## npm.yml

### npm.yml §1

Above: `name: npm`

Publish a released version's browser packages to npm under `@emf-vellum` (RELEASING.md, "Publish to npm").

Dispatch only, and a real publish only from a release TAG, because npm versions are permanent. `dry_run` is ticked by
default and may run on any ref: it does everything a publish does, ending in `npm publish --dry-run`, so the workflow
can be rehearsed before the first release that uses it. The logic is in `tools/` (`npm-pack.mjs`,
`npm-rehearsal.mjs`, `npm-publish.mjs`), which run locally as well; the workflow is wiring. `id-token: write` is for
npm's trusted publishing and the provenance statements, and `NPM_TOKEN` is used only when set, for a first publish
before npm trusts the workflow for a package. npm 11.5.1 or later is installed because trusted publishing needs it
and Node 22 ships npm 10.

## desktop-installers.yml

### desktop-installers.yml §1

Above: `name: desktop-installers`

Vellum desktop installers — the phase-5 native-packaging toolchain step (ADR 0015, Option D).

Produces the per-OS installers that bundle a JRE + the vellum-server dist + the production SPA alongside the Electron
shell (see vellum-desktop/). The Linux build runs on Linux and can also be produced by hand; the **macOS and Windows
installers must be built on their own OS** — a jlink JRE is native to the JDK that produces it (no cross-linking), and
code-signing/notarization need each platform's native toolchain. This workflow is that per-OS runner.

Signing is driven entirely by repository secrets and is optional: with them set, the job produces a **signed**
(and, on macOS, **notarized**) installer; without them, the same job produces an unsigned installer, so the pipeline
is runnable end to end before any certificate exists. Secrets consumed (all optional):
  macOS   MAC_CSC_LINK (base64 of a Developer-ID .p12) + MAC_CSC_KEY_PASSWORD;
          APPLE_ID + APPLE_APP_SPECIFIC_PASSWORD + APPLE_TEAM_ID  (notarization — see build/notarize.cjs)
  Windows WIN_CSC_LINK (base64 of an Authenticode .pfx) + WIN_CSC_KEY_PASSWORD

Expensive (three OS runners, a full Maven reactor build, an Electron download each), so it never runs on push or
tags: manual dispatch only, matching the repo's cost-aware CI policy.

### desktop-installers.yml §2

Above: `shell: bash`

bash on every runner, so the guard below is one spelling. An EMPTY CSC_LINK is not "no certificate" to
electron-builder: it resolves the value as a path, lands on the project directory, and fails with
"<project dir> not a file" — which is what the first run of this workflow did on macOS, 2026-12-12. With
no secret configured the variables must be absent, not blank, for the build to come out unsigned.

## docs-pages.yml

### docs-pages.yml §1

Above: `name: docs-pages`

Publishes the docs site (docs-site/) to GitHub Pages, at https://sdybiec.github.io/Vellum/.

WHEN IT RUNS. On dispatch only, and only from `main`. `main` moves solely by fast-forward to a commit a full
sweep passed on (CLAUDE.md, "The `main` branch"), and this is dispatched after each such move, so the published
site never shows a commit no sweep has seen. Not on push: no workflow here fires on a push since 2026-09-16, a
recorded decision to stop spending Actions minutes per commit, and GateWorkflowTriggersTest holds any workflow
with a branch-filtered push trigger to firing on every branch, which a deploy must not do. Dispatch-only is the
shape flake-hunt and desktop-installers already have.

WHAT IT PUBLISHES. Exactly what supply-chain's docs-site job checks: docs-site/build.py builds strict, refuses
each injected fault, and only then writes the site it built to --site-dir. A site that fails its own guards is
never uploaded.

BEFORE THE FIRST RUN, once, by hand: Settings → Pages → Build and deployment → Source: "GitHub Actions". The
workflow's token cannot enable Pages, and without that step deploy-pages fails naming it.

## flake-hunt.yml

### flake-hunt.yml §1

Above: `name: flake-hunt`

Hunt intermittent failures by repeating the reactor, where a soak can actually run.

WHY THIS EXISTS. A full-reactor run failed once in
`HessianPortCompressionTest.aCheckoutIsCompressedAndRebuildsIdentically`:

  Frame type(58) length(6648610) exceeds MAX_FRAME_SIZE(16384)

That message is the JDK's HTTP/2 FramesDecoder — 16384 is HTTP/2's default SETTINGS_MAX_FRAME_SIZE — so the
client was framing a cleartext connection as HTTP/2, and the numbers are the response's own bytes read as a
frame header (length 0x656E62 is 'e','n','b'; type 0x3A is ':'). The h2c-upgrade hazard behind it was already
diagnosed once in HybridRepositoryClient and is now pinned for every cleartext route by CleartextHttpVersion.

THAT FIX IS NOT PROVEN TO BE THE CAUSE, and this workflow exists because of the gap. The failure did not
reproduce in five full-module runs, eight runs of the class alone, three runs of the whole 191-test transport
package, or a forty-request probe that forced HTTP/2 onto that route directly and got 20/20 both ways. Against
roughly one occurrence in five full runs, a handful of repetitions proves nothing either way; a few dozen
starts to.

WHY NOT A LOOP ON A DEV MACHINE. It was tried in the agent container it was requested from, three times, and
died three times without recording a single completed run. The container is suspended when the session goes
idle and resumed when something wakes it, so a background loop only runs while someone is actively working —
which is exactly when a competing full build should not be running. `uptime` reporting "up 1 min" after a
half-hour gap is what settled it. A soak needs a machine that stays awake, and that is CI.

WHAT IT DOES. Repeats `mvn verify` in one job, counting passes and failures, and stops at the first failure so
the reports are the ones that matter. Manual by default with a chosen repeat count; the nightly schedule keeps
a small standing sample without anyone remembering to ask. It is deliberately NOT on push or pull_request:
nothing here gates a change, and a slow job that gates nothing trains people to ignore it.

WHAT IT SOAKS, AND WHY THAT TOOK THREE DISPATCHES. The whole reactor, which is what the one observed occurrence
came from. It could not, at first: the first dispatch died in 36 seconds with

  Could not find artifact com.humanfactor.emf:emf-codegen-maven-plugin:jar:4.2.0-SNAPSHOT

because `vellum-sdk-emf-sample-editor` runs that plugin on every build and it was built from a sibling project
published to no remote. The soak was narrowed to `-pl repository-transport-hessian -am` to get any sample at
all, and 24 runs of that closure reproduced nothing — evidence, but against the wrong population, since a
trigger that depends on contention with the rest of the build could not appear in it.

The plugin was then vendored, and is now ModelForge on Maven Central, so a clean runner builds the full reactor
and the soak samples what the failure was actually seen in. `module` still narrows it on demand — useful for
bisecting once something does reproduce.

WHAT IT HAS CAUGHT SO FAR, which is not what it was built for. Not the Hessian framing failure above: that has
still never recurred. On two consecutive nights it failed instead on
`ClosedConnectionRetryTest.aRequestWhoseConnectionDiesBeforeAnyResponseIsSentAgain` — run 5 of 12, then run 2
of 12 — and the cause was a missing `Connection: close` in that test's own fake server, which left the client
pooling a socket the server had already closed. Unloaded it is invisible (300 of 300 pass either way); under
contention it cost 8 of 1200. See that class's javadoc for the measurement.

And then a third, in `EventStreamBudgetTest.aStreamThatEndsReturnsItsPermitToTheBudget` — run 8 of 12, after
seven clean runs. It arrived as `NodeDrainingException: node is draining`, which the node could not have been:
that test never installs a NodeHealth, so both drain gates are unreachable. Every 503 wore that name until the
client learned to tell them apart, a day later. The real event was a load-shed 503 on a control call, the test
being deliberately configured with a one-permit shedder; measured at 4 in 200 attempts under CPU contention
and 0 in 120 idle, and fixed in the test, which was treating a correct answer as a defect.

Worth recording because it is the argument for keeping this job. A nightly soak that reproduces nothing for
weeks looks like waste right up to the point where it hands you a defect nobody was looking for, in a test
whose own subject is flakiness. The red mail it sends is the product, not a fault in it.

WHICH IS WHY THE TWO KINDS OF RED ARE NOW TOLD APART. Priming runs the same lifecycle the soak repeats, so an
ordinary breakage stops the job before a single repetition — and three of the first eight runs went red that
way, saying nothing about flakiness while looking exactly like the run that mattered. Both still fail, because
a silent green would be worse; what changed is that the annotation and the job summary now begin with WHICH
kind of red it is, and a reproduced flake carries the run number and the clean-run count that precede it. A
job whose red mail is usually somebody else's news is one people stop opening, which costs precisely the run
this exists for.

ONE THING NOT EXPLAINED, while the schedule existed. It said 03:15 UTC from the day this file was written, but
the scheduled runs started between 07:57 and 08:43 UTC — consistently, never near 03:15. GitHub delays queued
schedules under load, though not usually by nearly five hours. Recorded rather than quietly assumed away,
because anyone reasoning about "what the tree looked like at 03:15" would be reasoning about a tree this job
did not test. It also matters for what replaces the schedule: whatever runs this next does not have to
reproduce a fire time that was never honoured.

THE SCHEDULE IS GONE, AND THE REASON IS MINUTES RATHER THAN VALUE. Ten scheduled runs were measured from the
run history: the four full ones on consecutive nights took 89, 89, 72 and 85 minutes, and the longest on
record was 127. That is the single largest consumer of this account's 2,000 included Actions minutes a month —
roughly 85 a night against a budget the six gates already spend about 46 of per push. The job was switched off
at 90% of the month's allowance, with the gates needing what was left.

This is a budget decision and NOT a judgement that the soak stopped earning its place. It has caught three
real defects, listed above, two of them invisible without contention. The argument for running it somewhere is
unchanged; the argument for running it HERE is that GitHub's runners are the machine that stays awake, and
that is now the expensive part rather than the free one.

WHERE IT COULD RUN INSTEAD, with what is actually known about each:

  - Manually, here, via workflow_dispatch — which is what this file still offers, and the reason the job is not
    deleted. `runs: 4` costs about 30 minutes and is affordable when a specific suspicion needs testing. This
    is the only option below that needs nothing built.
  - A self-hosted runner. Same workflow, no included-minutes charge at all (self-hosted minutes are free), and
    the `runs-on` line is the whole diff. It needs a machine that stays awake, which is the requirement the
    agent container fails.
  - A developer or lab machine running the soak loop directly. The loop is nine lines of shell; the job's value
    is in its reporting, not its mechanism. Note the measured obstacle below before choosing this.
  - Another CI account or provider with its own free tier.

WHY NOT THIS AGENT CONTAINER, which is the option that looks free and is not. It was tried, three times, in the
container this job was requested from, and died three times without recording a single completed run: the
container is suspended when the session goes idle and resumed when something wakes it, so a background loop
only runs while someone is actively working — which is exactly when a competing full build should not be. That
measurement is why this became a CI job in the first place, and nothing about the minutes budget changes it.

### flake-hunt.yml §2

Above: `workflow_dispatch:`

Manual only. The nightly schedule was removed on 2026-09-16; see THE SCHEDULE IS GONE above for the budget
arithmetic and for the alternatives. Restoring it is one `schedule:` block, and costs about 85 minutes a
night at the default repeat count.

### flake-hunt.yml §3

Above: `- name: Record what is being soaked`

Warm the local repository once so the repetitions measure the tests rather than the downloads, and so a
network blip mid-soak cannot be mistaken for the defect being hunted.

It primes with `clean install` AND WITH TESTS, which is not belt-and-braces. The soak runs `mvn -o`, and
offline means every plugin and every provider jar the run touches must already be in the local repository
(the codegen plugin included, which is on Central like everything else). A first attempt
primed with `-DskipTests install` and every one of the 24 repetitions died in 0.3 seconds:

  Cannot access central in offline mode and the artifact
  org.apache.maven.plugins:maven-clean-plugin:jar:3.2.0 has not been downloaded from it before

-- because `install` alone never invokes `clean`. Skipping tests would leave the surefire provider
unfetched in the same way, and that one would not surface until the first test actually ran. Priming with
the identical lifecycle the soak repeats is the only version of this step that cannot be wrong, and it
buys a free extra sample.
WHAT IS BEING SOAKED, AND HOW OLD IT IS. A scheduled run tests the default branch's head AT FIRE TIME, so
on an active branch the tree it samples is already behind by the time anyone reads the mail — one run
here tested a commit that was twelve commits stale, and the defect it found had been fixed hours
earlier. That is not a fault to correct in the trigger; it is a fact to state on the run, so nobody
reconciles a red result against a tree it never saw.

### flake-hunt.yml §4

Above: `- name: Verdict — the tree was already broken`

A BROKEN TREE AND A REPRODUCED FLAKE ARE OPPOSITE RESULTS AND USED TO LOOK IDENTICAL. Priming runs the
same lifecycle the soak repeats, so an ordinary breakage stops it before a single repetition — and the
job then went red saying nothing about flakiness, which is the news the ordinary build already delivered.
Three of this job's first eight runs failed that way. A job whose red mail is usually somebody else's
news is one people stop opening, which costs exactly the run that matters.

It still fails — a silent green would be worse, and the tree really is broken — but it says which kind of
red it is, in the first line of the summary and of the annotation.

## rcp-resolve.yml

### rcp-resolve.yml §1

Above: `name: rcp-resolve`

RCP split-package / resolve guard (ADR 0010 phase 4).

The workbench RCP tree (repository-rcp) is Tycho-only: it does not build in the default offline
Maven reactor, so split packages, dropped imports, and transitive-supertype breaks are invisible
to `mvn verify` and only surface in a developer's IDE or at product launch. This workflow makes a
real Tycho resolve the gate:

  1. manifest-lint  — a fast, offline check (no network, no Maven) that encodes ADR 0010's
                      split-package invariant: none of the platform-split trio (org.eclipse.ui,
                      .part, .dialogs) may be taken by Import-Package, and every imported platform
                      package is provided. Seconds; fails first with a readable message.
  2. tycho-resolve  — resolve the pinned .target and compile every workbench bundle with Tycho.
                      This catches the split ("accessible from more than one module"), transitive
                      supertypes (IAdaptable via ViewPart), and method-chain return types that
                      static analysis cannot see. Runs with -DskipTests so that a RESOLVE failure
                      and a TEST failure are different red steps, not one.
  3. workbench tests  — the SWTBot bundles, driving the real workbench in a forked product launch
                      under xvfb, plus one headless fragment. Measured 139 s after the resolve
                      above (2 m 49 s from clean). These were skipped for the whole life of this
                      workflow on the grounds that they "need a display"; xvfb-run supplies one,
                      and that was never tested. See docs/design/verification-map.md.
                      NO COUNT HERE ON PURPOSE: this line read "76 SWTBot tests across 39 classes"
                      while the tier ran 120 / 62, and the comment on the step below had already
                      replaced a 76 / 39 of its own for the same reason. The step below carries the
                      dated figure and, more to the point, the two commands that derive it.

### rcp-resolve.yml §2

Above: `on:`

Trigger policy is cost-aware (the Tycho resolve downloads p2 repos, compiles every bundle, and
materializes the product — minutes per run, and now runs the UI tests too). CI does NOT run on
every push: the authoritative gate is the full lint + resolve + tests on a PR or a manual dispatch.
This is the one tier whose cost survived being measured — 2 m 49 s from clean against seconds for
everything else that was ungated alongside it — so the PR-only policy is kept deliberately rather
than inherited. ("A developer already runs it by hand" used to be part of this rationale; that is
what step 3 retires.) Push runs are intentionally not wired —
the per-push manifest-lint was noisy (it cannot see transitively-provided platform packages, so it
reported failures the authoritative Tycho resolve did not), so it no longer runs on push.
concurrency cancels a superseded in-flight run when you push again in quick succession.

### rcp-resolve.yml §3

Above: `codegen:`

The EMF code generator for the workbench's sample bundles and for anyone's Vellum-aware editor:
repository-rcp/emf-codegen, the Vellum editor templates, their precompiled classes and the generator adapter
factory. Standalone by design (no parent, in no reactor), and until this job in no workflow either, so its tests ran
only when someone ran them by hand. They are what keep three things true that nothing else checks:
  - the committed precompiled templates are what the templates compile to (TheCompiledTemplatesAreFreshTest);
  - regenerating the sample bundles through the plugin changes no Java file
    (RegeneratingTheSampleChangesNothingTest), so a template change cannot drift from the editor it generates;
  - a switched-on genmodel without a content type is refused on every route
    (AGenmodelWithoutAContentTypeIsRefusedTest), so a Vellum editor is always found by namespace.
A job of its own: it needs JDK 21 and Maven Central, which serves ModelForge, the codegen plugin, like the rest.
It needs no install, no Tycho and no display, so it runs beside the Tycho job, and its failure is a red job of its
own rather than one more step behind a resolve.

### rcp-resolve.yml §4

Above: `- name: Set up JDK 21`

JDK 21: the RCP target's execution environment is JavaSE-21 (the pinned Eclipse platform's
Help/Lucene chain requires it), so the Tycho resolve must run on a JDK 21. The plain-Maven SDK
built in the next step stays release 17 and compiles fine under JDK 21.

### rcp-resolve.yml §5

Above: `- name: Install the reactor into the local repository`

The later steps build the workbench on its own (-f repository-rcp/pom.xml), which leaves the Vellum
jars out of the reactor, so they resolve from the local repository and must be installed first.
workbench-sdk-jars' guard fails `validate` if one is missing, stale or not a bundle. The step after
this one does NOT need it: it builds from the root, where the jars come from the reactor.

The whole reactor rather than a module list, and that is a requirement rather than a tidy-up.
An earlier list (`clientkit-emf,clientkit-samples -am`) left repository-server out of its
closure, and the resolve failed at `validate` with "repository-server ... was never installed"
before anything this workflow calls authoritative had run. And `DisplayThreadTransportCallsTest`
builds a call graph across every module: a module missing from it does not make its answer
visibly smaller, it makes an edge that is never drawn. The merge wizard's path runs through
repository-transport-hessian.

### rcp-resolve.yml §6

Above: `- name: Tycho resolve + compile, one reactor (split-package / import guard)`

The resolve guard: resolve the target platform and compile every eclipse-plugin (and the
feature / product / test-plugin) under the tycho profile. A split package, an unresolved
import, or a broken supertype hierarchy fails HERE, before any test runs — which is the point
of keeping -DskipTests on this step: a resolve break and a test break are different defects
and should not share a red step.

FROM THE ROOT, which is the one command a developer runs: the client tiers and the workbench in
one reactor, the bundles taking the Vellum jars from it (workbench-sdk-jars,
pomDependencies=consider) rather than from the install above. It was
`-f repository-rcp/pom.xml verify` until then, which tested the bundles against the installed
copies and left the one-command build exercised by nothing.

### rcp-resolve.yml §7

Above: `- name: Workbench bytecode scans (display-thread call graph, listener marshalling, ghosts)`

The workbench is the half of this project that runs on the SWT display thread, and the only
place its compiled output exists is after the step above. It reads bytecode rather than source
because the chains it is about cross four modules through an interface dispatch: the attachment
download that froze the workbench for the life of the feature went
OpenAttachmentHandler → BlobService.open → BlobTransport.getBlob → the wire, with nothing on
the calling line to say so, and the source-level guard in the ordinary gate cannot see past the
first hop. Seconds, against the 139 s below, and a different defect from a test failure.

THE SCANS NOW LIVE AT THE END OF THE TYCHO REACTOR (repository-rcp/workbench-scan-tests), so this
step selects that one module and compiles nothing: the bundles it reads were compiled above.
They used to live in repository-integration-tests and run here with -pl/-Dtest; in the ordinary
gate they skipped, and on a developer's plain `mvn clean install` they refused over whatever the
last Tycho build had left behind, which is how a correct Windows checkout came to fail eleven of
them. The module also runs the ghost and missing-auxiliary checks over the bundles, which the
ordinary gate's copies of those checks now leave out for the same reason, and
SessionListenerCallbacksMarshalTest, which ran in no workflow at all while it lived in a module
whose gate never built what it reads. The two UI steps below run it again, as the last module of
their reactor; it costs seconds, and this step is what keeps its failure on a red step of its own.

### rcp-resolve.yml §8

Above: `- name: Install xvfb`

SWTBot drives a real workbench in a forked product launch, so it needs a display. xvfb-run
supplies one. (ubuntu-latest ships xvfb, but installing it explicitly keeps the dependency
visible rather than inherited from the runner image.)

### rcp-resolve.yml §9

Above: `- name: Workbench UI tests (SWTBot, under xvfb)`

129 tests / 63 classes across FOUR test bundles (119 + 6 + 3 + 1 tests), measured at the commit that
moved the location parse down into com.vellum.workbench.ui. Treat that as a dated observation and the step's own log as the authority:
`grep -c ' -- in '` for classes and the four `Tests run:` summary lines for tests.

THE FOURTH BUNDLE IS NOT AN SWTBOT BUNDLE. com.vellum.workbench.app.tests is a Fragment-Host fragment of
com.vellum.workbench.app with useUIHarness=false: it launches a plain OSGi framework, not the product, and
needs no display. It costs 3.7 s of the figure below, and it is here rather than in the ordinary gate only
because it is a Tycho module. If a test in it ever needs a workbench, it belongs in com.vellum.workbench
.tests instead — see that fragment's pom for why it exists at all.

THE FIGURE THIS REPLACED SAID 106 / 51 AND DID NOT MATCH THE COMMAND IT CITED -- the tier ran
111 / 56 at the commit before this one, so the stated numbers were five and five low. It is the
sixth hand-maintained count on this branch to drift, and the second in THIS comment, which had
already replaced a 76 / 39 for the same reason and added the remedy that nobody then ran. A count
written beside its own derivation still drifts; the derivation is the part to believe.

Do NOT count `surefire-reports/*.txt` on a developer machine:
`ls repository-rcp/*/target/surefire-reports/*.txt | sed 's|/target.*||' | sort | uniq -c` reads
58 for com.vellum.workbench.tests against 52 classes actually run, because reports of DELETED
tests stay on disk. That remedy was in the replaced text and is part of why it was wrong.

No anti-vacuity floor is needed here, unlike every other tier gated in this sweep:
tycho-surefire's failIfNoTests defaults to true, so a run that matched no tests fails with
"No tests found" rather than reporting an empty green. Confirmed by running this command with
-Dtest=NoSuchTestXyz.

THE SAME DEFAULT MEANS -Dtest IS UNUSABLE ON THIS REACTOR, which is not obvious from the line
above and cost a run. Naming one real class (-Dtest=ViewRefreshDropsASupersededReadTest) fails
the build in com.vellum.workbench.samples.extlibrary.tests, which has no class of that name --
before the bundle that does has run, so the output says "No tests found" and nothing about the
class under test.

-Dtest DOES WORK WITH -DfailIfNoTests=false, AND SINCE workbench-scan-tests JOINED THE REACTOR IT
ALSO NEEDS -Dsurefire.failIfNoSpecifiedTests=false. That module is plain Maven, so its surefire reads
the second flag and not the first: a run whose named classes all passed in the bundle exited 1 on
"No tests matching pattern" from the scans. Both flags, then:

  xvfb-run -a mvn -B -ntp -Ptycho -f repository-rcp/pom.xml verify -Dtest=SomeTest \
    -DfailIfNoTests=false -Dsurefire.failIfNoSpecifiedTests=false

WHAT TO USE INSTEAD IS -pl, AND IT MUST NAME com.vellum.workbench.target EXPLICITLY. Selecting the
bundle under test plus its dependencies runs one tier in seconds:

  mvn -B -ntp -Ptycho -f repository-rcp/pom.xml verify \
    -pl com.vellum.workbench.target,com.vellum.workbench.ui,com.vellum.workbench.app,com.vellum.workbench.app.tests

Measured 15.3 s against this step's 139 s, and it is what the reaper guard's falsification was run
with (red on isBusy(), green on isRunning(), same command).

`-am` IS NOT A SUBSTITUTE FOR NAMING THE MODULES, and the reason generalises: `-am` walks MAVEN
dependencies, while Tycho resolves OSGi requirements, and in this reactor the eclipse-plugin modules
declare almost nothing as a Maven dependency. So -am is blind to both of these, each of which cost a
run to learn:

  * the target platform, consumed by target-platform-configuration → "Could not resolve target
    platform specification artifact com.vellum.workbench.target";
  * every Require-Bundle → selecting com.vellum.workbench.tests with -am dies on "requires
    'osgi.bundle; org.eclipse.emf.examples.library' but it could not be found".

THE SUBSET IS THEREFORE ONLY WORTH IT FOR A BUNDLE WITH A SMALL OSGi CLOSURE you can enumerate --
com.vellum.workbench.app.tests has four modules, which is why the line above is written out in full.
com.vellum.workbench.tests requires nine bundles from this tree; for that one run the whole reactor
and pay the 2 m 49 s. Guessing at the list fails in resolution and never reaches a test, which reads
nothing like the failure you were looking for. A UI bundle selected this way still needs xvfb-run;
the app fragment does not.

The second pass reuses the compiled output from the step above, so it costs 139 s rather than
the 2 m 49 s a clean build takes.

### rcp-resolve.yml §10

Above: `- name: Workbench UI tests with live models off (the off-switch)`

LIVE MODELS ARE THE DEFAULT, SO THE STEP ABOVE TESTS THEM; THIS ONE TESTS THE WAY BACK. Project spaces open
as live EMF models unless -Dvellum.structuredSpaces=false (WorkspaceProjections.liveSpaces). The switch was
kept when the default changed, and a switch nothing runs is a switch that stops working: the copy-editing
path it selects carries its own assertions (the known gaps a copy still has, the stale-edit refusal, the
wizard reached through a moved head), which run only in this mode. The tests that exist only for live models
skip here, as the copy-only ones skip above. Reuses the compiled output, like the step above.

## release.yml

### release.yml §1

Above: `name: release`

Publish a release: the Maven artifacts to GitHub Packages, and the SDK p2 repository and both products as
release assets.

THIS FILE IS WIRING. Everything a release *decides* lives in tools/ReleaseGate.java, which runs on every
ordinary build through supply-chain and has a --self-test that proves it detects what it claims to. The
reason is blunt: a GitHub Actions workflow cannot be run anywhere but GitHub, so logic written here is
logic nobody executes until the one commit where being wrong is least recoverable — a published version
number cannot be withdrawn.

A TAG IS A CLAIM ABOUT A COMMIT, NOT AN INSTRUCTION TO MUTATE ONE. The gate refuses unless every place this
project states a version already says what the tag says. So a release is reproducible from its tag: check it
out, build it, and you get those artifacts. The alternative — a workflow that runs `versions:set` and commits
— publishes something that never existed in the history anybody reviewed.

WHY IT BUILDS AND TESTS RATHER THAN TRUSTING A GREEN RUN. The full reactor runs here even though supply-chain
ran it on the same commit. A release asserts that these artifacts come from code that passes; reading that off
another workflow's history is reading a claim about a different invocation, on a different runner, possibly
with a different cache. It costs minutes once per release.

### release.yml §2

Above: `publish:`

Off, a dispatch is a rehearsal and publishes nothing. On, it is the release itself, for whoever cannot
push a tag (an agent sandbox refuses tag pushes): the run creates the tag on the commit it checked out,
after verify passes and before anything is published, and then does exactly what a tag push does.

### release.yml §3

Above: `- name: A dispatched release is of main, under a new tag`

A dispatched release names a commit by branch rather than by tag, so two things a tag push guarantees
are checked here instead: the commit is main's (publishing from any other branch is the one thing this
workflow must never do), and the tag does not exist yet (a version is released once).

### release.yml §4

Above: `- name: Pin the archive timestamp to the tagged commit`

Reproducible jars: maven-archiver normalises every entry's timestamp to this, and the parent pins a
constant for ordinary builds with a comment saying to bump it on release. This is that bump, taken from
the commit rather than from a person — so rebuilding the tag produces byte-identical jars.

### release.yml §5

Above: `- name: Create the tag on this commit, and start supply-chain on it`

Before the irreversible step, so a release is never published without its tag, and after verify, so
a red build leaves no tag behind. Annotated, as RELEASING.md asks of a pushed tag.

A tag pushed with the workflow's own token starts no other workflow, which is what keeps this run from
starting a second release. It would also skip supply-chain's tag run (scan, sign, gate), so that is
started explicitly: a dispatch is the one event that token may trigger.

### release.yml §6

Above: `- name: Build the SDK p2 repository and the products`

Tycho needs the SDK jars in ~/.m2 (the RCP bundles resolve them from there, not from the reactor), a
reachable download.eclipse.org for the target platform, and JDK 21 for its osgi.ee. No display: the
SWTBot tiers are rcp-resolve's job, and a release that reran them would be asserting the same thing twice.

### release.yml §7

Above: `- name: Collect the assets`

Found by the first rehearsal, which is what a rehearsal is for. The original glob was `*.zip` with
`|| true`, and it collected THREE assets: the p2 repository and two Windows products. Tycho archives
linux and macOS as .tar.gz and only win32 as .zip, so a release would have published a Windows-only
product set — and `|| true` meant that finding no products at all would also have passed.

So the extensions are both, and the step ASSERTS what it collected rather than trusting a glob. A
platform token is checked for rather than a total counted: the claim is "an archive per platform", and
that is what is verified, so adding a fourth platform needs one line here and not a new arithmetic.

### release.yml §8

Above: `- name: Create the release, as a draft for a person to publish`

AS A DRAFT, which is the one half of a release that can still be taken back. By the time this step
runs the irreversible part has already happened -- the Maven artifacts are on GitHub Packages and a
published version number cannot be withdrawn -- so the release object is the last point at which a
person can look at what was built, read the asset list, correct the notes and decide. Published
directly, that decision was made by a `git push origin <tag>` and nothing afterwards.

It also makes the notes editable, which they otherwise are not: --notes below is a fixed string in a
workflow file, identical for every version, and nothing in it can say what this release changed. A
draft is where that gets written, by whoever knows.

Nothing downstream reads a release as a signal, so draft costs nothing: the p2 repository is consumed
by unzipping an attached asset, and a consumer who needs it before someone presses Publish can take
the same zip from the workflow run. If that ever stops being true -- an updatesite served from the
latest release, say -- this is the line to revisit.

### release.yml §9

Above: `- name: Publish the Maven artifacts`

A run that fails part-way is finished by **re-running it**, and `tools/release-resume.mjs` decides what the re-run
does with what the failed attempt left. v1.5.0's first run is why: it lost one plugin download from Maven Central
just after creating the tag. The publish job's re-run would then have failed creating the tag again, and a new
dispatch refused a tag that exists, so a person had to delete the tag to repeat a run that had published nothing.

- **The tag** is accepted when it is on this very commit and this is a re-run (`GITHUB_RUN_ATTEMPT` above 1). On
  another commit, or for a fresh dispatch, it is refused as before.
- **The modules** GitHub Packages already has are left out, because it refuses the same version twice. A re-run
  installs first, then asks for every file each module installed. A module that is there in part stops the run: it can
  be neither uploaded nor skipped. The first attempt asks nothing.
- **The draft release** of an earlier attempt gets the assets again instead of a second draft beside it.

`deployAtEnd` narrows the window as well: every module is built before the first is uploaded, so a failed build or
download leaves nothing on GitHub Packages. It uploads the same files as before.

A rehearsal asks GitHub Packages the same question and publishes nothing, so the asking is not first tried when a
release has already gone wrong.

## starter-template.yml

### starter-template.yml §1

Above: `name: starter-template`

`create-vellum-app` — does the thing we tell new users to run actually work? (12 checks)

Scaffolds all three starter templates (React, Svelte, Vue) into a temp workspace, builds each with the engine
bundles emitted, typechecks it, and runs its own starter tests. Measured 32 s, behind a 21 s engine-bundle build
and the three example apps' installs.

Its own workflow because it is the only tier whose subject is the *published starter experience* rather than the
product: it launches no browser and talks to no server, but it does need the transpiled engine bundle (the
scaffolded apps are built with it) and each example app's dependency tree, which the generated app borrows by
symlink so the dependency set is exact rather than approximate.

`web-ci` already runs this package's `npm test` — the scaffolder's drift guards, which need nothing but a
checkout. That is a different claim: the guards check the templates against the examples they are derived from,
while this checks that what comes out actually builds and passes its own tests. Neither substitutes for the
other, and until now only the cheap half was gated.

### starter-template.yml §2

Above: `name: starter-template`

ON NOT RUNNING PER COMMIT. The `push:` trigger was removed on 2026-09-16, by decision, to stop spending
included Actions minutes on every commit. NOTE that this repository's default branch IS the working
branch and pull requests are not currently used, so "it still runs on PRs" means it does not run at all
until one exists. Dispatch it by hand, or open a pull request, before trusting a change.

### starter-template.yml §3

Above: `- name: Set up JDK 21`

JDK 21 because this job's whole purpose is the J2CL bundle below, and
org.kie.j2cl.tools:j2cl-maven-plugin:0.23.8 refuses to run on anything older:

    Required Java version 21 is not met by current version: 17.0.20.1

This said 17 and had never been executed, because the workflow's branch filter matched no branch here.
The first run after that was fixed failed on this line, then failed seven more times downstream with
"transpiled bundle not found" -- one cause wearing eight hats. Invisible locally, where the default JDK
is 21 and nothing ever sets JAVA_HOME to 17; release.yml already pinned '21' and was the counter-example
sitting in the tree the whole time.

Only the TOOLCHAIN moves. maven.compiler.release stays 17, so the bytecode is unchanged and still loads
on a 17 runtime -- the same arrangement repository-rcp documents for Tycho. The gates that exist to
prove 17 compatibility (supply-chain, windows-build) deliberately keep their JDK 17 and both pass on it.

## supply-chain.yml

### supply-chain.yml §1

Above: `name: supply-chain`

Supply-chain assurance for Vellum (production-readiness PROD-17).

Generates an SBOM per build, scans dependencies for known vulnerabilities and GATES the release on
high/critical findings, and signs the artifacts (jar + container image) with keyless cosign, attaching the
SBOM as an attestation. Runs on pushes to the default branch and on tags (a release).

Network is available in CI (unlike the offline local build), so the SBOM/scan tools are fetched here — the
SBOM generation lives in a CI-only Maven profile (-Pci) so `mvn -o` local builds are unaffected.

### supply-chain.yml §2

Above: `name: supply-chain`

ON NOT RUNNING PER COMMIT. The branch half of the `push:` trigger was removed on 2026-09-16, by decision,
to stop spending included Actions minutes on every commit — this workflow runs the whole reactor and was
the most expensive of the Linux gates. NOTE that this repository's default branch IS the working branch
and pull requests are not currently used, so "it still runs on PRs" means it does not run at all until one
exists. Dispatch it by hand, or open a pull request, before trusting a change.

THE TAG HALF STAYS, and keeping the two halves straight matters. `tags:` without `branches:` is not a
narrower branch filter — GitHub then fires the workflow on TAGS ONLY, which is what is wanted here (a
release must still be scanned, signed and gated) and is exactly the shape GateWorkflowTriggersTest flags
as a defect when a workflow means to gate branches. Deleting the `push:` block wholesale would also have
taken the release path with it, silently.

### supply-chain.yml §3

Above: `concurrency:`

cancel-in-progress is FALSE here, unlike the other gates, and the tag trigger above is the reason: a run that
reaches "Push image" or the cosign attestation is half-publishing, and cancelling it leaves a pushed image with
no signature. The group is still worth having — it serialises runs per ref so a burst of pushes cannot put four
`mvn verify` jobs on runners at once — but this workflow must finish what it starts.

### supply-chain.yml §4

Above: `- name: Set up JDK 17, with a JDK 21 toolchain`

JDK 17 stays the default, so the reactor still proves it runs on 17. JDK 21 is listed too, so setup-java
writes a toolchain for it: com.vellum.rcp.ui compiles with a JDK 21 toolchain. setup-java makes the LAST
version listed the default, which is why 17 comes second.

### supply-chain.yml §5

Above: `- name: Vulnerability scan (Trivy, gate on HIGH/CRITICAL)`

--- Dependency / vulnerability scan, gating the release ---
The pin carries its `v`. It used to read `@0.24.0`, and that tag has never existed: every release of
this action is tagged `v0.24.0`, `v0.36.0`. GitHub resolves an action ref before running any step, so
the job died in *Set up job* — before checkout, before the build, before the SBOM — with
"unable to find version `0.24.0`". Nothing downstream of it has ever executed.

It survived from 2026-08-30 to the first release because of the trigger three lines from the top of
this file: `branches: [main]`, in a repository whose only branch is not named main. An unresolvable pin
inside a workflow that never fires is undetectable by construction — the outer absence hides the inner
one, and neither is visible to a reader of the YAML, where both look correct.

v0.36.0 rather than v0.24.0, which is what the missing `v` was reaching for: this step has never run,
so there is no behaviour to preserve by choosing the older one, and a two-year-old scanner is a worse
default than a current one. All five inputs below exist at v0.36.0 and `scan-ref` still defaults to `.`,
checked against that tag's action.yaml rather than assumed.

### supply-chain.yml §6

Above: `- name: The image name, lowercased`

--- The image name, lowercased, in ONE place ---
`ghcr.io/${{ github.repository }}` is not a valid image reference for this repository: the owner/name is
`sdybiec/EMFStore-NG` (since 2026-12-18 `sdybiec/Vellum`, which needs the same lowercasing) and OCI requires a lowercase repository path, so `docker build -t` refused it with

    invalid tag "ghcr.io/sdybiec/EMFStore-NG:<sha>": repository name must be lowercase

That was true on the day the step was written and the step had never once run, so nothing said so. The
comment below is about a gate being removed *so that the image would build on every commit* — it was
removed, and the build still never happened, because the workflow's own branch filter matched no branch
here. Two absences stacked: an ungated step inside a workflow that never fired, containing a tag that
could never have been valid. `ContainerBuildTest` guards this step by asserting its body carries no
`refs/tags/` — the shape, which was right, and not whether it works, which was not.

Computed once into $IMAGE rather than lowercased at each of the four use sites, because four copies of
the same incantation is four chances for one of them to be missed — which is the shape of the Jetty
version that was stated five times, and of the six release version surfaces that need a script to stay
in step.

### supply-chain.yml §7

Above: `- name: Build image`

--- Build the container image on EVERY run ---
This step used to be gated on `startsWith(github.ref, 'refs/tags/')`, so it ran only on a release tag.
The Dockerfile then went stale through the reactor split and stayed broken: the one step that would
have caught it was the one step that never ran on an ordinary commit, and it would have failed at the
moment it mattered most. Building unconditionally is what stops that recurring — only *publishing* is
release-gated below. ContainerBuildTest fails the suite if this gate comes back.

--- And it resolves from this job's Maven repository first ---
`--build-context m2=$HOME/.m2/repository` hands the image build the repository the `Build + test` step has
just filled, and the Dockerfile gives it to Maven as a read-only `maven.repo.local.tail`. The image build
used to start from an empty repository and fetch the whole server closure from Maven Central again, on
every run: on 2026-12-21 Central answered 429 Too Many Requests for six minutes and failed a docs-only
merge to main. Built offline from an empty repository with this job's repository as the tail, the build
needs nothing from Central; without the tail it stops at the first plugin. ContainerBuildTest fails the
suite if either half of the pair is dropped.

### supply-chain.yml §8

Above: `- name: Smoke-test image`

Smoke-test what was built. An image that builds but cannot start is the next failure mode after one
that cannot build — and with no configuration the server comes up as a single in-memory node, so
/healthz is reachable without a database.

### supply-chain.yml §9

Above: `postgres-dialect:`

The PostgreSQL dialect gate. PostgresStoreIntegrationTest is disabled unless POSTGRES_URL is set, and for a long
time nothing set it: the gate existed, was documented as the check on dialect-sensitive SQL, and had never run
anywhere. Measured against a real PostgreSQL 16: 0.3 seconds for five tests.

This job was added to fix that and did not: its own mvn line passed -DfailIfNoSpecifiedTests, which Surefire 3
ignores (it reads -Dsurefire.failIfNoSpecifiedTests). With -am the reactor therefore failed on repository-core,
the first module with no matching test, BEFORE reaching the test the job exists to run. A control that exists,
is documented, and is unreachable -- one layer out from the code, in the command meant to invoke it.
SurefirePropertyNamesTest now guards the property name.

It is not redundant with the H2 suite, and that was established by falsification rather than argument. The ACL
upsert is deliberately vendor-neutral (delete-then-insert). Replacing it with H2's `MERGE INTO acl KEY(...)` —
the shortcut a developer working against H2 naturally reaches for — leaves JdbcAclStoreTest and
JdbcAclStorePersistenceTest passing 6/6, and fails here with `PSQLException: syntax error`. Nothing else in
the repository can see that class of defect.

### supply-chain.yml §10

Above: `- name: Set up JDK 17, with a JDK 21 toolchain`

JDK 17 stays the default, so the reactor still proves it runs on 17. JDK 21 is listed too, so setup-java
writes a toolchain for it: com.vellum.rcp.ui compiles with a JDK 21 toolchain. setup-java makes the LAST
version listed the default, which is why 17 comes second.

### supply-chain.yml §11

Above: `- name: 'Postgres: fleet-shared JDBC stores against a real PostgreSQL'`

-Ppostgres-it supplies the PostgreSQL JDBC driver, which is not a default dependency (the offline local
build must not need it). Without the profile the class still compiles — it imports no PostgreSQL type —
and would fail at runtime on "No suitable driver", so the profile and the env var are a pair.

### supply-chain.yml §12

Above: `run: mvn -B -ntp -Ppostgres-it -pl repository-server -am -Dtest=PostgresStoreIntegrationTe`

BOTH classes, named. PostgresPartitionedReadIntegrationTest was added for partition-scoped reads,
whose saving lives in `versions.data` — the one column whose storage class differs by dialect (BYTEA
here, BLOB on H2) — and naming only the first class meant the second compiled, self-skipped nowhere,
and simply never ran on this tier. A glob (`Postgres*IntegrationTest`) fixes that and breaks
EnvGatedSuitesAreWiredTest, whose whole job is reading this `-Dtest=` list to check that a
self-disabling suite is run by a step that sets its variable: it cannot expand a pattern, and said so
by reporting its own scan as the suspect. So the list is explicit, and a third class forgotten here is
caught by InvocationInventoryTest's count reconciliation against the verification map.

### supply-chain.yml §13

Above: `replay-skip-rule:`

The replay tool's skip rule decides what NOT to run, so a bug in it is silent by construction: it can only
cause a row to be skipped that should have been replayed, and the report then reads "skipped" rather than
anything red. That is the one place in the falsification apparatus where being wrong looks exactly like
being right, so it is checked directly. `--self-test` runs the rule against a real manifest row and against
the one decay this manifest has on record (clientkit-validator-join at 6fad980); it runs no Maven and no
tests, so it costs a checkout and a second.

fetch-depth: 0 because the recorded-decay case reads two historical commits; it degrades to a reported skip
rather than a failure when the history is not there, which a shallow checkout would silently turn into.

### supply-chain.yml §14

Above: `docs-site:`

The release gate, run on every ordinary build rather than only on release day.

It answers one question — does every place this project states a version agree? — across four syntaxes and
six kinds of file that no single tool owns: Maven poms, OSGi manifests, feature.xml, .product, and the target
platform's hand-written copy of this project's own coordinates. Each is correct in isolation while
disagreeing with the others, and nothing reconciles them, so drift here is invisible right up to the moment
it is expensive: a p2 repository saying one number and Maven artifacts saying another, published together.

Running it here rather than only in `release` is the whole point. A gate that first runs on release day
reports its findings when the only remaining options are "ship it wrong" and "abandon the release", and it
will have accumulated every drift since the last one. Here it fails on the pull request that caused it.

--self-test second, for the reason the replay tool has one: this is a check made entirely of absences, and a
parse that stops matching finds nothing and passes. It corrupts each surface in memory and asserts the rule
notices — which caught a false rule on its first run, before that rule had ever been believed.
The docs site (docs-site/), built strict, and its guards proved.

One script, two halves: `mkdocs build --strict`, which fails on a broken link, a missing image or a code block
that has drifted from the tested source it quotes; then the same build of a temporary copy with each of those
faults injected, every one of which must fail it. The second half is the reason this is a script and not a
`mkdocs build` step: the first run of those injections "passed" all three, because the builds ran with `-q`,
which hides warnings, and a hidden warning does not fail a strict build. It is also the reason the local
runner sees it at all: run-ci-tiers.mjs recognises `python3 <script>.py`, and a bare `mkdocs` step would run
here and never there. build.py provisions its pinned MkDocs itself, outside the tree; see its docstring.

## transpiled-engine.yml

### transpiled-engine.yml §1

Above: `name: transpiled-engine`

The Node-only tiers over the J2CL-transpiled engine: the merge-parity gates and the engine-soak harness.

Two different questions over one substrate — the transpiled engine running under Node, with no browser, no wire
and no server:

  parity  — does it reproduce the Java goldens, byte for byte?
  the engine-soak tier — does the offline sync loop converge under adversarial scheduling, crashes, containment
    cascades and a rejecting server?

They share a workflow because they share their prerequisites exactly: a JDK to build the engine bundle, and
Node. No server dist, no Chromium, no npm install. One bundle build (21 s) serves both, and the whole job is
about two and a half minutes. (This file was `merge-parity.yml` when first added, before the engine-soak tier
joined it. The job was "about a minute" until containment scenarios landed in the soak on 2026-09-15 and took it
from 36 s to 101 s — the cost of a layer that CREATES elements rather than editing a fixed seed model, so each of
its scenarios ends three to four times larger and every per-op oracle pays for it.)

## The parity gates

Five Node runners replay the committed golden corpus (`vellum-client-web/parity/merge/`, 19 fixtures) through
the transpiled `MergeCoreBundle` and assert exact agreement with the bytes the Java `Merger` + `WireCodec`
produced:

  run-parity            one-shot mergeJson                                        19 fixtures
  run-parity-worker     the same, behind the Web Worker RPC boundary + write lock  19
  run-parity-session    the stateful record → applyIncoming loop                   19
  run-parity-store      the offline client loop over async stores, incl. reload    19
  run-parity-conflicts  the conflict / resolve verbs                               18 checks

and a sixth over a *different* corpus (`vellum-client-web/parity/conformance/`, 8 fixtures), added with ADR
0019 slice 6:

  run-parity-conformance  metamodel-conformance verdicts (validateJson)            8 fixtures

Measured: ~2 s for all five runners. Why they belong in CI: this is the only thing standing between "the Java
engine is correct" (which the reactor gates) and "the engine users actually run in a browser is correct". A
transpile-level divergence is invisible to every Java test and to every vitest suite.

## Engine-soak

59 seeded scenarios (19 base + 40 under `--soak`) of N `WorkspaceHost` actors over in-memory stores, diverging
and then contending against one shared in-memory server that validates every change package server-side. This
is where the *deep* oracles live — serial replay, reverse-cancellation, INV-1, the merge-algebra axiom, detector
self-agreement — plus adversarial delete-vs-reference, mid-edit crash with durable recovery, and mid-commit
ack-lost recovery proving exactly-once. Measured 36 s.

It overlaps the Maven reactor's oracles by design, but not in substrate: the reactor proves those properties of
the *Java* engine, and this proves them of the transpiled one, over the browser client's own store and sync-loop
code. Neither subsumes the other.

This is its own workflow rather than a job in `browser-e2e` because the prerequisite sets barely overlap, and
running separately means it runs in parallel — so it costs no wall-clock at all.

### transpiled-engine.yml §2

Above: `name: transpiled-engine`

ON NOT RUNNING PER COMMIT. The `push:` trigger was removed on 2026-09-16, by decision, to stop spending
included Actions minutes on every commit. NOTE that this repository's default branch IS the working
branch and pull requests are not currently used, so "it still runs on PRs" means it does not run at all
until one exists. Dispatch it by hand, or open a pull request, before trusting a change.

### transpiled-engine.yml §3

Above: `- name: Set up JDK 21`

JDK 21 because this job's whole purpose is the J2CL bundle below, and
org.kie.j2cl.tools:j2cl-maven-plugin:0.23.8 refuses to run on anything older:

    Required Java version 21 is not met by current version: 17.0.20.1

This said 17 and had never been executed, because the workflow's branch filter matched no branch here.
The first run after that was fixed failed on this line, then failed seven more times downstream with
"transpiled bundle not found" -- one cause wearing eight hats. Invisible locally, where the default JDK
is 21 and nothing ever sets JAVA_HOME to 17; release.yml already pinned '21' and was the counter-example
sitting in the tree the whole time.

Only the TOOLCHAIN moves. maven.compiler.release stays 17, so the bytecode is unchanged and still loads
on a 17 runtime -- the same arrangement repository-rcp documents for Tycho. The gates that exist to
prove 17 compatibility (supply-chain, windows-build) deliberately keep their JDK 17 and both pass on it.

### transpiled-engine.yml §4

Above: `- name: 'Parity: one-shot merge (mergeJson)'`

`loadFixtures()` throws unless the corpus is at least 19 fixtures AND still spans all six operation
families. Every runner below prints `${fixtures.length}/${fixtures.length}`, so a corpus that was emptied
or narrowed would not fail them — it would make them print a tick over nothing, which for a gate whose
whole subject is the corpus is the worst available outcome. That guard lives in `load-bundle.mjs`, the one
choke point all four fixture-driven runners share.

`if: ${{ !cancelled() }}` per step: five gates in one job, and "which ones diverged" is the question a red
run has to answer. Each still fails the job.

### transpiled-engine.yml §5

Above: `- name: 'Parity: metamodel conformance verdicts'`

The sixth runner, and the only one over a different corpus: metamodel conformance (ADR 0019 slice 6). The
browser does not reimplement the schema rules — it runs the server's own validator class over a data
projection of the `.ecore` — so what is left to prove is the compiler, and this is the shape most exposed
to it: type checks are `instanceof` over boxed types and the messages embed rendered values, which is
exactly where J2CL's `Double.toString` already diverged once.

### transpiled-engine.yml §6

Above: `- name: 'Engine-soak — replay + shrink self-test (planted fault)'`

the engine-soak tier's replay + delta-debug shrinker, exercised against a *planted* finding-#1 fault: the full plan must
fail, the minimised plan must still fail, and two shrinks must agree. 1 s, and it is the only thing that
holds the shrinker to its claim — a debugging aid with no passing self-test is a claim, not a tool, and
this one is only ever reached when something has already gone wrong.

## web-ci.yml

### web-ci.yml §1

Above: `name: web-ci`

Browser-tier (TypeScript) build + unit tests (ADR 0015).

The Java reactor is built and tested in CI by the `supply-chain` workflow (`mvn verify`), but the whole
web/TypeScript tier — the offline-first `@emf-vellum/client`, the React/Svelte/Vue framework adapters, the
`@emf-vellum/desktop` sidecar host, the example SPAs, and the `create-vellum-app` starter template — had no CI at all. This workflow is that gate: it
typechecks and runs the vitest suites for every web package on a PR (and on a push to the default branch),
so a regression in the browser tier fails a check instead of only a developer's local run.

What it does NOT run: the real-browser + live-server E2E exercises under `vellum-client-web/e2e`, and the native
installer build (`desktop-installers`, manual dispatch). This job is the fast unit-level gate: Node + vitest
only, no Java, no browser download.

Six of those E2E tiers ARE gated per-PR now, in the `browser-e2e` workflow: the browser-storage and multi-process tiers (the transpiled
engine in real Chromium against a real server) and the four live conformance-contract bindings. They live in
their own workflow rather than here because they need a JDK, two Maven-built artifacts and a Chromium download,
which is a different shape of job from this one; keeping them separate is what lets this stay the fast gate.
The rest of `e2e/` — the SPA-through-the-UI exercises — is still run by hand; see
docs/design/verification-map.md.

### web-ci.yml §2

Above: `name: web-ci`

ON NOT RUNNING PER COMMIT. The `push:` trigger was removed on 2026-09-16, by decision, to stop spending
included Actions minutes on every commit. NOTE that this repository's default branch IS the working
branch and pull requests are not currently used, so "it still runs on PRs" means it does not run at all
until one exists. Dispatch it by hand, or open a pull request, before trusting a change.

### web-ci.yml §3

Above: `- name: '@emf-vellum/client — install, build, typecheck, test'`

@emf-vellum/client is the base package every other one links to via a `file:` dependency, and its exports
resolve to dist/ — so it must be installed AND built before any consumer installs or tests.

The e2e package is installed because several suites import `e2e/harness.mjs`, which loads `playwright`
from e2e/node_modules. That installs the package only; no browser is downloaded.

`test:no-artifacts` is the whole suite except the two files that need the built server dist, the engine
bundle and a JDK, none of which this Node-only job has. browser-e2e runs them after building both, and
freshness.test.ts checks that both halves stay in place.

### web-ci.yml §4

Above: `- name: '@emf-vellum/svelte — install, build, typecheck, test'`

The build is here for the example SPAs, not for this package: @emf-vellum/svelte and @emf-vellum/vue are
consumed through `dist` (their `types` and `exports` both point there), and the two example steps
below import them. Their own typecheck and test pass from source without it, which is why it was
missing -- a build only a *dependant* needs is one nothing in this step would have noticed.

### web-ci.yml §5

Above: `- name: 'create-vellum-app — install, test (drift guards)'`

The starter template. `npm test` is the drift guards and the scaffolder's contract, which need nothing but
this checkout. Its `npm run verify` — which scaffolds all three templates and really builds them — is NOT run
here: it needs the example apps' installed node_modules and the Maven-built J2CL bundle, both of which put it
in the same class as the e2e exercises this workflow deliberately leaves out.

## windows-build.yml

### windows-build.yml §1

Above: `name: windows-build`

The reactor, built and tested on Windows.

WHY THIS EXISTS. The Java reactor was built in CI only on ubuntu-latest (the `supply-chain` workflow's
`mvn verify`). Every check was green for months while six real defects sat in the tree, because each one
is invisible on Linux by construction rather than by luck:

  1. Guards filtered paths with `p.toString().contains("/src/main/")`. On a `\`-separated path that matches
     nothing, the walk yields nothing, and a check that finds nothing PASSES. Around a dozen docs guards were
     auditing empty sets; the manifest's subject check declared all 222 rows stale.
  2. A hidden-segment test asked the absolute path instead of the relative one, so a checkout under any dotted
     parent excluded the whole repository from its own scan.
  3. A relativized path compared against a `/`-spelled literal. A present document read as missing, and the two
     files SchemaSourceOfTruthTest exists to PERMIT read as violations of it.
  4. ChildProcessLauncher called Path.of on a value documented to accept a literal classpath. A real Windows
     classpath is `C:\a.jar;C:\b.jar`, where a colon outside position 1 is illegal and Path.of THROWS. On Linux
     the same string is `/a:/b`, a legal path, so the check fell through and returned the right answer for the
     wrong reason. Local Vellum could not start.
  5. The SSE subscription's read loop never consulted the flag its own close() sets, so an event arriving in
     the window between the flag and the socket close was still delivered — the workbench applying an update
     after the user switched Real-time Updates off. Timing-dependent, and the window is wider on Windows.
  6. ServerHandle.stop() issued a forcible kill and never waited on it, so "stopped" could return while the
     child was still dying. Harmless where deleting an open file is an ordinary unlink; an error on Windows.

Four of the six were only ever going to be found by running here. Three were in production code, not tests.
That is the case for this workflow: not that Windows is a supported deployment target, but that it is a
supported DEVELOPMENT platform, and a platform nothing builds on is a platform that quietly stops working.

WHAT IT DOES NOT DO. It does not sign, scan, publish, or build an image — `supply-chain` owns all of that and
duplicating it here would double the release surface for no extra signal. This runs the reactor and nothing
else, because the reactor is the part whose behaviour differs.

ON LINE ENDINGS. No `core.autocrlf` step is needed and none should be added. The runner image sets
`core.autocrlf=true` globally, but `.gitattributes` pins `* text=auto eol=lf`, and the attribute beats the
config on checkout — verified, not assumed, by cloning with autocrlf=true and finding zero CRLF files.
WorkingTreeLineEndingsTest runs first in the reactor and fails loudly if that ever stops being true.

### windows-build.yml §2

Above: `name: windows-build`

ON NOT RUNNING PER COMMIT. This workflow lost its `push:` trigger on 2026-09-16, by decision, to stop
spending about twenty included Actions minutes on every commit — it bills at 2x on windows-latest and was
43% of the cost of a push.

WHAT THAT ACTUALLY COSTS, measured rather than assumed. It is narrower than it first looks, and the first
version of this comment got it wrong. `supply-chain`'s sbom-scan-sign job runs the SAME `mvn verify` over
the same reactor on ubuntu-latest, on every push. On 2fc3cdf both workflows went red for one cause —
BinaryVersionCodec could not encode a ReparentOperation — and the Linux job reported it six minutes
sooner. So what a push loses here is NOT the reactor: it is the reactor ON WINDOWS, which is only the
platform-specific class this file's header documents (a `\` separator that makes a path filter match
nothing, a literal classpath that Path.of rejects, a stop that does not wait). Those are the four defects
nothing else in the repository can see; the other two of the six were ordinary and Linux would have found
them.

Still worth knowing: this tier has no local substitute at all (`ci-tiers.mjs` cannot run it — the whole
point is a windows-latest runner), and this repository's default branch IS the working branch, so "on PR"
is not the usual safety net. Until a pull request exists this does not run. Dispatch it by hand before a
release, which is when the platform-specific class actually matters.

OFF PULL REQUESTS from 2026-12-11 and BACK ON 2026-12-12, by decision: it was taken off for its Actions minutes,
and the repository is now public, so pull requests run it at no cost.

### windows-build.yml §3

Above: `concurrency:`

The other five gate workflows have carried this block since they were written; this one and `supply-chain` were
the two that did not, and the omission is worth more here than anywhere else in the tree. A superseded run on
windows-latest is billed at 2x, so every push that landed while the previous one was still building spent about
twenty included minutes answering a question about a commit nobody was waiting on any more.

### windows-build.yml §4

Above: `timeout-minutes: 30`

The reactor takes about ten minutes here. Without this the job inherits GitHub's 360-minute default, which
on a 2x-billed runner is 720 included minutes from a single hang — more than a third of the monthly
allowance, spent by one stuck job. 30 leaves room for a slow runner without leaving room for that.

### windows-build.yml §5

Above: `- name: Set up JDK 17, with a JDK 21 toolchain`

JDK 17 stays the default, so the reactor still proves it runs on 17. JDK 21 is listed too, so setup-java
writes a toolchain for it: com.vellum.rcp.ui compiles with a JDK 21 toolchain. setup-java makes the LAST
version listed the default, which is why 17 comes second.

### windows-build.yml §6

Above: `- name: Build + test`

The same command a developer runs, and the same one `supply-chain` runs on Linux. Deliberately not
narrowed to a subset: the defects above were spread across the docs guards, the client, the client-kit
and the integration tests, so any subset chosen in advance would have missed some of them.

### windows-build.yml §7

Above: `- name: Upload surefire reports`

The whole point of this job is to see failures that cannot be reproduced on the machine most of this
is developed on. A red run whose only evidence is a truncated console line costs a round trip to
somebody with a Windows box; the reports carry the stack traces and the standard output that go with
them. `if: failure()` so a green run uploads nothing.

## The Maven cache

Written 2026-12-18, not moved from a workflow comment. Above: `Maven repository cache, this job's own`, in each of
`ci.yml`'s five Maven jobs.

ONE CACHE PER JOB, BECAUSE A SHARED ONE IS SAVED BY WHICHEVER JOB FINISHES FIRST. Until this date each job set
`cache: maven` on `actions/setup-java`, whose key is the OS and a hash of every `pom.xml`, and nothing else. So the
four Linux jobs shared one key, and a cache is written once per key, by the first job to finish without one. The
jobs need different sets: `postgres` builds `repository-server` and its upstream with `-Ppostgres-it`, `java` the
whole reactor, `workbench` adds Tycho and p2, `browser` the engine bundle. Whichever saved first, the others
restored a set that lacked what only they use, and downloaded it from Maven Central on every run. Three runs on
2026-12-18 failed on Central answering HTTP 429 for exactly such downloads, one of them a `postgres` job that had
restored the cache and still had to fetch the PostgreSQL driver's POM. The day's three releases, each a version bump
that changes every `pom.xml` and so the key, made every job miss at once.

The key is now the OS, the job's name and the POM hash, so each job saves and restores its own set. `restore-keys`
falls back to the same job's newest cache when the POMs change, so a version bump costs the few artifacts that
changed rather than the whole repository. This project's own artifacts, `com/humanfactor`, are left out: the jobs
build or install them, and restoring an older version's would only make the freshness guards' job harder.

What this does not do: it cannot stop Central from rate-limiting a runner that does need to download, such as a
first run after a dependency changes. It only stops jobs downloading what they had already fetched.

AND A JOB WITH NO CACHE OF ITS OWN STARTS FROM ANOTHER'S, AND A FAILED JOB STILL SAVES. Added the same day, after
the first pull-request runs with the new keys. A pull request's run restores only caches saved on its own branch or
on `main`, and `main`'s first run with the new keys was still going when three pull requests started theirs, so
every Maven job of all three restored nothing and downloaded its whole repository from Central at once; two of them
failed on HTTP 429 before building anything. Three changes:

- `restore-keys` ends with `maven-<OS>-`, so a job with no cache of its own, as after a change of key, restores the
  newest cache of any job on that OS and downloads only what it lacks. It still saves under its own key.
- The cache is restored and saved as two steps (`actions/cache/restore`, `actions/cache/save`), and the save runs
  whenever the job was not cancelled and did not restore its exact key. `actions/cache` saves only after a job
  succeeds, so a job that kept failing, as `postgres` and `browser` did on `main` that week, kept no cache and
  downloaded everything on every run. A failed job saves under its key plus `-partial-<run id>`, which the first
  `restore-keys` entry (the full key as a prefix) restores, so a partial set helps the next run without taking the
  key the complete set is saved under.
- `.mvn/maven.config` raises Maven's retries of a refused download from 3 to 8, starting 10 s apart. Maven 3.9's
  resolver already retries HTTP 429 and 503 and honors `Retry-After`; three tries were not enough that day. Measured
  against a local server that refuses each file five times with 429: without the file, `dependency:get` failed after
  four attempts; with it, it succeeded.

## The base images

The `java` job builds the server's image on two base images, and the `postgres` job runs a third. Each was pulled from a public
registry on every run, and public registries refuse GitHub's runners in turn: Docker Hub for over an hour on 2026-12-16,
then `public.ecr.aws`, which had replaced it, with "Data limit exceeded" on runs of pull requests 88, 90 and 91. Every one
of those runs had passed its tests, and needed a re-run to say so.

Now `deploy/base-images.sh` puts the images into the runner's Docker first, and the build and the database use what is there:

- **From GitHub's cache**, one file per job. An exact hit pulls nothing at all.
- **Refreshed weekly**, because a tag such as `17-jre` moves when its base gets security fixes. The key names the week, so
  the week's first run pulls; a release tag always pulls. If nobody serves the image then, last week's copy is used, with
  a warning, and is not saved under the new week.
- **From three registries** that serve the same Docker Official Images, three rounds of them, when there is no copy at all.

PostgreSQL is started by a step because a job's `services:` are pulled before any step runs. The runner has a PostgreSQL of
its own, which would need no image, but it is version 18 and changes with the runner; the gate is about 16.

Checked with Docker 29 and every registry blocked: a build on both cached base images succeeds and the cached
PostgreSQL 16 answers, while with no copy the script fails and says so. `ContainerBuildTest` refuses an image in `ci.yml` that
does not come this way.

## The Sapwood example

Written 2026-12-19, not moved from a workflow comment. Above: `@emf-vellum/example-sapwood — install, typecheck, test` in
the `web` job, and `Sapwood example: two browsers edit one project as a Sapwood model` in `browser`.

THE FIRST CI FOR A SAPWOOD MODEL IN A BROWSER. `vellum-example-sapwood` is ADR 0022 phase 5's example app: it reads a
project's own `.ecore` from the server, builds a Sapwood model of it, and edits it through `@emf-vellum/sapwood`. Until it,
`@emf-vellum/sapwood` ran only in Node, on the testkit's engine, and nothing in CI ran it at all. The `web` step typechecks the
app and runs its unit tests (the metamodel loader and the reflective view, against a real Sapwood model; no engine, so it
needs nothing the `web` job lacks). The `browser` step builds the app with Vite, serves it from the live server, and
drives two Chromium clients through retitles, an add and a delete, each synced and each read back from the other client
and from the server's head; it needs the engine bundle and the server dist, which only `browser` builds.

BOTH STEPS INSTALL `vellum-sapwood-web` FIRST. The app links the binding by `file:`, and the binding's own `node_modules`
holds the Sapwood it was written against. Vite's `resolve.dedupe` and the app's `tsconfig` `paths` then send every
import of Sapwood and of `@emf-vellum/client` to the app's copy: two copies of Sapwood's core in one page make an object
from one not an `EObject` to the other, which is how the spike's tests once all failed (ADR 0022 §11j).

What this does not cover: the binding's own test suite, which still runs only by hand.

SINCE THE NPM PREPARATION THE BINDING IS BUILT. `@emf-vellum/sapwood` now publishes `dist/`, like the other packages, so
both steps run its `build` after its install and before the app's: the app resolves the binding through `dist`, and the
dist freshness guard covers it as it covers every `file:`-linked dist.

## The engine package

Written 2026-12-20, not moved from a workflow comment. Above: `@emf-vellum/engine — test` in the `web` job.

`vellum-engine-npm` is `@emf-vellum/engine`: the three transpiled J2CL bundles, packed into the package by `prepack`,
and the `vellumEngine()` Vite plugin that serves them. Until it, each of the four example apps and the `_base` template
held its own copy of the plugin, of a `src/engine-bundles.ts` holding the bundle URLs, and of an `engine-bundle-dir.mjs`
naming the Maven output; a drift test kept the copies equal. Now they import the plugin and the URLs from the package,
and the package is the one place the bundle directory is named. In this repository it finds the Maven output; an
installed copy finds the `bundles/` that `prepack` wrote.

Its tests are pure (the URL list, the ordering of hashed and packaged names, the refusals), so the step needs no
install and no engine build. The apps' own steps are what show the plugin works: `create-vellum-app`'s `verify`
asserts each generated app's build emits the three bundles, and the `run-spa-*` tiers load them in a browser.

## The npm rehearsal

Written 2026-12-20, not moved from a workflow comment. Above: `npm rehearsal: the packed packages, installed into an
empty project` in the `browser` job.

EVERY OTHER CHECK SEES THE PACKAGES THROUGH `file:`. The example apps, the starter templates' `verify` and every test
link `@emf-vellum/*` by path, so a file left out of a package's `files`, a `file:` link left in a published
`package.json`, a type that resolves only from source, or an engine that loads only from the Maven output pass all of
them. `tools/npm-rehearsal.mjs` packs every publishable package with `tools/npm-pack.mjs` (which replaces the scoped
`file:` links with the lockstep version, as a publish will), installs the tarballs together into an empty project with
their peers from the registry, imports every export, typechecks every typed entry point, loads the engine through the
installed testkit and applies an edit with it, and builds a `create-vellum-app` React app whose `@emf-vellum` links
point at the tarballs, checking the build emitted the three engine bundles.

IT IS IN `browser` because that job alone has the engine bundle, which `@emf-vellum/engine`'s `prepack` copies into the
package. It builds the testkit first, the one package the job otherwise installs without building, and it refuses to
pack a stale dist or a stale engine bundle. It needs the npm registry for third-party packages; it publishes nothing.

What it does not cover: a browser. The packaged engine is loaded in Node and the starter app is built, not run; the
`run-spa-*` tiers run the same bundles in Chromium, through `file:` links.
