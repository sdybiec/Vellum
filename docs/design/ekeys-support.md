# Design note — Supporting Ecore's `eKeys`

*For anyone deciding whether Vellum should honour the keys a metamodel declares on a reference, and where.*

**Status:** proposed, 2026-12-24; its first decision taken the same day (§5). Nothing here is built. It revisits one verdict in
[metamodel-aware-merging.md](metamodel-aware-merging.md) §8, which declined a `key` field for the conformance schema,
and it is written against [ADR 0021](../adr/0021-the-boundary-of-the-conformance-schema.md)'s rule for admitting one.

The short version: treat `eKeys` as a uniqueness rule, not as identity and not as an index. Carry the keys in the
conformance schema, check them at commit like any other metamodel rule, and have the merge check the lists it has just
merged and ask the user about a duplicate two people made together. Keep the existing key rule beside it: it answers a
different question.

---

## 1. What `eKeys` means in EMF

`EReference.getEKeys()` names attributes of the target class whose values, taken together, tell apart the elements of
**one owner's list**. A department's `staff` keyed by `first` and `last` may hold one Ada Lovelace; another department
may hold another.

EMF's runtime uses it in two places (read from the class files of `org.eclipse.emf.ecore` 2.44.0):

- **Validation.** `EObjectValidator.validate_EveryKeyUnique` reports two elements of a list with equal keys.
- **URI fragments.** An element with no id gets a path such as `@staff[first='A',last='B']` instead of a position.

It is not an index and generates no lookup method. The code generator's templates only copy the keys into the package's
metadata.

## 2. What Vellum has today

Nothing in the merge, the schema or the validator reads `eKeys`. Only `EcoreToRubric` does, and it carries the first key
of a composite and records the rest as dropped.

Vellum has a key rule of its own: `FeatureConflictPolicy.keyedBy(feature, attribute)`, set in code or in project
settings. Two operations that add different elements with the same key conflict. The policy derived from a metamodel
(`EmfModelMapper.conflictPolicy`) takes the key from the target's `isID()` attribute or an annotation, never from
`eKeys`, and no sync applies that policy unless the application passes it in.

The two rules were run side by side, `FineGrainedConflictStrategy` against EMF's validator
(2.40.0):

| case | Vellum's rule | EMF |
| --- | --- | --- |
| same key, same owner | hard conflict | duplicate |
| same key, different owners | **hard conflict** | valid: a key is local to its owner |
| two attributes, only the first equal | cannot be stated | valid |
| an element renamed to a key the other user adds | **no conflict** | duplicate |
| both users rename to one key | **no conflict** | duplicate |
| both keys unset | hard conflict | duplicate |

The third row is a limit of the rule's shape, not a run. The fourth and fifth follow from how it works: it compares
pairs of operations and learns a key only from an element created in the same operation.

On the server, `KeyedUniquenessConstraint` runs over whole projects from the soft-conflict sweep and **reports**. It does
not refuse a commit. It also takes the key project-wide, and skips an unset one, which the merge does not.

## 3. Options

**A. Derive `keyedBy` from `eKeys`.** A few lines, and wrong in both directions: it would stop two users who add the same
name to two departments, and miss a rename. Rejected.

**B. Carry `eKeys` in the schema and validate it.** The server and any client running the shared validator check each
owner's list. No change to the merge.

**C. Check the merged result.** After a merge, look for equal keys in the lists either side touched, and make each pair a
decision for the user. Needs B's schema field.

**D. Treat equal keys as the same element.** Two users who both add ISBN X would get one book. Rejected as a default:
keys change, a key can be mistyped, and a wrong match silently combines two different things. It would suit a choice in
the merge wizard, where a person decides.

**E. Lookup by key.** A helper for applications, independent of merging. It waits for someone who needs it.

## 4. Recommendation: B, then C

B alone leaves a trap. Two users' additions merge cleanly into a duplicate, a server set to refuse metamodel violations
refuses the result, and the user is left with a commit that cannot succeed and no question that explains why. So on a
refusing project C is not an extra.

### 4.1 The schema field

`ConformanceSchema.Feature` gains `eKeys`, an ordered list of attribute names, empty when there are none or none are
known. Against ADR 0021:

- **§4.1, a named reader and a failing test.** The validator reads it (§4.2 below) and the merge does (§4.3 below). The
  rows in bold above are the tests.
- **§4.3, Ecore's meaning under Ecore's name.** This is what the declined `key` field failed: it meant `isID()` or an
  annotation. This one is `getEKeys()` and nothing else.
- **§4.4, family neutrality.** A Rubric or JSON metamodel could state the same fact.

The other objection to `key` was that project settings already carry the fact. They carry a different one: one
attribute, for a feature name, across the whole project.

Three details:

- A key attribute the neutral model does not store (derived, transient or volatile) cannot be compared. The projection
  then leaves the whole list empty, meaning *unknown*, instead of checking half a key.
- The codec writes the field only when it is present, and readers ignore names they do not know, so older browsers and
  older servers are unaffected. The list must be decoded as a list: the codec's existing `strings` helper returns a set.
- The record's published constructor changes. The present one has to stay as an overload, as the eleven-argument one did.

### 4.2 Validation

A new rule, `duplicate-key`, on the element that owns the list. It is recorded by
default. Where the project refuses violations, only a duplicate the commit **introduces** is refused (decided, §5).

**The incremental pass needs one addition.** Validation looks at the elements a commit touched. Renaming a book touches
the book, but the violation is on the library. So an edit to an attribute that is a key of some reference must also bring
in the elements that refer to it. On a plain project that is a scan of the whole state, which attribute-only commits do
not pay today. It must be limited to edits of key attributes, and measured on the large-model benchmark.

**Upgrading has two effects to design for.** The server does not store the schema; it derives it from the stored
`.ecore`. So existing projects gain the rule as soon as the server is upgraded, with no upload:

- A project that already holds duplicates and refuses violations would have **every** commit refused until they are
  fixed, because a commit whose base is not proven conformant is validated in full.
- A project whose head was proven conformant before the upgrade would have its old duplicates **missed**. The proof is
  stored, and is trusted while the validator's `provenance()` is unchanged. `EcoreModelValidator` and
  `SchemaModelValidator` must return a new value when this rule lands, which `ConformanceWatermark`'s javadoc already
  asks of any validator that changes what it checks.

Fixing the second would make the first certain rather than occasional: a new provenance leaves every head unproven, so the
next commit is validated in full. That is why refusal is limited to introduced duplicates.

**What "introduced" means.** Two elements of one owner's list have equal keys after the commit, and before it they were not
both in that list with equal keys. The pair is what is compared, not the count, so a commit that mends one duplicate and
makes another is refused for the one it makes. A third element added to an old duplicate is refused, because its pairs are
new. The rest are recorded and refuse nothing.

So the refusing path has to compare the affected lists with the same lists at the base, which other rules do not do. It
must also keep an old duplicate from refusing a commit when validation runs in full, and must not count a head that holds
one as proven conformant.

### 4.3 The merge

The check belongs on the merged state, not in the comparison of operation pairs. Only there are the owner, the whole
key and the result of a rename all known. Every merge already runs on an overlay that is written to the user's model
only when it finishes, so there is a state to check and nothing to undo.

The difficulty is order. Decisions are taken before operations are applied, and an interactive policy must be asked once
with everything. So:

1. Run the merge's apply step on a scratch overlay with every local edit kept.
2. In the lists either side added to, and the lists holding an element whose key either side changed, find equal keys.
3. For each pair, find the local and the incoming operations that brought it about: those that created, added or
   re-keyed one of the two. With at least one on each side, add a hard conflict between them. With only one side
   responsible, it is that user's own duplicate and is left to validation.
4. Build the decisions from the enlarged set, and merge as today.

Rejecting an operation can expose a new duplicate, for example when a rejected rename restores a key that a second local
edit had reused. The check therefore runs once more on the final state. What it finds there is one side's own doing, and
goes to validation.

The keys reach the merge the way containment does. A live EMF model answers from its own `EReference`; a plain project
answers from the schema handed to the merger. A client without the schema merges as it does today. In a project where no
reference has keys, the scratch pass must not run at all.

A containment loop is handled by dropping the local move without asking. A duplicate key should not be: dropping would
discard a new element the user typed in.

### 4.4 What stays

`keyedBy`, the settings' key rule and the sweep keep their meaning: one attribute, unique across the project. The derived
`isID()` policy stays too, since an id is unique across a resource, which is close to that meaning. `eKeys` adds a rule
and replaces none.

`EcoreToRubric` goes on dropping compound keys until Rubric can state them. That is a change to its grammar, and separate.

## 5. Decisions: one taken, two open

1. **Old duplicates on a refusing project. Decided 2026-12-24: refuse only the duplicates a commit introduces**, as the
   containment-loop check does, and not all of them, as other metamodel rules do. The rule arrives by upgrade, not by
   anyone's edit, and should not stop unrelated work. The cost is that this rule differs from its neighbours.
2. **Unset keys.** EMF counts two elements with no key values as duplicates. *Recommended:* validation agrees with EMF,
   and the merge ignores a key that is wholly unset. Two users who each add a blank row have not disagreed about anything.
   The cost is that on a refusing project their merged commit can still be refused.
3. **Should `keyedBy` stop conflicting on unset keys?** It does so today, and the sweep beside it does not. This is
   arguably a defect whether or not `eKeys` is supported, but fixing it changes what conflicts, so it is the owner's call.

## 6. Order of work and evidence

| step | what | evidence it needs |
| --- | --- | --- |
| 1 | schema field, projection, codec, `duplicate-key` rule, new provenance | the rule agrees with `validate_EveryKeyUnique` on generated models, composites included; a rename is caught incrementally; an old proof is not trusted; on a refusing project an old duplicate stops no commit and a new one does; the cost of a key-attribute commit on the large model |
| 2 | the merge's check, desktop and browser | each bold row of §2 as a two-client test, on live and plain models; different owners do not conflict; the convergence tests with a keyed list in the generator; merge time unchanged where nothing is keyed |
| 3 | documentation | a docs-site section that says which of the two key rules to use |

Each step can ship alone, with one condition: step 1 without step 2 leaves refusing projects in the trap of §4.

## 7. What this note cannot say

- **How common `eKeys` is.** The production metamodels in [rubric-emf-fidelity.md](rubric-emf-fidelity.md) declare it on 6
  of 525 features. That is one sample.
- **What either step costs.** Neither the scan in §4.2 nor the scratch pass in §4.3 has been measured. A second apply
  could nearly double the work of a merge on a keyed project.
- **Whether values always compare equal across clients.** Keys are compared as the neutral model stores them. Strings are
  safe; a number or a date that reached the project through JSON from one client and through EMF from another was not
  tested.
- **Defaults.** EMF compares an unset attribute by its default value. The schema knows that a default exists, not what it
  is, so an unset key and one explicitly set to the default would differ here and be equal in EMF.
