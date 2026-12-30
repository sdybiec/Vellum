package com.humanfactor.emf.repository.model;

/**
 * What each reference of a metamodel is, as a merge of three versions needs to know it
 * ({@link com.humanfactor.emf.repository.merge.Merger#withStructure}). A live EMF model answers from its {@code EClass}, and a
 * project's conformance schema for a plain project.
 */
public interface StructureFacts {

    /** What a reference is. */
    enum Role {
        /** Contains at most one element. */
        CONTAINS_ONE,
        /** Contains a list of elements. */
        CONTAINS_MANY,
        /** Refers to at most one element. */
        ONE,
        /** As {@link #ONE}, and no two elements refer to the same one: this end of a pair that is single at both ends. */
        ONE_EXCLUSIVE,
        /** Refers to a list of elements. */
        MANY,
        /** The end of a pair that follows from the other end, {@link StructureFacts#opposite}. */
        FOLLOWS,
        /** Something a merge of versions has no rule for: a pair that is its own opposite, or an unknown reference. */
        UNSUPPORTED
    }

    /** Nothing known: what a plain project says without a schema. */
    StructureFacts NONE = new StructureFacts() {
        @Override
        public Role role(String type, String feature) {
            return Role.UNSUPPORTED;
        }

        @Override
        public String opposite(String type, String feature) {
            return null;
        }

        @Override
        public boolean followsAlone(String type, String feature) {
            return false;
        }

        @Override
        public boolean containsInMap(String type, String feature) {
            return true;
        }
    };

    /** The role of a reference; {@link Role#UNSUPPORTED} for anything else, an attribute included. */
    Role role(String type, String feature);

    /** The feature at the other end of a pair, or {@code null}. */
    String opposite(String type, String feature);

    /** Whether a {@link Role#FOLLOWS} end holds at most one element. */
    boolean followsAlone(String type, String feature);

    /** Whether a map or feature map holds elements as its contents, which a merge of versions has no rule for. */
    boolean containsInMap(String type, String feature);

    /**
     * The role of one end of a pair. Of a list and a single reference the list follows; of two alike, the end that sorts
     * last. {@code end} and {@code otherEnd} name the ends the same from either side, as {@code Class.feature}.
     */
    static Role ofPair(boolean many, boolean otherMany, String end, String otherEnd) {
        int order = end.compareTo(otherEnd);
        if (order == 0) {
            return Role.UNSUPPORTED;
        }
        if (many != otherMany) {
            return many ? Role.FOLLOWS : Role.ONE;
        }
        return order > 0 ? Role.FOLLOWS : many ? Role.MANY : Role.ONE_EXCLUSIVE;
    }
}
