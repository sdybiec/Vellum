package com.humanfactor.emf.repository.it.docs;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The falsification manifest stays replayable: every recorded injection still resolves against the tree.
 *
 * <p>{@code docs/design/falsification-manifest.tsv} records, as data, which tests have been watched fail —
 * the part of the audit ledger a machine can replay. Each row says: put {@code replacement} where
 * {@code anchor} is in {@code file}, run {@code subject} in {@code module}, and the run must fail with
 * {@code expect} in its output. {@code tools/replay-falsifications.py} does that; it takes minutes.
 *
 * <p><b>This test is the cheap half, and it is the half that answers the durability objection.</b> An injection
 * expressed against source goes stale — the design note names that as the open question at the centre of the
 * manifest. The answer is not to make anchors immortal, which nothing can, but to make their decay <em>immediate
 * and loud</em>: an anchor either still occurs exactly once in its file or it does not, and that is decidable in
 * milliseconds without compiling or running anything. A row rots the moment the code moves, and the build says so
 * that day rather than months later when someone next runs a replay.
 *
 * <p>What it deliberately does <em>not</em> check is whether the injection still makes the test fail. That needs
 * the replay, and asserting it here would put minutes of build into every commit. The division is the point:
 * <b>integrity is continuous and cheap; reproduction is periodic and expensive.</b>
 */
@Tag("docs")
class FalsificationManifestTest {

    private static final Path REPO = Path.of("..").toAbsolutePath().normalize();
    private static final Path MANIFEST = REPO.resolve("docs/design/falsification-manifest.tsv");

    private record Row(int line, String id, String subject, String module, String install, String file,
                       String anchor, String replacement, String expect, String verified) { }

    private static String unescape(String s) {
        return s.replace("\\t", "\t").replace("\\n", "\n");
    }

    private static List<Row> rows() throws IOException {
        List<Row> rows = new ArrayList<>();
        // Normalised for the same reason the subjects are: a CRLF checkout would otherwise leave a trailing \r on
        // every row's last field, so the "verified" verdict would read "ok\r" and match nothing.
        String[] lines = normalized(MANIFEST).split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            // split(-1) keeps empty fields. A deletion has an empty `replacement`, and losing it silently
            // shifts every later column -- which is exactly how the first (bash) replay driver misread this
            // file, since tab is IFS whitespace and `read` collapses runs of it.
            String[] f = line.split("\t", -1);
            assertEquals(9, f.length, "manifest line " + (i + 1) + " has " + f.length + " fields, expected 9");
            rows.add(new Row(i + 1, f[0], f[1], f[2], f[3], f[4],
                    unescape(f[5]), unescape(f[6]), unescape(f[7]), f[8]));
        }
        return rows;
    }

    @Test
    void everyRowStillResolvesAgainstTheTree() throws IOException {
        List<Row> rows = rows();
        // Anti-vacuity: an empty or unparsed manifest would satisfy every assertion below.
        assertTrue(rows.size() >= 5, "expected the manifest to parse, found " + rows.size() + " row(s)");

        List<String> problems = new ArrayList<>();
        Set<String> ids = new LinkedHashSet<>();
        for (Row r : rows) {
            if (!ids.add(r.id())) {
                problems.add(r.id() + " (line " + r.line() + "): duplicate id");
            }
            Path subject = REPO.resolve(r.file());
            if (!Files.exists(subject)) {
                problems.add(r.id() + ": no such file — " + r.file());
                continue;
            }
            String body = normalized(subject);
            long hits = body.split(Pattern_quote(r.anchor()), -1).length - 1;
            if (hits != 1) {
                problems.add(r.id() + ": the anchor occurs " + hits + " time(s) in " + r.file()
                        + " — the code moved, so this row can no longer be replayed as written");
            }
            if (r.anchor().equals(r.replacement())) {
                problems.add(r.id() + ": the replacement equals the anchor, so the injection changes nothing");
            }
            if (r.expect().isBlank()) {
                problems.add(r.id() + ": no expected failure signature, so a red proves only that it went red");
            }
            if (!Files.exists(REPO.resolve(r.module()))) {
                problems.add(r.id() + ": no such module — " + r.module());
            }
        }

        assertEquals(List.of(), problems,
                "docs/design/falsification-manifest.tsv no longer describes this tree. Each row is a claim that "
                        + "someone watched this test fail for this reason; re-establish it with "
                        + "tools/replay-falsifications.py and update the row, rather than deleting it");
    }

    /**
     * Every row's <b>subject</b> still names a test that exists.
     *
     * <h2>The half nothing checked</h2>
     * Two guards already stood either side of this one and left a gap between them.
     * {@link #everyRowStillResolvesAgainstTheTree()} verifies a row's <em>address</em> — its anchor still occurs
     * once in the file it points at. {@link #everySubjectNamesATestClassThatExists()} verifies the <em>class</em>
     * half of its subject, and was written after three falsifications printed no failure and proved nothing. What
     * neither asks is whether the <em>method</em> still exists, or whether the class lives in the module the row
     * says to run it in — and a selector that resolves to no test exits 0 under
     * {@code -Dsurefire.failIfNoSpecifiedTests=false}, which is the same silence as a passing build.
     *
     * <p>These rot independently. Renaming a test method leaves every anchor resolving and the class still
     * present, so both existing guards stay green while the row becomes unreplayable.
     *
     * <p>Found the way such things usually are — by accident. Re-anchoring {@code hessian-route-calls-real} after
     * widening a documented table, its replay came back {@code NO-RUN}: "the selector matched no test". That
     * turned out to be a false alarm from an unrelated collision and the method was fine, but the time spent
     * proving so made the real gap obvious: had the subject genuinely been stale, the only thing that would ever
     * have said so is a full replay — an hour of build time, run occasionally, to discover a typo.
     *
     * <p><b>Fail fast means failing on the cheap check.</b> A stale subject costs a string comparison to detect
     * here and fifteen seconds of replay to detect by running it — and the replay only reports it when somebody
     * runs the whole file. This runs on every build.
     *
     * <h2>Inheritance is the whole difficulty</h2>
     * A conformance test's methods are declared on a shared contract rather than on the subclass a row names:
     * nine rows point at {@code *ConformanceTest} classes whose method lives in a base class or an interface, and
     * a check that looked only at the named file would call all nine stale on its first run. So resolution walks
     * {@code extends} and {@code implements} through the tree's own sources — JUnit 5 runs {@code @Test} methods
     * inherited from an interface, so both directions matter.
     *
     * <p>Source-level rather than reflective, deliberately: these subjects live in a dozen modules' test sources
     * and no single classpath sees them all, which the tree-wide serialVersionUID scan learned the expensive way.
     */
    @Test
    void everyRowsSubjectStillNamesATestThatExists() throws IOException {
        List<String> stale = new ArrayList<>();
        Map<String, List<Path>> sources = sourcesByClassName();

        for (Row r : rows()) {
            String subject = r.subject();
            int hash = subject.indexOf('#');
            String className = hash < 0 ? subject : subject.substring(0, hash);
            String method = hash < 0 ? null : subject.substring(hash + 1);

            // Deliberately "under this row's module", not "anywhere" — the class half is already checked
            // tree-wide by everySubjectNamesATestClassThatExists. What it cannot see is a class that exists in
            // some other module, which the replay runs as `mvn -pl <module>` and so never selects.
            boolean inModule = sources.getOrDefault(className, List.of()).stream()
                    .anyMatch(p -> REPO.relativize(p).startsWith(Path.of(r.module())));
            if (!inModule) {
                stale.add(r.id() + ": " + className + " exists but not under " + r.module()
                        + ", so `mvn -pl " + r.module() + " -Dtest=" + subject + "` selects nothing");
                continue;
            }
            if (method != null && !declaresOrInherits(className, method, sources, new LinkedHashSet<>())) {
                stale.add(r.id() + ": " + className + " has no test method " + method
                        + " — not declared, and not inherited from anything in this tree");
            }
        }

        assertEquals(List.of(), stale,
                "These rows name a test the replay cannot select, so each is unreplayable and proves nothing. "
                        + "The anchor check passes for them: a row's address and its subject rot independently, "
                        + "and renaming a test method breaks only the second. Re-point the subject at the test "
                        + "that now carries the claim and replay the row. If the test is gone because the claim "
                        + "is gone, delete the row — but that is a decision about evidence, and the manifest "
                        + "header says how to take it");
    }

    /** Anti-vacuity for the subject check: the scan must actually find this tree's test sources. */
    @Test
    void theSubjectScanFindsTheSourcesItSearches() throws IOException {
        Map<String, List<Path>> sources = sourcesByClassName();

        assertTrue(sources.size() > 500,
                "the source scan found only " + sources.size() + " classes, too few to be this tree — it is "
                        + "looking in the wrong place, and a subject check that finds nothing passes vacuously");
        assertTrue(sources.containsKey("FalsificationManifestTest"),
                "the scan cannot see its own file, so it is not scanning test sources at all");
        assertTrue(declaresOrInherits("FalsificationManifestTest", "everyRowsSubjectStillNamesATestThatExists",
                        sources, new LinkedHashSet<>()),
                "the resolver cannot find a method that is declared right here");
        assertFalse(declaresOrInherits("FalsificationManifestTest", "aMethodNobodyDeclared",
                        sources, new LinkedHashSet<>()),
                "the resolver claims a method that does not exist, so it would never report a stale subject");
    }

    /** {@code SimpleName -> the .java files declaring it}, over every module's sources. */
    private static Map<String, List<Path>> sourcesByClassName() throws IOException {
        Map<String, List<Path>> byName = new LinkedHashMap<>();
        try (Stream<Path> all = Files.walk(REPO)) {
            all.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !RepoPaths.hasSegment(p, "target"))
                    .filter(p -> RepoPaths.hasSegment(p, "src"))
                    .forEach(p -> byName.computeIfAbsent(
                            p.getFileName().toString().replace(".java", ""), k -> new ArrayList<>()).add(p));
        }
        return byName;
    }

    /**
     * Whether {@code className} carries {@code method}, following {@code extends} and {@code implements} upward.
     *
     * <p>A textual match on the method name rather than a signature parse, because the question is "does the
     * selector resolve" and surefire matches on the name alone — so the name is the right granularity.
     */
    private static boolean declaresOrInherits(String className, String method,
                                              Map<String, List<Path>> sources, Set<String> seen) {
        if (!seen.add(className)) {
            return false; // a cycle in declared supertypes cannot introduce a method
        }
        Pattern declaration = Pattern.compile("\\b" + Pattern.quote(method) + "\\s*\\(");
        for (Path p : sources.getOrDefault(className, List.of())) {
            String body;
            try {
                body = Files.readString(p, StandardCharsets.UTF_8);
            } catch (IOException unreadable) {
                continue;
            }
            if (declaration.matcher(body).find()) {
                return true;
            }
            for (String supertype : supertypesOf(body, className)) {
                if (declaresOrInherits(supertype, method, sources, seen)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<String> supertypesOf(String body, String className) {
        List<String> out = new ArrayList<>();
        Matcher head = Pattern.compile("\\b(?:class|interface)\\s+" + Pattern.quote(className) + "\\b([^{]*)\\{",
                Pattern.DOTALL).matcher(body);
        if (!head.find()) {
            return out;
        }
        String declared = head.group(1);
        Matcher extended = Pattern.compile("\\bextends\\s+([\\w.]+)").matcher(declared);
        if (extended.find()) {
            out.add(simpleName(extended.group(1)));
        }
        Matcher implemented = Pattern.compile("\\bimplements\\s+([^{]+)").matcher(declared);
        if (implemented.find()) {
            for (String type : implemented.group(1).split(",")) {
                String name = simpleName(type.trim().split("<")[0]);
                if (!name.isBlank()) {
                    out.add(name);
                }
            }
        }
        return out;
    }

    /**
     * A subject file's text with newlines normalised to {@code \n}, which is how an anchor must be matched.
     *
     * <h2>Why normalise here, when the tree is pinned to LF anyway</h2>
     * An anchor is a <b>locator</b>, not a checksum. Its whole job is to name a place in a file so the replay tool
     * can inject a mutation there; whether the checkout spells its line ends {@code \n} or {@code \r\n} says
     * nothing about whether the code it points at still exists. Matching raw bytes made this guard depend on a
     * property it does not care about, and the dependency was not benign: on a CRLF working tree <em>every</em>
     * multi-line anchor fails at once and the message — "the code moved" — sends the reader off to re-anchor rows
     * that are correct, which would then break them for everyone else.
     *
     * <p>The decisive argument is not portability but agreement. {@code replay-falsifications.py} reads subjects
     * with Python's default text mode, whose universal-newline translation already collapses {@code \r\n} to
     * {@code \n} before it looks for the anchor. So the tool could replay a row that this test called stale. A
     * guard that is stricter than the thing it guards does not protect the tool; it just reports failures the tool
     * would not have had.
     *
     * <p>This is not a licence to relax the suites that genuinely compare bytes. {@code RenderedTwinsTest} locks a
     * note to a SHA-256 of its contents and {@code ConfigTest} asserts a generated table appears verbatim — for
     * those the bytes <em>are</em> the claim, and {@code .gitattributes} plus
     * {@code com.humanfactor.emf.repository.build.WorkingTreeLineEndingsTest} is what keeps them honest.
     */
    private static String normalized(Path file) throws IOException {
        return Files.readString(file, StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    private static String simpleName(String type) {
        int dot = type.lastIndexOf('.');
        return dot < 0 ? type : type.substring(dot + 1);
    }

    /**
     * The row count the readiness checklist advertises is the count this file holds.
     *
     * <p>A small thing that had already gone wrong twice. The checklist says "N rows, all reproducing" as
     * evidence for its own claims, and a number written by hand drifts silently the moment a row is added — it
     * had been three behind before this check existed. It is the same failure the manifest itself is built
     * against, one level up: a claim about the evidence, asserted in prose, that nothing verifies.
     */
    @Test
    void theReadinessChecklistQuotesTheRealRowCount() throws IOException {
        String checklist = Files.readString(
                REPO.resolve("docs/design/production-readiness-checklist.md"), StandardCharsets.UTF_8);
        Matcher quoted = Pattern.compile("\\*\\*(\\d+) rows, all reproducing\\*\\*").matcher(checklist);
        assertTrue(quoted.find(), "the checklist no longer states a manifest row count");
        assertEquals(rows().size(), Integer.parseInt(quoted.group(1)),
                "docs/design/production-readiness-checklist.md quotes a manifest row count that is out of date");
    }

    /** {@link java.util.regex.Pattern#quote} without importing the class name into the assertions above. */
    private static String Pattern_quote(String literal) {
        return java.util.regex.Pattern.quote(literal);
    }

    // ---- the replay budget ---------------------------------------------------------------------------------

    /**
     * Seconds a row costs in a full replay, measured rather than assumed.
     *
     * <p>2026-09-06: 191 rows in 48 minutes, isolated, against a warm worktree — 15.1 s a row.
     *
     * <p>2026-09-13: 282 rows in 3,464 s (57.7 minutes), isolated — 12.28 s a row. Rows got cheaper, and
     * by more than that comparison shows, because the machine also got slower: the 100-client contention
     * benchmark re-run the same day against its 2026-09-09 recording came out <b>1.5–3.9× slower</b> across its
     * three model sizes. So the like-for-like improvement is larger than the 19% the raw figures suggest. The
     * cost is dominated by Maven rather than by the tests, so it moves with the install strategy and with cache
     * warmth — not when a test gets slower.
     *
     * <h2>Why a bare number here cannot be compared to a later one</h2>
     * Both figures above are wall clock on whatever machine happened to run them, and nothing was recorded
     * beside the first one to say how fast that machine was. That is why the 2026-09-13 re-measurement could
     * establish <em>that</em> rows had changed but needed a separate benchmark, found by trawling a commit
     * message from four days later, to say by how much. <b>A measured constant needs a co-measured reference or
     * it cannot be compared to anything.</b> The benchmark named above is that reference for this entry; quote a
     * fresh one when re-measuring, and say which.
     *
     * <h2>2026-09-16: 347 rows in 5,209 s (86.8 minutes), isolated — 15.01 s a row</h2>
     * <b>The 12.28 above was stale by 22%, and it was stale in the direction that hides the problem:</b> it
     * reported 71 minutes against a 71-minute ceiling while a full replay really cost 104. The manifest had
     * grown from 282 rows to 347 without the constant being re-measured, and rows had got dearer rather than
     * cheaper.
     *
     * <p>The co-measured reference, as the rule above demands: the 100-client contention benchmark at 200
     * books, run the same evening — longest lock hold 51.60 ms and 28.50 ms over two runs at 69.4% and 61.3%
     * contention, bracketing the 41.91 ms recorded beside the 18.07 s/row measurement earlier the same day. So
     * the machine held between those two runs, to within that spread.
     *
     * <h2>What the 18.07 → 15.01 drop is, and what it is not</h2>
     * Between the two the replay stopped discarding a test module's compiled tests for an injection that could
     * not have made them stale. <b>The drop across those two full runs understates that change, and the run
     * comparison is the wrong instrument for it.</b> Twenty rows of the population it targets, replayed under
     * both rules back to back on one machine, cost 24.25 s/row before and 16.55 s/row after — 7.70 s, which is
     * the 7.8 s the phase timings predicted. The two full replays were hours apart, and 9% of machine drift
     * between them is within what the reference benchmark's own spread admits. Compare ratios inside one run:
     * the whole-run figure is the right number to budget against and the wrong number to attribute with.
     */
    private static final double SECONDS_PER_ROW = 15.01;

    /** A ceiling on what a full replay may cost, the date it was set, and the argument for setting it there. */
    private record Budget(int minutes, String since, String why) { }

    /**
     * The ceiling, and every ceiling before it. The last entry is in force.
     *
     * <p>Raising it is a legitimate move and deliberately a visible one: append an entry saying what the extra
     * minutes buy. What this exists to stop is not growth but <em>drift</em> — 107 rows to 191 in two days, each
     * one added because adding one is easy, none of them weighed against the twelve minutes a day they were
     * putting onto every later full replay.
     *
     * <p><b>Appending here also means updating the manifest row {@code replay-budget-binds}</b>, whose injection
     * anchors on the entry in force. It anchored on the <em>first</em> entry, and the guard reads the
     * <em>last</em>, so the row silently stopped injecting anything the moment a second entry was appended on
     * 2026-09-08 — and stayed dead for five days. No incremental replay could find it: nothing in the row's
     * subject had changed, the list it indexes into had merely grown. The full replay of 2026-09-13 found it,
     * which is the audit doing precisely the job it exists for, on the row guarding this very budget.
     */
    private static final List<Budget> BUDGET = List.of(
            new Budget(60, "2026-09-06",
                    "the first ceiling, set at 191 rows and 48 measured minutes. An hour is what a periodic "
                            + "audit can cost without anyone scheduling around it, and the headroom is about a "
                            + "day of yesterday's pace — which is the point. A budget that never binds is "
                            + "theatre, and this one is meant to be reached and then argued with."),
            new Budget(70, "2026-09-08",
                    "reached at 239 rows, one over, and argued rather than paid for by retirement. What the ten "
                            + "minutes buy is the durability and resiliency rows: the atomic pending-log rewrite, "
                            + "the confirmed-commit ordering, the rebase's batch swap, the uncommitted-blob grace, "
                            + "the power-cut axis's own anti-vacuity, and the retry for a request whose response "
                            + "never began. Every one of them guards a window whose failure is SILENT — work lost "
                            + "with a self-consistent model left behind, or an edit duplicated into permanent "
                            + "history — which is exactly the criterion above for a row earning its seconds, so "
                            + "retiring one of these to stay under an hour would have been the illegitimate move "
                            + "the message names. Ten minutes and not thirty because the audit is unattended but "
                            + "not unbounded, and the next time this binds the argument should have to be made "
                            + "again rather than being pre-paid."),
            new Budget(71, "2026-09-12",
                    "reached at 279 rows, one over, and the argument the entry above asked to be made again. "
                            + "What the single minute buys is every-give-up-is-counted: a client retry loop that "
                            + "gives up without reporting it under-counts the one number an operator alerts on, "
                            + "and does so SILENTLY — the counter stays quiet and everything else about the "
                            + "client looks identical, so a fleet that has stopped converging reads exactly like "
                            + "a fleet with nothing to report. Nobody was looking must stay distinguishable from "
                            + "nothing went wrong, and that is the same silent-failure criterion the ten minutes "
                            + "above were bought under. ONE minute and not ten, deliberately: it buys this row "
                            + "and two more, so the observability rows that follow it have to argue here rather "
                            + "than arriving inside headroom somebody pre-paid. The alternative was retiring a "
                            + "row to stay at seventy, and the only rows cheap enough to lose are the ones whose "
                            + "own tests carry a floor that would fail loudly instead -- which is to say, not "
                            + "cheap for this reason at all."),
            new Budget(87, "2026-09-16",
                    "THE FIRST RAISE THAT BUYS NO ROWS, and that distinction is the whole argument. Every entry "
                            + "above paid for guards being added. This one pays for a MEASUREMENT that was "
                            + "wrong: SECONDS_PER_ROW stood at 12.28 while a full replay really cost 18.07 a "
                            + "row, so this guard reported 71 minutes against its own 71-minute ceiling while "
                            + "the audit it bounds took 104. About twelve of these sixteen minutes were already "
                            + "being spent and merely not counted. A ceiling that sits under its limit because "
                            + "its ruler is short is worse than no ceiling: it is an alarm wired to a number "
                            + "nobody re-measured. "
                            + "THE CHEAPER MOVE WAS TAKEN FIRST AND IS ALREADY IN THIS PRICE. The replay was "
                            + "discarding a test module's compiled tests before every row, for an injection "
                            + "that could not have made them stale; keying that wipe on the injected file "
                            + "instead saved 7.70 s a row on the rows it reaches, measured under both rules "
                            + "back to back on one machine (24.25 to 16.55). That is what brought a full replay "
                            + "from 104 minutes to 86.8, and it is why this asks for 87 rather than 105. "
                            + "IT BUYS ZERO HEADROOM, DELIBERATELY. At 15.01 s a row, 87 minutes admits exactly "
                            + "347 rows and the manifest is 347. The next row added fails this guard on the "
                            + "commit that adds it -- which is the behaviour the entry above asked for when it "
                            + "refused to pre-pay headroom, and the argument made here cannot be made twice, "
                            + "because the ruler is correct now and the cheap cut is spent. "
                            + "WHAT WOULD MAKE THIS THE WRONG MOVE: 87 unattended minutes are no harder to "
                            + "schedule around than 71, and that is the only reason it is defensible. If this "
                            + "audit ever has to be watched, the case for growth collapses and the move is "
                            + "retirement on the silent-failure criterion below, not another minute here."),
            new Budget(88, "2026-09-17",
                    "the entry above promised the next row would fail this guard on the commit that adds it, and "
                            + "it did. What the minute buys is rename-refuses-a-held-log: the production "
                            + "assertion that refuses to rename a replacement over a pending log another handle "
                            + "in this process still holds. It is bought on the silent-failure criterion, and it "
                            + "is close to the purest case of it in this manifest. Renaming over a held file is "
                            + "refused on Windows and PERFORMED on POSIX, and the POSIX success is the damage: "
                            + "the outgoing file is unlinked with the other holder's descriptor still on it, so "
                            + "that holder goes on appending into a file nothing will read again and reading back "
                            + "the batch from before the swap. The edit is acknowledged to its caller and gone at "
                            + "the next restart, with nothing logged -- work lost with a self-consistent model "
                            + "left behind, which is the phrase the ten minutes of 2026-09-08 were bought under. "
                            + "WHY A ROW AND NOT ITS OWN TEST. The guard is already covered by "
                            + "RenamingOverAHeldPendingLogIsRefusedTest in both directions, so this row is not "
                            + "buying first coverage; it is buying coverage against DECAY. The subject is a seam "
                            + "several callers reach by different routes -- rewrite and rebase, and every commit "
                            + "confirmation through the second -- which is exactly the shape this file's own "
                            + "history says decays quickly: clientkit-validator-join stopped reaching its code "
                            + "when a subject was rewired, and nothing said so. This class has been rediagnosed "
                            + "three times already and a fourth would be a check that had quietly stopped "
                            + "checking. "
                            + "THE HEADROOM IS AN ARTEFACT, NOT A PURCHASE. At 15.01 s a row this admits 351 "
                            + "rows against a manifest of 348. No integer ceiling gives exactly 348 -- that "
                            + "needs 87.06 minutes -- so the three spare rows are what rounding leaves, not "
                            + "pre-payment, and the entry above's rule stands: the fourth row added argues here."),
            new Budget(89, "2026-09-18",
                    "the fourth row, arguing here as promised. What the minute buys is the two remaining "
                            + "falsifications of the docs tag -- docs-tag-survives-a-segment-built-path and "
                            + "docs-tag-sees-a-helper-holding-the-path -- and the first thing to say is that "
                            + "THIS ENTRY EXISTS BECAUSE THE CEILING WAS ASKED TO MOVE, not because the rows "
                            + "could not be left out. They were left out one commit earlier, on capacity, and "
                            + "that call was reversed. So the argument has to stand on the rows. "
                            + "BOTH GUARD THE SCAN GOING BLIND, WHICH IS THE SILENT CASE. "
                            + "DocReadingTestsAreTaggedTest decides what -Dgroups=docs runs by looking for a "
                            + "docs/ literal in each test file. Its forward direction is already a row. These "
                            + "two cover the ways the DETECTOR stops seeing a file that is still reading "
                            + "documents. A path assembled from segments -- resolve(\"docs\").resolve(\"design\") "
                            + "-- reads the same directory and contains no docs/, and only the reverse direction "
                            + "notices; a helper holding the literal makes every caller look clean, and the "
                            + "callers are the tests. In both shapes the fast pass stays GREEN having stopped "
                            + "covering a guard, which is the same failure the forward row is bought against, "
                            + "reached by the two doors the forward row cannot see. "
                            + "THE HELPER ROW IS THE ONE THAT REALLY NEEDS BUYING. Its guard is a tripwire over "
                            + "an EMPTY SET -- there are no doc-reading helpers in this tree today -- so nothing "
                            + "in an ordinary build ever exercises it, and a tripwire nobody has watched fire is "
                            + "indistinguishable from one that cannot. The replay is the only thing that "
                            + "observes it working, which is precisely what a row is for. "
                            + "THE SPARE ROWS ARE ROUNDING AGAIN, NOT PRE-PAYMENT. At 15.01 s a row, 89 minutes "
                            + "admits 355 against a manifest of 353; 88 admits 351 and the manifest is over it. "
                            + "The rule the last three entries have kept stands unchanged: the next row past "
                            + "355 argues here, and 'the ceiling moved recently' is not an argument."),
            new Budget(90, "2026-09-19",
                    "the next row past 355, arguing here as required. What the minute buys is "
                            + "command-failure-seam: the falsification of VellumCommandStack.logError, the "
                            + "protected one-liner a host overrides to keep EMF's stderr trace off its console "
                            + "while still receiving the commandFailed announcement. "
                            + "THE WEAKNESS IN THIS ARGUMENT, STATED FIRST. The failure this guards is NOT "
                            + "silent in the ordinary sense -- if the seam is bypassed, EMF's stack traces come "
                            + "back, loudly, and someone will see them. Every entry above bought rows on the "
                            + "silent-failure criterion, and this one cannot make that claim as cleanly. "
                            + "WHAT IS SILENT IS WHERE THE NOISE IS ATTRIBUTED. The host's override becomes "
                            + "DEAD CODE the moment the single call site is bypassed: it still compiles, still "
                            + "overrides a real method, still reads as installed, and nothing in the host's own "
                            + "module fails. The traces that return look like EMF doing what EMF does, which is "
                            + "exactly where nobody will look for a Vellum regression -- the same shape as a "
                            + "control that was never installed, which this repository's ledger already carries "
                            + "eight instances of. "
                            + "THE SUBJECT IS DEMONSTRABLY MOVING, WHICH IS THE CRITERION ABOVE. The rule is "
                            + "that a row over a subject nothing is moving mostly buys reassurance. This method "
                            + "moved last commit: adding the seam broke command-failure-signal's anchor, on "
                            + "these very lines, and the reactor caught it. A region that has decayed an anchor "
                            + "once is the region the criterion is pointing at. The adjacent row proves the "
                            + "ANNOUNCEMENT survives; nothing proves the seam is still the only route from "
                            + "handleError to super, and a second route added later bypasses the override "
                            + "without touching the test. "
                            + "THE CADENCE IS ITSELF A SIGNAL, AND IT IS NOT A HEALTHY ONE. This is the fourth "
                            + "raise in four days -- 87, 88, 89, 90 -- which is the drift the first entry said "
                            + "this guard exists to stop, arriving one argued minute at a time instead of all "
                            + "at once. Each raise has been legitimate on its own terms and the sequence is "
                            + "still a trend. The honest reading: the mechanism is working (nothing has been "
                            + "added without arguing) and the answer to the NEXT one is retirement on the "
                            + "silent-failure criterion, not a fifth minute. If a row must be found to retire, "
                            + "look first at rows whose own tests carry a floor that would fail loudly. "
                            + "THE SPARE ROWS ARE ROUNDING, NOT PRE-PAYMENT. At 15.01 s a row, 90 minutes "
                            + "admits 359 against a manifest of 356; 89 admits 355 and the manifest is over "
                            + "it. The next row past 359 argues here."),
            new Budget(91, "2026-10-08",
                    "the next row past 359, arguing here as required -- and the first thing this entry owes is "
                            + "an answer to the one above, which says in terms that THE ANSWER TO THE NEXT "
                            + "RAISE IS RETIREMENT, NOT A FIFTH MINUTE. That instruction was aimed at a "
                            + "cadence: 87, 88, 89, 90 in four days, one argued minute at a time, which is "
                            + "drift wearing an argument. The cadence did not continue. This is the first raise "
                            + "in NINETEEN DAYS, and in between the budget bound and held -- the speculation "
                            + "channel and its display shipped on 2026-10-07 with seventeen injections recorded "
                            + "in the ledger and NONE added here, precisely because there was no room. That is "
                            + "the mechanism working as the first entry intended ('meant to be reached and then "
                            + "argued with'), not the trend the predecessor was refusing. A ceiling that binds "
                            + "once in three weeks and is then argued is the designed behaviour; four raises in "
                            + "four days was not. "
                            + "RETIREMENT WAS LOOKED FOR WHERE THE PREDECESSOR POINTED, AND IS NOT TAKEN HERE. "
                            + "It said to look first at rows whose own tests carry a floor that would fail "
                            + "loudly. There are seven: CompositionSurfaceTest (1), SeamContractCoverageTest "
                            + "(2), BrowserTierCountsTest (2), ParityCorpusCountTest (1), "
                            + "InvocationInventoryTest (1). Retiring four of those seven would buy these four "
                            + "rows with no raise at all. It is not done here because retiring a row REMOVES "
                            + "COVERAGE, which is a decision to raise and not a change to apply, and because "
                            + "the floors argue both ways -- a floor fails loudly when the scan goes empty, and "
                            + "says nothing about the injection the row actually replays. The option stands and "
                            + "is named so the next reader does not have to rediscover it. "
                            + "WHAT THE MINUTE BUYS: four rows from the speculation channel and its display "
                            + "(ADR 0006 phase 5, offline-client spec 10.6). THE WEAKNESS FIRST -- all four "
                            + "guards already have direct tests that were WATCHED TO FAIL on 2026-10-07, so "
                            + "none of these rows buys first coverage. They buy coverage against DECAY, which "
                            + "is this file's own stated bar, and each is argued on it. "
                            + "(1) speculation-gap-drops-the-preview. The rule the whole channel rests on: a "
                            + "stream with a gap in it is dropped rather than shown. Its failure is not a stale "
                            + "preview but a FABRICATED one -- a complete, plausible rendering of an edit that "
                            + "never happened -- and the seam is reached by three routes (the transport sink, "
                            + "the reset path, direct registry calls), which is exactly the shape this file's "
                            + "history says decays fast. "
                            + "(2) speculation-prefix-not-length. The one failure in this feature that the gap "
                            + "rule PROVABLY CANNOT CATCH: when canonizePending rewrites the pending list in "
                            + "place at the same length, a length check publishes nothing and the stream "
                            + "numbering stays perfectly contiguous, so no receiver anywhere notices. A guard "
                            + "whose downstream safety net is blind to its own failure is the clearest case for "
                            + "a row in this file. "
                            + "(3) speculative-view-runs-on-a-copy. The only failure here that WRITES TO A "
                            + "USER'S WORKSPACE: drop the .copy() and a peer's keystroke mutates the local "
                            + "project and is persisted by the next commit. Silent until that commit, and then "
                            + "indistinguishable from the user's own edit. "
                            + "(4) speculative-view-footprint. Bought on DOCUMENTED EVIDENCE THAT THE TEST CAN "
                            + "GO BLIND. The first injection of this exact rule left the test GREEN: the "
                            + "fixture was a single-element CreateDeleteOperation, whose modelElementId() IS "
                            + "the created element, so both sources of truth agreed and the assertion was about "
                            + "nothing. It is a reference operation now. A row is what notices if a later "
                            + "fixture simplification re-blinds it, and nothing else would. "
                            + "WHAT WAS NOT BOUGHT. Thirteen further injections from the same two commits stay "
                            + "in the ledger: their assertions name the defect directly over subjects nothing "
                            + "is moving, so a row would buy reassurance rather than decay coverage. "
                            + "NO SPARE ROWS AT ALL, NOT EVEN ROUNDING. At 15.01 s a row, 91 minutes admits "
                            + "exactly 363 and the manifest is exactly 363. Every previous entry had to explain "
                            + "its leftover rows as an artefact of integer division; this one has none to "
                            + "explain. The next row argues here, with no slack to spend first."),
            new Budget(92, "2026-10-29",
                    "one minute, one row, and the previous entry's instruction followed: there was no slack, so "
                            + "this argues. WHAT IT BUYS: "
                            + "session-reaches-the-secured-service. SessionScopedRepository overrides every "
                            + "method of the four interfaces it serves, and an override that stops consulting "
                            + "the session is INVISIBLE TO EVERY OTHER CHECK HERE. The structural tier beside "
                            + "it asserts the method is overridden and passes; every unit test that drives the "
                            + "adapter builds it with a VALID session and passes; the Hessian wide-surface test "
                            + "drives an authenticated client and passes. What is left is an unauthenticated "
                            + "call served over every guarded transport, with no symptom anywhere -- the "
                            + "silent-failure criterion this file sets, in its sharpest form, because the thing "
                            + "that fails silently is the access check itself. The row injects the real shape: "
                            + "declarationOf returning null without reaching the secured service, overridden, "
                            + "right return type, no session. "
                            + "WHY NOT THE OTHER TWO MOVES. Retiring to fund it would mean ranking a proven row "
                            + "below a new one, which the criterion above names as the wrong instrument. "
                            + "Re-measuring SECONDS_PER_ROW needs evidence rows got cheaper and there is none. "
                            + "WHAT WAS NOT BOUGHT, DELIBERATELY. The same test's second assertion -- "
                            + "validation ordered before authentication -- was injected, watched fail, and left "
                            + "in the ledger rather than given a row. Its reach is partial by construction: it "
                            + "catches validation that the type-default arguments trip, and the first injection "
                            + "of it (an isEmpty check against a default of \"x\") stayed GREEN. A row that "
                            + "replays one injection of a sampled argument space would buy confidence in the "
                            + "sample, not coverage. "
                            + "AND ONE ROW OF SLACK, NOT ZERO. At 15.01 s, 92 minutes admits 367 and the "
                            + "manifest is 364. The previous entry made a virtue of leaving none and then had "
                            + "to be argued against twice in one day -- once by a row that did not deserve it "
                            + "and once by this one. Three rows of headroom is not a licence; the next row "
                            + "still argues, and now it argues about the claim rather than about rounding."),
            new Budget(93, "2026-11-18",
                    "reached at 370 rows, three over, and argued down to one before a minute was bought. "
                            + "WHAT THE MINUTE BUYS is stale-edit-refused. An editor that edits a copy of its "
                            + "project, which every generated editor does, recorded the user's edit against the "
                            + "copy's old value after a remote commit had changed the project. The edit overwrote "
                            + "the peer's change, the commit sent the overwrite to the server, and nobody was "
                            + "told. Measured end to end in the workbench, and closed by a check that refuses an "
                            + "edit which does not fit the project. Delete that check and the lost update comes "
                            + "back with no symptom anywhere: the commit dialog succeeds, both models are "
                            + "self-consistent, and the peer's change is simply gone. That is the silent-failure "
                            + "criterion in its plainest form, so retiring a proven row to fund it would have "
                            + "been the move the message calls illegitimate. "
                            + "WHAT WAS NOT BOUGHT, DELIBERATELY. Two more rows were written, replayed red and "
                            + "then left in the ledger: stale-edit-unset-is-default and stale-edit-copies-carried. "
                            + "Each guards against the check refusing a VALID edit, an unset attribute's default "
                            + "or a deleted subtree's children read as disagreement. That failure is loud: the "
                            + "user is shown an 'Edit not recorded' warning, and the workbench's generated-editor "
                            + "tests fail, which is how the first of the two was found. A row earns its seconds "
                            + "when the failure is silent, and these are not. "
                            + "THREE ROWS OF SLACK, as the entry above argued for: 93 minutes admits 371 at "
                            + "15.01 s, and the manifest is 368."),
            new Budget(94, "2026-12-06",
                    "reached at 374 rows, three over, by the reserved settings model "
                            + "(docs/design/reserved-settings-model.md). WHAT THE MINUTE BUYS is three rows whose "
                            + "failures are silent, each on a seam that several callers reach by different "
                            + "routes, which is the case this file says a row is for. "
                            + "settings-conflict-needs-a-person: the Merger is reached by every Java client, the "
                            + "transpiled browser engine and the workbench; delete the rule and an automatic "
                            + "KEEP_MINE quietly overwrites a colleague's committed policy, with a merge that "
                            + "reports success. settings-commit-needs-admin: every transport commits through it; "
                            + "delete it and a WRITE holder changes how every merge of the project resolves, and "
                            + "nothing anywhere says so. settings-keys-checked-by-the-server: delete it and a "
                            + "duplicate key across two commits is reported nowhere, which is what absence of a "
                            + "check looks like from every side. "
                            + "WHAT WAS NOT BOUGHT. Seventeen more injections were replayed red and left in the "
                            + "ledger: the incoming-head rule, the detector overlay, project joins, the invariants, "
                            + "the client's unapplied span, the EMF edge and the share offer. Each is either "
                            + "loud when it breaks or asserted directly by a test over a subject nothing else "
                            + "moves. ONE ROW OF SLACK: 94 minutes admits 375 at 15.01 s, and the manifest is "
                            + "374."),
            new Budget(95, "2026-12-22",
                    "reached at 376 rows, one over, by the record of which metamodel each version was stored "
                            + "under (the ledger's 2026-12-22 entry). WHAT THE MINUTE BUYS is "
                            + "rebaseline-records-its-target. A migration's re-baseline recorded under the metamodel "
                            + "it migrated FROM is a confident wrong answer on every row after the cut: a client "
                            + "opening the head is told it needs the old metamodel and upgrades state that is "
                            + "already upgraded, and nothing else in the server reads the record, so no other "
                            + "check moves. That is the silent-failure criterion, not a loud one. "
                            + "WHAT WAS NOT BOUGHT. history-json-carries-metamodel, the JSON route dropping the "
                            + "field, was replayed red and left in the ledger: what it breaks reads as unknown, "
                            + "which the field defines as the answer to treat with care, and its test asserts the "
                            + "row directly. So were the fill of unrecorded versions and the JDBC write, each "
                            + "asserted directly by the parity test on every provider. THREE ROWS OF SLACK: 95 "
                            + "minutes admits 379 at 15.01 s, and the manifest is 376."));

    /**
     * A full replay stays inside the budget.
     *
     * <p><b>What a row actually costs, since retiring one for the wrong reason is the risk here.</b> Since the
     * incremental rule keys on a row's own subject, a row in a quiet part of the tree is skipped by every
     * ordinary run and costs nothing day to day. Its cost lands on a <em>full</em> replay — a verdict-engine
     * change, or the periodic audit that licenses the checklist's "all reproducing". So this budget is a bound on
     * that audit, not on the working day, and the row to retire is not the one that runs most often.
     *
     * <p><b>What earns a row its place.</b> A row is worth its seconds when the test could stop catching its
     * defect <em>silently</em>. This manifest's own history is one real decay in 191 rows —
     * {@code clientkit-validator-join}, where a subject was rewired onto a different production path and the
     * injection stopped reaching the code it was aimed at. A test whose assertion names the defect directly, over
     * a subject nothing is moving, decays slowly; a row on a seam that several callers reach by different routes
     * decays quickly. That is the question to ask when this fails, and the row count is only what forces it to be
     * asked.
     */
    @Test
    void aFullReplayStaysWithinItsBudget() throws IOException {
        Budget budget = BUDGET.get(BUDGET.size() - 1);
        int rows = rows().size();
        double minutes = rows * SECONDS_PER_ROW / 60.0;
        int capacity = (int) (budget.minutes() * 60 / SECONDS_PER_ROW);

        assertTrue(minutes <= budget.minutes(), String.format(
                "the manifest is %d rows, which is %.0f minutes of full replay against a %d-minute ceiling set on "
                        + "%s. Three moves are legitimate and one is not.%n"
                        + "  RETIRE a row whose test could not plausibly stop catching its defect without anyone "
                        + "noticing — see this method's javadoc for the criterion, which is not 'the one that "
                        + "looks least interesting'.%n"
                        + "  RAISE the ceiling by appending to BUDGET with what the extra minutes buy.%n"
                        + "  MAKE ROWS CHEAPER and re-measure SECONDS_PER_ROW; the ceiling is in minutes, so the "
                        + "capacity moves on its own.%n"
                        + "  What is not legitimate is deleting the row you were about to add and calling the "
                        + "claim covered, which is how a manifest quietly stops describing the system.%n"
                        + "Capacity at the current cost is %d rows; you are %d over.",
                rows, minutes, budget.minutes(), budget.since(), capacity, rows - capacity));
    }

    /**
     * The budget log is a log: dates ascending, ceilings never quietly lowered, and every entry arguing.
     *
     * <p>The same rule the other declared lists in this suite carry, for the same reason. An entry that does not
     * say what it bought is a number someone raised, and the next reader cannot tell whether it was ever weighed.
     */
    @Test
    void everyBudgetEntryArguesForItself() {
        assertTrue(!BUDGET.isEmpty(), "no budget is declared, so the cap above is vacuous");
        List<String> problems = new ArrayList<>();
        for (int i = 0; i < BUDGET.size(); i++) {
            Budget b = BUDGET.get(i);
            try {
                LocalDate.parse(b.since());
            } catch (DateTimeParseException e) {
                problems.add(b.since() + " is not an ISO date");
            }
            if (b.why().length() <= 60) {
                problems.add(b.since() + "'s reason is too short to be a reason");
            }
            if (b.minutes() <= 0) {
                problems.add(b.since() + " sets a ceiling of " + b.minutes() + " minutes");
            }
            if (i > 0) {
                Budget previous = BUDGET.get(i - 1);
                if (b.since().compareTo(previous.since()) < 0) {
                    problems.add(b.since() + " is dated before the entry it follows (" + previous.since() + ")");
                }
                if (b.minutes() < previous.minutes()) {
                    // Lowering is allowed — it is how a budget gets paid back — but not silently, so it has to
                    // be the thing the entry argues for rather than a number that drifted down.
                    if (!b.why().toLowerCase(java.util.Locale.ROOT).contains("lower")) {
                        problems.add(b.since() + " lowers the ceiling from " + previous.minutes() + " to "
                                + b.minutes() + " without its reason saying so");
                    }
                }
            }
        }
        assertEquals(List.of(), problems, "the budget log has entries that cannot be read as decisions");
    }

    /**
     * Every subject names a test class that exists, and names it the way Surefire resolves — {@code Class} or
     * {@code Class#method}. Recorded because a selector of a bare <em>method</em> name matches nothing, and with
     * {@code -Dsurefire.failIfNoSpecifiedTests=false} that is a clean exit 0: three falsifications written during
     * this work printed no failure and proved nothing for exactly that reason.
     */
    @Test
    void everySubjectNamesATestClassThatExists() throws IOException {
        List<Row> rows = rows();
        assertTrue(rows.size() >= 5, "expected the manifest to parse, found " + rows.size() + " row(s)");

        List<Path> tests;
        try (var tree = Files.walk(REPO)) {
            tests = tree.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> RepoPaths.hasSegments(p, "src", "test") || RepoPaths.hasSegmentEndingWith(p, ".tests"))
                    .toList();
        }
        assertTrue(tests.size() >= 100, "expected to find the test sources, found " + tests.size());

        List<String> problems = new ArrayList<>();
        for (Row r : rows) {
            String cls = r.subject().split("#")[0];
            if (tests.stream().noneMatch(p -> p.getFileName().toString().equals(cls + ".java"))) {
                problems.add(r.id() + ": no test class named " + cls);
            }
            if (r.subject().contains("#") && r.subject().endsWith("#")) {
                problems.add(r.id() + ": subject ends in '#' — Surefire needs Class#method");
            }
            try {
                LocalDate.parse(r.verified());
            } catch (DateTimeParseException e) {
                problems.add(r.id() + ": 'verified' is not an ISO date — " + r.verified());
            }
        }
        assertEquals(List.of(), problems, "manifest rows that cannot be replayed as written");
    }
}
