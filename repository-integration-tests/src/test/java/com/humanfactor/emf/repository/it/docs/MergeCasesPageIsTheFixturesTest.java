package com.humanfactor.emf.repository.it.docs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.transport.Json;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * <b>{@code docs/merge-cases.md} is the merge-parity fixtures, in words.</b>
 *
 * <h2>Why the page is generated</h2>
 * The fixtures are the one place where "what happens when two people do this" is settled: each is a base model, one
 * user's edits, another's, a policy, and the outcome the Java merge produces — which the browser's transpiled engine
 * is then held to byte for byte. An app developer deciding how their edits should be written wants exactly that table
 * and cannot read it out of 32 JSON files. A page written by hand from them would be right on the day it was written.
 * This one is rendered from the files and compared with what is on disk, so a fixture that changes, or a new one,
 * fails here until the page says so.
 *
 * <h2>What the page states that the fixture does not</h2>
 * Nothing about the outcome. The operations, the result, the model afterwards and what is left to commit are all
 * computed from the fixture. Only two things are written here: which family a fixture is filed under, and the words
 * for each kind of operation. A fixture with no family, or an operation with no words, fails rather than being
 * rendered as raw JSON — the point of the page is that a person can read it.
 *
 * <h2>Regenerating</h2>
 * {@code mvn -o -pl repository-integration-tests test -Dtest=MergeCasesPageIsTheFixturesTest -Dvellum.mergeCases=write}
 */
@Tag("docs")
class MergeCasesPageIsTheFixturesTest {

    private static final Path REPO = Path.of("..").toAbsolutePath().normalize();
    private static final Path CORPUS = REPO.resolve("vellum-client-web/parity/merge");
    private static final Path PAGE = REPO.resolve("docs/merge-cases.md");

    /** Families in page order, each with the question it answers. A fixture is filed by the first prefix it matches. */
    private static final Map<String, String[]> FAMILIES = families();

    private static Map<String, String[]> families() {
        Map<String, String[]> f = new LinkedHashMap<>();
        f.put("The same attribute, and different ones", new String[] {
            "Two people edit one element's attributes. Different attributes merge; the same one is a conflict the "
                    + "policy decides.",
            "attribute-conflict-", "attribute-independent-", "attribute-idempotent-", "harvest-attribute-"});
        f.put("Something is deleted while someone else still uses it", new String[] {
            "One person deletes an element; the other edits it or points at it. The delete is already at the server "
                    + "when you merge, and a reference cannot bring an element back.",
            "delete-vs-reference-", "double-delete-", "harvest-delete-", "featuremap-add-ref-vs-delete-"});
        f.put("A reference that holds one target", new String[] {
            "Two people point the same single-valued reference somewhere.",
            "harvest-singleref-"});
        f.put("Lists of references and lists of values", new String[] {
            "Adds, removes and reorders of the same list. A list marked unique is merged as a set; position is kept "
                    + "where it can be.",
            "multiref-", "harvest-multiref-", "moveref-", "multiattribute-", "moveattr-"});
        f.put("Maps", new String[] {
            "Two people put into the same map. Different keys merge; the same key is a conflict.",
            "map-"});
        f.put("Feature maps", new String[] {
            "Mixed-content lists, where each entry names the feature it belongs to.",
            "featuremap-", "movefeaturemap-"});
        f.put("Edits grouped into one action", new String[] {
            "Several operations recorded as one composite, which the merge keeps or drops together.",
            "composite-"});
        f.put("Values that have to arrive exactly", new String[] {
            "Not conflicts: these exist so that a decimal, a timestamp or an awkward string is the same value on "
                    + "the desktop, on the wire and in the browser. Each merges two unrelated edits.",
            "attribute-", "create-with-long-"});
        return f;
    }

    @Test
    void thePageIsWhatTheFixturesSay() throws IOException {
        String rendered = render();
        if ("write".equals(System.getProperty("vellum.mergeCases"))) {
            Files.writeString(PAGE, rendered);
        }
        assertTrue(Files.exists(PAGE), "docs/merge-cases.md does not exist; generate it with -Dvellum.mergeCases=write");
        assertEquals(rendered, Files.readString(PAGE),
                "docs/merge-cases.md is not what the merge-parity fixtures say. A fixture changed, or the page was "
                        + "edited by hand. Regenerate it: mvn -o -pl repository-integration-tests test "
                        + "-Dtest=MergeCasesPageIsTheFixturesTest -Dvellum.mergeCases=write");
    }

    @Test
    void everyFixtureIsOnThePageOnceUnderAFamily() {
        List<Map<String, Object>> fixtures = fixtures();
        // The corpus moved or emptied would render a page of headings, and a page of headings would match itself.
        assertTrue(fixtures.size() >= 19, "only " + fixtures.size() + " fixtures at " + CORPUS
                + ": the corpus moved, and this test would be comparing an empty page with an empty page");
        String page = render();
        for (Map<String, Object> fixture : fixtures) {
            String name = (String) fixture.get("name");
            assertEquals(1, occurrences(page, "\n### `" + name + "`\n"), name + " should be on the page exactly once");
        }
        for (Map.Entry<String, String[]> family : FAMILIES.entrySet()) {
            assertFalse(filedUnder(family.getKey(), fixtures).isEmpty(),
                    "no fixture is filed under \"" + family.getKey() + "\": a family with nothing in it is a heading "
                            + "left behind");
        }
    }

    @Test
    void thePageSaysWhatHappenedAndNotOnlyWhatWasMeantTo() {
        // The one fixture whose description and outcome disagreed until the page put them side by side: a reference
        // to an element the other side deletes, under PreferLocal. The local reference does not survive, whatever
        // the policy is called, and the page has to say so in the result rows a reader actually trusts.
        String page = render();
        String section = page.substring(page.indexOf("\n### `delete-vs-reference-prefer-local`\n"));
        section = section.substring(0, section.indexOf("\n### `", 5));
        assertTrue(section.contains("| **You** | point `book.writtenBy` at `author` |"), section);
        assertTrue(section.contains("| **They** | delete `author` |"), section);
        assertTrue(section.contains("| **The model afterwards** | `author` is gone |"), section);
        assertTrue(section.contains("| **Left for you to commit** | nothing |"), section);
    }

    // ---- rendering -------------------------------------------------------------------------------------------

    private static String render() {
        List<Map<String, Object>> fixtures = fixtures();
        StringBuilder out = new StringBuilder();
        out.append("# What happens when two people edit the same model\n\n");
        out.append("<!-- GENERATED from vellum-client-web/parity/merge/*.json by MergeCasesPageIsTheFixturesTest. "
                + "Do not edit: the test compares this file with what it renders. -->\n\n");
        out.append("Every case below is one of the **").append(fixtures.size()).append(" merge fixtures** this ")
                .append("project's merge is held to: a starting model, what you did, what someone else did, a policy, ")
                .append("and the outcome. The desktop merge produces each outcome and the browser's engine has to ")
                .append("reproduce it exactly, so this is what your users will get, on either client.\n\n");
        out.append("**How to read a case.** *You* are the person merging: your edits are still local. *They* have ")
                .append("already committed, so their edits are at the server and arrive when you update. The ")
                .append("*policy* is what you asked the merge to do when the two collide:\n\n");
        out.append("- `PreferLocal` — where they collide, yours wins.\n");
        out.append("- `PreferIncoming` — where they collide, theirs wins.\n");
        out.append("- `AbortOnHardConflict` — do not decide: stop, change nothing, and let the person choose.\n\n");
        out.append("*The model afterwards* is what changed between the starting model and the merged one, your kept ")
                .append("edits included. *Left for you to commit* is what the merge kept of your edits, rewritten ")
                .append("against their changes; \"nothing\" means your edit was dropped or was already there.\n\n");
        out.append("This page is generated from the fixtures and a test fails if it falls behind them. To try a case ")
                .append("on your own model, see `@emf-vellum/testkit`'s README: \"Merging for real\" and \"Do my app's ")
                .append("edits converge?\".\n");
        Set<String> filed = new LinkedHashSet<>();
        for (Map.Entry<String, String[]> family : FAMILIES.entrySet()) {
            List<Map<String, Object>> members = new ArrayList<>();
            for (Map<String, Object> fixture : filedUnder(family.getKey(), fixtures)) {
                if (filed.add((String) fixture.get("name"))) {
                    members.add(fixture);
                }
            }
            out.append("\n## ").append(family.getKey()).append("\n\n").append(family.getValue()[0]).append("\n");
            for (Map<String, Object> fixture : members) {
                out.append(renderCase(fixture));
            }
        }
        for (Map<String, Object> fixture : fixtures) {
            if (!filed.contains(fixture.get("name"))) {
                throw new AssertionError("fixture " + fixture.get("name") + " matches no family in "
                        + "MergeCasesPageIsTheFixturesTest.FAMILIES: file it, so it has a place on the page");
            }
        }
        return out.toString();
    }

    /** The fixtures a family claims by prefix, in file order. An earlier family's claim wins, in {@link #render}. */
    private static List<Map<String, Object>> filedUnder(String family, List<Map<String, Object>> fixtures) {
        String[] spec = FAMILIES.get(family);
        List<Map<String, Object>> claimed = new ArrayList<>();
        for (Map<String, Object> fixture : fixtures) {
            String name = (String) fixture.get("name");
            for (int i = 1; i < spec.length; i++) {
                if (name.startsWith(spec[i]) && firstFamilyOf(name).equals(family)) {
                    claimed.add(fixture);
                    break;
                }
            }
        }
        return claimed;
    }

    private static String firstFamilyOf(String name) {
        // The most specific prefix wins, so `featuremap-add-ref-vs-delete-…` is a delete case and not a feature-map one.
        String best = "";
        int length = -1;
        for (Map.Entry<String, String[]> family : FAMILIES.entrySet()) {
            String[] spec = family.getValue();
            for (int i = 1; i < spec.length; i++) {
                if (name.startsWith(spec[i]) && spec[i].length() > length) {
                    best = family.getKey();
                    length = spec[i].length();
                }
            }
        }
        return best;
    }

    private static String renderCase(Map<String, Object> fixture) {
        Map<String, Object> expected = map(fixture.get("expected"));
        String status = (String) expected.get("status");
        long decisions = ((Number) expected.get("decisionCount")).longValue();
        StringBuilder out = new StringBuilder();
        out.append("\n### `").append(fixture.get("name")).append("`\n\n");
        out.append(fixture.get("description")).append("\n\n");
        out.append("| | |\n| --- | --- |\n");
        out.append("| **You** | ").append(operations(list(fixture.get("local")))).append(" |\n");
        out.append("| **They** | ").append(operations(list(fixture.get("incoming")))).append(" |\n");
        out.append("| **Policy** | `").append(fixture.get("policy")).append("` |\n");
        if ("ABORTED".equals(status)) {
            out.append("| **Result** | Stopped on ").append(count(decisions, "conflict"))
                    .append(" for you to resolve. Nothing changed: your edits are still local and theirs are not ")
                    .append("applied. |\n");
            return out.toString();
        }
        out.append("| **Result** | Merged. ").append(decisions == 0
                ? "Nothing collided, so the policy decided nothing."
                : "The policy decided " + count(decisions, "conflict") + ".").append(" |\n");
        List<Object> pending = list(expected.get("mergedPending"));
        Set<String> lists = new LinkedHashSet<>();
        listFeatures(list(fixture.get("local")), lists);
        listFeatures(list(fixture.get("incoming")), lists);
        out.append("| **The model afterwards** | ")
                .append(difference(map(fixture.get("base")), map(expected.get("mergedProject")), lists)).append(" |\n");
        out.append("| **Left for you to commit** | ").append(pending.isEmpty() ? "nothing" : operations(pending))
                .append(" |\n");
        return out.toString();
    }

    private static String count(long n, String noun) {
        return n + " " + noun + (n == 1 ? "" : "s");
    }

    private static String operations(List<Object> ops) {
        if (ops.isEmpty()) {
            return "nothing";
        }
        List<String> words = new ArrayList<>();
        for (Object op : ops) {
            words.add(operation(map(op)));
        }
        return String.join("; ", words);
    }

    /** One operation in words. An unknown kind throws: raw JSON on this page would be the page failing quietly. */
    private static String operation(Map<String, Object> op) {
        String kind = (String) op.get("op");
        String at = "`" + op.get("element") + "." + op.get("feature") + "`";
        switch (kind) {
            case "attribute":
                return op.get("newValue") == null
                        ? "clear " + at + was(value(op.get("oldValue")))
                        : "set " + at + " to " + value(op.get("newValue")) + was(value(op.get("oldValue")));
            case "singleRef":
                return op.get("newValue") == null
                        ? "clear " + at + was(id(op.get("oldValue")))
                        : "point " + at + " at " + id(op.get("newValue")) + was(id(op.get("oldValue")));
            case "multiRef":
                return addOrRemove(op, at, ids(list(op.get("values"))));
            case "multiAttr":
                return addOrRemove(op, at, values(list(op.get("values"))));
            case "featureMap":
                return addOrRemove(op, at, "the `" + op.get("entryFeature") + "` entry " + value(op.get("entryValue")));
            case "moveRef":
                return moved(op, at, id(op.get("value")));
            case "moveAttr":
                return moved(op, at, value(op.get("value")));
            case "moveFeatureMap":
                return moved(op, at, "the `" + op.get("entryFeature") + "` entry " + value(op.get("entryValue")));
            case "map":
                if (op.get("newValue") == null) {
                    return "remove the key " + value(op.get("key")) + " from " + at + was(value(op.get("oldValue")));
                }
                return "put " + value(op.get("key")) + " → " + value(op.get("newValue")) + " in " + at
                        + (op.get("oldValue") == null ? " (a new key)" : was(value(op.get("oldValue"))));
            case "createDelete": {
                List<String> named = new ArrayList<>();
                for (Object element : list(op.get("elements"))) {
                    named.add("`" + map(element).get("id") + "`");
                }
                return (Boolean.TRUE.equals(op.get("isDelete")) ? "delete " : "create ") + String.join(", ", named);
            }
            case "composite":
                return "as one grouped edit: " + operations(list(op.get("subOperations")));
            default:
                throw new AssertionError("no words for a \"" + kind + "\" operation in "
                        + "MergeCasesPageIsTheFixturesTest.operation: add them, so the page can say what it does");
        }
    }

    private static String addOrRemove(Map<String, Object> op, String at, String what) {
        return Boolean.TRUE.equals(op.get("isAdd"))
                ? "add " + what + " to " + at + " at position " + op.get("index")
                : "remove " + what + " from " + at + " at position " + op.get("index");
    }

    private static String moved(Map<String, Object> op, String at, String what) {
        return "move " + what + " in " + at + " from position " + op.get("oldIndex") + " to " + op.get("newIndex");
    }

    private static String was(String old) {
        return old == null ? "" : " (was " + old + ")";
    }

    private static String id(Object id) {
        return id == null ? null : "`" + id + "`";
    }

    private static String ids(List<Object> ids) {
        List<String> out = new ArrayList<>();
        for (Object id : ids) {
            out.add(id(id));
        }
        return String.join(", ", out);
    }

    private static String values(List<Object> values) {
        List<String> out = new ArrayList<>();
        for (Object value : values) {
            out.add(value(value));
        }
        return String.join(", ", out);
    }

    /** A wire value as a reader would write it: a string quoted, a reference as the element's id, the rest plain. */
    private static String value(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof List) {
            List<String> out = new ArrayList<>();
            for (Object item : (List<?>) raw) {
                out.add(value(item));
            }
            return "[" + String.join(", ", out) + "]";
        }
        if (!(raw instanceof Map)) {
            return "`" + raw + "`";
        }
        Map<String, Object> v = map(raw);
        if (v.containsKey("dat")) {
            return value(v.get("dat"));
        }
        if (v.containsKey("ref")) {
            return id(v.get("ref"));
        }
        if (v.containsKey("key") && v.containsKey("value")) {
            return value(v.get("key")) + " → " + value(v.get("value"));
        }
        if (v.containsKey("feature") && v.containsKey("value")) {
            return "`" + v.get("feature") + "` " + value(v.get("value"));
        }
        if (v.containsKey("k") && v.containsKey("v")) {
            String k = (String) v.get("k");
            Object held = v.get("v");
            switch (k) {
                case "s":
                case "c":
                    return "\"" + escape(String.valueOf(held).replace("\\", "\\\\").replace("\"", "\\\"")) + "\"";
                case "ref":
                    return id(held);
                case "d": // carried as the bits of the double, so that no number formatter is ever trusted with it
                    return "`" + Double.longBitsToDouble(Long.parseLong((String) held)) + "`";
                case "f":
                    return "`" + (float) Double.longBitsToDouble(Long.parseLong((String) held)) + "`";
                case "t": { // seconds and nanoseconds since the epoch
                    String[] parts = ((String) held).split(":");
                    return "`" + java.time.Instant.ofEpochSecond(Long.parseLong(parts[0]), Long.parseLong(parts[1])) + "`";
                }
                default:
                    return "`" + escape(String.valueOf(held)) + "`";
            }
        }
        throw new AssertionError("no way to write the value " + Json.write(raw) + " on the merge-cases page");
    }

    /** Markdown table cells cannot hold a pipe or a newline, and a control character would not survive a browser. */
    private static String escape(String text) {
        StringBuilder out = new StringBuilder();
        for (char c : text.toCharArray()) {
            if (c == '|') {
                out.append("\\|");
            } else if (c == '\n') {
                out.append("\\n");
            } else if (c == '\t') {
                out.append("\\t");
            } else if (c == '`') {
                out.append("'");
            } else if (c < 0x20 || c == 0x7f) {
                out.append(String.format("\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** What changed between two models, element by element and feature by feature. */
    private static String difference(Map<String, Object> before, Map<String, Object> after, Set<String> lists) {
        Map<String, Map<String, Object>> was = byId(before);
        Map<String, Map<String, Object>> is = byId(after);
        List<String> changes = new ArrayList<>();
        for (String id : was.keySet()) {
            if (!is.containsKey(id)) {
                changes.add("`" + id + "` is gone");
            }
        }
        for (Map.Entry<String, Map<String, Object>> element : is.entrySet()) {
            String id = element.getKey();
            if (!was.containsKey(id)) {
                changes.add("`" + id + "` is new");
                continue;
            }
            for (String bucket : List.of("attributes", "references", "maps", "featureMaps", "multiAttributes")) {
                Map<String, Object> old = map(was.get(id).getOrDefault(bucket, Map.of()));
                Map<String, Object> now = map(element.getValue().getOrDefault(bucket, Map.of()));
                Set<String> features = new LinkedHashSet<>(old.keySet());
                features.addAll(now.keySet());
                for (String feature : features) {
                    if (!Objects.equals(old.get(feature), now.get(feature))) {
                        String shown = now.get(feature) == null ? "unset"
                                : "references".equals(bucket)
                                        ? refs(now.get(feature), lists.contains(id + "." + feature))
                                        : value(now.get(feature));
                        changes.add("`" + id + "." + feature + "` is " + shown);
                    }
                }
            }
        }
        return changes.isEmpty() ? "unchanged" : String.join("; ", changes);
    }

    /** A single reference and a list of one are the same array on the wire; the operations say which it is. */
    private static String refs(Object targets, boolean isList) {
        List<Object> ids = list(targets);
        return ids.isEmpty() ? "empty" : ids.size() == 1 && !isList ? id(ids.get(0)) : "[" + ids(ids) + "]";
    }

    /** The features these operations treat as lists, as {@code element.feature}. */
    private static void listFeatures(List<Object> ops, Set<String> into) {
        for (Object raw : ops) {
            Map<String, Object> op = map(raw);
            if ("multiRef".equals(op.get("op")) || "moveRef".equals(op.get("op"))) {
                into.add(op.get("element") + "." + op.get("feature"));
            }
            listFeatures(list(op.get("subOperations")), into);
        }
    }

    private static Map<String, Map<String, Object>> byId(Map<String, Object> project) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Object element : list(project.get("elements"))) {
            out.put((String) map(element).get("id"), map(element));
        }
        return out;
    }

    // ---- reading ---------------------------------------------------------------------------------------------

    private static List<Map<String, Object>> fixtures() {
        try (Stream<Path> files = Files.list(CORPUS)) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Path file : files.filter(p -> p.getFileName().toString().endsWith(".json")).sorted().toList()) {
                out.add(Json.parseObject(Files.readString(file)));
            }
            return out;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static int occurrences(String text, String needle) {
        int n = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + 1)) {
            n++;
        }
        return n;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object value) {
        return value == null ? List.of() : (List<Object>) value;
    }
}
