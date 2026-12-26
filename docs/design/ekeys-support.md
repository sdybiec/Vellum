# Design note — Supporting Ecore's `eKeys`

*For anyone deciding whether Vellum should honour the keys a metamodel declares on a reference, and where.*

**Status:** built, 2026-12-24: the schema field and commit validation (§8), and the merge's check (§9); the older key
rule was then brought into line on unset keys (§5). Since 2026-12-26 an application can choose which lists the merge
asks about (§10). It revisits one verdict in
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
  older servers are unaffected. The order matters and is
  kept.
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
edit had reused. That one is not asked about: it is found by validation, as the user's own duplicate would be.

The keys reach the merge the way containment does. A live EMF model answers from its own `EReference`; a plain project
answers from the schema handed to the merger. A client without the schema merges as it does today. In a project where no
reference has keys, the scratch pass does not run at all.

A containment loop is handled by dropping the local move without asking. A duplicate key should not be: dropping would
discard a new element the user typed in.

### 4.4 What stays

`keyedBy`, the settings' key rule and the sweep keep their meaning: one attribute, unique across the project. The derived
`isID()` policy stays too, since an id is unique across a resource, which is close to that meaning. `eKeys` adds a rule
and replaces none.

`EcoreToRubric` goes on dropping compound keys until Rubric can state them. That is a change to its grammar, and separate.

## 5. Decisions

1. **Old duplicates on a refusing project. Decided 2026-12-24: refuse only the duplicates a commit introduces**, as the
   containment-loop check does, and not all of them, as other metamodel rules do. The rule arrives by upgrade, not by
   anyone's edit, and should not stop unrelated work. The cost is that this rule differs from its neighbours.
2. **Unset keys.** EMF counts two elements with no key values as duplicates. Built as recommended here, and easily changed:
   validation agrees with EMF, and the merge does not ask about a key that is wholly unset, since two users who each add
   a blank row have not disagreed about anything. The cost is that on a refusing project their merged commit is refused
   until one row is filled in.
3. **`keyedBy` and unset keys. Decided 2026-12-24: two unset keys are not a conflict.** Until then `keyedBy` treated them
   as one shared key, which neither the sweep beside it nor the merge's `eKeys` check did. An empty string is a value the
   user could have typed, so two of those still conflict, in all three.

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

## 8. As built: step 1 (2026-12-24)

`ConformanceSchema.Feature.eKeys`, projected by `EcoreSchemas` and carried by the codec as `ek`; the rule and the refusal
in `DuplicateKeys`; the code is `duplicate-key`.

**Every place that decides a refusal decides it the same way**, through `DuplicateKeys.refusing`: a commit, a dry run, the
desktop's optional pre-commit gate, and the engine's `judgeCommitJson`, which the testkit's server uses. Under a refusing
policy a dry run lists only what the commit would be refused for. The state before the change is resolved a second time
only when a duplicate involves an element the change names, so unrelated work beside an old duplicate does not pay for it.
It does pay for full validation, since a head that holds a duplicate is never recorded as proven.

**A gap found on the way.** A move is recorded against the element that moves, so incremental validation never looked at
the list it landed in, for any rule. It now re-checks all three elements a move names. That also reaches the upper bound
of the new list, which a move could exceed unseen.

**Three choices the design left open:**

- *Provenance changes only for a schema that declares keys.* A new rule that cannot fire is no reason to validate every
  other governed project again after an upgrade.
- *An array is not comparable.* EMF compares a `byte[]` by identity, so no two are ever equal there. Such a key leaves the
  list unchecked, as an unstored one does.
- *The message names the values of strings, integers and booleans only.* A floating-point number prints differently in the
  browser, and the parity corpus compares messages.

**Agreement with EMF.** `EKeysAgreeWithEmfTest` puts 300 random models through the real mapper and compares each list with
`EObjectValidator`'s verdict: string, composite, enum and many-valued keys, unset and default values. They agree on all of
them. §7's concern about defaults needs a client other than EMF to arise: EMF does not store an attribute that holds its
default, unless it is unsettable.

**Cost**, at 628,146 elements on a plain project, best of seven in one JVM:

| what is validated | no keys declared | keys declared |
| --- | --- | --- |
| an edit of an ordinary attribute | under 0.1 ms | under 0.1 ms |
| an edit of a key attribute | under 0.1 ms | 117 ms |
| creating an element | 139 ms | 150 ms |
| the whole project | 552 ms | 724 ms |

Copying the project, which a validated commit already pays for, took 134 ms in the same run. So renaming something that is a
key costs about what creating something does.

**What step 1 cannot say.** `eKeys` on a feature map's members, or on a map, are not checked.

## 9. As built: step 2 (2026-12-24)

`DuplicatesOfTheMerge`, called by `Merger` before anything is decided. The keys come from `KeyFacts`: a live model answers
from its metamodel (`Project.keyFacts`), and the browser's session hands its merger the schema (`Merger.withKeys`). Both
derive a key in one place, `EmfKeys`.

**The test is the server's.** Two elements conflict when they share a key in the merged list and shared none in either side's
own state. That is simpler than §4.3's attribution of blame and replaces it: which operations are behind a pair decides
only what the decision holds. A duplicate either side already had is not asked about.

**The conflict inbox had to change.** The workbench's inbox, and previews, merged `current.copy()`. A live model's copy is a
neutral project, which no longer knows its metamodel, so the sync would have stopped for a decision the inbox did not
show. They now merge on an overlay of the live model, as the sync does. The same change lets the inbox see what the sync
sees of containment loops.

**What each answer means.** Taking theirs drops the edits behind the duplicate, and leaves one element with the key. Keeping
mine keeps both elements: the decision is about my edits, and it does not delete someone else's work. On a refusing
project that commit is then refused, by a message that names both elements and their key, until one is changed.

**Checked** by `AMergeAsksAboutADuplicateKeyItWouldMakeTest`, whose last case compares 4,000 random pairs of edits with an
oracle that shares none of the check's reasoning; by two desktop clients of a refusing server
(`TwoUsersAreAskedAboutADuplicateKeyTest`); and by two browser workspaces on the real engine (`duplicate-keys.test.ts`).

**Cost**, at 628,146 elements on a plain project, best of nine in one JVM:

| both sides' edits | merge without keys | with keys |
| --- | --- | --- |
| no key and no keyed list touched by one of them | 0.1–1.9 ms | the same |
| both add to a keyed list | 2.6 ms | 3.3 ms |
| both set a key attribute | under 0.1 ms | 92 ms |

The last row is the search for the lists that hold a renamed element, which a plain project can answer only by a walk. A
live model has an index for it; that was not measured.

**What step 2 cannot say.**

- Rejecting an edit can expose a duplicate among one's own (§4.3). Validation finds it; nothing asks.
- A client that merges a plain project and is given no schema still merges into a duplicate: the CLI, the server's edit
  sessions, and any Java client that builds a `Merger` itself.

## 10. Which lists a merge asks about (2026-12-26)

§9's question was not optional: a list with `eKeys` was asked about in every merge of a live model. An application with a
policy of its own could not keep it. Bindery lets a model or a project say that a duplicate is only a warning, or allowed,
and there Vellum's question would stop a merge that the policy lets through. Where the policy does ask, the user would be
asked twice.

`EmfWorkspace.askingAboutDuplicatesIn(Predicate<EReference>)` says which lists to ask about. The default is all of them, so
nothing changes for a caller that does not use it.

**It filters the keys, not the conflicts.** The choice is applied where a live model answers `Project.keyFacts`. The sync,
the conflict inbox, a preview and a resolve all read it there, so they cannot disagree about what is asked. A merge in which
nothing is asked about does not run the scratch pass either.

**It is asked again at every merge**, because the answer may come from a project's settings, which an update can change.

**It does not reach the server.** What a refusing project accepts is the project's own setting. A client that leaves a list
out there merges into a commit that is refused until one of the two elements is changed, which is §4's trap, now by choice.
The method's documentation says so.

**A gap found on the way.** `carryAcrossUpgrade` merges the user's edits with what was committed before the upgrade, in a
handle it opens itself, and that handle had none of the workspace's rules. Rules added with `reserving` were not applied
there either. Both are now.

**What this cannot say.** The workbench and the browser still ask about every keyed list. In the browser the engine may run
in a worker, which cannot be given a function, so the choice has to be sent there as data. That waits for the browser's
half of the policy that needs it.
