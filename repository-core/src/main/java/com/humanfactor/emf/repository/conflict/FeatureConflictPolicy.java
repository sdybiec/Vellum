package com.humanfactor.emf.repository.conflict;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Per-feature conflict semantics consulted by {@link FineGrainedConflictStrategy} (spec §8.3, §8.5).
 *
 * <p>The default fine-grained tables assume every multi-valued reference is <em>ordered</em> and impose no
 * uniqueness constraint. Real metamodels are more specific: some list features are unordered (element order
 * carries no meaning), and some keyed containment features must not hold two elements sharing a key. This
 * policy lets a developer declare those per-feature facts without rewriting the strategy — the strategy
 * consults it to <em>relax</em> ordering conflicts and to <em>raise</em> keyed-uniqueness conflicts.
 *
 * <p>Lookups are by feature name — the identifier an operation already carries ({@code FeatureOperation.featureName()}).
 * {@link #defaults()} declares nothing, so the strategy behaves exactly as the shipped default. A production
 * policy can be hand-built with {@link #builder()} or derived from the metamodel ({@code EReference.isOrdered()} /
 * {@code isUnique()} / an {@code EAnnotation}) — that derivation is intentionally out of scope here so the policy
 * stays a plain, metamodel-agnostic value.
 *
 * <p><b>Correctness note (spec §8.2).</b> Declaring a feature <em>keyed</em> only ever <em>raises</em> severity, so
 * it is always safe. Declaring a feature <em>unordered</em> <em>lowers</em> severity, which is safe only when the
 * feature's order is genuinely insignificant — the developer asserting {@code unordered(f)} takes responsibility
 * that reordering {@code f} is semantically a no-op.
 */
public interface FeatureConflictPolicy {

    /**
     * Whether the order of elements in {@code feature}'s list is semantically significant. When {@code false},
     * two edits that differ only in resulting order do not conflict. Default {@code true} — the conservative
     * assumption, so an unknown feature never has an ordering conflict silently dropped.
     */
    boolean isOrdered(String feature);

    /**
     * The attribute whose value must be unique among elements added to {@code feature}, if the feature is keyed.
     * When present, concurrently adding two <em>different</em> elements that share a key value is a hard conflict.
     * Two elements whose key is <em>unset</em> do not share one: neither user has chosen a key yet.
     * Empty (the default) means no uniqueness constraint.
     */
    Optional<String> uniqueKey(String feature);

    /** The neutral policy: every feature ordered, none keyed — reproduces the shipped default behavior exactly. */
    static FeatureConflictPolicy defaults() {
        return builder().build();
    }

    static Builder builder() {
        return new Builder();
    }

    /** Declarative builder for an in-memory policy keyed by feature name. */
    final class Builder {
        private final Map<String, Boolean> ordered = new HashMap<>();
        private final Map<String, String> keys = new HashMap<>();

        /** Declares {@code feature}'s element order insignificant — relaxes its ordering conflicts to none. */
        public Builder unordered(String feature) {
            ordered.put(feature, false);
            return this;
        }

        /** Declares {@code feature} ordered (the default; provided for explicitness). */
        public Builder ordered(String feature) {
            ordered.put(feature, true);
            return this;
        }

        /** Declares {@code feature} keyed by {@code keyAttribute} — added elements must not share a key value. */
        public Builder keyedBy(String feature, String keyAttribute) {
            keys.put(feature, keyAttribute);
            return this;
        }

        public FeatureConflictPolicy build() {
            Map<String, Boolean> orderedByFeature = Map.copyOf(ordered);
            Map<String, String> keyByFeature = Map.copyOf(keys);
            return new FeatureConflictPolicy() {
                @Override
                public boolean isOrdered(String feature) {
                    return orderedByFeature.getOrDefault(feature, true);
                }

                @Override
                public Optional<String> uniqueKey(String feature) {
                    return Optional.ofNullable(keyByFeature.get(feature));
                }
            };
        }
    }
}
