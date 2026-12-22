package com.humanfactor.emf.repository.server.codec;

import com.humanfactor.emf.repository.version.Branch;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The wire/file format for a full project-history export (spec §13.4; history export/import). A bundle carries a
 * project's whole version graph — <b>every</b> {@link Version} across all branches (each with its change package and,
 * where materialized, its snapshot), plus the branch heads and the recorded metamodel id — so it can be re-materialized
 * verbatim as a new project on any server.
 *
 * <p>Each version is serialized with the stable {@link BinaryVersionCodec} (class-shape-independent, PROD-01), so a
 * bundle survives domain-class refactors. The container is a small self-describing binary frame ({@code 'V' 'H'} +
 * format byte); versions are length-prefixed so a reader can skip/scan them.
 */
public final class ProjectHistoryBundle {

    private static final int MAGIC_0 = 'V';
    private static final int MAGIC_1 = 'H';
    private static final byte FORMAT_1 = 1;

    private final BinaryVersionCodec versionCodec = new BinaryVersionCodec();

    /**
     * The decoded contents of a bundle. {@code versionMetamodels} is {@code version id → metamodel id} for the
     * versions the exporting server had recorded one for; empty for a bundle written before it carried them.
     * {@code versionCommitters} is {@code version id → authenticated username} likewise, and empty for a bundle
     * written before it carried them.
     */
    public record Decoded(String metamodelId, List<Version> versions, List<Branch> branches,
                          Map<String, String> versionMetamodels, Map<String, String> versionCommitters) {

        public Decoded {
            versionMetamodels = versionMetamodels == null ? Map.of() : Map.copyOf(versionMetamodels);
            versionCommitters = versionCommitters == null ? Map.of() : Map.copyOf(versionCommitters);
        }

        /** Contents without version committers, as a bundle written before they were carried decodes. */
        public Decoded(String metamodelId, List<Version> versions, List<Branch> branches,
                       Map<String, String> versionMetamodels) {
            this(metamodelId, versions, branches, versionMetamodels, Map.of());
        }

        /** Contents without version metamodels, as a bundle written before they were carried decodes. */
        public Decoded(String metamodelId, List<Version> versions, List<Branch> branches) {
            this(metamodelId, versions, branches, Map.of(), Map.of());
        }
    }

    /**
     * The metamodel each version was stored under travels in a trailer after the versions rather than in a new
     * format: a {@code 'M'} byte, a count, then {@code version id, metamodel id} pairs. A bundle with none
     * recorded has no trailer, so it is what it was before; a build older than the trailer stops reading before
     * it and imports the versions as unknown rather than refusing a bundle it could otherwise import whole.
     *
     * <p>Who committed each version is a second trailer section of the same shape after it, a {@code 'C'} byte
     * then {@code version id, username} pairs, written only when there is one. A 1.2.x build stops before both.
     */
    private static final int VERSION_METAMODELS = 'M';
    private static final int VERSION_COMMITTERS = 'C';

    /**
     * Encodes a project's full history into a bundle. {@code metamodelId} may be {@code null} (legacy project);
     * {@code versions} is every stored version (order irrelevant — the reader sorts by sequence); {@code branches} are
     * the branch heads.
     */
    public byte[] encode(String projectId, String metamodelId, List<Version> versions, List<Branch> branches) {
        return encode(projectId, metamodelId, versions, branches, Map.of());
    }

    /**
     * As {@link #encode(String, String, List, List)}, also carrying the metamodel each version was stored under
     * ({@code version id → metamodel id}; empty writes no trailer).
     */
    public byte[] encode(String projectId, String metamodelId, List<Version> versions, List<Branch> branches,
                         Map<String, String> versionMetamodels) {
        return encode(projectId, metamodelId, versions, branches, versionMetamodels, Map.of());
    }

    /**
     * As {@link #encode(String, String, List, List, Map)}, also carrying who committed each version
     * ({@code version id → authenticated username}; empty writes no section).
     */
    public byte[] encode(String projectId, String metamodelId, List<Version> versions, List<Branch> branches,
                         Map<String, String> versionMetamodels, Map<String, String> versionCommitters) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(MAGIC_0);
            out.writeByte(MAGIC_1);
            out.writeByte(FORMAT_1);
            writeNullableString(out, metamodelId);

            out.writeInt(branches.size());
            for (Branch branch : branches) {
                out.writeUTF(branch.name());
                out.writeUTF(branch.head().value());
            }

            out.writeInt(versions.size());
            for (Version version : versions) {
                byte[] encoded = versionCodec.encode(projectId, version);
                out.writeInt(encoded.length);
                out.write(encoded);
            }
            writeSection(out, VERSION_METAMODELS, versionMetamodels);
            writeSection(out, VERSION_COMMITTERS, versionCommitters);
        } catch (IOException impossible) {
            throw new UncheckedIOException("encoding a project-history bundle to memory should not fail", impossible);
        }
        return buffer.toByteArray();
    }

    /** Decodes a bundle produced by {@link #encode}. {@code projectId} is the target project the versions belong to. */
    public Decoded decode(String projectId, byte[] data) {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(data))) {
            if (in.readByte() != MAGIC_0 || in.readByte() != MAGIC_1) {
                throw new IllegalArgumentException("not a Vellum project-history bundle");
            }
            byte format = in.readByte();
            if (format != FORMAT_1) {
                throw new IllegalArgumentException("unsupported project-history bundle format: " + format);
            }
            String metamodelId = readNullableString(in);

            int branchCount = in.readInt();
            List<Branch> branches = new ArrayList<>(branchCount);
            for (int i = 0; i < branchCount; i++) {
                String name = in.readUTF();
                VersionId head = VersionId.of(in.readUTF());
                branches.add(new Branch(name, head));
            }

            int versionCount = in.readInt();
            List<Version> versions = new ArrayList<>(versionCount);
            for (int i = 0; i < versionCount; i++) {
                byte[] encoded = new byte[in.readInt()];
                in.readFully(encoded);
                versions.add(versionCodec.decode(projectId, encoded));
            }
            Map<String, String> versionMetamodels = new LinkedHashMap<>();
            Map<String, String> versionCommitters = new LinkedHashMap<>();
            // The sections, in the order encode writes them; each is optional.
            int marker = in.read();
            if (marker == VERSION_METAMODELS) {
                readPairs(in, versionMetamodels);
                marker = in.read();
            }
            if (marker == VERSION_COMMITTERS) {
                readPairs(in, versionCommitters);
                marker = in.read();
            }
            if (marker != -1) {
                throw new IllegalArgumentException("unexpected data after the versions of a project-history bundle");
            }
            return new Decoded(metamodelId, versions, branches, versionMetamodels, versionCommitters);
        } catch (IOException malformed) {
            throw new IllegalArgumentException("malformed project-history bundle", malformed);
        }
    }

    private static void writeNullableString(DataOutputStream out, String value) throws IOException {
        out.writeBoolean(value != null);
        if (value != null) {
            out.writeUTF(value);
        }
    }

    private static String readNullableString(DataInputStream in) throws IOException {
        return in.readBoolean() ? in.readUTF() : null;
    }

    private static void writeSection(DataOutputStream out, int marker, Map<String, String> pairs) throws IOException {
        if (pairs.isEmpty()) {
            return;
        }
        out.writeByte(marker);
        out.writeInt(pairs.size());
        for (Map.Entry<String, String> entry : pairs.entrySet()) {
            out.writeUTF(entry.getKey());
            out.writeUTF(entry.getValue());
        }
    }

    private static void readPairs(DataInputStream in, Map<String, String> into) throws IOException {
        int count = in.readInt();
        for (int i = 0; i < count; i++) {
            into.put(in.readUTF(), in.readUTF());
        }
    }
}
