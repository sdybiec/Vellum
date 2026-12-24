# Releasing Vellum

Five steps, and only one of them is irreversible.

```
mvn -Pbump -Dnewversion=X.Y.Z validate     # 1. state the new version everywhere
git commit -am "chore: state version X.Y.Z everywhere, ahead of the vX.Y.Z tag"
java tools/ReleaseGate.java --tag vX.Y.Z   # 2. prove every place agrees
git tag -a vX.Y.Z -m "Vellum X.Y.Z"        # 3. name that commit -- local, and still undoable
git push origin vX.Y.Z                     # 4. the irreversible one
                                           # 5. publish the draft release
```

**Step 3 was missing from this list.** It read as four steps, and the fourth pushed a tag that nothing
in the list had created: `git push origin vX.Y.Z` then stops with *src refspec vX.Y.Z does not match
any*, which costs somebody the time it takes to work out that the procedure is incomplete rather than
their checkout. Nothing is published wrongly by the omission — it fails before the irreversible step —
but the one document a person follows while cutting a release is the wrong place to leave a gap.

The `v` prefix is what `release.yml` fires on, and the tag is annotated so the release carries an
author, a date and a message of its own rather than borrowing the commit's. The gate at step 2 takes
the tag as a string and does not need it to exist yet, which is why it comes first: a disagreement is
cheaper to find before there is a ref to delete.

## Why the bump comes first

**A tag is a claim about a commit, not an instruction to mutate one.** `tools/ReleaseGate.java` refuses
unless every place this project states a version already says what the tag says, so a release is
reproducible from its tag: check it out, build it, get those artifacts. A workflow that ran
`versions:set` and committed would publish something that never existed in the history anybody
reviewed.

The version lives in more places than Maven's own poms — the transpiled engine's coordinates and the
server image's tag among them, and since 2026-12-20 the publishable npm packages (`@emf-vellum/*`, every
`package.json` not marked `private`), which move in lockstep with the Maven version — which is why the bump is one
command rather than `versions:set`. The
gate knows every place and names each one that disagrees; it has a `--self-test` that breaks each
surface in memory and checks it notices, and it runs on every ordinary build through `ci.yml`'s `checks` job,
so it is not first exercised on the one commit where being wrong is least recoverable.

## What the tag push does, and what cannot be undone

Pushing `vX.Y.Z` runs `.github/workflows/release.yml`, which gates, builds and tests the full reactor
on that commit, then:

1. **Deploys the Maven artifacts to GitHub Packages.** This is the irreversible step. **A published
   version number cannot be withdrawn** — not retracted, not re-cut. Everything before it is a
   rehearsal and everything after it is editable.
2. Builds the SDK p2 repository and both products, and asserts it collected an archive per platform
   rather than trusting a glob. (The first rehearsal found the original glob publishing a
   Windows-only product set, because Tycho archives linux and macOS as `.tar.gz`.)
3. Creates the GitHub release **as a draft**, with those assets attached.

## Why the release is a draft

Because by then the irreversible part has already happened, and the release object is the last point
at which a person can look at what was actually built, read the asset list, and decide. Published
directly, that decision was made by a `git push` and nothing afterwards.

It is also the only place the notes can say anything. `--notes` in the workflow is a fixed string,
identical for every version; it cannot describe what a release changed. Write that in the draft,
then publish.

Nothing downstream reads a release as a signal — the p2 repository is consumed by unzipping an
attached asset, and anyone who needs it before the draft is published can take the same zip from the
workflow run. If that stops being true, the `--draft` flag is the line to revisit.

## Releasing without pushing a tag

An agent sandbox cannot push a tag (its proxy refuses tag pushes), so the release workflow can create
the tag itself. In the Actions tab, run **release** on `main` with the tag, e.g. `v1.0.0`, and
**publish** ticked. The run:

1. gates, as for a pushed tag, and also refuses unless it is running on `main` and the tag does not
   exist yet;
2. verifies the reactor;
3. creates the annotated tag on the commit it checked out, after verify passes and before anything is
   published, then starts `ci` on the tag, because a tag created by the workflow's own token
   starts no other workflow;
4. publishes exactly as a tag push does: Maven artifacts, assets, a draft release.

Run it on the commit the bump is on, so the gate passes; the commit is `main`'s head when the run starts.
Pushing the tag yourself still works and remains the usual path.

## If the run fails

Open the failed run and choose **Re-run failed jobs**. It accepts the tag the first attempt created, uploads only
the Maven modules GitHub Packages does not have yet, and goes on to the draft release. Don't delete the tag and don't
start a new run: a new run refuses a tag that exists. Two failures need a person: a tag on a different commit, and a
module that reached GitHub Packages in part, which the run names. Delete that version of that package, then re-run.

This is for a failure that has nothing to do with the code, such as a lost download. If the code has to change, the
fix is a new version.

## Rehearsing

`workflow_dispatch` on the release workflow, with the tag as input and **publish** left unticked: it gates, verifies the reactor and
builds every asset, and publishes nothing — no Packages deploy, no release object. The tag need not
exist yet. Use it when the release process itself has changed; the expensive half of a release is
worth testing without spending the irreversible half.

## Publish to Maven Central

Once the release workflow has created a tag, the same version's **libraries** can go to Maven Central,
where anyone resolves them with no repository entry and no token. Run **central** (Actions → central →
Run workflow) and pick the release's tag `vX.Y.Z` under *Use workflow from → Tags*. It refuses any ref
that is not a `vX.Y.Z` tag, runs the same gate as the release, skips a version Central already has, and
builds the root POM's `central` profile: each library's jar with a sources jar, a javadoc jar and GPG
signatures, uploaded through the Central Portal (<https://central.sonatype.com>) with
`central-publishing-maven-plugin`.

The validated deployment then waits in the Portal: open *Publishing → Deployments* and press
**Publish** on "Vellum X.Y.Z". Tick the workflow's `auto_publish` to skip that step. It reaches
`repo1.maven.org` within about 30 minutes.

**Only the libraries go.** GitHub Packages takes every module; Central takes the parent POM, the core,
client and server, H2 storage, the EMF adapter, the Hessian transport, the client kits and testkit, both
CLIs, the `vellum-sdk*` aggregates, `com.vellum.ui.host` and the SWT editor core: eighteen artifacts.
The tests, samples, build tooling, the browser engine's transpile inputs, the server distribution and the
workbench are listed in the profile's `excludeArtifacts`. A module added to the reactor is published
unless it is added there too, and `ThePublishedApiMovesOnlyWhenSaidSoTest` then requires its public
signatures to be pinned in `published-api.txt` or a reason recorded for not pinning them.

**Central versions are permanent**, more so than GitHub Packages: a published version can never be
changed, deleted or re-published. **The sources jars make the source public.** And the first version
on Central is 1.0.1: the workflow builds the tag's own commit, and `v1.0.0` predates the `central`
profile.

### One-time setup

The groupId `com.humanfactor.emf` publishes under the **`com.humanfactor`** namespace, already verified
for ModelForge and used by Tessera, so the Portal account, namespace, user token and signing key are
theirs. This repository needs the same four secrets (Settings → Secrets and variables → Actions):

| Secret | Value |
| --- | --- |
| `CENTRAL_TOKEN_USERNAME` | the Portal user token's username (not your Portal login) |
| `CENTRAL_TOKEN_PASSWORD` | the Portal user token's password |
| `GPG_PRIVATE_KEY` | `gpg --armor --export-secret-keys KEY_ID` |
| `GPG_PASSPHRASE` | that key's passphrase |

The workflow checks all four first and names any that are missing.

### Rehearse without uploading

To see exactly what would be uploaded, build and sign the bundle locally with your own key and no
upload:

```sh
mvn -Pcentral -DskipTests -DskipUpload=true deploy
unzip -l target/central-publishing/central-bundle.zip
```

The plugin wants a `<server>` with id `central` in `~/.m2/settings.xml` even then; dummy credentials
do. Check the list against the eighteen above, and that no published POM depends (outside test scope)
on an artifact the bundle leaves out: such a POM would not resolve from Central.

## Publish to npm

The browser packages (`@emf-vellum/client`, `engine`, `react`, `svelte`, `vue`, `testkit`, `sapwood`: every
`package.json` not marked `private`) go to npm under the `@emf-vellum` organization, at the release's version: they
move in lockstep with Maven, and the bump and the gate cover them. Run **npm** (Actions → npm → Run workflow) on the
release's tag `vX.Y.Z` with **dry run** unticked. It refuses to publish from any ref that is not a `vX.Y.Z` tag, runs
the gate with `--tag`, builds the engine bundle and every package, runs the same rehearsal CI runs (the packed
packages installed into an empty project and checked), and publishes them dependencies first with
`tools/npm-publish.mjs`. A version already on npm is skipped, so a run that stopped half way is finished by running
it again.

**npm versions are permanent**: a published version can be deprecated but never replaced, and unpublishing is
limited and leaves the version number used. Every publish from the workflow carries a **provenance** statement
linking the tarball to the run that built it.

**Rehearse** with **dry run** ticked, on any branch or tag: everything above, then `npm publish --dry-run` for each
package. Locally, `node tools/npm-rehearsal.mjs` and `node tools/npm-publish.mjs --dry-run` do the same without the
workflow.

### One-time setup

The workflow authenticates by **trusted publishing**: npm accepts a short-lived token GitHub Actions issues to this
repository's `npm.yml`, so nothing is stored. npm trusts a workflow per package, and when this was written npm's
settings page for that existed only for a package already on the registry. So the first publish uses a token:

1. On npmjs.com, as an owner of the `emf-vellum` organization, create a **granular access token** with read and
   write access to the `@emf-vellum` scope's packages (and permission to bypass two-factor authentication for
   publishing, which an automated publish needs). Add it to this repository as the secret **`NPM_TOKEN`**.
2. Run **npm** on the release tag with **dry run** unticked. It publishes all seven.
3. For each of the seven packages, on npmjs.com: *Settings → Trusted publishing → GitHub Actions*, with
   organization or user `sdybiec`, repository `Vellum` and workflow `npm.yml`.
4. Delete the `NPM_TOKEN` secret, and revoke the token on npmjs.com. Later releases publish through trusted
   publishing alone.

If npm lets you add a trusted publisher before a package's first version, skip the token: do step 3 first.

