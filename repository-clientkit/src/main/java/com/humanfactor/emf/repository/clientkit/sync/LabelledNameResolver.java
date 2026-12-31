package com.humanfactor.emf.repository.clientkit.sync;

import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.ModelElementId;
import com.humanfactor.emf.repository.model.TypeNames;
import java.util.function.Supplier;

/**
 * The labelling half of {@link NameResolver#forProject} and {@link NameResolver#withCapturedElements}: the installed
 * {@link ElementLabeller} when it has an answer, the metamodel-agnostic form when it has none or fails. Package-private,
 * so the published surface stays the interface and its two factories.
 */
abstract class LabelledNameResolver implements NameResolver {

    private final ElementLabeller labeller;

    LabelledNameResolver(ElementLabeller labeller) {
        this.labeller = labeller;
    }

    /** The labeller's text for {@code element}, else {@code type name}. */
    String text(ModelElement element) {
        String text = ask(() -> labeller.text(element));
        return text != null && !text.isBlank() ? text : display(element);
    }

    /** The labeller's image for {@code element}, or {@code null}. */
    Object image(ModelElement element) {
        return ask(() -> labeller.image(element));
    }

    @Override
    public String featureName(String type, String feature) {
        String name = type == null || feature == null ? null : ask(() -> labeller.featureName(type, feature));
        return name != null && !name.isBlank() ? name : feature;
    }

    @Override
    public String valueText(String type, String feature, Object value) {
        return type == null || feature == null || value == null
                ? null : ask(() -> labeller.valueText(type, feature, value));
    }

    /** A labeller that throws has no opinion: a label must never break a tree. */
    private <T> T ask(Supplier<T> question) {
        if (labeller == null) {
            return null;
        }
        try {
            return question.get();
        } catch (RuntimeException failed) {
            return null;
        }
    }

    /** "{@code type name}" — an element's type plus its name attribute (or a short id when it has no name). */
    static String display(ModelElement element) {
        Object name = element.getAttribute("name");
        String base = name != null && !name.toString().isBlank() ? name.toString() : shortId(element.id());
        return TypeNames.simple(element.type()) + " " + base;
    }

    static String shortId(ModelElementId id) {
        String value = id.value();
        return value.length() > 12 ? value.substring(0, 8) + "…" : value;
    }
}
