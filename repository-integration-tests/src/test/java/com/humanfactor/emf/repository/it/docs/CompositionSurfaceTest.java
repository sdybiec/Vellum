package com.humanfactor.emf.repository.it.docs;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * <b>Every {@code withX} builder the server exposes is either called by the composition root or declared here
 * with a reason.</b>
 *
 * <p>PROD-06 replaced "Java {@code withX} builders only" with external configuration, and left a follow-on:
 * wire the builders to read from {@code Config} at startup. Nobody had measured what that was worth. Measured,
 * it was 69 builders of which the launcher called 35 — and the gap was not a list of missing knobs. It included
 * a snapshot-cache tier that four documented config keys configured and nothing constructed, a
 * {@code LockManager} left at its node-local default so a {@code sync} lock was not honoured across a fleet,
 * and a {@code CommitTokenStore} left in-memory so exactly-once held per node. Two of those are correctness
 * claims, not tuning. It also held {@code PerformanceMetrics}, the spec §13.3 slice, whose recording call sites
 * all existed behind {@code if (metrics != null)} guards that nothing ever made true.
 *
 * <p>So this is a pinned inventory rather than a filter, on the same terms as
 * {@code ProductionControlReachabilityTest}: <b>set equality</b>, so a newly-added builder that nothing calls
 * fails here on the day it is written, <em>and</em> paying off a declared entry fails until the entry is
 * deleted. A debt that can be silently inherited is not a debt anyone pays.
 *
 * <p><b>Known blind spot, stated rather than discovered later.</b> A call is matched by method <em>name</em>,
 * not by receiver type — resolving receivers would need real type analysis, which a source scan does not have.
 * So a builder counts as wired the moment <em>any</em> class's same-named builder is called: wiring
 * {@code RepositoryService.withMetrics} makes {@code LockManager.withMetrics} and
 * {@code RepositoryHttpServer.withMetrics} invisible here too, even though the launcher calls neither. The
 * approximation only ever errs one way — it can call a gap wired, never call a wired thing a gap — so this
 * guard has false negatives and no false positives. {@link #ambiguousBuilderNamesArePinned} keeps the set of
 * names where that can happen visible, so the blind spot grows loudly instead of quietly. It is eight names
 * today — the first guess was one, which is why it is measured rather than asserted.
 *
 * <p>{@code withLeaseMillis} is the eighth, and it arrived the way this guard is meant to catch: the sync lock's
 * lease became configurable on {@code LockManager}, and the campaign runner already had a builder of that name
 * for an unrelated lease. Neither call site is wrong and the collision is only a name, but from now on calling
 * either one makes both read as wired here — so the sync-lock lease is proven by observing its effect, in
 * {@code TunableSettingsWiringTest}, rather than by this file seeing the call.
 *
 * <p>{@code withGracefulStopSeconds} is the seventh and the instructive one, because it was created on purpose.
 * The node drain lives on {@code RepositoryHttpServer} <em>and</em> on {@code JettyHttpServer}, and the launcher
 * must call both: under the default Jetty provider the {@code RepositoryHttpServer} is handler-only and Jetty is
 * what holds the socket, so setting the drain on the handler alone is a knob that reads as configured and severs
 * every request anyway. From now on either call makes both look wired here, which is exactly the shape this
 * guard cannot see through — so the drain is proven by observing the effect, in
 * {@code TunableSettingsWiringTest}, on both providers.
 *
 * <p>The declarations are split by kind on purpose. {@code BY_DESIGN} is a builder that should not be
 * launcher-driven — an alternative injection seam, or a collaborator a deployment supplies. {@code UNTUNED} is
 * a real setting with no config key, reachable only by an embedder that builds the component itself: not a
 * defect, but not the same thing as "deliberate" either, and worth keeping visible so the next person deciding
 * whether to add a key can see the whole list. Collapsing the two into one "excluded" set is how a finding
 * becomes an exemption.
 */
@Tag("docs")
class CompositionSurfaceTest {

    private enum Kind { BY_DESIGN, UNTUNED }

    private record Exclusion(Kind kind, String reason) { }

    /** Declared builders the launcher does not call, keyed {@code Class#withX}. */
    private static final Map<String, Exclusion> EXPECTED = new LinkedHashMap<>();

    static {
        // --- BY_DESIGN: not things a config key should drive. -----------------------------------------------
        put("RepositoryHttpServer#withExecutor", Kind.BY_DESIGN,
                "alternative to withWorkerThreads, which the launcher does call; an embedder supplying its own "
                        + "pool is choosing to own the lifecycle");
        put("RepositoryService#withConformance", Kind.BY_DESIGN, "test-conformance seam, not a deployment knob");
        put("RepositoryService#withConformanceFactory", Kind.BY_DESIGN, "test-conformance seam");
        put("RepositoryService#withConformancePolicy", Kind.BY_DESIGN,
                "the per-writer conformance posture (ADR 0019). Unkeyed for one reason only: it is asked "
                        + "solely for a project that already has a validator, and neither seam that "
                        + "installs one is reachable from a deployment (the two entries above). A key "
                        + "here would be a dial on a machine with no power switch. DISCHARGE CONDITION: "
                        + "the moment withConformance or withConformanceFactory gets a key -- which is "
                        + "what slice 2 of ADR 0019 is for -- the posture needs one in the same change, "
                        + "because an operator who can turn governance on and cannot choose between "
                        + "accept-and-flag and refuse has been handed the cost without the decision. "
                        + "This test will not catch that: closing the gap above leaves this entry "
                        + "legitimately declared, so the obligation is written here instead");
        put("RepositoryService#withAsyncConformanceAudit", Kind.BY_DESIGN,
                "where FLAG's validation runs (ADR 0019 slice 5). An Executor, not a setting: the thread "
                        + "pool's lifecycle is the embedder's, which is the same reason "
                        + "RepositoryHttpServer#withExecutor is declared above, and a config key cannot "
                        + "supply one. A key would also be premature for the reason the posture's entry "
                        + "gives -- there is still no deployment-reachable way to install a validator, so "
                        + "there is nothing for this to take off a thread. DISCHARGE CONDITION: when "
                        + "governance becomes keyable, this wants a BOOLEAN key (whether to run the audit "
                        + "off-thread) wired to a pool the launcher owns -- not an Executor key -- plus the "
                        + "queue depth if MAX_PENDING_PER_PROJECT ever needs tuning. An operator who turns "
                        + "governance on and cannot take it off the commit path has been handed the "
                        + "serialized cost with no way to decline it");
        put("RepositoryService#withValidator", Kind.BY_DESIGN,
                "a deployment supplies its own ModelValidator; there is no built-in to select by key");
        // RepositoryService#withTagStore was here, declared BY_DESIGN: "tags are served from the default store;
        // a durable one has no key yet and no table". Every clause of that was true and the conclusion was
        // wrong — it described the defect and filed it as intent, which is how a store holding user-created
        // release labels stayed an in-heap map. ServerLauncher now installs JdbcTagStore over the tags table
        // (schema V8). The declaration is deleted rather than reworded, which is what this test asks for.
        put("CachingPersistenceProvider#withCachePolicy", Kind.BY_DESIGN,
                "set by CachingProviderFactory from vellum.cache.disabled-tenants");
        put("CachingPersistenceProvider#withReuseProfiler", Kind.BY_DESIGN,
                "set by CachingProviderFactory from vellum.cache.reuse-profiler.sample-rate");
        put("JdbcPersistenceProvider#withEagerSnapshotReads", Kind.BY_DESIGN,
                "the way back from ADR 0017's lazy snapshot reads, and the second arm of the comparison that "
                        + "proves they do something -- deliberately NOT reachable from a deployment. This test "
                        + "asked the right question of it: a switch no deployment can select is a switch nobody "
                        + "finds out is broken, which is exactly why it is not offered as a config key. Its one "
                        + "caller is TheLazyAndEagerArmsAreComparedTest, which runs both arms over the same "
                        + "history on every build and requires them to agree on the model and disagree on the "
                        + "residency. It should be DELETED, not keyed, once the lazy path has run against a real "
                        + "import -- so this declaration is a debt with a discharge condition, not an exemption");
        put("PresenceWebSocketServlet#withReauthorizationInterval", Kind.BY_DESIGN,
                "set by JettyHttpServer.withPresence, which the launcher calls with the interval from "
                        + "vellum.events.reauthorization-interval -- the same value the SSE stream gate gets, "
                        + "so an operator cannot tighten one transport and leave the other open");
        put("SpeculationWebSocketServlet#withReauthorizationInterval", Kind.BY_DESIGN,
                "set by JettyHttpServer.withSpeculation, which the launcher calls with the same interval it "
                        + "passes withPresence -- one key for every long-lived channel's gate, for the reason "
                        + "given on the presence entry above. The second servlet with this builder is why "
                        + "withReauthorizationInterval had to join AMBIGUOUS_NAMES");
        put("SecuredRepositoryService#withWindowedQuota", Kind.BY_DESIGN,
                "quota dimensions beyond identity are registered by name through the admin surface, not by "
                        + "config key -- which of them a deployment wires is a deployment choice "
                        + "(docs/config-reference.md)");
        for (String dim : List.of("Branch", "MetamodelType", "OperationType", "Project", "Role", "Tenant")) {
            put("SecuredRepositoryService#with" + dim + "Quota", Kind.BY_DESIGN,
                    "quota dimension registered by name through the admin surface, not by config key");
        }

        // --- UNTUNED: real settings with no key. Reachable only by an embedder. ----------------------------
        // Empty, and that is the point of keeping the kind. It held seven entries -- the node drain timeout,
        // the SSE stream cap, the two re-authorization intervals, the campaign lease and retry budget, and
        // read-repair -- each a real knob on a shipped component that no deployment could reach. All seven now
        // have keys (vellum.drain.timeout, vellum.events.max-streams, vellum.events.reauthorization-interval,
        // vellum.campaign.lease, vellum.campaign.max-attempts, vellum.store.reencode-on-read), so their
        // declarations are gone rather than kept as history: the set is a ratchet, and a paid debt that stays
        // declared makes the next unpaid one look ordinary.
    }

    private static void put(String key, Kind kind, String reason) {
        EXPECTED.put(key, new Exclusion(kind, reason));
    }

    /** Builders the launcher does not call must be exactly the declared set — no more, and no fewer. */
    @Test
    void everyBuilderIsWiredOrDeclared() throws IOException {
        Set<String> unwired = unwiredBuilders();
        assertEquals(new TreeSet<>(EXPECTED.keySet()), new TreeSet<>(unwired),
                "the set of withX builders the composition root does not call has changed. A NEW entry is a "
                        + "setting or collaborator no deployment can reach — wire it in ServerLauncher, or "
                        + "declare it here with the reason it should not be. A MISSING entry means a declared "
                        + "gap was closed: delete its declaration, or the debt outlives the defect");
    }

    /**
     * The builder names defined on more than one class — the exact set where the name-based match above can
     * call a gap wired. Pinned so that adding a same-named builder to a second class is a visible event.
     */
    private static final Set<String> AMBIGUOUS_NAMES = new TreeSet<>(List.of(
            "withAllowedOrigins", "withGracefulStopSeconds", "withHealth", "withLeaseMillis", "withLegalHolds",
            "withMetrics", "withNotifications", "withReauthorizationInterval", "withTracer"));

    @Test
    void ambiguousBuilderNamesArePinned() throws IOException {
        assertEquals(AMBIGUOUS_NAMES, namesDefinedOnMoreThanOneClass(),
                "the set of builder names shared by more than one class has changed. Each such name is a place "
                        + "where this test's name-based matching can report a builder as wired because a "
                        + "DIFFERENT class's same-named builder is called. Adding one is allowed; leaving it "
                        + "undeclared is how the blind spot grows unnoticed");
    }

    /**
     * The two kinds are held apart so the untuned list stays legible as a list of decisions not yet taken.
     * Fails if a declaration carries no reason.
     */
    @Test
    void everyDeclarationCarriesAReason() {
        List<String> unexplained = EXPECTED.entrySet().stream()
                .filter(e -> e.getValue().reason() == null || e.getValue().reason().isBlank())
                .map(Map.Entry::getKey)
                .toList();
        assertEquals(List.of(), unexplained, "a declared exclusion has no reason");
    }

    // ---- the scan ----------------------------------------------------------------------------------------

    private static final Pattern DEFINITION = Pattern.compile(
            "public\\s+[\\w<>,\\[\\]. ]+\\s+(with[A-Z]\\w*)\\s*\\(");
    private static final Pattern CALL = Pattern.compile("\\.(with[A-Z]\\w*)\\s*\\(");

    /** {@code Class#withX} for every public builder in repository-server that ServerLauncher never calls. */
    private static Set<String> unwiredBuilders() throws IOException {
        Path root = repoRoot();
        Path serverMain = root.resolve("repository-server/src/main/java");
        String launcher = Files.readString(
                serverMain.resolve("com/humanfactor/emf/repository/launch/ServerLauncher.java"),
                StandardCharsets.UTF_8);
        Set<String> called = new TreeSet<>();
        Matcher call = CALL.matcher(launcher);
        while (call.find()) {
            called.add(call.group(1));
        }

        Set<String> unwired = new TreeSet<>();
        for (Path java : sourcesUnder(serverMain)) {
            String cls = java.getFileName().toString().replace(".java", "");
            if (cls.equals("ServerLauncher")) {
                continue;
            }
            Matcher def = DEFINITION.matcher(Files.readString(java, StandardCharsets.UTF_8));
            while (def.find()) {
                if (!called.contains(def.group(1))) {
                    unwired.add(cls + "#" + def.group(1));
                }
            }
        }
        return unwired;
    }

    /** {@code withX} names declared by two or more classes under repository-server. */
    private static Set<String> namesDefinedOnMoreThanOneClass() throws IOException {
        Map<String, Set<String>> byName = new LinkedHashMap<>();
        for (Path java : sourcesUnder(repoRoot().resolve("repository-server/src/main/java"))) {
            String cls = java.getFileName().toString().replace(".java", "");
            Matcher def = DEFINITION.matcher(Files.readString(java, StandardCharsets.UTF_8));
            while (def.find()) {
                byName.computeIfAbsent(def.group(1), k -> new TreeSet<>()).add(cls);
            }
        }
        return byName.entrySet().stream()
                .filter(e -> e.getValue().size() > 1)
                .map(Map.Entry::getKey)
                .collect(Collectors.toCollection(TreeSet::new));
    }

    private static List<Path> sourcesUnder(Path dir) throws IOException {
        try (Stream<Path> tree = Files.walk(dir)) {
            return tree.filter(p -> p.toString().endsWith(".java")).collect(Collectors.toCollection(ArrayList::new));
        }
    }

    private static Path repoRoot() {
        return Path.of(System.getProperty("user.dir")).toAbsolutePath().getParent();
    }
}
