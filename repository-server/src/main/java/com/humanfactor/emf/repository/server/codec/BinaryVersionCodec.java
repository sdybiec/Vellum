package com.humanfactor.emf.repository.server.codec;

import com.humanfactor.emf.repository.server.persistence.JdbcPersistenceProvider;
import com.humanfactor.emf.repository.server.persistence.PersistenceException;
import com.humanfactor.emf.repository.change.ChangePackage;
import com.humanfactor.emf.repository.change.LogMessage;
import com.humanfactor.emf.repository.model.FeatureMapEntry;
import com.humanfactor.emf.repository.model.InMemoryProject;
import com.humanfactor.emf.repository.model.MapValue;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.Project;
import com.humanfactor.emf.repository.progress.CurrentWork;
import com.humanfactor.emf.repository.progress.WorkCounter;
import com.humanfactor.emf.repository.operation.AbstractOperation;
import com.humanfactor.emf.repository.operation.AttributeOperation;
import com.humanfactor.emf.repository.operation.CompositeOperation;
import com.humanfactor.emf.repository.operation.CreateDeleteOperation;
import com.humanfactor.emf.repository.operation.FeatureMapMoveOperation;
import com.humanfactor.emf.repository.operation.FeatureMapOperation;
import com.humanfactor.emf.repository.operation.MAttributeMoveOperation;
import com.humanfactor.emf.repository.operation.MapOperation;
import com.humanfactor.emf.repository.operation.MReferenceMoveOperation;
import com.humanfactor.emf.repository.operation.MultiAttributeOperation;
import com.humanfactor.emf.repository.operation.MultiReferenceOperation;
import com.humanfactor.emf.repository.operation.ReparentOperation;
import com.humanfactor.emf.repository.operation.SingleReferenceOperation;
import com.humanfactor.emf.repository.version.Snapshot;
import com.humanfactor.emf.repository.version.Version;
import com.humanfactor.emf.repository.version.VersionId;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.OutputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.CheckedOutputStream;

/**
 * The <b>explicit, class-shape-independent</b> {@link VersionCodec} (spec §12; production-readiness PROD-01).
 * Where {@link JavaSerializationVersionCodec} writes the Java object graph — so any refactor of
 * {@code Version}/{@code ChangePackage}/an operation class risks breaking {@code decode} of history already in
 * the store — this writes each field explicitly under a self-describing header ({@code 'V' 'C'} + a format
 * version byte). The format is defined by <em>this codec</em>, not by the domain classes, so those classes can
 * evolve freely as long as the codec keeps mapping them to the (stable) wire format.
 *
 * <p><b>Legacy fallback.</b> {@link #decode} sniffs the first two bytes: this format starts {@code 0x56 0x43},
 * a Java-serialization stream always starts {@code 0xAC 0xED}, so an older Java-serialized blob is detected and
 * decoded through {@link JavaSerializationVersionCodec}. A {@link JdbcPersistenceProvider#reencode} pass reads
 * legacy blobs and rewrites them in this format — the format-migration path.
 *
 * <p><b>Format versions.</b> {@link #decode} dispatches on the third header byte. The codec writes
 * {@code FORMAT_2} — the base body followed by a trailing CRC32 that catches corruption of a blob at rest —
 * and still reads {@code FORMAT_1} (the same body without the trailer), so blobs already in a store keep
 * decoding. Unknown formats are rejected rather than mis-read. {@link JdbcPersistenceProvider#reencode}
 * rewrites {@code FORMAT_1} (and Java-serialized) blobs forward into {@code FORMAT_2} one at a time.
 *
 * <p>Composes under {@link EncryptingVersionCodec} exactly like the legacy codec: this produces/consumes the
 * plaintext {@code Version} bytes, and the encryption layer seals/opens them on top.
 */
public final class BinaryVersionCodec implements VersionCodec {

    private static final int MAGIC_0 = 'V';
    private static final int MAGIC_1 = 'C';
    private static final byte FORMAT_1 = 1;
    private static final byte FORMAT_2 = 2; // FORMAT_1 body + a trailing CRC32 integrity check
    /**
     * {@code FORMAT_3} — the {@code FORMAT_2} framing with one field added to the body: a snapshot's state digest,
     * written after the snapshot's project and only when there is a snapshot.
     *
     * <p>This is the "future body-shape change" the decode path below was written to expect, and it takes the shape
     * that comment prescribed: a new case, its own reader, and every older format still read as it always was. The
     * digest is <b>stored rather than recomputed on read</b> because option B's whole claim is that the cost lands
     * where state is already in hand; recomputing at read time would move that cost onto every checkout of every
     * snapshotted version, which is the opposite trade.
     *
     * <p>It is also a permanent compatibility surface, and the reason is worth being blunt about: a stored digest
     * is only meaningful while the canonical form that produced it is unchanged. {@code ProjectDigestTest} pins
     * that form, so a change to it fails there — loudly, naming this — rather than silently turning every stored
     * digest into a mismatch report against history.
     */
    private static final byte FORMAT_3 = 3;

    /**
     * {@code FORMAT_4} — {@code FORMAT_3} with one more trailing body field: the version's option D history
     * chain, written <b>unconditionally</b> rather than inside the snapshot block.
     *
     * <p>That difference from the digest is the interesting part of this format. A state digest exists only where
     * a snapshot landed, so FORMAT_3 nests it under {@code hasSnapshot}; a chain is folded from the change
     * package the version already carries, costs nothing to compute, and therefore exists on <em>every</em>
     * version. Nesting it would have made a cheap universal field look like an expensive sparse one.
     *
     * <p>An older blob decodes with a null chain, and that null is load-bearing: it means <em>this version
     * predates chains</em>, not that its history is suspect. {@link #shouldReencode} upgrades such a blob's
     * framing on read and deliberately does <b>not</b> synthesise a chain for it — the same refusal FORMAT_3
     * makes about digests, for the same reason. A chain fabricated at read time would be computed from whatever
     * this build folds, then stored as though it had been recorded at commit, which is the one claim a history
     * checksum must never make about itself.
     */
    private static final byte FORMAT_4 = 4;

    /**
     * {@code FORMAT_5} — {@code FORMAT_4} with two more fields <b>inside</b> the snapshot block, after the
     * digest: the containment/fragmenting declaration's fingerprint, and one {@code int} per element in blob
     * order naming the slot of that element's partition root. Addressable partition membership
     * ({@code docs/design/addressable-partition-membership.md}), which turns "compute the partitions by walking
     * the project" into a lookup.
     *
     * <p><b>The current write format.</b> It arrived read-only one commit earlier — the format-migration note's
     * order, teach every reader first so no node can write a blob another cannot read — and this is the flip.
     *
     * <p><b>What the flip does and does not turn on.</b> Every blob written from here carries the two fields,
     * and by default they say <em>no declaration</em>: a {@code null} fingerprint and a count of {@code -1}.
     * That is five bytes an element short of a partitioning, and it is deliberate. Computing an assignment
     * needs a declaration the codec cannot see, and {@code encode} has six call sites in this module — two of
     * which re-encode a <em>decoded historical version</em> during a format migration, where computing a fresh
     * assignment would apply today's declaration to a snapshot written under another one. So the assignment is
     * supplied by {@link #encodeFormat5} at a call site that knows it is storing a new snapshot, and the
     * default write carries the field without filling it.
     *
     * <p>An {@code int} per element rather than the varint the design sketched. A varint would save about a
     * byte an element on a body that runs 372 bytes an element, so the whole saving is a fraction of a percent
     * of the blob in exchange for a new primitive in a format whose every field is explicit. The design note
     * is corrected rather than followed.
     *
     * <p>Inside the snapshot block because the partitioning describes a snapshot's elements and nothing else; a
     * version with no snapshot has nothing to partition. Same reason FORMAT_3 nested the digest there.
     */
    private static final byte FORMAT_5 = 5;

    // Operation type tags.
    private static final int OP_ATTR = 1;
    private static final int OP_SINGLE_REF = 2;
    private static final int OP_MULTI_REF = 3;
    private static final int OP_MOVE = 4;
    private static final int OP_CREATE_DELETE = 5;
    private static final int OP_COMPOSITE = 6;
    private static final int OP_MAP = 7; // put/update/remove one entry of a map-valued feature (EMap)
    private static final int OP_FEATUREMAP = 8; // add/remove one entry of a feature-map-valued feature
    private static final int OP_MULTI_ATTR = 9; // add/remove datatype values of a many-valued attribute
    private static final int OP_MATTR_MOVE = 10; // move one datatype value within a many-valued attribute
    private static final int OP_FEATUREMAP_MOVE = 11; // reorder one entry within a feature-map-valued feature
    private static final int OP_REPARENT = 12; // move one element between containment features, as one operation

    // Attribute-value type tags.
    private static final int V_NULL = 0;
    private static final int V_STRING = 1;
    private static final int V_BOOL = 2;
    private static final int V_INT = 3;
    private static final int V_LONG = 4;
    private static final int V_DOUBLE = 5;
    private static final int V_FLOAT = 6;
    private static final int V_SHORT = 7;
    private static final int V_BYTE = 8;
    private static final int V_CHAR = 9;
    private static final int V_JAVA = 10; // escape: JDK-stable value serialized with ObjectOutputStream
    private static final int V_REF = 11;  // a ModelElementId (an EObject map key), written as its id string
    /**
     * A string value too long for {@code V_STRING}: an {@code int} byte length, then the same modified UTF-8
     * {@code writeUTF} would have written.
     *
     * <p>{@code V_STRING} carries {@code writeUTF}'s two-byte length, so it stops at 65,535 bytes, and a longer
     * value used to make the encode throw {@code UTFDataFormatException} (issue #70). This tag is written only
     * for those values. Every value an earlier build could encode is still encoded byte for byte as before, so
     * no blob changes shape and no format number moves: the tag appears only in blobs no earlier build could
     * have written at all.
     *
     * <p>Modified UTF-8 rather than standard UTF-8 so the value round-trips exactly, unpaired surrogates and
     * NULs included, and so it is decoded by the same {@link ModifiedUtf8#decode} the snapshot index uses.
     */
    private static final int V_LONG_STRING = 12;

    /** The most bytes {@code writeUTF} can write: its length field is an unsigned short. */
    private static final int MAX_UTF_BYTES = 0xFFFF;

    private final VersionCodec legacy = new JavaSerializationVersionCodec();

    @Override
    public byte[] encode(String projectId, Version version) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            encodeTo(bytes, projectId, version);
        } catch (IOException e) {
            throw new PersistenceException("encode version (binary)", e);
        }
        return bytes.toByteArray();
    }

    /**
     * One forward pass, which is all this format ever needed (D-210).
     *
     * <p>The trailer is a CRC32 of everything before it, and {@link CheckedOutputStream} computes that as the
     * bytes go past rather than from a finished array — so the four bytes are written at the end instead of
     * being appended by copying the whole blob to add them. {@code appendChecksum} is gone and
     * {@link #verifyChecksum} is untouched, because the bytes are identical: a blob written before this change
     * and one written after it are the same blob, which is what lets this ship without a format bump or a
     * re-encode.
     *
     * <p>The CRC is written to {@code out} directly and not through {@code checked}, since it must not be part
     * of what it checksums. That is the one ordering this method has to get right, and
     * {@code TheBlobIsWrittenWithoutBuildingItTest} is what holds it: it compares these bytes to
     * {@link #encode}'s for every fixture and requires them equal.
     *
     * <p>{@code encode} is built on this, so the copy that used to append the checksum is gone and the array
     * path costs two copies rather than three. Removing the last two needs a sink that is not an array, and
     * {@link VersionCodec#encodeTo} records why the obvious one — a JDBC blob — was measured and refused.
     */
    @Override
    public void encodeTo(OutputStream sink, String projectId, Version version) throws IOException {
        CheckedOutputStream checked = new CheckedOutputStream(sink, new CRC32());
        DataOutputStream out = new DataOutputStream(checked);
        out.writeByte(MAGIC_0);
        out.writeByte(MAGIC_1);
        out.writeByte(FORMAT_5);
        writeVersion(out, version, FORMAT_5, null, null);
        out.flush();
        long crc = checked.getChecksum().getValue();
        sink.write((int) (crc >>> 24) & 0xFF);
        sink.write((int) (crc >>> 16) & 0xFF);
        sink.write((int) (crc >>> 8) & 0xFF);
        sink.write((int) crc & 0xFF);
    }

    /**
     * Writes {@code version} as {@code FORMAT_5}, with {@code partitionOf} naming each element's partition root.
     *
     * <h2>Why a second writer still exists, now that FORMAT_5 is the default</h2>
     *
     * It existed first because the readers had to be tested against real FORMAT_5 bytes before anything wrote
     * them. That reason is spent: {@link #encodeTo} stamps {@code FORMAT_5} now. What it is for from here is the
     * <b>assignment</b>, which the default write cannot supply — the codec has no view of a project's
     * containment/fragmenting declaration, and two of {@code encode}'s call sites re-encode decoded historical
     * versions where a freshly computed assignment would be wrong rather than missing.
     *
     * <p>So this stays as the encoder a caller reaches for when it knows it is storing a <em>new</em> snapshot
     * and can say what the partitions are. Still package-private: a production caller needs a declaration
     * source that does not exist yet, and acquiring one is the next phase rather than something to leave a door
     * open for.
     *
     * @param partitionOf each element's partition-root id, by element id; an element the map does not name is
     *                    its own partition's root. {@code null} writes the field as "no declaration" (count
     *                    {@code -1}), which is how a FORMAT_5 blob says it was encoded without one — a
     *                    different fact from an older blob having no field, and the same answer from both.
     * @param fingerprint the declaration the assignment was computed under, carried so a reader can refuse a
     *                    stale one; ignored when {@code partitionOf} is {@code null}
     */
    byte[] encodeFormat5(String projectId, Version version, String fingerprint,
            java.util.Map<ModelElementId, ModelElementId> partitionOf) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            CheckedOutputStream checked = new CheckedOutputStream(bytes, new CRC32());
            DataOutputStream out = new DataOutputStream(checked);
            out.writeByte(MAGIC_0);
            out.writeByte(MAGIC_1);
            out.writeByte(FORMAT_5);
            writeVersion(out, version, FORMAT_5, fingerprint, partitionOf);
            out.flush();
            long crc = checked.getChecksum().getValue();
            bytes.write((int) (crc >>> 24) & 0xFF);
            bytes.write((int) (crc >>> 16) & 0xFF);
            bytes.write((int) (crc >>> 8) & 0xFF);
            bytes.write((int) crc & 0xFF);
        } catch (IOException e) {
            throw new PersistenceException("encode version (binary, FORMAT_5)", e);
        }
        return bytes.toByteArray();
    }

    /**
     * The version, with its snapshot read <b>through the blob</b> rather than materialised (ADR 0017 §5.2).
     *
     * <h2>What changed, and what it is worth</h2>
     *
     * <p>This used to hand back a graph and let the caller drop the array. ADR 0017 §5.2 asked for the inverse
     * — "afterwards, the array is what the snapshot <em>is</em>" — and named
     * {@code CachingPersistenceProvider} as the caller it is for: that cache weighs a version entry at its
     * serialized size, which is the blob's length to the byte, while retaining whatever the snapshot holds.
     * Measured, a decoded entry retained <b>7.9 to 10.7 times</b> its recorded weight and a blob-backed one
     * 1.06 to 1.36 ({@code HowMuchBiggerAGraphIsThanItsBlobTest}), so this is the difference between a budget
     * that means something and a budget out by an order of magnitude.
     *
     * <p><b>It costs the same walk it always did.</b> The index is built by the real readers — every element
     * decoded, measured and dropped — so allocation is what a full decode allocates (phase 9 measured 1.02×)
     * and what is <em>retained</em> is three {@code int} arrays and the blob. Peak, not allocation, is what
     * exhausts a heap.
     *
     * <p><b>The change package is still built.</b> Only the snapshot becomes lazy: a version's operations are
     * what a history read and a replay are made of, and nothing is saved by deferring them.
     *
     * <p><b>Two cases still materialise</b>, and {@link #decodeMaterialised} is how a caller asks: a pending
     * format migration, because the copy-forward encode would carry old element framing into the new blob, and
     * the store's eager opt-out, which exists to be a way back. A blob with no snapshot has nothing to defer
     * and takes this path unchanged; a legacy Java-serialized blob has no element boundary to point at and is
     * decoded as it always was.
     *
     * <p><b>It retains {@code data}.</b> Every caller of this method now holds its version's bytes for as long
     * as it holds the version — which is {@code Snapshot}'s documented property for a restored snapshot, and is
     * the point. A caller that wants neither representation should ask {@link #metadataOf}.
     */
    @Override
    public Version decode(String projectId, byte[] data) {
        // CurrentWork and not NONE: this overload is what the five layers between a checkout and here call, and
        // CurrentWork is how a counter established at that edge reaches this one without any of them carrying
        // it. See CurrentWork for why the ambient route is the right trade in this chain and the explicit
        // parameter below is still what a direct caller uses.
        return decode(projectId, data, CurrentWork.current());
    }

    /**
     * {@inheritDoc}
     *
     * <p>This codec can report, because its format states the element count before the elements — so the
     * denominator is read rather than guessed, which is the condition {@code WorkCounter.expecting} sets. The
     * count reaches {@link #readProject}, which is the one loop that knows it.
     *
     * <p><b>A legacy blob reports nothing</b>, and silently: it is read by {@code JavaSerializationVersionCodec},
     * whose format has no element count to state, and the interface default is to count nothing rather than to
     * invent a total. A checkout of an old blob therefore shows an indeterminate bar instead of a wrong one,
     * which is {@code ProgressSink.UNKNOWN}'s own argument.
     */
    @Override
    public Version decode(String projectId, byte[] data, WorkCounter counter) {
        if (!(data.length >= 2 && (data[0] & 0xFF) == MAGIC_0 && (data[1] & 0xFF) == MAGIC_1)) {
            return legacy.decode(projectId, data); // an older Java-serialized blob (0xAC 0xED)
        }
        if (data.length < 3) {
            throw new PersistenceException("truncated binary version blob (no format byte)", null);
        }
        int format = data[2] & 0xFF;
        int bodyEnd = bodyEnd(data, format);           // validates + strips any CRC32 trailer
        Counting counting = new Counting(new UnlockedByteArrayInput(data, 3, bodyEnd - 3));
        Collector collector = new Collector(counting);
        Version walked;
        try (DataInputStream in = new DataInputStream(counting)) {
            // operations kept, project walked and dropped -- and counted, because the walk IS the wait S-09
            // measured: 53-72% of a large checkout is this loop reading elements it then drops.
            walked = readVersion(in, format, collector, true, counter);
        } catch (IOException e) {
            throw new PersistenceException("decode version (binary)", e);
        }
        SnapshotIndex index = collector.build(data);
        if (!index.hasSnapshot()) {
            return walked; // nothing to read lazily; the walk above already produced the whole version
        }
        return withSnapshot(walked, Snapshot.restored(new BlobBackedProject(index), collector.digest()));
    }

    /**
     * {@inheritDoc}
     *
     * <p>The decode this class performed before ADR 0017 §5.2's other half landed: one pass that builds the
     * project. Kept as a method rather than a flag because the two callers that need it are asking a question
     * about one blob, not configuring a codec.
     */
    @Override
    public Version decodeMaterialised(String projectId, byte[] data) {
        if (!(data.length >= 2 && (data[0] & 0xFF) == MAGIC_0 && (data[1] & 0xFF) == MAGIC_1)) {
            return legacy.decode(projectId, data); // an older Java-serialized blob (0xAC 0xED)
        }
        if (data.length < 3) {
            throw new PersistenceException("truncated binary version blob (no format byte)", null);
        }
        int format = data[2] & 0xFF;
        int bodyEnd = bodyEnd(data, format);           // validates + strips any CRC32 trailer
        // FORMAT_1 and FORMAT_2 share a body layout and differ only in framing; FORMAT_3 adds one trailing field
        // inside the snapshot. So the reader takes the format rather than the body being assumed uniform — the
        // shape the original comment here prescribed for exactly this change.
        try (DataInputStream in = new DataInputStream(new UnlockedByteArrayInput(data, 3, bodyEnd - 3))) {
            return readVersion(in, format);
        } catch (IOException e) {
            throw new PersistenceException("decode version (binary)", e);
        }
    }

    /**
     * The walked version with a snapshot attached, since the index it reads through cannot exist until the walk
     * that measures it has finished.
     *
     * <p>{@code next} links are carried across although nothing writes them: they are derived from
     * {@code previous} and are not persisted (see {@code JdbcPersistenceProvider}), so this loop copies an
     * empty list today and will copy a full one if that ever changes, rather than dropping it silently.
     */
    private static Version withSnapshot(Version walked, Snapshot snapshot) {
        Version withState = new Version(walked.id(), walked.branch(), walked.sequence(), walked.previous(),
                walked.mergedFrom(), walked.changePackage(), snapshot, walked.historyChain());
        for (VersionId child : walked.next()) {
            withState.addNext(child);
        }
        return withState;
    }

    /**
     * The branch, read out of the header and nothing else.
     *
     * <p>{@code writeVersion} puts the branch second, straight after the id and before the change package and
     * the snapshot, so this reads two short strings and stops. That is the whole point: a blob carrying a
     * snapshot carries the entire project, and {@link #decode} on one of those is what exhausted a heap
     * during a large first import.
     *
     * <p>The CRC32 trailer is deliberately not verified here. Checking it costs a pass over every byte of the
     * blob, which is the cost this method exists to avoid, and it would buy nothing a header read can use:
     * nothing structural is trusted, a corrupt branch string fails the comparison that asked for it, and the
     * {@link #decode} that reads the version for real still verifies. A blob that is not ours, or is truncated
     * before the branch, falls back to the full decode so the caller gets the same exception it always did.
     */
    @Override
    public String branchOf(String projectId, byte[] data) {
        if (!(data.length >= 3 && (data[0] & 0xFF) == MAGIC_0 && (data[1] & 0xFF) == MAGIC_1)) {
            return legacy.decode(projectId, data).branch();
        }
        int format = data[2] & 0xFF;
        if (format != FORMAT_1 && format != FORMAT_2 && format != FORMAT_3 && format != FORMAT_4
                && format != FORMAT_5) {
            throw new PersistenceException("unknown binary version format: " + format, null);
        }
        try (DataInputStream in = new DataInputStream(
                new UnlockedByteArrayInput(data, 3, data.length - 3))) {
            readStr(in);              // the id, which this caller does not want
            return readStr(in);
        } catch (IOException truncatedHeader) {
            // Shorter than its own header, which decode reports in its own words rather than this one's.
            return decode(projectId, data).branch();
        }
    }

    /**
     * A stored version without its snapshot: ids, sequence, ancestry, change package and history chain.
     *
     * <p><b>This exists because a history listing exhausted a heap, and the listing is the one caller that wants
     * every version at once.</b> {@code VersioningEngine.history} walks a branch's whole ancestry and had no
     * choice but {@link #decode}, so a project with 146 versions decoded <em>every</em> stored snapshot into a
     * graph and accumulated them in one list. On a 44,000-track library the blob of a single import commit is
     * 285 MB and its project is 855,734 elements; one of those does not fit beside the rest of the application,
     * let alone a hundred.
     *
     * <p>{@link #branchOf} is the same idea one field wide (D-230) and the reason it is not enough here: a
     * history row needs the log message and the operations, which sit <em>in front of</em> the snapshot, and the
     * history chain, which sits <em>behind</em> it. So this cannot stop early and cannot seek — the snapshot's
     * length is not recorded anywhere, because an element's encoding is variable. It walks the project with
     * {@link #readProject}'s drop mode: every element is decoded by the real reader, measured and discarded,
     * which is {@link #indexSnapshot}'s traversal and the same argument against a second skipping reader.
     *
     * <p>So this costs a full pass in <b>allocation</b> and keeps nothing of the project. That is the
     * distinction D-219 was taught the hard way and {@code indexSnapshot} records: {@code peak}, not
     * {@code allocated}, is what exhausts a heap.
     *
     * <p><b>It does not retain {@code data}</b>, which is where it differs from {@link #lazySnapshot}: that one
     * is for a caller holding <em>one</em> snapshot it intends to read, and its own javadoc warns that holding
     * many means holding each one's bytes. A history listing holds every version there is.
     *
     * <p>The returned {@code Version} has a <b>null snapshot</b> rather than an empty one. A version that
     * carried a snapshot and one that never did are different facts, and {@link #hadSnapshot} is how a caller
     * asks — rather than this returning something a caller could mistake for state.
     */
    @Override
    public Version metadataOf(String projectId, byte[] data) {
        if (!(data.length >= 3 && (data[0] & 0xFF) == MAGIC_0 && (data[1] & 0xFF) == MAGIC_1)) {
            // An older Java-serialized blob has no field order to walk, so there is nothing to do but decode it
            // and drop what is not wanted. Honest rather than fast: these predate ADR 0017 and the alternative
            // is refusing to list a history that contains one.
            Version whole = legacy.decode(projectId, data);
            return new Version(whole.id(), whole.branch(), whole.sequence(), whole.previous(),
                    whole.mergedFrom(), whole.changePackage(), null, whole.historyChain());
        }
        int format = data[2] & 0xFF;
        int end = bodyEnd(data, format);
        try (DataInputStream in = new DataInputStream(new UnlockedByteArrayInput(data, 3, end - 3))) {
            return readVersion(in, format, DROPPING, true);
        } catch (IOException e) {
            throw new PersistenceException("read version metadata (binary)", e);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>Six fields and then it stops. The change package is the sixth, the {@code hasSnapshot} boolean is the
     * seventh, and everything behind that boolean — the project's elements, the state digest, the history chain —
     * is never read from the stream. On a store whose column lives out of the row those bytes are never fetched
     * either, which is the cost this exists to remove: {@link #metadataOf} walks all of them, because the chain
     * is written last and a reader cannot reach it any other way.
     *
     * <p>The prefix is <b>the same in all four formats</b>, which is why there is no dispatch on the format byte
     * beyond rejecting one this codec does not know. FORMAT_2 added a trailer, FORMAT_3 a digest inside the
     * snapshot block and FORMAT_4 a field after it; none of the three touched the six fields in front.
     *
     * <p>Empty for anything that is not this format — a legacy Java-serialized blob, a truncated one, a format
     * from a future build. The caller falls back to reading the whole array, which is what it did before this
     * existed. Note that three bytes have been consumed from the stream by then, so a caller cannot retry on the
     * same stream; {@code JdbcPersistenceProvider} re-reads the row instead, which costs one extra read on
     * exactly the rows that are already paying for a full decode.
     */
    @Override
    public java.util.Optional<ChangePackage> changePackageOf(String projectId, java.io.InputStream data)
            throws IOException {
        DataInputStream in = new DataInputStream(data);
        int magic0 = data.read();
        int magic1 = data.read();
        int format = data.read();
        if (magic0 != MAGIC_0 || magic1 != MAGIC_1
                || !(format == FORMAT_1 || format == FORMAT_2 || format == FORMAT_3 || format == FORMAT_4
                        || format == FORMAT_5)) {
            return java.util.Optional.empty();
        }
        readStr(in);    // id
        readStr(in);    // branch
        in.readInt();   // sequence
        readStr(in);    // previous
        readStr(in);    // mergedFrom
        return java.util.Optional.of(readChangePackage(in, true));
    }

    /**
     * Whether this blob carries a snapshot, read from the one boolean that says so.
     *
     * <p>Beside {@link #metadataOf}, which returns a null snapshot either way: "this version stored state" and
     * "this version did not" are different facts and a caller that needs to tell them apart should not have to
     * infer it from an absence.
     */
    public boolean hadSnapshot(String projectId, byte[] data) {
        if (!(data.length >= 3 && (data[0] & 0xFF) == MAGIC_0 && (data[1] & 0xFF) == MAGIC_1)) {
            return legacy.decode(projectId, data).snapshot() != null;
        }
        int format = data[2] & 0xFF;
        int end = bodyEnd(data, format);
        try (DataInputStream in = new DataInputStream(new UnlockedByteArrayInput(data, 3, end - 3))) {
            readStr(in);                      // id
            readStr(in);                      // branch
            in.readInt();                     // sequence
            readStr(in);                      // previous
            readStr(in);                      // mergedFrom
            readChangePackage(in, false);      // walked and dropped; the boolean is behind it
            return in.readBoolean();
        } catch (IOException e) {
            throw new PersistenceException("read whether a version has a snapshot (binary)", e);
        }
    }

    /**
     * An {@link ElementSpans} that records nothing, so a walk drops what it decodes.
     *
     * <p>Not a {@code Collector}: that one keeps three {@code int} arrays per element, which is about 10 MB for
     * a 855,734-element snapshot and exactly the thing a history listing must not accumulate once per version.
     * {@link #readProject} only needs {@code spans} to be non-null to take its drop path, and the positions it
     * reports here go nowhere.
     */
    private static final ElementSpans DROPPING = new ElementSpans() {

        @Override
        public int position() {
            return 0;
        }

        @Override
        public void snapshot() {
            // Nothing to mark: there is no index being built.
        }

        @Override
        public void snapshotDigest(String digest) {
            // Dropped with the rest of the snapshot. metadataOf's contract is that state is not returned.
        }

        @Override
        public void element(int offset, int length) {
            // The whole point: decoded, measured by the reader, and not kept.
        }
    };

    /**
     * Indexes a stored snapshot without materialising its project (ADR 0017 phase 1).
     *
     * <p>One forward pass with the <b>real readers</b>: every operation and every element is decoded by the same
     * code a {@link #decode} uses, measured, and dropped. So the pass costs allocation and keeps only the three
     * {@code int} arrays {@link SnapshotIndex} holds — which is the distinction D-219 was taught the hard way,
     * where a change that improved allocation was measured as a win and the symptom was peak residency.
     *
     * <p>Only this format can be indexed. A legacy Java-serialized blob cannot: its layout is the object graph's,
     * so there is no element boundary to point at. Such a blob is reported rather than quietly treated as empty,
     * because an empty index for a snapshot that has elements is the one failure here that would be silent.
     *
     * <p><b>Package-private, because it has no production caller and should not pretend otherwise.</b> The
     * resolve goes through {@link #lazySnapshot}; this is the seam phase 1's claim is tested through — that
     * every element's span is the element — and a test seam published as API is the
     * mechanism-with-no-caller shape this project sweeps for. Noticed while measuring phase 9, which had to ask
     * which of the two paths production actually takes.
     */
    SnapshotIndex indexSnapshot(String projectId, byte[] data) {
        if (!(data.length >= 3 && (data[0] & 0xFF) == MAGIC_0 && (data[1] & 0xFF) == MAGIC_1)) {
            throw new PersistenceException(
                    "only a binary version blob can be indexed; this one is not ours (first bytes "
                            + Integer.toHexString(data.length > 0 ? data[0] & 0xFF : 0) + " "
                            + Integer.toHexString(data.length > 1 ? data[1] & 0xFF : 0) + ")", null);
        }
        int format = data[2] & 0xFF;
        int end = bodyEnd(data, format);
        Counting counting = new Counting(new UnlockedByteArrayInput(data, 3, end - 3));
        Collector collector = new Collector(counting);
        try (DataInputStream in = new DataInputStream(counting)) {
            readVersion(in, format, collector);
        } catch (IOException e) {
            throw new PersistenceException("index version (binary)", e);
        }
        return collector.build(data);
    }

    /**
     * The snapshot of a stored version, as a {@link BlobBackedProject} over the blob rather than a graph; empty
     * when this blob carries no snapshot or is not this format (ADR 0017 phase 6, narrowed by phase 9).
     *
     * <p><b>A snapshot and not a version, which is phase 9's doing.</b> This returned a whole {@code Version}
     * until the change package in front of the snapshot was measured: <b>211 bytes of garbage per operation</b>,
     * so an import-shaped commit of 42,000 operations cost about 9 MB per resolve for a package the resolve does
     * not read. It replays the versions <em>after</em> the snapshot, which it fetches separately; this one's
     * operations were decoded, handed over and dropped.
     *
     * <p>Returning the snapshot alone removes that, and removes the question with it: there is no
     * {@code Version} here with a conspicuously empty change package for a later caller to trip over. The
     * digest is kept — {@code Snapshot.restored} stores whatever the blob carried rather than recomputing, for
     * the reason its own javadoc gives.
     *
     * <p><b>It retains {@code data}.</b> That is what a lazy snapshot is, and {@code Snapshot}'s javadoc says
     * so. A caller that held many of these would hold each one's bytes — about a quarter of what holding each
     * one's graph costs, but not nothing.
     *
     * <p><b>It counts, because this is the path a checkout actually takes.</b> {@link #decode} counts too, and
     * counting only there is the mistake the end-to-end test caught: {@code lazySnapshotReads} is a
     * {@code JdbcPersistenceProvider} default, so a real resolve reaches the blob through here and the bar never
     * moved. The counter arrives the same way it arrives in {@code decode} — ambiently, through
     * {@link CurrentWork} — so nothing between the client and this line carries a progress argument. The
     * elements walked here are the ones the index is built over, which is the work the wait is made of.
     */
    @Override
    public java.util.Optional<Snapshot> lazySnapshot(String projectId, byte[] data) {
        if (!(data.length >= 3 && (data[0] & 0xFF) == MAGIC_0 && (data[1] & 0xFF) == MAGIC_1)) {
            return java.util.Optional.empty(); // an older Java-serialized blob has no spans to point at
        }
        int format = data[2] & 0xFF;
        int end = bodyEnd(data, format);
        Counting counting = new Counting(new UnlockedByteArrayInput(data, 3, end - 3));
        Collector collector = new Collector(counting);
        try (DataInputStream in = new DataInputStream(counting)) {
            readVersion(in, format, collector, false, CurrentWork.current());
        } catch (IOException e) {
            throw new PersistenceException("read snapshot lazily (binary)", e);
        }
        SnapshotIndex index = collector.build(data);
        if (!index.hasSnapshot()) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(Snapshot.restored(new BlobBackedProject(index), collector.digest()));
    }

    /** Counts the body bytes consumed, so an element's start and end are known as the reader passes them. */
    private static final class Counting extends java.io.FilterInputStream {

        private int count;

        Counting(java.io.InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) {
                count++;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) {
                count += n;
            }
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            long skipped = super.skip(n);
            count += (int) skipped;
            return skipped;
        }

        int count() {
            return count;
        }
    }

    /**
     * Collects element spans into three growable {@code int} arrays, then sorts them by id hash.
     *
     * <p>The sort is a single {@code long[]} of {@code (hash, slot)} pairs rather than three parallel sorts: one
     * {@code Arrays.sort} over packed longs, then one permutation.
     *
     * <p><b>The packing is sign-safe by construction, and the first version of this comment claimed otherwise.</b>
     * It warned that a sign mistake here would lose every id with a negative hash, and a mutant written to prove
     * that — zero-extending the hash before the shift — turned out to be <em>the same instruction</em>: either way
     * the hash's 32 bits land in the long's high word, so the signed comparison of the longs agrees with the
     * signed comparison of the hashes, which is what {@code Arrays.binarySearch(int[], int)} expects. A comment
     * asserting a hazard the code cannot have is worse than no comment, because the next reader defends against
     * it twice. What <em>would</em> break the invariant is an <b>unsigned</b> order — {@code Long.compareUnsigned}
     * in place of the natural sort — and that is the mutant the straddling-hashes test actually refuses.
     */
    private static final class Collector implements ElementSpans {

        private static final int BODY_BASE = 3; // the body starts after the two magic bytes and the format byte

        private final Counting counting;
        private int[] offsets = new int[64];
        private int[] lengths = new int[64];
        private int size;
        private boolean sawSnapshot;

        Collector(Counting counting) {
            this.counting = counting;
        }

        @Override
        public int position() {
            return BODY_BASE + counting.count();
        }

        private String digest;

        @Override
        public void snapshot() {
            sawSnapshot = true;
        }

        @Override
        public void snapshotDigest(String digest) {
            this.digest = digest;
        }

        String digest() {
            return digest;
        }

        private int[] partitionRoot;
        private String partitioningFingerprint;

        @Override
        public void partitioning(String fingerprint, int[] roots) {
            this.partitioningFingerprint = fingerprint;
            this.partitionRoot = roots;
        }

        @Override
        public void element(int offset, int length) {
            if (size == offsets.length) {
                offsets = java.util.Arrays.copyOf(offsets, size * 2);
                lengths = java.util.Arrays.copyOf(lengths, size * 2);
            }
            offsets[size] = offset;
            lengths[size] = length;
            size++;
        }

        SnapshotIndex build(byte[] blob) {
            // The offsets and lengths stay in BLOB order, which is load-bearing: a lazy project walks these
            // slots to enumerate its ids, so re-ordering them re-orders a copy-forward encode's output and an
            // untouched project stops reproducing its base blob exactly. Only the lookup is sorted.
            long[] order = new long[size];
            for (int i = 0; i < size; i++) {
                // The hash from the blob rather than from a decoded id (phase 9). SnapshotIndex owns the
                // arithmetic, because it is the same arithmetic its own lookup verification uses and two copies
                // of it would be two opinions about where an id starts.
                order[i] = ((long) SnapshotIndex.idHashAt(blob, offsets[i]) << 32) | (i & 0xFFFFFFFFL);
            }
            java.util.Arrays.sort(order);
            int[] sortedHashes = new int[size];
            int[] sortedSlots = new int[size];
            for (int i = 0; i < size; i++) {
                sortedSlots[i] = (int) order[i];
                sortedHashes[i] = (int) (order[i] >> 32);
            }
            // A partitioning whose length disagrees with the element count describes a different snapshot, so
            // it is dropped rather than trusted -- the index would otherwise answer for the wrong slots.
            int[] partitions = partitionRoot != null && partitionRoot.length == size ? partitionRoot : null;
            return new SnapshotIndex(blob, java.util.Arrays.copyOf(offsets, size),
                    java.util.Arrays.copyOf(lengths, size), sortedHashes, sortedSlots, sawSnapshot,
                    partitions, partitioningFingerprint);
        }
    }

    @Override
    public boolean shouldReencode(String projectId, byte[] data) {
        // Cheap header sniff: anything not already FORMAT_4 (an older binary blob, or a legacy Java-serialized
        // 0xAC 0xED stream) re-encodes to different bytes, so a read can upgrade it in place to FORMAT_3.
        //
        // Note what the upgrade does and does not recover. Re-encoding a FORMAT_2 blob writes whatever digest the
        // decoded snapshot carries, and a FORMAT_2 snapshot carries none — so an upgraded blob gains the format
        // and not the digest. Recomputing here would look like a free improvement and would be a lie of a
        // different kind: it would digest the state as this build canonicalises it and store it as though it had
        // been computed at capture, which is precisely the claim a drift detector must not make about itself.
        //
        // Reads "older than what we write", not "not what we write". Those were the same test until FORMAT_5
        // existed to be read, and the difference is a downgrade: a FORMAT_5 blob is not FORMAT_4, so the old
        // test said re-encode it -- and `encode` writes FORMAT_4, so a read-triggered upgrade would have
        // rewritten a partitioned blob without its partitioning and called that a migration forward. Nothing
        // would have complained; the blob still decodes, and the partition array it no longer carries reads as
        // ABSENT, which is indistinguishable from a project that never had one.
        return !(data.length >= 3 && (data[0] & 0xFF) == MAGIC_0 && (data[1] & 0xFF) == MAGIC_1
                && data[2] >= FORMAT_5);
    }

    /** The exclusive end of the version body within {@code data}, per format. */
    private static int bodyEnd(byte[] data, int format) {
        switch (format) {
            case FORMAT_1:
                return data.length;                    // no trailer
            case FORMAT_2:
            case FORMAT_3:
            case FORMAT_4:
            case FORMAT_5:
                return verifyChecksum(data);           // validates + strips the CRC32 trailer
            default:
                throw new PersistenceException("unknown binary version format: " + format, null);
        }
    }

    // ---- FORMAT_2 integrity trailer ------------------------------------------

    /** Validates a {@code FORMAT_2} trailer and returns the body end (exclusive); throws if truncated or corrupt. */
    private static int verifyChecksum(byte[] data) {
        if (data.length < 3 + 4) {
            throw new PersistenceException("truncated FORMAT_2 blob (missing CRC32 trailer)", null);
        }
        int bodyEnd = data.length - 4;
        CRC32 crc = new CRC32();
        crc.update(data, 0, bodyEnd);
        long expected = crc.getValue();
        long actual = ((long) (data[bodyEnd] & 0xFF) << 24)
                | ((long) (data[bodyEnd + 1] & 0xFF) << 16)
                | ((long) (data[bodyEnd + 2] & 0xFF) << 8)
                | (data[bodyEnd + 3] & 0xFF);
        if (expected != actual) {
            throw new PersistenceException("FORMAT_2 checksum mismatch: version blob is corrupt", null);
        }
        return bodyEnd;
    }

    // ---- Version -------------------------------------------------------------

    private static void writeVersion(DataOutputStream out, Version v) throws IOException {
        writeVersion(out, v, FORMAT_5, null, null);
    }

    /**
     * {@link #writeVersion(DataOutputStream, Version)} for a named {@code format}, which adds FORMAT_5's two
     * snapshot fields. The six fields in front are untouched, which is the property every format bump in this
     * codec has preserved.
     *
     * <p>The format is a parameter rather than inferred from the stream, because a writer that guessed which
     * format it was producing would be a second opinion about the bytes it is in the middle of emitting.
     */
    private static void writeVersion(DataOutputStream out, Version v, byte format, String fingerprint,
            java.util.Map<ModelElementId, ModelElementId> partitionOf) throws IOException {
        if (partitionOf == null) {
            // Ambient, when a caller storing a new snapshot has opened a scope. An explicit argument wins, so
            // encodeFormat5 stays the direct route and this is the default source -- the same arrangement the
            // work counter has, and the reason neither sizeOf nor encodeTo grew a parameter.
            CurrentPartitioning.Assignment assignment = CurrentPartitioning.current();
            if (assignment != null) {
                fingerprint = assignment.fingerprint();
                partitionOf = assignment.roots();
            }
        }
        writeStr(out, v.id() == null ? null : v.id().value());
        writeStr(out, v.branch());
        out.writeInt(v.sequence());
        writeStr(out, v.previous() == null ? null : v.previous().value());
        writeStr(out, v.mergedFrom() == null ? null : v.mergedFrom().value());
        writeChangePackage(out, v.changePackage());
        boolean hasSnapshot = v.snapshot() != null;
        out.writeBoolean(hasSnapshot);
        if (hasSnapshot) {
            // stateOwned(), not state(): the encoder is a reader. `state()` deep-copies the whole project,
            // and measured that copy was 91% of the encode's allocation -- 838 bytes an element, 5.2x the
            // blob -- and a second complete object graph resident while the blob is built. Twice per insert,
            // because `sizeOf` runs this same writer to count the bytes before `encodeTo` writes them.
            //
            // This is the ~3.5 MB D-216 measured "in the writes themselves" and left unexplained after three
            // refuted hypotheses. It was never in the writes. Found by a JFR allocation histogram naming
            // InMemoryModelElement.deepCopy, which is what asking an instrument instead of guessing a fourth
            // time buys.
            //
            // Sound because nothing below mutates: writeProject reads elementIds() and elementForReading(),
            // and elementForReading is documented as a read that does not promote. The copy protects a caller
            // that will mutate, which is why the resolve keeps it (VersioningEngine.baseStateOf).
            writeProject(out, v.snapshot().stateOwned());
            writeStr(out, v.snapshot().stateDigest()); // FORMAT_3; null for a snapshot restored from an older blob
            if (format >= FORMAT_5 && partitionOf != null) {
                // FORMAT_5. In blob order, which is writeProject's order -- the same walk, so slot i here is
                // slot i there. Resolving an id to a slot needs the ids in that order, so they are collected
                // in one pass and indexed after it rather than searched per element.
                java.util.List<ModelElementId> inBlobOrder = new java.util.ArrayList<>();
                for (ModelElementId id : v.snapshot().stateOwned().elementIds()) {
                    inBlobOrder.add(id);
                }
                java.util.Map<ModelElementId, Integer> slotOf = new java.util.HashMap<>();
                for (int slot = 0; slot < inBlobOrder.size(); slot++) {
                    slotOf.put(inBlobOrder.get(slot), slot);
                }
                writeStr(out, fingerprint);
                out.writeInt(inBlobOrder.size());
                for (int slot = 0; slot < inBlobOrder.size(); slot++) {
                    ModelElementId root = partitionOf.getOrDefault(inBlobOrder.get(slot), inBlobOrder.get(slot));
                    // An element whose root the snapshot does not hold is its own root -- the same refusal
                    // ContainmentFragmentingStrategy makes when a fragmenting reference dangles, rather than
                    // writing a slot that points at nothing.
                    out.writeInt(slotOf.getOrDefault(root, slot));
                }
            } else if (format >= FORMAT_5) {
                // FORMAT_5 encoded with no declaration: the fields are present and say so. A reader must be
                // able to tell "this build had nothing to partition by" from "this blob predates the field",
                // even though both end as no partitioning -- otherwise a missing declaration looks like a
                // missing format and someone goes looking for a migration that would not help.
                writeStr(out, null);
                out.writeInt(-1);
            }
        }
        writeStr(out, v.historyChain()); // FORMAT_4; unconditional — every version has one, snapshot or not
    }

    /**
     * Told where each of a snapshot's elements lies in the blob, as the reader walks past it.
     *
     * <p>The alternative was a second reader that skips the format without decoding it, and a second reader is a
     * second answer to "what are these bytes?" — the drift this codec's whole shape exists to prevent. So the
     * index is built by <b>the real reader</b>, with a position hook: each element is constructed, measured and
     * dropped, so the walk costs allocation churn and keeps nothing. {@code peak}, not {@code allocated}, is what
     * exhausts a heap.
     */
    interface ElementSpans {

        /** How many body bytes the reader has consumed, counting from the format byte's successor. */
        int position();

        /**
         * Where an element began and how long it was, called once per element in blob order.
         *
         * <p><b>No id</b>, since phase 9: the id's hash is read out of the blob at {@code offset} when the
         * index is built, so the walk does not have to decode a String and a {@code ModelElementId} per element
         * to supply a number that is already in the bytes.
         */
        void element(int offset, int length);

        /** Called when the version turns out to carry a snapshot, before any element. */
        void snapshot();

        /** The digest stored beside the snapshot, read after its elements; {@code null} on an older blob. */
        void snapshotDigest(String digest);

        /**
         * The snapshot's partitioning, as FORMAT_5 recorded it: a fingerprint of the declaration it was computed
         * under, and the partition-root slot of every element in blob order. Called once, after the elements and
         * before the body ends; never called for an older format, which is how an index ends up with none.
         */
        default void partitioning(String fingerprint, int[] partitionRoot) {
        }

    }

    private static Version readVersion(DataInputStream in, int format) throws IOException {
        return readVersion(in, format, null, true);
    }

    private static Version readVersion(DataInputStream in, int format, ElementSpans spans)
            throws IOException {
        return readVersion(in, format, spans, false);
    }

    /**
     * @param spans told where each snapshot element lies, and, by being non-null, that the project is to be
     *     <b>walked and dropped</b> rather than built
     * @param collectOperations whether the change package is kept
     *
     * <p>Two flags where there was one, and the conflation is why no metadata read existed. {@code spans != null}
     * used to mean both "walk the project without building it" <em>and</em> "keep none of the change package",
     * because the only caller that wanted either wanted both. {@link #metadataOf} wants one and not the other:
     * the change package <em>is</em> what a history row is made of, and the project is what must not be
     * materialised. They are different questions about different parts of the blob and are now asked separately.
     */
    private static Version readVersion(
            DataInputStream in, int format, ElementSpans spans, boolean collectOperations)
            throws IOException {
        return readVersion(in, format, spans, collectOperations, WorkCounter.NONE);
    }

    /** {@link #readVersion(DataInputStream, int, ElementSpans, boolean)}, counting the project's elements. */
    private static Version readVersion(
            DataInputStream in, int format, ElementSpans spans, boolean collectOperations, WorkCounter counter)
            throws IOException {
        VersionId id = versionId(readStr(in));
        String branch = readStr(in);
        int sequence = in.readInt();
        VersionId previous = versionId(readStr(in));
        VersionId mergedFrom = versionId(readStr(in));
        ChangePackage cp = readChangePackage(in, collectOperations);
        Snapshot snapshot = null;
        if (in.readBoolean()) {
            if (spans != null) {
                spans.snapshot();
            }
            Project state = readProject(in, spans, counter);
            // FORMAT_3 stores the digest; older blobs have none, and `restored` keeps that distinction rather
            // than recomputing — see Snapshot.restored for why this path must not pay for a hash.
            String digest = format >= FORMAT_3 ? readStr(in) : null;
            if (spans != null) {
                spans.snapshotDigest(digest);
            }
            // FORMAT_5 stores the partitioning. A count of -1 is "encoded under no declaration", which is a
            // different fact from an older blob having no field at all -- and both end as no partitioning,
            // because neither can answer which partition an element is in.
            if (format >= FORMAT_5) {
                String fingerprint = readStr(in);
                int entries = in.readInt();
                if (entries >= 0) {
                    int[] partitionRoot = new int[entries];
                    for (int i = 0; i < entries; i++) {
                        partitionRoot[i] = in.readInt();
                    }
                    if (spans != null) {
                        spans.partitioning(fingerprint, partitionRoot);
                    }
                }
            }
            snapshot = state == null ? null : Snapshot.restored(state, digest);
        }
        // FORMAT_4 stores the history chain; older blobs have none, and null is kept rather than folded here.
        // Recomputing would need the whole ancestry, and would store this build's answer as though it had been
        // recorded at commit — see the FORMAT_4 note.
        String historyChain = format >= FORMAT_4 ? readStr(in) : null;
        return new Version(id, branch, sequence, previous, mergedFrom, cp, snapshot, historyChain);
    }

    // ---- ChangePackage / LogMessage ------------------------------------------

    private static void writeChangePackage(DataOutputStream out, ChangePackage cp) throws IOException {
        writeLogMessage(out, cp.logMessage());
        out.writeInt(cp.operations().size());
        for (AbstractOperation op : cp.operations()) {
            writeOperation(out, op);
        }
    }

    private static ChangePackage readChangePackage(DataInputStream in) throws IOException {
        return readChangePackage(in, true);
    }

    /**
     * {@code collect == false} reads the package and keeps none of it, for the index walk.
     *
     * <p>It <em>is</em> a skip now, and on the same traversal (ADR 0017 phase 9). The previous version of this
     * javadoc said a real skip "would need a parallel implementation of the operation framing, which is the one
     * thing this format must not have two of", and decoded every operation and dropped it instead. The premise
     * was false: {@link #readOperation} takes the same walk either way and only its construction is
     * conditional, so there is one description of the framing and no parallel implementation. The sentence had
     * also measured nothing — it is <b>199 bytes of garbage per operation</b>, or 8 MB for one import-shaped
     * commit, which is not "a real transient cost" worth a paragraph of resignation.
     */
    private static ChangePackage readChangePackage(DataInputStream in, boolean collect)
            throws IOException {
        LogMessage log = readLogMessage(in);
        int n = in.readInt();
        List<AbstractOperation> ops = collect ? new ArrayList<>(n) : null;
        for (int i = 0; i < n; i++) {
            AbstractOperation operation = readOperation(in, collect);
            if (ops != null) {
                ops.add(operation);
            }
        }
        return ops == null ? null : new ChangePackage(ops, log);
    }

    private static void writeLogMessage(DataOutputStream out, LogMessage log) throws IOException {
        out.writeBoolean(log != null);
        if (log == null) {
            return;
        }
        writeStr(out, log.author());
        writeInstant(out, log.timestamp());
        writeStr(out, log.message());
    }

    private static LogMessage readLogMessage(DataInputStream in) throws IOException {
        if (!in.readBoolean()) {
            return null;
        }
        String author = readStr(in);
        Instant timestamp = readInstant(in);
        String message = readStr(in);
        return new LogMessage(author, timestamp, message);
    }

    // ---- Operations ----------------------------------------------------------

    private static void writeOperation(DataOutputStream out, AbstractOperation op) throws IOException {
        if (op instanceof AttributeOperation a) {
            out.writeByte(OP_ATTR);
            writeStr(out, a.modelElementId().value());
            writeStr(out, a.featureName());
            writeValue(out, a.oldValue());
            writeValue(out, a.newValue());
        } else if (op instanceof MReferenceMoveOperation m) {
            out.writeByte(OP_MOVE);
            writeStr(out, m.modelElementId().value());
            writeStr(out, m.featureName());
            writeStr(out, m.value().value());
            out.writeInt(m.oldIndex());
            out.writeInt(m.newIndex());
        } else if (op instanceof MultiReferenceOperation r) {
            out.writeByte(OP_MULTI_REF);
            writeStr(out, r.modelElementId().value());
            writeStr(out, r.featureName());
            out.writeBoolean(r.bidirectional());
            writeStr(out, r.oppositeFeature());
            out.writeBoolean(r.isAdd());
            out.writeInt(r.index());
            out.writeInt(r.values().size());
            for (ModelElementId id : r.values()) {
                writeStr(out, id.value());
            }
            // Reference uniqueness is deliberately NOT persisted here: the server applies committed spans verbatim and
            // never re-records them, so the merge's uniqueness handling (the only reader of the flag) never sees a
            // server-decoded op. Decoding restores the default (unique=true), correct for every EMF EReference. This
            // also keeps the on-disk version format — and its golden fixtures — unchanged.
        } else if (op instanceof SingleReferenceOperation s) {
            out.writeByte(OP_SINGLE_REF);
            writeStr(out, s.modelElementId().value());
            writeStr(out, s.featureName());
            out.writeBoolean(s.bidirectional());
            writeStr(out, s.oppositeFeature());
            writeStr(out, s.oldValue() == null ? null : s.oldValue().value());
            writeStr(out, s.newValue() == null ? null : s.newValue().value());
        } else if (op instanceof CreateDeleteOperation cd) {
            out.writeByte(OP_CREATE_DELETE);
            out.writeBoolean(cd.isDelete());
            out.writeInt(cd.elements().size());
            for (ModelElement e : cd.elements()) {
                writeElement(out, e);
            }
        } else if (op instanceof CompositeOperation c) {
            out.writeByte(OP_COMPOSITE);
            writeStr(out, c.modelElementId() == null ? null : c.modelElementId().value());
            out.writeInt(c.subOperations().size());
            for (AbstractOperation sub : c.subOperations()) {
                writeOperation(out, sub);
            }
        } else if (op instanceof MapOperation mp) {
            out.writeByte(OP_MAP);
            writeStr(out, mp.modelElementId().value());
            writeStr(out, mp.featureName());
            writeValue(out, mp.key());
            writeMapValue(out, mp.oldValue());
            writeMapValue(out, mp.newValue());
        } else if (op instanceof FeatureMapMoveOperation fm) { // subtype: must precede FeatureMapOperation
            out.writeByte(OP_FEATUREMAP_MOVE);
            writeStr(out, fm.modelElementId().value());
            writeStr(out, fm.featureName());
            writeFeatureMapEntry(out, fm.entry());
            out.writeInt(fm.oldIndex());
            out.writeInt(fm.newIndex());
        } else if (op instanceof FeatureMapOperation fm) {
            out.writeByte(OP_FEATUREMAP);
            writeStr(out, fm.modelElementId().value());
            writeStr(out, fm.featureName());
            out.writeBoolean(fm.isAdd());
            out.writeInt(fm.index());
            writeFeatureMapEntry(out, fm.entry());
        } else if (op instanceof MAttributeMoveOperation m) {
            out.writeByte(OP_MATTR_MOVE);
            writeStr(out, m.modelElementId().value());
            writeStr(out, m.featureName());
            writeValue(out, m.value());
            out.writeInt(m.oldIndex());
            out.writeInt(m.newIndex());
        } else if (op instanceof MultiAttributeOperation ma) {
            out.writeByte(OP_MULTI_ATTR);
            writeStr(out, ma.modelElementId().value());
            writeStr(out, ma.featureName());
            out.writeBoolean(ma.isAdd());
            out.writeInt(ma.index());
            out.writeInt(ma.values().size());
            for (Object value : ma.values()) {
                writeValue(out, value);
            }
            // Attribute uniqueness is deliberately NOT persisted here, exactly as reference uniqueness is not (above):
            // the server applies committed spans verbatim and never re-records them, so the merge — the only reader of
            // the flag — never sees a server-decoded op. Decoding restores the default (unique=false, a bag), and the
            // on-disk version format and its golden fixtures stay unchanged.
        } else if (op instanceof ReparentOperation rp) {
            // Both ends, both features and both indices. Nothing here is derivable from the rest: the pairing key
            // narrows to the child (see ReparentOperation), so a decoder that reconstructed the parents from
            // modelElementId() would rebuild a different operation than the one committed.
            out.writeByte(OP_REPARENT);
            writeStr(out, rp.child().value());
            writeStr(out, rp.oldParent().value());
            writeStr(out, rp.oldFeature());
            out.writeInt(rp.oldIndex());
            writeStr(out, rp.newParent().value());
            writeStr(out, rp.newFeature());
            out.writeInt(rp.newIndex());
        } else {
            throw new PersistenceException("unknown operation type for binary encoding: "
                    + op.getClass().getName(), null);
        }
    }

    private static AbstractOperation readOperation(DataInputStream in) throws IOException {
        return readOperation(in, true);
    }

    /**
     * Reads an operation, or walks past one (ADR 0017 phase 9).
     *
     * <p>The index pass walks the change package that sits in front of a snapshot and keeps none of it, and
     * measured, that is <b>199 bytes of garbage per operation</b> — on an import-shaped commit of 42,000
     * operations, 8 MB a resolve for a package nothing reads. Same arrangement as {@link #readElement}: one
     * traversal, with the construction at the end of each arm conditional.
     *
     * <p>Each arm therefore reads into locals first and constructs afterwards, which it mostly already did.
     * That is not stylistic: Java evaluates arguments left to right, so an arm that constructed inline could
     * not skip without a second description of its fields.
     */
    private static AbstractOperation readOperation(DataInputStream in, boolean keep) throws IOException {
        int tag = in.readByte();
        switch (tag) {
            case OP_ATTR: {
                String id = readStr(in, keep);
                String feature = readStr(in, keep);
                Object oldV = readValue(in, keep);
                Object newV = readValue(in, keep);
                return keep ? new AttributeOperation(id(id), feature, oldV, newV) : null;
            }
            case OP_MOVE: {
                String id = readStr(in, keep);
                String feature = readStr(in, keep);
                String value = readStr(in, keep);
                int oldIndex = in.readInt();
                int newIndex = in.readInt();
                return keep
                        ? new MReferenceMoveOperation(id(id), feature, id(value), oldIndex, newIndex) : null;
            }
            case OP_MULTI_REF: {
                String id = readStr(in, keep);
                String feature = readStr(in, keep);
                boolean bidi = in.readBoolean();
                String opposite = readStr(in, keep);
                boolean isAdd = in.readBoolean();
                int index = in.readInt();
                int n = in.readInt();
                List<ModelElementId> values = keep ? new ArrayList<>(n) : null;
                for (int i = 0; i < n; i++) {
                    String value = readStr(in, keep);
                    if (values != null) {
                        values.add(id(value));
                    }
                }
                return keep
                        ? new MultiReferenceOperation(id(id), feature, bidi, opposite, isAdd, index, values)
                        : null; // unique defaults true
            }
            case OP_SINGLE_REF: {
                String id = readStr(in, keep);
                String feature = readStr(in, keep);
                boolean bidi = in.readBoolean();
                String opposite = readStr(in, keep);
                String oldV = readStr(in, keep);
                String newV = readStr(in, keep);
                return keep
                        ? new SingleReferenceOperation(id(id), feature, bidi, opposite, id(oldV), id(newV))
                        : null;
            }
            case OP_CREATE_DELETE: {
                boolean isDelete = in.readBoolean();
                int n = in.readInt();
                List<ModelElement> elements = keep ? new ArrayList<>(n) : null;
                for (int i = 0; i < n; i++) {
                    ModelElement element = readElement(in, keep);
                    if (elements != null) {
                        elements.add(element);
                    }
                }
                return keep ? new CreateDeleteOperation(elements, isDelete) : null;
            }
            case OP_COMPOSITE: {
                String representative = readStr(in, keep);
                int n = in.readInt();
                List<AbstractOperation> subs = keep ? new ArrayList<>(n) : null;
                for (int i = 0; i < n; i++) {
                    AbstractOperation sub = readOperation(in, keep);
                    if (subs != null) {
                        subs.add(sub);
                    }
                }
                return keep ? new CompositeOperation(subs, id(representative)) : null;
            }
            case OP_MAP: {
                String id = readStr(in, keep);
                String feature = readStr(in, keep);
                Object key = readValue(in, keep);
                MapValue oldV = readMapValue(in, keep);
                MapValue newV = readMapValue(in, keep);
                return keep ? new MapOperation(id(id), feature, key, oldV, newV) : null;
            }
            case OP_FEATUREMAP: {
                String id = readStr(in, keep);
                String feature = readStr(in, keep);
                boolean isAdd = in.readBoolean();
                int index = in.readInt();
                FeatureMapEntry entry = readFeatureMapEntry(in, keep);
                return keep ? new FeatureMapOperation(id(id), feature, isAdd, index, entry) : null;
            }
            case OP_FEATUREMAP_MOVE: {
                String id = readStr(in, keep);
                String feature = readStr(in, keep);
                FeatureMapEntry entry = readFeatureMapEntry(in, keep);
                int oldIndex = in.readInt();
                int newIndex = in.readInt();
                return keep
                        ? new FeatureMapMoveOperation(id(id), feature, entry, oldIndex, newIndex) : null;
            }
            case OP_MATTR_MOVE: {
                String id = readStr(in, keep);
                String feature = readStr(in, keep);
                Object value = readValue(in, keep);
                int oldIndex = in.readInt();
                int newIndex = in.readInt();
                return keep
                        ? new MAttributeMoveOperation(id(id), feature, value, oldIndex, newIndex) : null;
            }
            case OP_MULTI_ATTR: {
                String id = readStr(in, keep);
                String feature = readStr(in, keep);
                boolean isAdd = in.readBoolean();
                int index = in.readInt();
                int n = in.readInt();
                List<Object> values = keep ? new ArrayList<>(n) : null;
                for (int i = 0; i < n; i++) {
                    Object value = readValue(in, keep);
                    if (values != null) {
                        values.add(value);
                    }
                }
                return keep ? new MultiAttributeOperation(id(id), feature, isAdd, index, values)
                        : null; // unique defaults false (a bag)
            }
            case OP_REPARENT: {
                String child = readStr(in, keep);
                String oldParent = readStr(in, keep);
                String oldFeature = readStr(in, keep);
                int oldIndex = in.readInt();
                String newParent = readStr(in, keep);
                String newFeature = readStr(in, keep);
                int newIndex = in.readInt();
                return keep ? new ReparentOperation(id(child), id(oldParent), oldFeature, oldIndex,
                        id(newParent), newFeature, newIndex) : null;
            }
            default:
                throw new PersistenceException("unknown operation tag in binary blob: " + tag, null);
        }
    }

    // ---- Project / ModelElement (for snapshots and create/delete) ------------

    /**
     * Writes a snapshot's project, copying unchanged elements' bytes forward where the project offers them.
     *
     * <p>Three things here are deliberate and each was a choice.
     *
     * <p><b>The count is taken by a first pass over the ids</b>, not by building a list of them. The format puts
     * the element count before the first element (fact 2 of ADR 0017 §2), so the count has to be known first —
     * and a {@code List<ModelElementId>} of half a million ids is tens of megabytes held for the length of the
     * write, on the one path whose whole purpose is not to hold the project. {@code elementIds()} is documented as
     * a snapshot, so iterating it twice sees the same set both times.
     *
     * <p><b>The copy-forward path is optional.</b> The codec probes for {@link ByteBackedProject} and falls back
     * to {@code writeElement} for any project that does not offer it, so an eager project encodes exactly as it
     * always did and correctness never depends on the fast path existing.
     *
     * <p><b>The generic path reads for reading.</b> {@code elementForReading} rather than {@code element},
     * because encoding a project is not editing one and a lazy project keeps whatever {@code element} hands out —
     * so encoding through it would make the library resident to write it, which is the cost being removed.
     */
    /**
     * <b>Counts what it encodes, to whatever counter is ambient</b> (S-09, T-14.45) — the encode side of
     * {@link #readProject(DataInputStream, ElementSpans, WorkCounter)}, and what lets an in-process share report
     * its wait.
     *
     * <p>Ambient rather than a parameter, which is the arrangement {@code writeVersion} states two methods up
     * for {@code CurrentPartitioning} and calls "the same arrangement the work counter has, and the reason
     * neither {@code sizeOf} nor {@code encodeTo} grew a parameter". So the counter arrives through
     * {@link CurrentWork} from whichever edge opened a scope — {@code InProcessServerConnection.share} — and
     * nothing between it and here carries a progress argument.
     *
     * <p><b>{@code expecting} is free here, unlike on the JSON side.</b> This writer has to count the elements
     * before it writes any, because the count goes in the header — so the denominator is a number already in
     * hand rather than a pre-walk added for the bar. {@code WireCodec.encodeProject} has no header and no
     * {@code size()}, which is why the share over HTTP is honestly indeterminate and this one is not: the same
     * operation reports better in process, because the format happens to demand the number anyway.
     *
     * <p>The stride and the flushed remainder are {@code readProject}'s, for its reasons: a call per element
     * would be a quarter of a million virtual calls to deliver what no display can draw, and a project of 1,500
     * elements must not report 1,000 and stop.
     *
     * <p><b>The sizing pass does not reach this with a counter.</b> {@code VersionCodec.sizeOf} runs this same
     * writer to measure the blob and silences the counter while it does, or an insert would report twice and the
     * bar would reach 200%. That suppression is stated there.
     */
    private static void writeProject(DataOutputStream out, Project project) throws IOException {
        WorkCounter counter = CurrentWork.current();
        Iterable<ModelElementId> ids = project.elementIds();
        int count = 0;
        for (ModelElementId ignored : ids) {
            count++;
        }
        out.writeInt(count);
        counter.expecting(count);
        ByteBackedProject backed = project instanceof ByteBackedProject ? (ByteBackedProject) project : null;
        int sinceReport = 0;
        for (ModelElementId id : ids) {
            if (backed != null && backed.unchangedFromBase(id)) {
                out.write(backed.bytes(), backed.baseOffsetOf(id), backed.baseLengthOf(id));
            } else {
                writeElement(out, project.elementForReading(id));
            }
            if (++sinceReport == ELEMENTS_PER_REPORT) {
                counter.worked(sinceReport);
                sinceReport = 0;
            }
        }
        if (sinceReport > 0) {
            counter.worked(sinceReport);
        }
    }

    private static Project readProject(DataInputStream in) throws IOException {
        return readProject(in, null);
    }

    /** {@link #readProject(DataInputStream, ElementSpans, WorkCounter)} with nothing counting. */
    private static Project readProject(DataInputStream in, ElementSpans spans) throws IOException {
        return readProject(in, spans, WorkCounter.NONE);
    }

    /**
     * How many elements are reported per {@link WorkCounter#worked} call (S-09, T-14.45).
     *
     * <p>A stride rather than a call per element, which the ask that commissioned this specified. The arithmetic
     * it comes from: S-09 measured 27.9 µs an element, so a thousand elements is about 28 ms of decoding and a
     * quarter-million-element project reports roughly 250 times over seven seconds — about 36 a second, which is
     * more often than anybody reads a number and seldom enough that the sink is never what the decode is waiting
     * for. One call per element would be a quarter of a million virtual calls to deliver the same information at
     * a rate no display can draw.
     *
     * <p>The remainder is reported too, from the end of the loop: a project of 1,500 elements must not report
     * 1,000 and stop, because the last thing a bar does is the thing a reader is watching for.
     */
    private static final int ELEMENTS_PER_REPORT = 1_000;

    /**
     * Reads a snapshot's project, or — when {@code spans} is given — walks it without building one.
     *
     * <p>The second mode is the index build, and the thing it must not do is exactly what the first does: adding
     * every element to a project is the 743 MB this work exists to remove, so an index built that way would have
     * measured its own problem.
     *
     * <p><b>{@code counter} is told the element count before the first element and the running total as the loop
     * goes</b> (S-09, T-14.45). The count is read from the blob here, which is why this is the only place the
     * denominator can honestly come from: it is a fact the format states, not an estimate anybody formed. Both
     * modes report, because both are the wait — the walk is what a lazy checkout pays and the build is what a
     * materialised one pays, and a caller that supplied a counter wants to know about whichever it asked for.
     */
    private static Project readProject(DataInputStream in, ElementSpans spans, WorkCounter counter)
            throws IOException {
        int n = in.readInt();
        counter.expecting(n);
        InMemoryProject project = spans == null ? new InMemoryProject() : null;
        int sinceReport = 0;
        for (int i = 0; i < n; i++) {
            if (project != null) {
                project.addElement(readElement(in, true));
            } else {
                // The span is all the index needs, and the id is not read at all: its hash comes from the
                // blob, at the offset recorded here. Before phase 9 this passed `element.id()`, which meant
                // one String and one ModelElementId per element for a number that is in the bytes already.
                int start = spans.position();
                readElement(in, false);
                spans.element(start, spans.position() - start);
            }
            if (++sinceReport == ELEMENTS_PER_REPORT) {
                counter.worked(sinceReport);
                sinceReport = 0;
            }
        }
        if (sinceReport > 0) {
            counter.worked(sinceReport);
        }
        return project;
    }

    private static void writeElement(DataOutputStream out, ModelElement e) throws IOException {
        writeStr(out, e.id().value());
        writeStr(out, e.type());
        Map<String, Object> attrs = e.attributes();
        out.writeInt(attrs.size());
        for (Map.Entry<String, Object> attr : attrs.entrySet()) {
            writeStr(out, attr.getKey());
            writeValue(out, attr.getValue());
        }
        Map<String, List<ModelElementId>> refs = e.allReferences();
        out.writeInt(refs.size());
        for (Map.Entry<String, List<ModelElementId>> ref : refs.entrySet()) {
            writeStr(out, ref.getKey());
            out.writeInt(ref.getValue().size());
            for (ModelElementId target : ref.getValue()) {
                writeStr(out, target.value());
            }
        }
        // Map-valued features (EMap): feature → (datatype key → value cell). Appended after the references
        // block; a mapless element writes a 0 count.
        Map<String, Map<Object, MapValue>> maps = e.allMaps();
        out.writeInt(maps.size());
        for (Map.Entry<String, Map<Object, MapValue>> mapFeature : maps.entrySet()) {
            writeStr(out, mapFeature.getKey());
            out.writeInt(mapFeature.getValue().size());
            for (Map.Entry<Object, MapValue> entry : mapFeature.getValue().entrySet()) {
                writeValue(out, entry.getKey());
                writeMapValue(out, entry.getValue());
            }
        }
        // Feature-map-valued features (FeatureMap): feature → ordered [ member-feature · cell ]. Appended after
        // the map block; a feature-mapless element writes a 0 count, so the block is additive like the map one.
        Map<String, List<FeatureMapEntry>> featureMaps = e.allFeatureMaps();
        out.writeInt(featureMaps.size());
        for (Map.Entry<String, List<FeatureMapEntry>> fmFeature : featureMaps.entrySet()) {
            writeStr(out, fmFeature.getKey());
            out.writeInt(fmFeature.getValue().size());
            for (FeatureMapEntry entry : fmFeature.getValue()) {
                writeFeatureMapEntry(out, entry);
            }
        }
        // Many-valued attributes: feature → ordered [ tagged value ]. Appended after the feature-map block; an
        // element with none writes a 0 count, additive like the map / feature-map blocks.
        Map<String, List<Object>> multiAttrs = e.allMultiAttributes();
        out.writeInt(multiAttrs.size());
        for (Map.Entry<String, List<Object>> maFeature : multiAttrs.entrySet()) {
            writeStr(out, maFeature.getKey());
            out.writeInt(maFeature.getValue().size());
            for (Object value : maFeature.getValue()) {
                writeValue(out, value);
            }
        }
    }

    /**
     * Reads one element from a stream positioned at its span — the production read behind
     * {@link BlobBackedProject}, and the reason fact 1 of ADR 0017 §2 matters.
     *
     * <p>It is the same {@link #readElement} a whole-blob decode uses, which is the point: an element's bytes
     * depend on nothing outside the element, so reading one in isolation is reading it, not approximating it.
     */
    static ModelElement readElementAt(DataInputStream in) throws IOException {
        return readElement(in);
    }

    private static ModelElement readElement(DataInputStream in) throws IOException {
        return readElement(in, true);
    }

    /**
     * Reads an element, or walks past one, on the same traversal (ADR 0017 phase 9).
     *
     * <p>Every {@code readInt} that frames a block, and the order of the five blocks, is read identically in
     * both modes — so the index pass and a decode cannot disagree about where an element ends. What {@code keep}
     * decides is only whether each leaf builds its value and whether the results are assembled, which is why
     * the assembly sites are guarded rather than the reads.
     *
     * <p>Returns {@code null} when {@code keep} is false. A caller that wants a span rather than an element
     * reads the stream position before and after; see {@link #readProject(DataInputStream, ElementSpans)}.
     */
    private static ModelElement readElement(DataInputStream in, boolean keep) throws IOException {
        String idValue = readStr(in, keep);
        String type = readStr(in, keep);
        ModelElement e = keep ? ModelElement.create(id(idValue), type) : null;
        int attrCount = in.readInt();
        for (int i = 0; i < attrCount; i++) {
            String key = readStr(in, keep);
            Object value = readValue(in, keep);
            if (e != null) {
                e.setAttribute(key, value);
            }
        }
        int refCount = in.readInt();
        for (int i = 0; i < refCount; i++) {
            String feature = readStr(in, keep);
            int n = in.readInt();
            List<ModelElementId> targets = e == null ? null : e.references(feature);
            for (int j = 0; j < n; j++) {
                String target = readStr(in, keep);
                if (targets != null) {
                    targets.add(id(target));
                }
            }
        }
        int mapCount = in.readInt();
        for (int i = 0; i < mapCount; i++) {
            String feature = readStr(in, keep);
            int n = in.readInt();
            Map<Object, MapValue> map = e == null ? null : e.mapValues(feature);
            for (int j = 0; j < n; j++) {
                Object key = readValue(in, keep);
                MapValue value = readMapValue(in, keep);
                if (map != null) {
                    map.put(key, value);
                }
            }
        }
        int fmCount = in.readInt();
        for (int i = 0; i < fmCount; i++) {
            String feature = readStr(in, keep);
            int n = in.readInt();
            List<FeatureMapEntry> list = e == null ? null : e.featureMap(feature);
            for (int j = 0; j < n; j++) {
                FeatureMapEntry entry = readFeatureMapEntry(in, keep);
                if (list != null) {
                    list.add(entry);
                }
            }
        }
        int maCount = in.readInt();
        for (int i = 0; i < maCount; i++) {
            String feature = readStr(in, keep);
            int n = in.readInt();
            List<Object> values = e == null ? null : e.attributeValues(feature);
            for (int j = 0; j < n; j++) {
                Object value = readValue(in, keep);
                if (values != null) {
                    values.add(value);
                }
            }
        }
        return e;
    }

    /** A feature-map entry: its member-feature name, then the value cell (always present). */
    private static void writeFeatureMapEntry(DataOutputStream out, FeatureMapEntry entry) throws IOException {
        writeStr(out, entry.feature());
        writeMapValue(out, entry.value());
    }

    private static FeatureMapEntry readFeatureMapEntry(DataInputStream in) throws IOException {
        return readFeatureMapEntry(in, true);
    }

    private static FeatureMapEntry readFeatureMapEntry(DataInputStream in, boolean keep) throws IOException {
        String feature = readStr(in, keep);
        MapValue value = readMapValue(in, keep);
        return keep ? new FeatureMapEntry(feature, value) : null;
    }

    /** A map-entry value cell: a present-flag, then a reference id or a tagged datatype value. */
    private static void writeMapValue(DataOutputStream out, MapValue v) throws IOException {
        out.writeBoolean(v != null); // present-flag: null cell ⇒ key absent (an operation's old/new)
        if (v == null) {
            return;
        }
        out.writeBoolean(v.isReference());
        if (v.isReference()) {
            writeStr(out, v.reference().value());
        } else {
            writeValue(out, v.datatype());
        }
    }

    private static MapValue readMapValue(DataInputStream in) throws IOException {
        return readMapValue(in, true);
    }

    private static MapValue readMapValue(DataInputStream in, boolean keep) throws IOException {
        if (!in.readBoolean()) {
            return null;
        }
        if (in.readBoolean()) {
            String ref = readStr(in, keep);
            return keep ? MapValue.ref(id(ref)) : null;
        }
        Object datatype = readValue(in, keep);
        return keep ? MapValue.datatype(datatype) : null;
    }

    // ---- primitives ----------------------------------------------------------

    /** Writes a nullable string as a present-flag then the UTF bytes. */
    private static void writeStr(DataOutputStream out, String s) throws IOException {
        out.writeBoolean(s != null);
        if (s != null) {
            out.writeUTF(s);
        }
    }

    private static String readStr(DataInputStream in) throws IOException {
        return readStr(in, true);
    }

    /**
     * Reads a nullable string, or — when {@code keep} is false — advances past it without building one.
     *
     * <p><b>This is the one parameter that makes the index pass cheap, and it is a parameter rather than a
     * second reader on purpose</b> (ADR 0017 phase 9). Phase 1 found element spans by decoding every element
     * with the real readers and dropping the result, so that there would be one answer to "what are these
     * bytes?" rather than two. That was right about duplication and wrong about cost: measured, the index pass
     * allocated <em>1.02×</em> what the full decode it replaced allocated, so the lazy resolve moved the peak
     * and left the rate exactly where it was.
     *
     * <p>Threading {@code keep} through the leaves keeps the property phase 1 wanted. There is still one
     * traversal — one description of the field order, the counts and the framing — and the only thing that
     * varies is whether a leaf materialises its value or skips its bytes. A skipping *reader* would have been a
     * second traversal and could drift; a skipping *leaf* cannot, because it is on the same walk.
     *
     * <p>The skip reads {@code readUTF}'s own two-byte length and jumps that many bytes, which is exactly what
     * {@code readUTF} consumes. {@code TheIndexPassSkipsWhatItDoesNotKeepTest} holds the two against each other
     * over every string shape, because "exactly" is the whole of the claim: one byte out and every span after
     * it is wrong.
     */
    private static String readStr(DataInputStream in, boolean keep) throws IOException {
        if (!in.readBoolean()) {
            return null;
        }
        if (keep) {
            return in.readUTF();
        }
        skipFully(in, in.readUnsignedShort());
        return null;
    }

    /**
     * Skips {@code n} bytes, or refuses: a short skip is the one way this walk could go wrong quietly.
     *
     * <p>A read that falls short throws. A <em>skip</em> that falls short simply leaves the stream somewhere
     * else, and then every span after it is measured from the wrong place — an index that describes byte ranges
     * which decode to something, for a lazy project to serve as the wrong element.
     *
     * <p><b>Declared as unreachable rather than claimed as tested.</b> Two things make it so today, and neither
     * is a property of this method: the body is always a {@code ByteArrayInputStream}, whose {@code skip} is
     * exact within its bounds, and a blob whose body is shorter than its header says has already been refused
     * by the {@code FORMAT_2} trailer checksum before the walk starts. A falsification mutant replacing this
     * with a bare {@code skipBytes} therefore stays green, and that is the honest state of it: this is an
     * assertion about an invariant held elsewhere, not a recovery path. If either of those two things changes,
     * this is what turns a silent wrong answer into a refusal.
     */
    private static void skipFully(DataInputStream in, int n) throws IOException {
        int skipped = in.skipBytes(n);
        if (skipped != n) {
            throw new java.io.EOFException("blob ends " + (n - skipped)
                    + " bytes into a value the index pass was skipping");
        }
    }

    private static void writeInstant(DataOutputStream out, Instant t) throws IOException {
        out.writeBoolean(t != null);
        if (t != null) {
            out.writeLong(t.getEpochSecond());
            out.writeInt(t.getNano());
        }
    }

    private static Instant readInstant(DataInputStream in) throws IOException {
        return in.readBoolean() ? Instant.ofEpochSecond(in.readLong(), in.readInt()) : null;
    }

    /** Writes an attribute value with a type tag; JDK-stable types are explicit, the rest escape to Java. */
    private static void writeValue(DataOutputStream out, Object v) throws IOException {
        if (v == null) {
            out.writeByte(V_NULL);
        } else if (v instanceof String s) {
            writeStringValue(out, s);
        } else if (v instanceof Boolean b) {
            out.writeByte(V_BOOL);
            out.writeBoolean(b);
        } else if (v instanceof Integer i) {
            out.writeByte(V_INT);
            out.writeInt(i);
        } else if (v instanceof Long l) {
            out.writeByte(V_LONG);
            out.writeLong(l);
        } else if (v instanceof Double d) {
            out.writeByte(V_DOUBLE);
            out.writeDouble(d);
        } else if (v instanceof Float f) {
            out.writeByte(V_FLOAT);
            out.writeFloat(f);
        } else if (v instanceof Short sh) {
            out.writeByte(V_SHORT);
            out.writeShort(sh);
        } else if (v instanceof Byte by) {
            out.writeByte(V_BYTE);
            out.writeByte(by);
        } else if (v instanceof Character c) {
            out.writeByte(V_CHAR);
            out.writeChar(c);
        } else if (v instanceof ModelElementId ref) {
            out.writeByte(V_REF); // an EObject map key: carried as its element id, like a reference cell
            writeStr(out, ref.value());
        } else {
            out.writeByte(V_JAVA);
            byte[] blob = javaEncode(v);
            out.writeInt(blob.length);
            out.write(blob);
        }
    }

    /**
     * Writes a string attribute value as {@code V_STRING} when {@code writeUTF} can hold it, else as
     * {@code V_LONG_STRING}.
     *
     * <p>A string of at most 21,845 chars always fits, since modified UTF-8 spends at most three bytes a char, so
     * only longer strings pay for counting their bytes.
     */
    private static void writeStringValue(DataOutputStream out, String s) throws IOException {
        if (s.length() <= MAX_UTF_BYTES / 3) {
            out.writeByte(V_STRING);
            out.writeUTF(s);
            return;
        }
        int length = ModifiedUtf8.lengthOf(s);
        if (length <= MAX_UTF_BYTES) {
            out.writeByte(V_STRING);
            out.writeUTF(s);
            return;
        }
        out.writeByte(V_LONG_STRING);
        out.writeInt(length);
        ModifiedUtf8.write(out, s);
    }

    private static Object readValue(DataInputStream in) throws IOException {
        return readValue(in, true);
    }

    /**
     * Reads a tagged value, or walks it without materialising one.
     *
     * <p>The primitive arms read their bytes either way — reading an {@code int} into a local allocates nothing,
     * and reading it is the same arithmetic as skipping four bytes with one fewer place to get wrong. Only the
     * arms that would build something (a string, a boxed primitive, an id, a Java-serialized graph) are
     * conditional.
     */
    private static Object readValue(DataInputStream in, boolean keep) throws IOException {
        int tag = in.readByte();
        switch (tag) {
            case V_NULL: return null;
            case V_STRING: {
                if (keep) {
                    return in.readUTF();
                }
                skipFully(in, in.readUnsignedShort());
                return null;
            }
            case V_BOOL: { boolean v = in.readBoolean(); return keep ? v : null; }
            case V_INT: { int v = in.readInt(); return keep ? v : null; }
            case V_LONG: { long v = in.readLong(); return keep ? v : null; }
            case V_DOUBLE: { double v = in.readDouble(); return keep ? v : null; }
            case V_FLOAT: { float v = in.readFloat(); return keep ? v : null; }
            case V_SHORT: { short v = in.readShort(); return keep ? v : null; }
            case V_BYTE: { byte v = in.readByte(); return keep ? v : null; }
            case V_CHAR: { char v = in.readChar(); return keep ? v : null; }
            case V_REF: { String v = readStr(in, keep); return keep ? id(v) : null; }
            case V_LONG_STRING: {
                int length = in.readInt();
                if (length < 0) {
                    throw new PersistenceException("negative string length in binary blob: " + length, null);
                }
                if (!keep) {
                    skipFully(in, length);
                    return null;
                }
                byte[] bytes = new byte[length];
                in.readFully(bytes);
                return ModifiedUtf8.decode(bytes, 0, length);
            }
            case V_JAVA: {
                int length = in.readInt();
                if (!keep) {
                    skipFully(in, length); // and so an escaped value is never deserialized to be skipped
                    return null;
                }
                byte[] blob = new byte[length];
                in.readFully(blob);
                return javaDecode(blob);
            }
            default:
                throw new PersistenceException("unknown value tag in binary blob: " + tag, null);
        }
    }

    private static byte[] javaEncode(Object v) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream oos = new ObjectOutputStream(bytes)) {
            oos.writeObject(v);
        }
        return bytes.toByteArray();
    }

    private static Object javaDecode(byte[] blob) throws IOException {
        try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(blob))) {
            return ois.readObject();
        } catch (ClassNotFoundException e) {
            throw new PersistenceException("decode escaped attribute value", e);
        }
    }

    private static VersionId versionId(String s) {
        return s == null ? null : VersionId.of(s);
    }

    private static ModelElementId id(String s) {
        return s == null ? null : ModelElementId.fromString(s);
    }
}
