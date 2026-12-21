package com.humanfactor.emf.repository.server.codec;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.MapValue;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.version.Snapshot;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * A string attribute value longer than {@code writeUTF} can hold encodes, decodes and indexes (issue #70).
 *
 * <p>{@code V_STRING} carries a two-byte length, so a value over 65,535 bytes of modified UTF-8 used to make the
 * encode throw — after the commit had been accepted, so the version could be stored and then never read. Such
 * values now go out as {@code V_LONG_STRING}. The shapes here sit on both sides of the boundary in bytes rather
 * than chars, since a three-byte char reaches it at a third of the length, and include the characters where
 * modified UTF-8 is not UTF-8.
 */
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class AStringOver64KbRoundTripsTest {

    private static final BinaryVersionCodec CODEC = new BinaryVersionCodec();
    private static final LogMessage LOG = new LogMessage("tester", Instant.EPOCH, "long strings");

    /** Each with its length in modified UTF-8 bytes in the comment. */
    private static final String[] SHAPES = {
            "x".repeat(65_535),                      // 65,535: the largest V_STRING
            "x".repeat(65_536),                      // 65,536: the smallest V_LONG_STRING
            "中".repeat(21_845),                      // 65,535 in three-byte chars
            "中".repeat(21_846),                      // 65,538
            "é".repeat(40_000),                      // 80,000 in two-byte chars
            "\u0000".repeat(40_000),                 // 80,000: NUL is two bytes in modified UTF-8
            "sign 🎵 here ".repeat(10_000),          // surrogate pairs, written as two three-byte halves
            "\uD800 unpaired ".repeat(8_000),        // an unpaired surrogate, which standard UTF-8 would lose
            "iVBORw0KGgoAAAANSUhEUgAA".repeat(8_000)  // 192,000: the base64 image that found this
    };

    @Nested
    class A_snapshot {

        @Test
        void decodes_to_the_values_it_was_encoded_with() {
            for (String shape : SHAPES) {
                Project decoded = CODEC.decode("p", CODEC.encode("p", snapshotOf(projectWith(shape))))
                        .snapshot().state();
                ModelElement logo = decoded.element(ModelElementId.fromString("logo"));
                assertEquals(shape, logo.getAttribute("data"), "the attribute value, for " + describe(shape));
                assertEquals(List.of("short", shape), List.copyOf(logo.attributeValues("parts")),
                        "a many-valued attribute, for " + describe(shape));
                assertEquals(MapValue.datatype(shape), logo.mapValues("byKey").get(shape),
                        "a map key and value, for " + describe(shape));
            }
        }

        /**
         * Gets a span per element from the index pass, which skips a long string by its four-byte length.
         *
         * <p>Two elements after the long one, so a skip short or long by a byte moves their offsets and the
         * decode of their spans fails or answers wrongly.
         */
        @Test
        void is_indexed_with_spans_that_decode_to_their_elements() {
            for (String shape : SHAPES) {
                InMemoryProject project = projectWith(shape);
                project.addElement(plain("after"));
                byte[] blob = CODEC.encode("p", snapshotOf(project));

                SnapshotIndex index = CODEC.indexSnapshot("p", blob);
                Project decoded = CODEC.decode("p", blob).snapshot().state();

                assertEquals(3, index.size(), "every element should have a span, for " + describe(shape));
                for (int slot = 0; slot < index.size(); slot++) {
                    ModelElementId id = index.idAt(slot);
                    assertEquals(decoded.element(id), elementAt(blob, index, slot),
                            "the span of " + id + " does not decode to its element, for " + describe(shape));
                }
            }
        }

        @Test
        void is_sized_at_the_bytes_the_encode_writes() throws IOException {
            for (String shape : SHAPES) {
                Version version = snapshotOf(projectWith(shape));
                assertEquals(CODEC.encode("p", version).length, CODEC.sizeOf("p", version),
                        "sizeOf is what the cache weighs a version by, for " + describe(shape));
            }
        }
    }

    @Nested
    class An_attribute_operation {

        /** Old and new values both long, and the elements after the change package still where they were. */
        @Test
        void carries_long_old_and_new_values() {
            String before = "a".repeat(70_000);
            String after = "中".repeat(30_000);
            InMemoryProject project = projectWith(after);
            List<AbstractOperation> ops = List.of(
                    new AttributeOperation(ModelElementId.fromString("logo"), "data", before, after));
            Version version = new Version(VersionId.of("v1"), "trunk", 1, null, null,
                    new ChangePackage(ops, LOG), Snapshot.restored(project, null));
            byte[] blob = CODEC.encode("p", version);

            Version decoded = CODEC.decode("p", blob);
            AttributeOperation op = (AttributeOperation) decoded.changePackage().operations().get(0);
            assertEquals(before, op.oldValue());
            assertEquals(after, op.newValue());

            SnapshotIndex index = CODEC.indexSnapshot("p", blob);
            for (int slot = 0; slot < index.size(); slot++) {
                ModelElementId id = index.idAt(slot);
                assertEquals(decoded.snapshot().state().element(id), elementAt(blob, index, slot),
                        "the span of " + id + " moved, so a long value in an operation was skipped wrongly");
            }
        }
    }

    @Nested
    class A_short_string {

        /**
         * Is still written as {@code writeUTF} wrote it, so a blob without a long value has the bytes an earlier
         * build wrote and an earlier build can read it.
         */
        @Test
        void keeps_the_writeUTF_layout() throws IOException {
            String value = "x".repeat(65_535);
            byte[] utf = writeUTF(value);
            byte[] blob = CODEC.encode("p", snapshotOf(projectWith(value)));
            assertTrue(indexOf(blob, utf) >= 0,
                    "the largest string writeUTF can hold should still be written by writeUTF");
        }
    }

    @Nested
    class The_long_form {

        /** Is modified UTF-8 byte for byte, so it can be checked against the JDK below the boundary. */
        @Test
        void writes_the_bytes_writeUTF_writes_after_its_length() throws IOException {
            for (String shape : new String[] {"plain", "", "\u0000", "éè", "中文", "sign 🎵 here", "\uD800",
                    "߿", "ࠀ", "x".repeat(65_535)}) {
                byte[] jdk = writeUTF(shape);
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                ModifiedUtf8.write(new DataOutputStream(bytes), shape);
                byte[] ours = bytes.toByteArray();

                assertEquals(jdk.length - 2, ModifiedUtf8.lengthOf(shape), "lengthOf, for " + describe(shape));
                assertArrayEquals(java.util.Arrays.copyOfRange(jdk, 2, jdk.length), ours,
                        "write, for " + describe(shape));
                assertEquals(shape, ModifiedUtf8.decode(ours, 0, ours.length), "decode, for " + describe(shape));
            }
        }
    }

    // ---- helpers ---------------------------------------------------------------

    private static InMemoryProject projectWith(String value) {
        InMemoryProject project = new InMemoryProject();
        project.addElement(plain("before"));
        ModelElement logo = ModelElement.create(ModelElementId.fromString("logo"), "Image");
        logo.setAttribute("data", value);
        logo.setAttribute("width", 120);
        logo.attributeValues("parts").add("short");
        logo.attributeValues("parts").add(value);
        logo.mapValues("byKey").put(value, MapValue.datatype(value));
        project.addElement(logo);
        return project;
    }

    private static ModelElement plain(String id) {
        ModelElement e = ModelElement.create(ModelElementId.fromString(id), "Track");
        e.setAttribute("title", id);
        return e;
    }

    private static Version snapshotOf(Project state) {
        return new Version(VersionId.of("v0"), "trunk", 0, null, null,
                new ChangePackage(List.of(), LOG), Snapshot.restored(state, null));
    }

    private static ModelElement elementAt(byte[] blob, SnapshotIndex index, int slot) {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(
                blob, index.offsetAt(slot), index.lengthAt(slot)))) {
            ModelElement element = BinaryVersionCodec.readElementAt(in);
            assertTrue(in.read() < 0, "the span is longer than the element it describes");
            return element;
        } catch (IOException e) {
            throw new AssertionError("the span of slot " + slot + " does not decode", e);
        }
    }

    private static byte[] writeUTF(String value) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeUTF(value);
        }
        return bytes.toByteArray();
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    /** A failure message that names the shape rather than printing 100 KB of it. */
    private static String describe(String shape) {
        return shape.length() + " chars / " + ModifiedUtf8.lengthOf(shape) + " bytes starting \""
                + shape.substring(0, Math.min(12, shape.length())).replace("\u0000", "\\0") + "\"";
    }
}
