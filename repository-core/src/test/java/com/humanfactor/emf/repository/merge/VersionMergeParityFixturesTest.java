package com.humanfactor.emf.repository.merge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.model.InMemoryModelElement;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.validate.ConformanceSchema;
import com.humanfactor.emf.repository.validate.ConformanceSchema.FeatureKind;
import com.humanfactor.emf.repository.validate.ConformanceSchema.ValueKind;
import com.humanfactor.emf.repository.validate.ConformanceSchemaCodec;
import com.humanfactor.emf.repository.transport.Json;
import com.humanfactor.emf.repository.transport.WireCodec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Writes the merges of versions that {@code vellum-engine-mergecore/parity/run-parity-conflicts.mjs} replays in the browser's
 * engine, and checks that they are up to date. Regenerate with
 * {@code mvn test -pl repository-core -Dtest=VersionMergeParityFixturesTest -Dvellum.parity.write=true}.
 */
class VersionMergeParityFixturesTest {

    private static final Path CORPUS = Path.of("..", "vellum-client-web", "parity", "versions", "merges.json");
    private static final int MERGES = 120;

    @Test
    void theCorpusIsWrittenAndStaysFresh() throws Exception {
        ConformanceSchema schema = schema();
        List<Object> merges = new ArrayList<>();
        int asked = 0;
        for (int seed = 0; seed < MERGES; seed++) {
            Random random = new Random(seed);
            InMemoryProject written = base(random);
            // Read back from JSON first, as the browser gets them.
            Project base = WireCodec.decodeProject(Json.parse(Json.write(WireCodec.encodeProject(written))));
            Project workspace = base.copy();
            List<AbstractOperation> local = new ArrayList<>();
            for (AbstractOperation op : reread(edits(written, random, "m", schema))) {
                local.add(RecordedOperations.correctedAndApplied(op, workspace)); // as the browser's session records them
            }
            List<AbstractOperation> incoming = reread(edits(written, random, "t", schema));
            boolean keepMine = random.nextBoolean();
            MergeResult result = new Merger().withContainment(schema).withKeys(schema).withStructure(schema)
                    .merge(workspace, local, incoming, d -> keepMine ? MergeChoice.ACCEPT_LOCAL : MergeChoice.ACCEPT_INCOMING);
            assertTrue(result.isMerged());
            asked += result.decisions().isEmpty() ? 0 : 1;
            Map<String, Object> merge = new LinkedHashMap<>();
            merge.put("base", WireCodec.encodeProject(base));
            merge.put("local", WireCodec.encodeOps(local));
            merge.put("incoming", WireCodec.encodeOps(incoming));
            merge.put("policy", keepMine ? "PreferLocal" : "PreferIncoming");
            merge.put("decisions", result.decisions().size());
            merge.put("project", WireCodec.encodeProject(workspace));
            merge.put("pending", WireCodec.encodeOps(result.mergedPending()));
            merges.add(merge);
        }
        assertTrue(asked > MERGES / 4 && asked < MERGES, "merges with and without a question: " + asked);
        Map<String, Object> corpus = new LinkedHashMap<>();
        corpus.put("schema", ConformanceSchemaCodec.encodeToMap(schema));
        corpus.put("merges", merges);
        String json = Json.write(corpus) + "\n";
        if (Boolean.getBoolean("vellum.parity.write")) {
            Files.createDirectories(CORPUS.getParent());
            Files.writeString(CORPUS, json, StandardCharsets.UTF_8);
        }
        assertEquals(json, Files.readString(CORPUS, StandardCharsets.UTF_8).replace("\r\n", "\n"),
                "regenerate with -Dvellum.parity.write=true");
    }

    private static List<AbstractOperation> reread(List<AbstractOperation> operations) {
        return WireCodec.decodeOps(Json.parse(Json.write(WireCodec.encodeOps(operations))));
    }

    private static ConformanceSchema schema() {
        Set<String> shelf = Set.of("name", "books");
        Set<String> book = Set.of("title", "cites", "citedBy", "sequel", "prequel", "see", "tags");
        return new ConformanceSchema("http://example.com/library", Map.of(
                "Shelf", new ConformanceSchema.SchemaClass("Shelf", false, Set.of("Shelf"), shelf, List.of(
                        text("name", false), link("books", true, true, "Book", null))),
                "Book", new ConformanceSchema.SchemaClass("Book", false, Set.of("Book"), book, List.of(
                        text("title", false), text("tags", true), link("cites", true, false, "Book", "citedBy"),
                        link("citedBy", true, false, "Book", "cites"), link("sequel", false, false, "Book", "prequel"),
                        link("prequel", false, false, "Book", "sequel"), link("see", true, false, "Book", null)))),
                Set.of());
    }

    private static ConformanceSchema.Feature text(String name, boolean many) {
        return new ConformanceSchema.Feature(name, FeatureKind.ATTRIBUTE, 0, many ? -1 : 1, many, "EString",
                ValueKind.STRING, List.of(), false, false, null);
    }

    private static ConformanceSchema.Feature link(String name, boolean many, boolean contains, String type, String opposite) {
        return new ConformanceSchema.Feature(name, FeatureKind.REFERENCE, 0, many ? -1 : 1, many, type,
                ValueKind.UNCHECKED, List.of(), false, false, type, contains, opposite, true, Set.of());
    }

    private static InMemoryProject base(Random random) {
        InMemoryProject project = new InMemoryProject();
        for (int s = 0; s < 3; s++) {
            project.addElement(new InMemoryModelElement(id("s" + s), "Shelf"));
        }
        for (int b = 0; b < 5; b++) {
            create(project, id("b" + b), id("s" + random.nextInt(3)));
        }
        for (int i = 0; i < 8; i++) {
            edit(project, random, "b9");
        }
        return project;
    }

    private static List<AbstractOperation> edits(InMemoryProject base, Random random, String side, ConformanceSchema schema) {
        InMemoryProject version = base.copy();
        for (int i = 0, n = 1 + random.nextInt(5); i < n; i++) {
            edit(version, random, side + i);
        }
        Set<ModelElementId> all = new LinkedHashSet<>();
        base.elementIds().forEach(all::add);
        version.elementIds().forEach(all::add);
        return VersionDifference.between(base, version, all, schema);
    }

    private static void edit(InMemoryProject project, Random random, String name) {
        List<ModelElementId> shelves = ofType(project, "Shelf");
        List<ModelElementId> books = ofType(project, "Book");
        ModelElementId shelf = shelves.isEmpty() ? null : shelves.get(random.nextInt(shelves.size()));
        if (books.isEmpty() || shelf == null) {
            return;
        }
        ModelElementId book = books.get(random.nextInt(books.size()));
        ModelElementId other = books.get(random.nextInt(books.size()));
        switch (random.nextInt(10)) {
            case 0 -> project.element(book).setAttribute("title", "title " + name);
            case 1 -> {
                remove(project, book, "books");
                project.element(shelf).references("books").add(book);
            }
            case 2 -> delete(project, book);
            case 3 -> {
                for (ModelElementId each : List.copyOf(project.element(shelf).references("books"))) {
                    delete(project, each);
                }
                project.removeElement(shelf);
            }
            case 4 -> create(project, id(name), shelf);
            case 5, 6 -> {
                if (!project.element(book).references("cites").remove(other)) {
                    project.element(book).references("cites").add(other);
                    project.element(other).references("citedBy").add(book);
                } else {
                    project.element(other).references("citedBy").remove(book);
                }
            }
            case 7 -> {
                unlink(project, book, "sequel", "prequel");
                unlink(project, other, "prequel", "sequel");
                project.element(book).references("sequel").add(other);
                project.element(other).references("prequel").add(book);
            }
            case 8 -> {
                if (!project.element(book).references("see").remove(other)) {
                    project.element(book).references("see").add(random.nextInt(
                            project.element(book).references("see").size() + 1), other);
                }
            }
            default -> project.element(book).attributeValues("tags").add("tag " + random.nextInt(3));
        }
    }

    private static void create(InMemoryProject project, ModelElementId id, ModelElementId shelf) {
        if (!project.contains(id)) {
            project.addElement(new InMemoryModelElement(id, "Book"));
            project.element(id).setAttribute("title", id.value());
            project.element(shelf).references("books").add(id);
        }
    }

    private static void delete(InMemoryProject project, ModelElementId book) {
        unlink(project, book, "sequel", "prequel");
        unlink(project, book, "prequel", "sequel");
        for (String list : List.of("books", "cites", "citedBy", "see")) {
            remove(project, book, list);
        }
        project.removeElement(book);
    }

    private static void unlink(InMemoryProject project, ModelElementId from, String end, String otherEnd) {
        List<ModelElementId> link = project.element(from).references(end);
        if (!link.isEmpty()) {
            project.element(link.remove(0)).references(otherEnd).clear();
        }
    }

    private static void remove(InMemoryProject project, ModelElementId target, String list) {
        for (ModelElementId id : project.elementIds()) {
            ModelElement element = project.element(id);
            if (element.type().equals(list.equals("books") ? "Shelf" : "Book")) {
                element.references(list).remove(target);
            }
        }
    }

    private static List<ModelElementId> ofType(InMemoryProject project, String type) {
        List<ModelElementId> found = new ArrayList<>();
        for (ModelElementId id : project.elementIds()) {
            if (project.element(id).type().equals(type)) {
                found.add(id);
            }
        }
        return found;
    }

    private static ModelElementId id(String value) {
        return ModelElementId.fromString(value);
    }
}
