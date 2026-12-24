// Lets a release run that failed part-way be finished by re-running it, instead of by deleting its tag.
//
//   node tools/release-resume.mjs check      # may this run release $TAG at all? (the gate job)
//   node tools/release-resume.mjs tag        # create $TAG on this commit, or accept it if an earlier attempt did
//   node tools/release-resume.mjs packages   # which modules still have to go to GitHub Packages (after mvn install)
//
// Every step of release.yml's publish job can fail for a reason that has nothing to do with the release (v1.5.0's
// first run lost one download from Maven Central, just after creating the tag). A re-run then meets what the earlier
// attempt left behind: a tag, and perhaps some of the modules, which GitHub Packages refuses to accept twice.
//
// A tag counts as this run's own only when it is on this very commit AND this is a re-run ($GITHUB_RUN_ATTEMPT > 1).
// A fresh dispatch for a tag that exists is refused, as before: a version is released once.
import { execFileSync } from "node:child_process";
import { existsSync, readFileSync, readdirSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import { pathToFileURL } from "node:url";

const GROUP = "com.humanfactor.emf";

/** What to do about the tag: "create" it, "resume" with the one there, or refuse with a reason. */
export function decideTag({ tag, tagCommit, commit, attempt }) {
  if (!tagCommit) return { action: "create" };
  if (tagCommit !== commit) {
    return { action: "refuse", reason: `${tag} already exists on ${tagCommit}, not on ${commit}; a version is released once` };
  }
  if (!(attempt > 1)) {
    return {
      action: "refuse",
      reason: `${tag} already exists; a version is released once. If the run that created it failed, open that run and `
        + "choose 'Re-run failed jobs': it carries on from where it stopped",
    };
  }
  return { action: "resume" };
}

/** The commit a tag names, from `git ls-remote` output: the peeled `^{}` line for an annotated tag. */
export function tagCommitFrom(lsRemote, tag) {
  const refs = new Map(lsRemote.split("\n").filter(Boolean).map((l) => l.split("\t").reverse()));
  return refs.get(`refs/tags/${tag}^{}`) ?? refs.get(`refs/tags/${tag}`) ?? null;
}

/** The default reactor's modules as Maven's -pl wants them, with each one's artifact id. "." is the parent. */
export function reactorModules(root) {
  const pom = (dir) => readFileSync(join(root, dir, "pom.xml"), "utf8")
    .replace(/<!--[\s\S]*?-->/g, "").replace(/<profiles>[\s\S]*?<\/profiles>/g, "");
  const artifactId = (xml) => /<artifactId>([^<]+)</.exec(xml.replace(/<parent>[\s\S]*?<\/parent>/, ""))[1].trim();
  const found = [];
  const visit = (dir) => {
    const xml = pom(dir);
    if (!/<maven\.deploy\.skip>\s*true/.test(xml)) found.push({ module: dir, artifactId: artifactId(xml) });
    for (const m of xml.matchAll(/<module>([^<]+)<\/module>/g)) visit(dir === "." ? m[1].trim() : `${dir}/${m[1].trim()}`);
  };
  visit(".");
  return found;
}

/**
 * Splits the modules into those still to deploy and those already there. `files(artifactId)` names every file a module
 * installs; `published(artifactId, file)` asks the registry. A module that is there in part can be neither deployed
 * (its files would be refused) nor skipped (it would stay incomplete), so it needs a person.
 */
export async function remainingModules(modules, files, published) {
  const remaining = [];
  const done = [];
  const partial = [];
  for (const { module, artifactId } of modules) {
    const expected = files(artifactId);
    if (expected.length === 0) throw new Error(`${artifactId} installed nothing; run mvn install first`);
    const there = [];
    for (const f of expected) if (await published(artifactId, f)) there.push(f);
    if (there.length === 0) remaining.push(module);
    else if (there.length === expected.length) done.push(module);
    else partial.push(`${artifactId} (missing ${expected.filter((f) => !there.includes(f)).join(", ")})`);
  }
  if (partial.length > 0) {
    throw new Error(`published in part, which a re-run cannot repair: ${partial.join("; ")}. Delete that version of the `
      + "package on GitHub, then re-run");
  }
  return { remaining, done };
}

/** Whether GitHub Packages answers yes. Only 404 is a no: any other answer is a failure to ask. */
export function publishedFrom(status, url) {
  if (status === 200) return true;
  if (status === 404) return false;
  throw new Error(`could not ask GitHub Packages about ${url}: HTTP ${status}`);
}

function env(name) {
  const value = process.env[name];
  if (!value) throw new Error(`${name} is not set`);
  return value;
}

const git = (...args) => execFileSync("git", args, { encoding: "utf8", stdio: ["ignore", "pipe", "inherit"] });

function currentDecision() {
  const tag = env("TAG");
  const decision = decideTag({
    tag,
    tagCommit: tagCommitFrom(git("ls-remote", "origin", `refs/tags/${tag}`, `refs/tags/${tag}^{}`), tag),
    commit: env("GITHUB_SHA"),
    attempt: Number(process.env.GITHUB_RUN_ATTEMPT ?? 1),
  });
  if (decision.action === "refuse") throw new Error(decision.reason);
  return decision.action;
}

function tagThisCommit() {
  const tag = env("TAG");
  if (currentDecision() === "create") {
    git("tag", "-a", tag, "-m", `Vellum ${tag.slice(1)}`, env("GITHUB_SHA"));
    git("push", "origin", `refs/tags/${tag}`);
    console.log(`::notice::created ${tag} on ${env("GITHUB_SHA")}`);
  } else {
    console.log(`::notice::${tag} is already on this commit, from an earlier attempt; carrying on`);
  }
  // A tag pushed with the workflow's own token starts nothing, so ci is started here, unless an earlier attempt did.
  const ci = `repos/${env("GITHUB_REPOSITORY")}/actions/workflows/ci.yml`;
  const gh = (...args) => execFileSync("gh", ["api", ...args], { encoding: "utf8", stdio: ["ignore", "pipe", "inherit"] });
  if (Number(gh(`${ci}/runs?branch=${tag}`, "--jq", ".total_count").trim()) === 0) {
    gh("-X", "POST", `${ci}/dispatches`, "-f", `ref=${tag}`);
    console.log(`::notice::started ci on ${tag}`);
  }
}

async function packagesToDeploy() {
  const version = env("TAG").slice(1);
  const path = GROUP.replaceAll(".", "/");
  const local = process.env.MAVEN_REPO_LOCAL ?? join(homedir(), ".m2/repository");
  const files = (a) => {
    const dir = join(local, path, a, version);
    return existsSync(dir) ? readdirSync(dir).filter((f) => f.startsWith(`${a}-${version}`) && !/\.(sha1|md5|lastUpdated)$/.test(f)) : [];
  };
  const auth = `Basic ${Buffer.from(`${env("GITHUB_ACTOR")}:${env("GITHUB_TOKEN")}`).toString("base64")}`;
  const published = async (a, f) => {
    const url = `https://maven.pkg.github.com/${env("GITHUB_REPOSITORY")}/${path}/${a}/${version}/${f}`;
    const answer = await fetch(url, { headers: { authorization: auth } });
    await answer.body?.cancel();
    return publishedFrom(answer.status, url);
  };
  const { remaining, done } = await remainingModules(reactorModules("."), files, published);
  console.log(`::notice::${done.length} module(s) already on GitHub Packages, ${remaining.length} to deploy`);
  console.log(`remaining=${remaining.join(",")}`);
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const commands = { check: () => console.log(currentDecision()), tag: tagThisCommit, packages: packagesToDeploy };
  const command = commands[process.argv[2]];
  if (!command) {
    console.error("usage: node tools/release-resume.mjs check|tag|packages");
    process.exit(2);
  }
  try {
    await command();
  } catch (e) {
    console.error(`::error::${e.message}`);
    process.exit(1);
  }
}
