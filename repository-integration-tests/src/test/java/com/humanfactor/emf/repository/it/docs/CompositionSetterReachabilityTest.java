package com.humanfactor.emf.repository.it.docs;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <b>The reachability tier, one level down: a <em>method</em> on a class the composition root builds.</b>
 *
 * <h2>Why a second tier, when {@code ProductionControlReachabilityTest} exists</h2>
 *
 * That tier decides <b>class-level non-isolation</b> and says so: "a class two other unreached classes talk to
 * passes". It has a second limit it did not state, because nothing had demonstrated it yet — <b>a class that is
 * plainly reached can still be half-wired.</b> {@code AdminHttpServer} is constructed by
 * {@code ServerLauncher} on every launch, so it is reached by any measure; its {@code withAllowedOrigins} had
 * no production caller at all, and a launched node's admin CORS was dead. Class granularity cannot see that,
 * and it is the shape this repository has now produced <b>eleven</b> times: a control written, a unit test that
 * constructs the control itself, and the wire from the composition root missing.
 *
 * <h2>The rule</h2>
 *
 * For every class {@code ServerLauncher} instantiates or obtains from a static factory, each public
 * builder-idiom method it declares — {@code public Own foo(...)}, the fluent-setter shape — must be called from
 * some other production file, <b>on a receiver of that class's own type</b>, or be listed below with a reason.
 *
 * <h2>The receiver type is the whole check, and a name-only scan is vacuous</h2>
 *
 * This was written as a name scan first: does any production file contain {@code .withAllowedOrigins(}? It
 * found <b>nothing</b> with the admin wiring deliberately removed — because {@code ServerLauncher} calls
 * {@code repository.withAllowedOrigins(...)} eleven lines above, and a name scan cannot tell the two ports
 * apart. <b>The guard would have been blind to precisely the defect that motivated it</b>, and the only reason
 * that is known is that the injection was run before the test was believed. So calls are resolved through the
 * receiver: a variable or field declared at the type, or a chain rooted at {@code new Own(...)} /
 * {@code Own.factory(...)}, followed to the end of its statement so a fluent chain's later links count.
 *
 * <p>Two further things are references and were missed by the first sound version:
 * <ul>
 *   <li><b>A method reference is a wire.</b> {@code parsePairs(...).forEach(residency::pin)} is the one
 *       production path that establishes a residency pin, and a {@code .pin(} scan reported
 *       {@code ResidencyRegistry.pin} as dead. Reporting the method whose absence motivated the <em>parent</em>
 *       tier as unreachable would have been a memorable way to be wrong.</li>
 *   <li><b>Comments and string literals are not.</b> Same reasoning, and the same blanking pass, as the parent
 *       tier — a {@code {@link #withFoo}} in a sibling's javadoc is a description, not a call.</li>
 * </ul>
 *
 * <h2>What this decides, and what it does not</h2>
 *
 * It decides <b>that some production file turns the knob</b>, not that a launched node turns it. A setter
 * called only from a path the launcher never takes passes. It is also blind to a setter called with a value
 * that cannot matter — wiring {@code withAllowedOrigins(Set.of())} would satisfy it exactly as the real wire
 * does. Both limits are stated because a check whose limits are unwritten gets trusted past them; neither
 * stops it seeing the eleven-times defect, which is a call site that does not exist.
 *
 * <p>It fires on <b>19 of 92</b> setters on the classes the launcher builds. The parent tier's standard applies: a
 * rule that fired on most would be reporting a category error, one that fired on none would be decorative. Most of
 * the 19 are knobs sitting at a default that <em>is</em> applied, or features with no configuration key, and each
 * says which it is.
 *
 * <h2>Why only the fluent shape, measured rather than assumed</h2>
 *
 * {@code public Own foo(...)} looks like a convenience restriction and is load-bearing. The same scan over
 * <b>void</b> setter-shaped methods ({@code setFoo}, {@code addFoo}, {@code enableFoo}) on the same 19 classes
 * reports <b>26 of 36 unwired — 72%</b>, which by the standard above is a category error rather than 26
 * findings. The cause is one thing: a void setter is very often an <em>interface</em> method, and a call
 * through the interface is as much a wire as a call through the class. Eight of those 26 are declared on
 * {@code PersistenceProvider} and called in production as {@code engine.provider().setContainment(...)} — a
 * receiver that is a <em>method return</em> of interface type — and as {@code delegate.setContainment(...)} on
 * a field typed at the interface. Neither is visible to a matcher that resolves receivers at the concrete
 * type, and four more are {@code javax.sql.DataSource}'s own {@code setLogWriter}/{@code setLoginTimeout},
 * which nothing in this repository is supposed to call.
 *
 * <p>A covariant return of the declaring type is what rules that out: it pins the method to the concrete class,
 * which is exactly what makes its receiver resolvable. Extending this tier to void setters is therefore not a
 * widened regex — it needs supertype-aware resolution, and <b>without that it reports three false positives for
 * every real one</b>. 20% against 72% is the whole argument, and it is here because the restriction otherwise
 * reads as an oversight a later reader would helpfully remove.
 */
class CompositionSetterReachabilityTest {

    private static final Path REPO = Path.of("..").toAbsolutePath().normalize();

    private enum Kind {
        /** Unwired on purpose: an embedding seam, a test instrument, or a knob whose default is the answer. */
        BY_DESIGN,
        /** A capability the code implements and no deployment can ask for: no caller and no configuration key. */
        NO_KEY
    }

    private record Exclusion(Kind kind, String reason) { }

    /**
     * Every unwired setter, with the claim it does or does not contradict. Set equality, both directions, for
     * the reason the parent tier gives: a new one fails the build the day it is written, and paying one off
     * also fails, so the list can only shrink and cannot become where findings go to be forgotten.
     *
     * <p>There is deliberately no {@code UNWIRED} kind here. The parent tier has one and ratcheted it to zero;
     * a setter that a document or a {@code PROD-} row <em>claims</em> is wired belongs in the launcher, not in
     * this list. {@code EncryptingVersionCodec.withTracer} was exactly that and was wired rather than listed.
     */
    private static final Map<String, Exclusion> EXPECTED = new LinkedHashMap<>();

    static {
        EXPECTED.put("AuditEvent.withTraceId", new Exclusion(Kind.BY_DESIGN,
                "redundant rather than dead: every request-driven record site (AdminService, AdminControlApi, "
                        + "RepositoryHttpServer's login trail) passes the trace through the six-arg "
                        + "constructor, and the background jobs use the five-arg one because their traceId is "
                        + "null by design. This wither is a second way to do what the constructor already "
                        + "does. Read it as a dead-API finding, not a wiring one -- audit entries DO carry "
                        + "trace ids, which a grep for the method name alone suggests they do not"));
        EXPECTED.put("JdbcPersistenceProvider.withEagerSnapshotReads", new Exclusion(Kind.BY_DESIGN,
                "its own javadoc says it is NOT a long-lived configuration knob and should not become one: two "
                        + "live paths through a storage layer is two things to keep right. Both arms are held "
                        + "by TheLazyAndEagerArmsAreComparedTest and the switch is meant to be deleted once "
                        + "the lazy path has run against a real import. A production caller here would "
                        + "contradict the comment"));
        EXPECTED.put("RepositoryHttpServer.maxBlobBytes", new Exclusion(Kind.BY_DESIGN,
                "a DoS backstop at its default, and the default is applied: the upload path wraps the body in "
                        + "CappedInputStream(.., maxBlobBytes) at 256 MiB whether or not anyone calls this. "
                        + "Unwired means unconfigurable, not uncapped -- the distinction worth keeping, "
                        + "because the two read identically in a reachability report"));
        EXPECTED.put("RepositoryHttpServer.maxStreamedOperations", new Exclusion(Kind.BY_DESIGN,
                "the same: a per-commit operation ceiling enforced at its default on every streamed commit. "
                        + "No key, and no evidence anyone has needed one"));
        EXPECTED.put("RepositoryHttpServer.withExecutor", new Exclusion(Kind.BY_DESIGN,
                "an embedding seam (spec 14.7): serve on a caller-supplied pool whose lifecycle the caller "
                        + "owns. The launcher runs Jetty by default and sizes the JDK provider's own pool "
                        + "through withWorkerThreads, so taking this path here would mean owning a pool stop() "
                        + "deliberately does not shut down"));
        EXPECTED.put("RepositoryHttpServer.withMetrics", new Exclusion(Kind.NO_KEY,
                "project and version-count gauges on /metrics (spec 13.3). Wiring it is a DECISION, not a "
                        + "wire, and that is why it is here rather than fixed: the gauge is labelled per "
                        + "project, so supplying it publishes project ids on the scrape endpoint, and the only "
                        + "producer (AdminService.metrics) gates on the server-operator role first. The data "
                        + "is a session-free read off the engine, so the obstacle is the exposure and not the "
                        + "plumbing"));
        EXPECTED.put("RepositoryService.withValidator", new Exclusion(Kind.NO_KEY,
                "the trust-boundary commit validator (spec 14.1). An embedding supplies one; there is no key "
                        + "that names a validator and no default implementation to point at, so a standalone "
                        + "node commits without one"));
        EXPECTED.put("RepositoryService.withConformance", new Exclusion(Kind.NO_KEY,
                "metamodel conformance, deliberately off: withConformanceFactory's javadoc states the posture "
                        + "-- the default builds nothing, so the server stays agnostic -- and no PROD row or "
                        + "checklist entry claims otherwise. Two test classes compose it to drive the "
                        + "watermark and audit paths. A standalone node cannot enable it, which is the finding "
                        + "and is a key, not a wire"));
        EXPECTED.put("RepositoryService.withConformanceFactory", new Exclusion(Kind.NO_KEY,
                "the same feature's second entry point: reconstruct a validator per metamodel id from the "
                        + "stored artifact, cached per id. No key reaches it"));
        EXPECTED.put("RepositoryService.withConformancePolicy", new Exclusion(Kind.NO_KEY,
                "the same feature's policy dial (FLAG_EVERY_WRITER / REJECT_EVERY_WRITER). Unreachable "
                        + "together with the registry it governs -- a policy with no validator decides nothing"));
        EXPECTED.put("RepositoryService.withAsyncConformanceAudit", new Exclusion(Kind.NO_KEY,
                "the same feature's off-thread audit executor, which is what keeps conformance checking off "
                        + "the commit's critical path. Unreachable with the rest of it, and the dimension an "
                        + "operator would need most if the feature were ever given a key"));
        EXPECTED.put("SecuredRepositoryService.withProjectQuota", new Exclusion(Kind.NO_KEY,
                "a per-project commit/operation budget (spec 13.2, 14.7), implemented, tested and defaulting "
                        + "to UnlimitedCommitQuota. The identity quota beside it HAS keys and IS wired "
                        + "(vellum.identity.max-*), which is what makes the other six readable as an omission "
                        + "rather than a design: the same ceiling, by a different subject, with no way to ask"));
        EXPECTED.put("SecuredRepositoryService.withTenantQuota", new Exclusion(Kind.NO_KEY,
                "the per-tenant budget, same family: implemented, tested, defaulted off, no key. In a "
                        + "multi-tenant node this is the quota dimension an operator would reach for first"));
        EXPECTED.put("SecuredRepositoryService.withBranchQuota", new Exclusion(Kind.NO_KEY,
                "the per-branch budget, same family: implemented, tested, defaulted off, no key. The finest "
                        + "scope of the seven -- the subject is the composite (project, branch) key, so "
                        + "same-named branches in different projects are budgeted independently"));
        EXPECTED.put("SecuredRepositoryService.withRoleQuota", new Exclusion(Kind.NO_KEY,
                "the per-role budget, same family: implemented, tested, defaulted off, no key. The only one of "
                        + "the seven that takes a second argument -- a RoleResolver mapping the caller to the "
                        + "role they act in on the project -- so a key for it needs more than a number"));
        EXPECTED.put("SecuredRepositoryService.withOperationTypeQuota", new Exclusion(Kind.NO_KEY,
                "the per-operation-type budget, same family: implemented, tested, defaulted off, no key"));
        EXPECTED.put("SecuredRepositoryService.withMetamodelTypeQuota", new Exclusion(Kind.NO_KEY,
                "the per-metamodel-type budget, same family: implemented, tested, defaulted off, no key"));
        EXPECTED.put("SecuredRepositoryService.withWindowedQuota", new Exclusion(Kind.NO_KEY,
                "a repository-wide rolling-window throughput ceiling, same family: implemented, tested, "
                        + "defaulted off, no key. This is the one that bounds aggregate write RATE rather "
                        + "than any subject's lifetime total, so the rate limiter is not a substitute for it"));
    }

    // ---- corpus -----------------------------------------------------------------------------------------

    private static final Set<String> SKIP_DIRS = Set.of("target", "node_modules", ".git", "dist", "installers");

    private static List<Path> productionSources() throws IOException {
        try (var tree = Files.walk(REPO)) {
            return tree.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> {
                        for (Path part : REPO.relativize(p)) {
                            if (SKIP_DIRS.contains(part.toString())) {
                                return false;
                            }
                        }
                        return true;
                    })
                    .filter(RepoPaths::isMainSource)
                    .filter(p -> !RepoPaths.isTestSource(p))
                    .toList();
        }
    }

    /** Strings before comments, each bounded to one line, for the reasons the parent tier records. */
    private static final Pattern COMMENT_OR_STRING = Pattern.compile(
            "\"(?:\\\\.|[^\"\\\\\\n])*\"|'(?:\\\\.|[^'\\\\\\n])*'|/\\*.*?\\*/|//[^\\n]*", Pattern.DOTALL);

    private static String codeOnly(String text) {
        String blanked = COMMENT_OR_STRING.matcher(text).replaceAll(" ");
        StringBuilder out = new StringBuilder(blanked.length());
        for (String line : blanked.split("\n", -1)) {
            out.append(line.stripLeading().startsWith("import ") ? "" : line).append('\n');
        }
        return out.toString();
    }

    // ---- the scan ---------------------------------------------------------------------------------------

    /**
     * Method names invoked on a receiver of type {@code own}: through a variable or field declared at that
     * type, or a chain rooted at {@code new Own(...)} / {@code Own.something(...)}. Each occurrence is followed
     * to its statement's {@code ;} so the later links of a fluent chain are attributed to the same receiver.
     * Method references count, in both the {@code var::foo} and {@code Own::foo} spellings.
     */
    private static Set<String> callsOn(String body, String own) {
        Set<String> found = new LinkedHashSet<>();
        List<String> spans = new ArrayList<>();
        Matcher declared = Pattern.compile("\\b" + Pattern.quote(own) + "\\s+(\\w+)\\s*[=;)]").matcher(body);
        while (declared.find()) {
            Matcher use = Pattern.compile("\\b" + Pattern.quote(declared.group(1)) + "\\b").matcher(body);
            while (use.find()) {
                int end = body.indexOf(';', use.end());
                spans.add(body.substring(use.start(), end < 0 ? body.length() : end));
            }
        }
        Matcher rooted = Pattern.compile(
                "(?:new\\s+" + Pattern.quote(own) + "\\s*\\(|\\b" + Pattern.quote(own) + "\\s*\\.)").matcher(body);
        while (rooted.find()) {
            int end = body.indexOf(';', rooted.end());
            spans.add(body.substring(rooted.start(), end < 0 ? body.length() : end));
        }
        for (String span : spans) {
            Matcher call = Pattern.compile("\\.\\s*(\\w+)\\s*\\(").matcher(span);
            while (call.find()) {
                found.add(call.group(1));
            }
            Matcher ref = Pattern.compile("::\\s*(\\w+)").matcher(span);
            while (ref.find()) {
                found.add(ref.group(1));
            }
        }
        Matcher typeRef = Pattern.compile("\\b" + Pattern.quote(own) + "\\s*::\\s*(\\w+)").matcher(body);
        while (typeRef.find()) {
            found.add(typeRef.group(1));
        }
        return found;
    }

    @Test
    void everySetterOnAClassTheLauncherBuildsIsTurnedBySomeProductionFile() throws IOException {
        List<Path> sources = productionSources();
        Map<Path, String> bodies = new LinkedHashMap<>();
        for (Path p : sources) {
            try {
                bodies.put(p, codeOnly(Files.readString(p, StandardCharsets.UTF_8)));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        Path launcher = bodies.keySet().stream()
                .filter(p -> p.getFileName().toString().equals("ServerLauncher.java"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("the composition root is the corpus; it was not found"));
        String root = bodies.get(launcher);

        // The composition surface, derived from the launcher rather than listed: what it constructs, plus what
        // it reaches through a static factory (AdminHttpServer.handler, CachingProviderFactory.assemble).
        Set<String> built = new LinkedHashSet<>();
        Matcher instantiated = Pattern.compile("new\\s+([A-Z]\\w*)\\s*\\(").matcher(root);
        while (instantiated.find()) {
            built.add(instantiated.group(1));
        }
        Matcher viaFactory = Pattern.compile("\\b([A-Z]\\w*)\\.[a-z]\\w*\\s*\\(").matcher(root);
        while (viaFactory.find()) {
            built.add(viaFactory.group(1));
        }

        Map<String, List<Path>> declaring = new TreeMap<>();
        for (var entry : bodies.entrySet()) {
            String own = entry.getKey().getFileName().toString().replace(".java", "");
            if (!built.contains(own)) {
                continue;
            }
            Matcher setter = Pattern.compile(
                    "public\\s+" + Pattern.quote(own) + "\\s+([a-z]\\w*)\\s*\\(").matcher(entry.getValue());
            while (setter.find()) {
                declaring.computeIfAbsent(own + "." + setter.group(1), k -> new ArrayList<>())
                        .add(entry.getKey());
            }
        }

        // Anti-vacuity, and it is the lesson of this file: the name-only version of this scan reported a clean
        // tree with the motivating defect injected. Every assertion below is satisfied by an empty corpus, so a
        // regex that stops matching retires the tier silently. The tell is not a check that failed; it is a
        // check that said nothing.
        assertTrue(sources.size() >= 300, "expected the production sources, found " + sources.size());
        assertTrue(declaring.size() >= 60,
                "expected the launcher's composition surface to declare builder-idiom setters, found "
                        + declaring.size() + " — the scan, not the tree, is the likely defect");

        List<String> unwired = new ArrayList<>();
        int wired = 0;
        for (var entry : declaring.entrySet()) {
            String own = entry.getKey().substring(0, entry.getKey().indexOf('.'));
            String method = entry.getKey().substring(entry.getKey().indexOf('.') + 1);
            Set<Path> ownFiles = Set.copyOf(entry.getValue());
            boolean turned = bodies.entrySet().stream()
                    .filter(b -> !ownFiles.contains(b.getKey()))
                    .anyMatch(b -> callsOn(b.getValue(), own).contains(method));
            if (turned) {
                wired++;
            } else {
                unwired.add(entry.getKey());
            }
        }

        // The other half of the pair: proves the receiver resolution resolves something, so "nothing is
        // unwired" cannot be produced by a scan that matches everything.
        assertTrue(wired >= 40,
                "expected most composition-surface setters to be turned, found " + wired + " of "
                        + declaring.size() + " — the receiver resolution, not the tree, is the likely defect");

        List<String> problems = new ArrayList<>();
        for (String found : unwired) {
            if (!EXPECTED.containsKey(found)) {
                problems.add(found + " is declared on a class ServerLauncher builds and is called by no other "
                        + "production file on a receiver of that type. A unit test that constructs the class "
                        + "and calls the setter itself passes either way — that is the defect this tier sees. "
                        + "Wire it at the composition root, or add it to EXPECTED with the claim it "
                        + "contradicts");
            }
        }
        for (String expected : EXPECTED.keySet()) {
            if (!unwired.contains(expected)) {
                problems.add(expected + " is now turned by the production tree — delete its entry from "
                        + "EXPECTED. The list is a ratchet: paying one off has to fail too, or it becomes a "
                        + "backlog");
            }
        }
        assertEquals(List.of(), problems, "the composition root does not turn a knob the code declares");
    }

    /** Every entry carries a reason a reader can check, so the list cannot decay into a list of names. */
    @Test
    void everyExclusionExplainsItself() {
        List<String> problems = new ArrayList<>();
        EXPECTED.forEach((name, exclusion) -> {
            if (exclusion.reason().length() < 80) {
                problems.add(name + ": the reason is too short to be a reason");
            }
        });
        assertEquals(List.of(), problems, "exclusions without a checkable justification");
        assertTrue(EXPECTED.values().stream().anyMatch(e -> e.kind() == Kind.BY_DESIGN)
                        && EXPECTED.values().stream().anyMatch(e -> e.kind() == Kind.NO_KEY),
                "expected both kinds to be populated: a knob at its default and a capability with no key are "
                        + "different findings, and collapsing them is how one becomes an exemption");
    }
}
