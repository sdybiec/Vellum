package com.humanfactor.emf.repository.server.codec;

/**
 * Reads one {@code DataOutput.writeUTF} string straight out of a byte array.
 *
 * <p>Exists for {@link SnapshotIndex}, which verifies a candidate element by comparing the id written at an
 * offset against the id asked for. Going through a {@code DataInputStream} over a {@code ByteArrayInputStream}
 * would do the same thing and allocate two streams per lookup, on the hottest path a lazy project has.
 *
 * <p><b>This is a second reader of one small piece of the format, and that is a risk this codec elsewhere
 * refuses.</b> It is taken here because the piece is a JDK format rather than ours — {@code writeUTF}'s encoding
 * is specified by {@code DataInput} and cannot drift with this file — and because
 * {@code SnapshotIndexTest.the_id_read_from_the_blob_is_the_id_the_stream_reads} holds this against
 * {@code DataInputStream.readUTF} over the same bytes for every string shape it can build, including the three
 * cases that are the whole reason modified UTF-8 is not UTF-8: a NUL, a character above the BMP, and a
 * three-byte character.
 */
final class ModifiedUtf8 {

    private ModifiedUtf8() {
    }

    /**
     * The number of bytes {@code writeUTF} would write for {@code s}, without its two-byte length.
     *
     * <p>{@code DataOutputStream.writeUTF}'s own rule: one byte for U+0001 to U+007F, two for NUL and U+0080 to
     * U+07FF, three for the rest, each surrogate counted on its own. A {@code long}, so a string too long even
     * for an {@code int} is refused rather than wrapped.
     */
    static int lengthOf(String s) {
        long length = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x0001 && c <= 0x007F) {
                length += 1;
            } else if (c <= 0x07FF) {
                length += 2;
            } else {
                length += 3;
            }
        }
        if (length > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("string of " + s.length() + " chars is too long to encode");
        }
        return (int) length;
    }

    /**
     * Writes {@code s} as modified UTF-8 with no length prefix: the bytes {@code writeUTF} writes after its
     * length, for a string of any length. {@link #decode} reads them back.
     */
    static void write(java.io.DataOutput out, String s) throws java.io.IOException {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x0001 && c <= 0x007F) {
                out.write(c);
            } else if (c <= 0x07FF) {
                out.write(0xC0 | ((c >> 6) & 0x1F));
                out.write(0x80 | (c & 0x3F));
            } else {
                out.write(0xE0 | ((c >> 12) & 0x0F));
                out.write(0x80 | ((c >> 6) & 0x3F));
                out.write(0x80 | (c & 0x3F));
            }
        }
    }

    /** Decodes {@code length} bytes of modified UTF-8 starting at {@code from}. */
    static String decode(byte[] bytes, int from, int length) {
        char[] out = new char[length];
        int written = 0;
        int at = from;
        int end = from + length;
        while (at < end) {
            int first = bytes[at] & 0xFF;
            if (first < 0x80) {
                out[written++] = (char) first;
                at++;
            } else if ((first & 0xE0) == 0xC0) {
                if (at + 1 >= end) {
                    throw new IllegalStateException("truncated two-byte sequence at " + at);
                }
                out[written++] = (char) (((first & 0x1F) << 6) | (bytes[at + 1] & 0x3F));
                at += 2;
            } else if ((first & 0xF0) == 0xE0) {
                if (at + 2 >= end) {
                    throw new IllegalStateException("truncated three-byte sequence at " + at);
                }
                out[written++] = (char) (((first & 0x0F) << 12)
                        | ((bytes[at + 1] & 0x3F) << 6)
                        | (bytes[at + 2] & 0x3F));
                at += 3;
            } else {
                // Modified UTF-8 has no four-byte form: a supplementary character is written as two three-byte
                // surrogates, which the branch above already handles. Anything here is not writeUTF's output.
                throw new IllegalStateException(
                        "byte " + Integer.toHexString(first) + " at " + at + " is not modified UTF-8");
            }
        }
        return new String(out, 0, written);
    }

    /**
     * The {@code String.hashCode()} of {@code length} bytes of modified UTF-8, without building the String
     * (ADR 0017 phase 9).
     *
     * <p>The index build needs one number per element — the hash its sorted lookup is keyed by — and used to
     * get it by decoding the id into a {@code String} and asking. Per element that is a {@code char[]}, a
     * {@code String} and a {@code ModelElementId} for an {@code int}.
     *
     * <p><b>The ASCII arm is not an approximation.</b> Modified UTF-8 encodes every character below 0x80 as
     * itself, so for such bytes the decoded chars <em>are</em> the bytes and Java's
     * {@code h = 31 * h + c} over them is the same arithmetic over the same values. Element ids in practice are
     * ASCII, so this is the arm that runs. Anything else falls back to {@link #decode} and asks the String —
     * slower, allocating, and sharing the one decoder rather than growing a second.
     *
     * <p>{@code SnapshotIndexTest} holds this against {@code decode(...).hashCode()} over every string shape it
     * builds, the non-ASCII ones included, because the only thing that matters about a hash function here is
     * that it is <em>the same</em> hash function.
     */
    static int hashOf(byte[] bytes, int from, int length) {
        int end = from + length;
        int hash = 0;
        for (int at = from; at < end; at++) {
            int b = bytes[at] & 0xFF;
            if (b >= 0x80) {
                return decode(bytes, from, length).hashCode();
            }
            hash = 31 * hash + b;
        }
        return hash;
    }
}
