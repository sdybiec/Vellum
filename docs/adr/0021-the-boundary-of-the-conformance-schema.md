# ADR 0021 — The boundary of the conformance schema: Ecore's structure as data, never EMF's runtime

- **Status:** Proposed — no code built: `ConformanceSchema`'s javadoc carries no rule table yet and no guard reads
  every field. Phase 3's judgment was made on 2026-12-10 (§3: none admitted), and the merging note points here. It states a rule for what `ConformanceSchema` may grow to carry, before the
  growth that [metamodel-aware-merging.md](../design/metamodel-aware-merging.md) and
  [server-metamodel-understanding.md](../design/server-metamodel-understanding.md) recommend turns it, one field at a
  time, into an incomplete second Ecore.
- **Date:** 2026-12-10
- **Deciders:** Vellum maintainers
- **Related:** [ADR 0019](0019-optional-per-writer-metamodel-conformance.md) (slice 6 created the schema: one
  validator, transpiled, run by the server and the browser over a data projection of the metamodel),
  [ADR 0014](0014-metamodel-neutral-model-content-type.md) (the metamodel-neutral content type, and the EMF-free
  families the server carries), [ADR 0012](0012-emfjson-shape-and-rubric-json-metamodel.md) and
  [ADR 0013](0013-enforcing-the-rubric-grammar.md) (Rubric, a non-EMF metamodel family with its own validator),
  [ADR 0018](0018-containment-keyed-per-owning-type.md) (containment keyed per owning type, a fact the schema now
  carries per class)

---

## 1. Context

`ConformanceSchema` (repository-core, `validate`) is a metamodel as data: classes, their supertypes as a set,
features with bounds, kinds and value kinds, enum literals, and — since step 1 of `metamodel-aware-merging.md` —
containment, the opposite of a cross-reference pair, uniqueness, and a feature-map group's unique members.
`EcoreSchemas` projects it from an `.ecore`; `SchemaModelValidator` reads it; the same validator runs on the server
and, transpiled, in the browser. Its class comment already states the principle this record turns into a rule:
*"the fields are what the rules consult — no more"*, and *"this is a projection, not a published schema language."*

Two design notes now recommend growing it. Step 3 of the merging note adds list order, feature-map groups and conflict
keys, so the merge reads facts instead of guessing them. The server note recommends a small declarative rule
vocabulary and a versioned schema. Each addition is reasonable on its own. Together they raise a fair question: if the
schema keeps absorbing Ecore's capabilities, has the project built EMF in the browser under a different name — an
incomplete, lagging copy, with meanings that can drift from Ecore's?

## 2. What EMF is, and which part the schema touches

EMF is three things:

1. **Ecore, the metamodel language** — classes, supertypes, attributes, references, bounds, containment, opposites,
   uniqueness, order, enums, data types, feature maps, maps, generics, operations, annotations.
2. **The runtime** — model objects, notifications and adapters, resource sets and cross-resource proxies,
   serialization, change recording, commands and undo, derived and volatile features, operations backed by code, the
   validation framework, OCL.
3. **The tooling** — code generation, the Edit framework, editors.

The schema is a data projection of **part of layer 1**, and only the part a rule reads. Most of EMF's value and nearly
all of its weight are in layers 2 and 3, and none of that is in the schema or proposed for it. So the risk is not that
the browser acquires EMF. It is that the schema acquires Ecore's *vocabulary* without Ecore's *discipline*: fields
added because Ecore has them, meanings that differ from Ecore's under the same names, and behaviour smuggled in as
data.

## 3. What the schema carries today

| Ecore capability | In the schema | How |
| --- | --- | --- |
| classes, abstractness, supertypes | yes | `SchemaClass`; supertypes as a closed `conformsTo` set |
| attributes, references, bounds, many | yes | `Feature` |
| value types | yes, as kinds | `ValueKind`: eleven native scalars, enum, factory string (checked only as a string), unchecked |
| enum literals | yes | `enumLiterals` |
| default value present, unsettable | yes, as flags | used to avoid refusing what EMF would accept |
| feature maps, maps | yes, as kinds | `FEATURE_MAP_GROUP`, `MAP_GROUP` |
| containment, opposites, uniqueness, unique feature-map members | yes | step 1 of the merging note |
| `eKeys` | yes | since 2026-12-24, with Ecore's meaning: unique within one owner's list ([ekeys-support.md](../design/ekeys-support.md)). Read by the `duplicate-key` rule and by the merge; `DuplicateKeysTest` and `AMergeAsksAboutADuplicateKeyItWouldMakeTest` fail without it |
| transient features | declared, not stored | a transient feature's name is not undeclared. Since 2026-12-11 a **write** to one — or to a feature-map member outside its group — is refused on every governed project (`UnstoredFeatureWrites`): the first rule to read the gap between declared and checked names, with `AWriteToADerivedFeatureKeepsReplicasEqualTest` failing without it. No field was added; the fact was already there |
| list order, feature-map groups, conflict keys | no | judged under §4.1 on 2026-12-10 and none admitted: order-only conflicts are soft and change no outcome, keys as conflict detection uses them live in project settings, and nothing reads a group (merging note §8) |
| ID attributes, default values themselves, annotations | no | |
| generics, operations, derived behaviour, proxies, notifications, OCL, generated code | no | |

Today only Ecore is projected into the schema. Rubric validates with its own grammar (ADR 0013), and nothing projects
a JSON or Rubric metamodel into `ConformanceSchema`.

## 4. Decision

**4.1 The membership rule.** A field enters `ConformanceSchema` only when a named consumer reads it — a validator rule,
the merge, or conflict detection — and a test fails without it. "Ecore has it" is not a reason. A field nothing reads
is removed.

**4.2 Data, never behaviour.** The schema carries facts that are read, never logic that is run. Nothing that must be
evaluated enters it: derived features, operations, default-value computation, data-type conversion beyond a value's
kind, constraint expressions. This is what keeps it safe on a shared server, translatable to the browser, and cheap
enough to scope to the elements a commit touches.

**4.3 Ecore's meaning, under Ecore's name.** Where a field corresponds to an Ecore concept, it has Ecore's meaning and,
where practical, Ecore's name. A field that means something narrower says so in its javadoc. The schema is documented
as *a declared subset of Ecore's structural semantics, as data* — not as a schema language of its own, and not as
EMF.

**4.4 Family neutrality as a design test.** Before a field is added, ask whether a non-EMF family could state the same
fact. Containment, bounds and uniqueness pass. Proxies, generated code and resource sets do not. A field that fails is
a sign the need belongs to EMF's runtime rather than to the schema. This is a test of the design, not a description
of the code: no non-EMF projector exists yet (§3).

**4.5 The stop condition.** If the browser comes to need something in the last row of §3, the schema is not extended.
That need is met with Ecore itself in the browser — an existing JavaScript implementation of Ecore, or EMF's own core
translated as this project translates its merge engine — decided in its own record. Neither route has been assessed
(§5).

*Since 2026-12-11 that record exists:* [ADR 0022](0022-sapwood-as-the-browsers-live-model.md) proposes Sapwood, a
clean-room TypeScript Ecore, as the browser's live model. It assesses the first route and not the second. Its spike
(2026-12-13) passed three of its four gate cases and the record was rejected under its own rule; the one that failed
— a containment loop — is made by the merge, which no live model in the browser is asked about. *2026-12-16:* the merge
now reads containment from the schema and the server refuses a loop; with all four cases passing the record was
reopened, as Proposed. *2026-12-18:* the owner accepted it, with all five of its phases built (ADR 0022 §11k).

**4.6 The boundary is published.** The table in §3, kept current, is to live in `ConformanceSchema`'s javadoc (§8,
phase 1), where any design note that proposes a new field reads it.

## 5. Reasoning

This record began as a question put to the recommendation in `server-metamodel-understanding.md`: if the schema
keeps gaining EMF's modelling capabilities, has the project rebuilt EMF in the browser under another name? The
reasoning that led to §4 is set down here, including the part that changed while it was being written.

**The question is fair, and the answer is "partly".** The schema does re-express Ecore concepts, and each recent
addition (containment, opposites, uniqueness) is one. Followed without a rule, the trajectory ends in an incomplete,
lagging Ecore with its own meanings — the worst of both, because EMF users would trust the familiar names. So the
risk is not invented.

**But "EMF" names three layers, and the schema only touches the first.** The capabilities that make EMF worth its
weight — notification, proxies, commands, derived behaviour, generated code, OCL — are runtime and tooling, and none
of them is in the schema or proposed for it. Carrying every structural fact Ecore has would give the browser Ecore's
*structure* as data, not EMF. That distinction is what makes a boundary possible at all: it falls between facts that
are read and behaviour that is run.

**Why the boundary sits at "read, never run".** The schema's useful properties are all consequences of being data. It
is safe on a shared server because it executes nothing a tenant supplied. It runs in the browser because it is plain
data plus one transpiled validator. It is cheap because a rule over data can be scoped to the elements a commit
touches, where an arbitrary expression cannot. Each kind of behaviour admitted would cost at least one of these, which
is why §4.2 admits none rather than weighing each case.

**Why "a consumer and a failing test" and not "what Ecore has".** The alternative criteria considered were
completeness against Ecore, which is the drift this record exists to stop, and usefulness, which every field can
claim. A named consumer with a test that fails without the field is checkable, and it ties each field to the reason it
exists. It is the existing class comment's principle — "the fields are what the rules consult" — made enforceable.

**Why Ecore's names rather than neutral ones.** Neutral names would make the schema look like its own language, which
invites growth on its own terms and hides from EMF users that a field means what they expect. Ecore's names, with
any narrowing stated, make the schema honestly a subset of something they know.

**What changed while writing it.** The argument as first made held that the schema "must serve more than EMF",
because ADR 0014 put a JSON family and Rubric on the same server, and so needs a language of its own. Checking the
code before writing this record showed that nothing projects a non-EMF metamodel into `ConformanceSchema`: Ecore is
its only source, and Rubric validates with its own grammar (ADR 0013). That argument was therefore overstated. It
survives only as a design test (§4.4) — a field no other family could state is a sign the need is EMF's runtime —
and not as a claim about present use. Taken alone, that would weaken the case for a separate schema; it does not
change the decision, because the case rests on the properties above, which hold whatever the source.

**What this reasoning does not establish.** Whether an existing JavaScript implementation of Ecore, or a translation
of EMF's own core, would serve the browser better than the schema was not assessed, so §6 rejects option C on the
absence of a present need rather than on its merits. And no measurement says how often the boundary will be tested:
the three fields step 3 proposes are the first test, which is why §8's third phase applies the rule to them.

## 6. Options considered

**A. Keep growing the schema case by case.** What has happened so far, and it has worked: each field arrived with a
rule that reads it. Rejected as a policy because nothing stops the next field arriving without one, and the question
this record answers would then be settled by accumulation.

**B. Draw the boundary now (chosen).** Costs one rule and one table, and turns each future addition into a decision
with a test.

**C. Put Ecore in the browser now, and retire the schema.** Gives every client EMF's full semantics. Rejected for now:
the browser has no need today that the schema cannot meet; it would make the browser's correctness depend on a port or
a translation nobody here has assessed; and the server would still need a data form to judge commits without running
tenant code. It remains the route §4.5 names if the stop condition is ever met.

**D. Replace the schema with a published Ecore-as-JSON format** (for example the emfjson shape of ADR 0012) and
validate against that. Honest about its source, and readable by other tools. Rejected for now because a published
format is a promise to keep every field the format has, which is the opposite of §4.1; the schema's own comment calls
it deliberately not a serialization format. Revisit if another tool needs to read it.

## 7. Consequences

- Step 3 of the merging note and the server note's rule vocabulary proceed field by field, each justified by its
  consumer and its test. The server note's versioned schema is unaffected: versioning says *which* schema, not what one
  may contain.
- Some Ecore facts will stay out even though EMF users expect them — ID attributes and default values, until a rule
  needs them. That is intended, and §3 says so where a user can find it.
- A browser need for EMF's runtime becomes a visible decision under §4.5 instead of a gradual extension.
- The rule cannot catch a field whose consumer is later deleted; that is what §4.1's "a field nothing reads is
  removed" asks reviewers to check, and what the guard proposed in §8 would check mechanically.

## 8. Implementation phases

1. **The table and the rule in `ConformanceSchema`'s javadoc**, replacing the two sentences it carries now, and a
   pointer to this record from `metamodel-aware-merging.md` §3.1.
2. **A guard that every schema field is read.** A test that lists `Feature`'s and `SchemaClass`'s components and fails
   for any that no consumer outside the codec reads. Whether this can be done by scanning sources reliably, rather than
   by a hand-kept list, is open.
3. **Apply the rule to step 3's three proposed fields** (order, group, key) before they are built, recording each
   consumer and test in the merging note.

## 9. References

- `repository-core/.../validate/ConformanceSchema.java` — the schema, and the comment this record builds on.
- `repository-emf/.../emf/EcoreSchemas.java` — the projector; skips transient features and feature-map members.
- [metamodel-aware-merging.md](../design/metamodel-aware-merging.md) §3.1 and §8.
- [server-metamodel-understanding.md](../design/server-metamodel-understanding.md) §3.1–§3.2 and §5.
