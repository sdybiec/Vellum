package com.humanfactor.emf.repository.clientkit.emf;

import com.humanfactor.emf.repository.clientkit.sync.ElementLabeller;
import com.humanfactor.emf.repository.model.ModelElement;
import com.humanfactor.emf.repository.model.TypeNames;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.MissingResourceException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.eclipse.emf.common.notify.AdapterFactory;
import org.eclipse.emf.common.util.Enumerator;
import org.eclipse.emf.ecore.EAttribute;
import org.eclipse.emf.ecore.EClass;
import org.eclipse.emf.ecore.EEnum;
import org.eclipse.emf.ecore.EObject;
import org.eclipse.emf.ecore.EPackage;
import org.eclipse.emf.ecore.EStructuralFeature;
import org.eclipse.emf.ecore.util.EcoreUtil;
import org.eclipse.emf.ecore.util.FeatureMapUtil;
import org.eclipse.emf.edit.provider.IItemLabelProvider;
import org.eclipse.emf.edit.provider.IItemPropertyDescriptor;
import org.eclipse.emf.edit.provider.IItemPropertySource;
import org.eclipse.emf.edit.provider.ItemProviderAdapter;

/**
 * The change trees' {@link ElementLabeller} for EMF models: an element's text and image, a feature's display name and a
 * value's text, each asked of the EMF.Edit item providers, so the Commit dialog names things the way the model's editor
 * does. "Book A Study of Fairy Tales" instead of "Book b0", "Birth Year" instead of {@code birthYear}.
 *
 * <p><b>It labels a temporary object, never the user's model.</b> For each element it creates an object of the
 * element's class and copies the element's attribute values onto it, then asks the item provider about that object.
 * The same path serves an element in a live model, in a copy, captured by a delete, arriving in an update, or in a
 * historical diff, so all of them read alike. It also leaves the live model alone: no adapter is added to a user's
 * object, and nothing here has to run on the thread that owns it.
 *
 * <p>What that costs: references are not copied, so a provider that builds its text from a reference, rather than from
 * an attribute as the generated and reflective providers do, falls back to its class name and attributes. And an
 * element whose class is abstract, or that no registered metamodel declares, gets no answer, which leaves the
 * resolver's own {@code type name}.
 *
 * <p>Feature names come from the property descriptor when the class has one for the feature. A containment has none,
 * so they come next from the provider's own {@code _UI_<Class>_<feature>_feature} string (a generated, localized name),
 * and otherwise from the feature's name split at its capitals, which is what EMF's reflective providers show.
 *
 * <p>Pass the same adapter factory an editor uses, generated providers first through the registry and the reflective
 * ones last, so a model with generated {@code .edit} code is labelled by it.
 */
public final class ItemProviderLabeller implements ElementLabeller {

    private final AdapterFactory adapterFactory;
    private final Supplier<? extends Collection<EPackage>> metamodels;
    private final Map<String, Optional<EClass>> classes = new ConcurrentHashMap<>();
    private final Map<String, Optional<String>> featureNames = new ConcurrentHashMap<>();
    private final Map<EClass, EObject> prototypes = new ConcurrentHashMap<>();

    /**
     * @param adapterFactory the item-provider factory to ask, an editor's
     * @param metamodels     the metamodels whose classes elements may be of, asked again on a miss, so a metamodel
     *                       registered later is found
     */
    public ItemProviderLabeller(AdapterFactory adapterFactory, Supplier<? extends Collection<EPackage>> metamodels) {
        this.adapterFactory = Objects.requireNonNull(adapterFactory, "adapterFactory");
        this.metamodels = Objects.requireNonNull(metamodels, "metamodels");
    }

    /** Over a fixed list of metamodels. */
    public ItemProviderLabeller(AdapterFactory adapterFactory, List<EPackage> metamodels) {
        this(adapterFactory, () -> metamodels);
    }

    @Override
    public String text(ModelElement element) {
        EObject object = standIn(element);
        IItemLabelProvider labels = object == null ? null
                : (IItemLabelProvider) adapterFactory.adapt(object, IItemLabelProvider.class);
        return labels == null ? null : labels.getText(object);
    }

    @Override
    public Object image(ModelElement element) {
        EObject object = standIn(element);
        IItemLabelProvider labels = object == null ? null
                : (IItemLabelProvider) adapterFactory.adapt(object, IItemLabelProvider.class);
        return labels == null ? null : labels.getImage(object);
    }

    @Override
    public String featureName(String type, String feature) {
        return featureNames.computeIfAbsent(type + '\u0000' + feature,
                key -> Optional.ofNullable(findFeatureName(type, feature))).orElse(null);
    }

    @Override
    public String valueText(String type, String feature, Object value) {
        EClass eClass = eClassOf(type);
        if (eClass == null || !(eClass.getEStructuralFeature(feature) instanceof EAttribute attribute)) {
            return null;
        }
        if (value instanceof String && !(attribute.getEType() instanceof EEnum)) {
            return null; // the renderer quotes strings; an enumeration is stored as its literal's name, a string too
        }
        Object emf = EmfEnums.toEmf(attribute, value);
        IItemPropertyDescriptor descriptor = descriptorFor(eClass, attribute);
        if (descriptor != null) {
            EObject prototype = prototype(eClass);
            String text = descriptor.getLabelProvider(prototype).getText(emf);
            if (text != null && !text.isBlank()) {
                return text;
            }
        }
        return attribute.getEType() instanceof EEnum && emf instanceof Enumerator literal ? literal.getName() : null;
    }

    // --- the stand-in object -------------------------------------------------------------------------------------

    /** An object of {@code element}'s class carrying its attribute values, or {@code null} when there can be none. */
    @SuppressWarnings("unchecked")
    private EObject standIn(ModelElement element) {
        EClass eClass = eClassOf(element.type());
        if (eClass == null || eClass.isAbstract() || eClass.isInterface()) {
            return null;
        }
        EObject object = EcoreUtil.create(eClass);
        for (Map.Entry<String, Object> attribute : element.attributes().entrySet()) {
            EStructuralFeature feature = eClass.getEStructuralFeature(attribute.getKey());
            if (feature instanceof EAttribute && !feature.isMany() && !FeatureMapUtil.isFeatureMap(feature)) {
                try {
                    object.eSet(feature, EmfEnums.toEmf(feature, attribute.getValue()));
                } catch (RuntimeException unsettable) {
                    // a value this class no longer accepts; the label is made from the rest
                }
            }
        }
        for (Map.Entry<String, List<Object>> values : element.allMultiAttributes().entrySet()) {
            EStructuralFeature feature = eClass.getEStructuralFeature(values.getKey());
            if (feature instanceof EAttribute && feature.isMany()) {
                try {
                    List<Object> list = (List<Object>) object.eGet(feature);
                    for (Object value : values.getValue()) {
                        list.add(EmfEnums.toEmf(feature, value));
                    }
                } catch (RuntimeException unsettable) {
                    // as above
                }
            }
        }
        return object;
    }

    /**
     * The class named {@code type}: of the metamodel a qualified name says, and for a plain one of the first that declares
     * it unambiguously. {@code null} when there is none.
     */
    private EClass eClassOf(String type) {
        if (type == null) {
            return null;
        }
        Optional<EClass> known = classes.get(type);
        if (known != null && known.isPresent()) {
            return known.get();
        }
        String qualifiedBy = TypeNames.metamodelOf(type); // a class of a further metamodel of the project's
        for (EPackage metamodel : metamodels.get()) {
            try {
                EClass found = qualifiedBy == null ? EmfTypes.resolve(null, metamodel, type)
                        : EmfTypeNames.of(List.of(), List.of(metamodel)).qualifiedClass(type);
                if (found != null) {
                    classes.put(type, Optional.of(found));
                    return found;
                }
            } catch (IllegalArgumentException ambiguousWithinThisMetamodel) {
                // skipped, as StructuredEmfProject routes it
            }
        }
        return null; // not cached: a metamodel registered later may declare it
    }

    /** One featureless object per concrete class, to ask descriptors with; {@code null} for an abstract class. */
    private EObject prototype(EClass eClass) {
        if (eClass.isAbstract() || eClass.isInterface()) {
            return null;
        }
        return prototypes.computeIfAbsent(eClass, EcoreUtil::create);
    }

    // --- feature names -------------------------------------------------------------------------------------------

    private String findFeatureName(String type, String feature) {
        EClass eClass = eClassOf(type);
        EStructuralFeature eFeature = eClass == null ? null : eClass.getEStructuralFeature(feature);
        if (eFeature == null) {
            return null;
        }
        IItemPropertyDescriptor descriptor = descriptorFor(eClass, eFeature);
        EObject prototype = prototype(eClass);
        if (descriptor != null) {
            String name = descriptor.getDisplayName(prototype);
            if (name != null && !name.isBlank()) {
                return name;
            }
        }
        String generated = generatedName(prototype, eFeature);
        return generated != null ? generated : words(feature);
    }

    private IItemPropertyDescriptor descriptorFor(EClass eClass, EStructuralFeature feature) {
        EObject prototype = prototype(eClass);
        IItemPropertySource properties = prototype == null ? null
                : (IItemPropertySource) adapterFactory.adapt(prototype, IItemPropertySource.class);
        if (properties == null) {
            return null;
        }
        List<IItemPropertyDescriptor> descriptors = properties.getPropertyDescriptors(prototype);
        if (descriptors == null) {
            return null;
        }
        for (IItemPropertyDescriptor descriptor : descriptors) {
            if (descriptor.getFeature(prototype) == feature) {
                return descriptor;
            }
        }
        return null;
    }

    /** A generated provider's {@code _UI_<Class>_<feature>_feature} string, which is how it names a containment. */
    private String generatedName(EObject prototype, EStructuralFeature feature) {
        Object provider = prototype == null ? null : adapterFactory.adapt(prototype, IItemLabelProvider.class);
        if (!(provider instanceof ItemProviderAdapter adapter)) {
            return null;
        }
        try {
            // An item provider is its own ResourceLocator, over its plug-in's strings.
            return adapter.getString(
                    "_UI_" + feature.getEContainingClass().getName() + "_" + feature.getName() + "_feature");
        } catch (MissingResourceException notGenerated) {
            return null;
        }
    }

    /** {@code borrowedBooks} as "Borrowed Books", the way EMF's reflective providers show a feature. */
    static String words(String feature) {
        StringBuilder words = new StringBuilder(feature.length() + 4);
        for (int i = 0; i < feature.length(); i++) {
            char c = feature.charAt(i);
            if (i == 0) {
                words.append(Character.toUpperCase(c));
            } else {
                if (Character.isUpperCase(c) && !Character.isUpperCase(feature.charAt(i - 1))) {
                    words.append(' ');
                }
                words.append(c);
            }
        }
        return words.toString();
    }
}
