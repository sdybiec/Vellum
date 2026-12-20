import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Does every place that states this project's version agree, and is the tag one of them?
 *
 * <pre>
 *   java tools/ReleaseGate.java                 # do the surfaces agree? (run on every build)
 *   java tools/ReleaseGate.java --tag v0.2.0    # …and does the tag agree, and is it a release version?
 *   java tools/ReleaseGate.java --self-test     # does this gate detect the disagreements it claims to?
 * </pre>
 *
 * <h2>Why this is a program and not steps in a workflow</h2>
 *
 * <p>A GitHub Actions workflow cannot be run here, so logic living in YAML is logic nobody executed
 * before it ran for real — on the one commit where being wrong is least recoverable, because a
 * published version number cannot be taken back. Everything a release decides that can be decided
 * locally is decided here, where it runs on every ordinary build ({@code supply-chain}) and can be
 * falsified. The workflow is left as wiring: checkout, set up a JDK, call this, build, publish.
 *
 * <h2>Why single-file Java, and not the Python this replaces</h2>
 *
 * <p>Because every machine that can build this project already has a JDK, and that is not true of
 * Python on Windows. A release gate that will not run on a maintainer's machine is a gate that gets
 * skipped on exactly the commit it exists for. {@code java tools/ReleaseGate.java} needs no install,
 * no virtualenv and no classpath: single-file source launching runs it directly, on any OS the build
 * already supports. Sonoteca's {@code tools/release/ReleaseChecks.java} and Tessera's
 * {@code tools/VersionGate.java} are the same move for the same reason.
 *
 * <p>The six rules, the output and the self-test's separation of a <em>stale anchor</em> from a
 * <em>broken rule</em> are carried over unchanged, because each of them was paid for. What the
 * language change buys is reach, not behaviour.
 *
 * <h2>What drifts, and why it drifts silently</h2>
 *
 * <p>This project states its version in six kinds of place, in three syntaxes:
 *
 * <pre>
 *   0.1.0-SNAPSHOT   Maven poms, and the target platform's &lt;dependency&gt; entries
 *   0.1.0.qualifier  OSGi bundle manifests, feature.xml, .product
 *   0.1.0            the npm packages
 * </pre>
 *
 * <p>Nothing makes them agree. The Tycho build reads the manifests, the Maven build reads the poms,
 * the target file reads its own copy of the coordinates, and each is correct in isolation while
 * disagreeing with the others. A release is the moment that stops being harmless: the p2 repository
 * says one number, the Maven artifacts say another, and an adopter's target platform resolves a
 * bundle whose version does not match the jar they compiled against.
 *
 * <p><b>The npm packages are checked since 2026-12-20, and were deliberately not before.</b> While they
 * were unpublished, requiring one number across npm and Maven would have been inventing a coupling. When
 * the owner decided to publish them, the decision was that they move in lockstep with the Maven version:
 * {@code @emf-vellum/engine} carries the bundles the Maven build transpiles, so its version is that
 * build's, and one number across every artifact of a release is what an adopter can reason about. Rule 7
 * holds every package that is not {@code "private": true} to the Maven version; the bump profile rewrites
 * them.
 *
 * <p>{@code --tag v0.2.0} adds the release-day question: does the tag name the version this commit
 * actually states? A tag is then a <b>claim about a commit</b> rather than an instruction to mutate
 * one, which is what makes a release reproducible from the tag — check it out, build it, get those
 * artifacts.
 */
public final class ReleaseGate {

  /**
   * The upstream EMF example bundles keep the version they have upstream.
   *
   * <p>They are the canonical {@code org.eclipse.emf.examples.library*} ids, regenerated from
   * {@code extlibrary.genmodel} and maintained with the generated sources, so renumbering them to
   * this project's version would be claiming authorship of somebody else's sample. Named here rather
   * than filtered by a pattern, because a pattern would also swallow the next one by accident.
   */
  private static final Set<String> FOREIGN_VERSIONS = Set.of(
      "repository-rcp/org.eclipse.emf.examples.library",
      "repository-rcp/org.eclipse.emf.examples.library.edit",
      "repository-rcp/org.eclipse.emf.examples.library.editor");

  /**
   * The number {@code --self-test} injects. Not a version this project will ever state, so finding it
   * in a rule's output can only mean the injection reached the rule.
   */
  private static final String BAD_NUMBER = "0.9.9";

  /**
   * The target platform that still names this project's jars by coordinate: the IDE's. The build's own
   * target file stopped carrying them when the workbench began taking them from the reactor
   * ({@code repository-rcp/workbench-sdk-jars}); the IDE has no reactor and keeps the location.
   */
  private static final String TARGET_FILE =
      "repository-rcp/com.vellum.workbench.target/com.vellum.workbench.ide.target";

  /** Directories a version surface never lives in, and that cost minutes to walk. */
  private static final Set<String> PRUNED = Set.of("target", "node_modules", "dist", ".git", "third-party");

  private static final Pattern PARENT_VERSION =
      Pattern.compile("<artifactId>repository-parent</artifactId>\\s*<version>([^<]+)</version>");
  private static final Pattern PARENT_BLOCK = Pattern.compile("(?s)<parent>(.*?)</parent>");
  private static final Pattern ANY_VERSION = Pattern.compile("<version>([^<]+)</version>");
  private static final Pattern NPM_PRIVATE = Pattern.compile("(?m)^  \"private\":\\s*true");
  private static final Pattern NPM_VERSION = Pattern.compile("(?m)^  \"version\":\\s*\"([^\"]+)\"");
  private static final Pattern BUNDLE_VERSION = Pattern.compile("(?m)^Bundle-Version:\\s*(\\S+)");
  private static final Pattern ROOT_ELEMENT = Pattern.compile("(?s)<(feature|product)\\s[^>]*>");
  private static final Pattern VERSION_ATTRIBUTE = Pattern.compile("\\sversion=\"([^\"]+)\"");
  private static final Pattern OUR_COORDINATE = Pattern.compile(
      "<groupId>com\\.humanfactor\\.emf</groupId>\\s*<artifactId>([^<]+)</artifactId>\\s*"
          + "<version>([^<]+)</version>");
  private static final Pattern MODULE_ARTIFACT =
      Pattern.compile("(?s)</parent>\\s*<artifactId>([^<]+)</artifactId>");

  public static void main(String[] args) {
    String tag = null;
    boolean selfTest = false;
    Path root = Path.of(".");
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--tag" -> tag = args[++i];
        case "--repo" -> root = Path.of(args[++i]);
        case "--self-test" -> selfTest = true;
        default -> {
          System.err.println(
              "usage: java tools/ReleaseGate.java [--tag vX.Y.Z] [--repo DIR] [--self-test]");
          System.exit(2);
        }
      }
    }
    Tree tree = new Tree(root.toAbsolutePath().normalize(), Map.of());
    System.exit(selfTest ? selfTest(tree) : report(tree, tag));
  }

  // ---- the surfaces -------------------------------------------------------------------------

  /** The reactor parent's version — the one number everything else is compared against. */
  static String projectVersion(Tree tree) {
    // The FIRST <version> after the artifactId that names this pom, not the first in the file: the
    // parent block of a child pom and the dependencyManagement entries below are both <version> too.
    Matcher matched = PARENT_VERSION.matcher(tree.read("pom.xml"));
    if (!matched.find()) {
      throw new GateException(
          "cannot find the reactor parent's version in pom.xml — this gate is reading the wrong file");
    }
    return matched.group(1).trim();
  }

  /** {@code 0.1.0-SNAPSHOT} -> {@code 0.1.0.qualifier}; {@code 0.2.0} -> {@code 0.2.0}. */
  static String osgiForm(String mavenVersion) {
    return mavenVersion.endsWith("-SNAPSHOT")
        ? mavenVersion.substring(0, mavenVersion.length() - "-SNAPSHOT".length()) + ".qualifier"
        : mavenVersion;
  }

  /** {@code repository-rcp/com.vellum.workbench.ui/META-INF/MANIFEST.MF} -> the module directory. */
  static String moduleOf(String relative) {
    String[] parts = relative.split("/");
    return parts.length > 2 ? parts[0] + "/" + parts[1] : parts[0];
  }

  /** Every place whose stated version is not {@code version}. */
  static List<Disagreement> disagreements(Tree tree, String version) {
    List<Disagreement> found = new ArrayList<>();
    String osgi = osgiForm(version);

    // 1. Maven: every module's parent reference. A module that has drifted resolves a different
    //    parent and inherits a different dependencyManagement, which is a much larger failure than a
    //    wrong number.
    for (String relative : tree.walk("pom.xml")) {
      if (FOREIGN_VERSIONS.contains(moduleOf(relative)) || relative.equals("pom.xml")) {
        continue;
      }
      Matcher parent = PARENT_BLOCK.matcher(tree.read(relative));
      if (!parent.find()) {
        continue;
      }
      Matcher stated = ANY_VERSION.matcher(parent.group(1));
      if (stated.find() && !stated.group(1).equals(version)) {
        found.add(new Disagreement(relative + " (parent)", stated.group(1), version));
      }
    }

    // 2. OSGi manifests.
    for (String relative : tree.walk("MANIFEST.MF")) {
      if (FOREIGN_VERSIONS.contains(moduleOf(relative))) {
        continue;
      }
      Matcher stated = BUNDLE_VERSION.matcher(tree.read(relative));
      if (stated.find() && !stated.group(1).equals(osgi)) {
        found.add(new Disagreement(relative, stated.group(1), osgi));
      }
    }

    // 3. Features and products, whose own version is the one on their ROOT ELEMENT.
    //
    //    Matched by element name and not by position. The first `version="…"` in either file is the
    //    XML declaration's `version="1.0"`, so a positional rule reports every feature and product in
    //    the tree as claiming version 1.0 — which it did, and which the self-test caught on its first
    //    run before this rule had ever been believed. A gate whose first output is four false
    //    positives is a gate its reader learns to skip.
    for (String relative : tree.walk("feature.xml", ".product")) {
      if (FOREIGN_VERSIONS.contains(moduleOf(relative))) {
        continue;
      }
      Matcher root = ROOT_ELEMENT.matcher(tree.read(relative));
      if (!root.find()) {
        continue;
      }
      // version="0.0.0" is p2 for "whatever is there". The inherited comment said it is what <plugin>
      // lines carry and never a root element — which, since this rule reads only the root element, makes
      // the guard unreachable by its own argument. The sweep confirmed it: deleting it changes nothing,
      // because all four features and products here state 0.2.3. Kept anyway, as the one survivor with a
      // reason: a .product may legitimately defer its version, and the cost of being wrong is a release
      // held up by a false positive the reader has been taught to distrust.
      Matcher stated = VERSION_ATTRIBUTE.matcher(root.group(0));
      if (stated.find() && !stated.group(1).equals("0.0.0") && !stated.group(1).equals(osgi)) {
        found.add(new Disagreement(relative, stated.group(1), osgi));
      }
    }

    // 4. The target platform's own copy of this project's coordinates. It names versions by hand, so
    //    it is the surface most likely to be left behind — and the one whose staleness resolves an
    //    OLD JAR into the build rather than failing.
    Matcher coordinate = OUR_COORDINATE.matcher(tree.read(TARGET_FILE));
    while (coordinate.find()) {
      String artifact = coordinate.group(1);
      String stated = coordinate.group(2);
      if (artifact.equals("emodel") || artifact.equals("partitioning")) {
        continue; // sibling products with their own versions, vendored rather than built here
      }
      if (!stated.equals(version)) {
        found.add(new Disagreement(TARGET_FILE + " (" + artifact + ")", stated, version));
      }
    }

    // 4b. A dependency on one of this project's own modules, written with a literal version.
    //    `${project.version}` is the usual spelling and needs nothing, but the workbench declares the Vellum jars
    //    with literals (repository-rcp/workbench-sdk-jars and the EMF example editor say why: Tycho maps a
    //    property in the wrong project's context), and a literal is exactly the surface that drifts. Read as a
    //    rule over every pom rather than a list of two files, so the next literal is covered before anyone
    //    knows to add it. repository-rcp/pom.xml is rule 5's.
    Set<String> ownModules = new LinkedHashSet<>();
    for (String relative : tree.walk("pom.xml")) {
      Matcher module = MODULE_ARTIFACT.matcher(tree.read(relative));
      if (module.find()) {
        ownModules.add(module.group(1));
      }
    }
    for (String relative : tree.walk("pom.xml")) {
      if (relative.equals("repository-rcp/pom.xml")) {
        continue;
      }
      Matcher reference = OUR_COORDINATE.matcher(tree.read(relative));
      while (reference.find()) {
        String artifact = reference.group(1);
        String stated = reference.group(2).trim();
        if (ownModules.contains(artifact) && !stated.startsWith("${") && !stated.equals(version)) {
          found.add(new Disagreement(relative + " (" + artifact + ")", stated, version));
        }
      }
    }

    // 5. The target-platform artifact reference in repository-rcp/pom.xml, which is a <version> that
    //    rule 1 cannot see: it sits in target-platform-configuration's <artifact> block, not in a
    //    <parent>.
    Matcher rcp = OUR_COORDINATE.matcher(tree.read("repository-rcp/pom.xml"));
    while (rcp.find()) {
      if (!rcp.group(2).equals(version)) {
        found.add(new Disagreement(
            "repository-rcp/pom.xml (" + rcp.group(1) + ")", rcp.group(2), version));
      }
    }

    // 6. Version-bearing ARTIFACT PATHS in scripts and tests.
    //
    //    The rule this gate did not have when it was written, and the omission was not theoretical:
    //    five files hard-code `vellum-engine-mergecore/target/vellum-engine-mergecore-0.1.0-SNAPSHOT/`,
    //    which is the directory Maven names after the version. Bump the version and that directory is
    //    called something else — so the parity harnesses, the freshness guard, the browser e2e
    //    harness and the starter template's scaffold all point at a path that no longer exists.
    //    Twenty-two CI checks, broken by a correct version bump, with every *stated* version in
    //    perfect agreement.
    //
    //    Anchored on real artifact ids rather than on a bare version pattern, so it matches a path
    //    Maven derives and not, say, a version in prose or a dependency of something else.
    Set<String> artifacts = new LinkedHashSet<>();
    for (String relative : tree.walk("pom.xml")) {
      Matcher stated = MODULE_ARTIFACT.matcher(tree.read(relative));
      if (stated.find()) {
        artifacts.add(stated.group(1));
      }
    }
    if (!artifacts.isEmpty()) {
      List<String> longestFirst = new ArrayList<>(artifacts);
      longestFirst.sort(Comparator.comparingInt(String::length).reversed().thenComparing(x -> x));
      StringBuilder alternation = new StringBuilder();
      for (String artifact : longestFirst) {
        alternation.append(alternation.isEmpty() ? "" : "|").append(Pattern.quote(artifact));
      }
      Pattern naming = Pattern.compile(
          "(" + alternation + ")-(\\d+\\.\\d+\\.\\d+(?:-SNAPSHOT)?)");
      for (String relative : tree.walk(".mjs", ".js", ".ts", ".java", ".json")) {
        if (relative.startsWith("tools/") || FOREIGN_VERSIONS.contains(moduleOf(relative))) {
          continue;
        }
        Matcher hit = naming.matcher(tree.read(relative));
        while (hit.find()) {
          if (!hit.group(2).equals(version)) {
            found.add(new Disagreement(
                relative + " (" + hit.group(1) + "-…)", hit.group(2), version));
          }
        }
      }
    }

    // 7. The npm packages that can be published: every package.json not marked private. Derived from
    //    `private` rather than listed, so a new package is held to the version the day it stops being
    //    private, and the bump profile's list of names is checked by this rule rather than trusted.
    //    Read at the top level only (npm writes it two spaces in), so a dependency's "version" field in
    //    some nested object can never be mistaken for the package's own.
    for (String relative : tree.walk("package.json")) {
      if (!relative.equals("package.json") && !relative.endsWith("/package.json")) {
        continue;
      }
      String manifest = tree.read(relative);
      if (NPM_PRIVATE.matcher(manifest).find()) {
        continue;
      }
      Matcher stated = NPM_VERSION.matcher(manifest);
      String own = stated.find() ? stated.group(1) : "(none)";
      if (!own.equals(version)) {
        found.add(new Disagreement(relative, own, version));
      }
    }

    return found;
  }

  // ---- reporting ----------------------------------------------------------------------------

  private static int report(Tree tree, String tag) {
    String version;
    List<Disagreement> problems;
    try {
      version = projectVersion(tree);
      problems = new ArrayList<>(disagreements(tree, version));
    } catch (GateException | UncheckedIOException unreadable) {
      System.out.println(unreadable.getMessage());
      return 1;
    }

    if (tag != null) {
      String expected = tag.startsWith("v") ? tag.substring(1) : tag;
      if (!expected.equals(version)) {
        problems.add(new Disagreement("the tag " + tag, expected, version));
      }
      if (version.endsWith("-SNAPSHOT")) {
        problems.add(new Disagreement(
            "the version being released", version, "a release version, not a -SNAPSHOT"));
      }
    }

    if (!problems.isEmpty()) {
      System.out.printf("the project states version %s, and %d place(s) disagree:%n%n",
          version, problems.size());
      int width = problems.stream().mapToInt(p -> p.where().length()).max().orElse(0);
      for (Disagreement problem : problems) {
        System.out.printf("  %-" + width + "s  says %s, expected %s%n",
            problem.where(), quoted(problem.stated()), quoted(problem.expected()));
      }
      System.out.println("\nA release publishes all of these at once. Reconcile them before tagging:");
      System.out.println("  mvn -Pbump -Dnewversion=X.Y.Z validate");
      System.out.println("  (one command, both halves, any OS -- see RELEASING.md in the repository root)");
      return 1;
    }

    System.out.printf("every stated version agrees on %s%s%n",
        version, tag == null ? "" : " and the tag " + tag);
    return 0;
  }

  /** Python's {@code repr} of a plain version string, so this gate's output is unchanged by the port. */
  private static String quoted(String value) {
    return "'" + value + "'";
  }

  // ---- the self-test ------------------------------------------------------------------------

  /**
   * Breaks each surface in memory and checks this gate notices.
   *
   * <p>A gate made of absences passes when its own parsing stops matching, which is the failure every
   * scan in this repository is written against. So each rule is exercised against a known-bad input
   * rather than trusted.
   *
   * <p><b>The injections are derived from the stated version, not spelled out.</b> They used to be
   * literals — replace {@code 0.1.0-SNAPSHOT} here, {@code 0.1.0.qualifier} there. The release bump
   * rewrote every surface to plain {@code 0.1.0}, so all six needles became strings that occur
   * nowhere in the tree, and a replace of an absent needle is a no-op that raises nothing: each
   * "corrupted" file was the original file, the gate correctly reported agreement, and the self-test
   * read that agreement as six rules that do not work. Which is precisely the failure a self-test
   * exists to catch, one level up — a check whose literal stopped matching — reported exactly
   * backwards, blaming six working rules.
   *
   * <p>Two things prevent the repeat. The number comes from {@link #projectVersion}, so a bump carries
   * the injections with it. And an injection that finds no site is reported <em>as</em> a missing
   * site, separately from a rule that failed to detect one: they need opposite fixes, and a run that
   * cannot tell them apart sends its reader to rewrite the wrong half.
   */
  private static int selfTest(Tree tree) {
    String stated;
    try {
      stated = projectVersion(tree);
    } catch (GateException | UncheckedIOException unreadable) {
      System.out.println(unreadable.getMessage());
      return 1;
    }
    String bad = stated.replaceFirst("^[^-]+", BAD_NUMBER);
    String statedOsgi = osgiForm(stated);
    String badOsgi = osgiForm(bad);

    // Anchored on the surrounding markup rather than on indentation, which a reformat moves and which
    // made two of these injections depend on the exact tab run in a .target file.
    String mavenVersion = "(" + Pattern.quote(stated) + ")";
    String osgiVersion = "(" + Pattern.quote(statedOsgi) + ")";
    List<Case> cases = List.of(
        new Case("a module's parent version", "repository-client/pom.xml",
            "<artifactId>repository-parent</artifactId>\\s*<version>" + mavenVersion + "</version>"),
        new Case("an OSGi bundle version",
            "repository-rcp/com.vellum.workbench.ui/META-INF/MANIFEST.MF",
            "Bundle-Version: " + osgiVersion),
        new Case("a feature version", "repository-rcp/com.vellum.sdk.feature/feature.xml",
            "\\bversion=\"" + osgiVersion + "\""),
        new Case("a version-bearing artifact path", "vellum-engine-mergecore/parity/freshness.mjs",
            "vellum-engine-mergecore-" + mavenVersion),
        new Case("the target-platform artifact reference", "repository-rcp/pom.xml",
            "<artifactId>com\\.vellum\\.workbench\\.target</artifactId>\\s*<version>"
                + mavenVersion + "</version>"),
        new Case("a literal dependency on our own module", "repository-rcp/workbench-sdk-jars/pom.xml",
            "<artifactId>repository-clientkit</artifactId>\\s*<version>" + mavenVersion + "</version>"),
        new Case("the target platform's coordinates", TARGET_FILE,
            "<artifactId>repository-clientkit</artifactId>\\s*<version>" + mavenVersion + "</version>"),
        new Case("a publishable npm package's version", "vellum-engine-npm/package.json",
            "\"version\":\\s*\"" + mavenVersion + "\""));

    List<String> unanchored = new ArrayList<>();
    List<String> wrong = new ArrayList<>();
    for (Case each : cases) {
      String injected = corrupt(tree.read(each.path()), each.anchor(), statedOsgi, bad, badOsgi);
      if (injected == null) {
        System.out.printf("  %-40s NO INJECTION SITE%n", each.name());
        unanchored.add(each.name());
        continue;
      }
      Tree patched = tree.with(each.path(), injected);
      boolean caught = disagreements(patched, projectVersion(patched)).stream()
          .anyMatch(found -> found.stated().contains(BAD_NUMBER));
      System.out.printf("  %-40s %s%n", each.name(), caught ? "ok" : "NOT DETECTED");
      if (!caught) {
        wrong.add(each.name());
      }
    }

    if (!unanchored.isEmpty()) {
      System.out.printf("%n%d injection(s) found nothing to corrupt, so THIS SELF-TEST is stale, "
          + "not the rules it names.%n", unanchored.size());
      System.out.printf("The tree no longer states '%s' / '%s' where the anchor above looks for it. "
          + "Those rules are%nunproven rather than broken — re-anchor them before concluding anything "
          + "about the gate itself.%n", stated, statedOsgi);
    }
    if (!wrong.isEmpty()) {
      System.out.printf("%n%d rule(s) did not detect their own injection, so this gate is not "
          + "checking them%n", wrong.size());
    }
    if (!unanchored.isEmpty() || !wrong.isEmpty()) {
      return 1;
    }
    System.out.printf("%nevery rule detected its injection against the stated version %s%n", stated);
    return 0;
  }

  /** Rewrites the version captured by {@code anchor}'s single group; null when nothing matches. */
  private static String corrupt(
      String text, String anchor, String statedOsgi, String bad, String badOsgi) {
    Matcher hit = Pattern.compile(anchor).matcher(text);
    if (!hit.find()) {
      return null;
    }
    String replacement = hit.group(1).equals(statedOsgi) ? badOsgi : bad;
    return text.substring(0, hit.start(1)) + replacement + text.substring(hit.end(1));
  }

  private record Case(String name, String path, String anchor) {}

  /** One place that states the wrong version. */
  record Disagreement(String where, String stated, String expected) {}

  // ---- the tree -----------------------------------------------------------------------------

  /**
   * The files this gate reads, with an overlay for the self-test's injections.
   *
   * <p>The overlay replaces what the Python version did by reassigning its module-level
   * {@code read}. An explicit overlay is the same idea said out loud, and it means the self-test
   * never writes to the working tree: a gate that corrupts a pom to prove it can detect a corrupt pom
   * has one failure mode nobody wants, which is dying between the two.
   */
  static final class Tree {

    private final Path root;
    private final Map<String, String> overlay;
    private final Map<String, List<String>> walked = new LinkedHashMap<>();

    Tree(Path root, Map<String, String> overlay) {
      this.root = root;
      this.overlay = overlay;
    }

    Tree with(String relative, String text) {
      Map<String, String> extended = new LinkedHashMap<>(overlay);
      extended.put(relative, text);
      return new Tree(root, extended);
    }

    String read(String relative) {
      String injected = overlay.get(relative);
      if (injected != null) {
        return injected;
      }
      try {
        return Files.readString(root.resolve(relative), StandardCharsets.UTF_8);
      } catch (IOException unreadable) {
        throw new UncheckedIOException("cannot read " + relative, unreadable);
      }
    }

    /** Every file under the root whose name ends with one of {@code suffixes}, repo-relative. */
    List<String> walk(String... suffixes) {
      return walked.computeIfAbsent(String.join("\u0000", suffixes), key -> {
        List<String> found = new ArrayList<>();
        try {
          Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
              String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
              return dir.equals(root) || !(PRUNED.contains(name) || name.startsWith("."))
                  ? FileVisitResult.CONTINUE
                  : FileVisitResult.SKIP_SUBTREE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
              String name = file.getFileName().toString();
              for (String suffix : suffixes) {
                if (name.endsWith(suffix)) {
                  found.add(root.relativize(file).toString().replace(java.io.File.separatorChar, '/'));
                  break;
                }
              }
              return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException failure) {
              return FileVisitResult.CONTINUE;
            }
          });
        } catch (IOException failure) {
          throw new UncheckedIOException("cannot walk " + root, failure);
        }
        found.sort(Comparator.naturalOrder());
        return List.copyOf(found);
      });
    }
  }

  /** A surface that cannot be read as one — never a disagreement, always a broken gate. */
  static final class GateException extends RuntimeException {
    GateException(String message) {
      super(message);
    }
  }

  private ReleaseGate() {}
}
