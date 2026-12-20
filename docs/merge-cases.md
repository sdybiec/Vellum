# What happens when two people edit the same model

<!-- GENERATED from vellum-client-web/parity/merge/*.json by MergeCasesPageIsTheFixturesTest. Do not edit: the test compares this file with what it renders. -->

Every case below is one of the **33 merge fixtures** this project's merge is held to: a starting model, what you did, what someone else did, a policy, and the outcome. The desktop merge produces each outcome and the browser's engine has to reproduce it exactly, so this is what your users will get, on either client.

**How to read a case.** *You* are the person merging: your edits are still local. *They* have already committed, so their edits are at the server and arrive when you update. The *policy* is what you asked the merge to do when the two collide:

- `PreferLocal` — where they collide, yours wins.
- `PreferIncoming` — where they collide, theirs wins.
- `AbortOnHardConflict` — do not decide: stop, change nothing, and let the person choose.

*The model afterwards* is what changed between the starting model and the merged one, your kept edits included. *Left for you to commit* is what the merge kept of your edits, rewritten against their changes; "nothing" means your edit was dropped or was already there.

This page is generated from the fixtures and a test fails if it falls behind them. To try a case on your own model, see `@emf-vellum/testkit`'s README: "Merging for real" and "Do my app's edits converge?".

## The same attribute, and different ones

Two people edit one element's attributes. Different attributes merge; the same one is a conflict the policy decides.

### `attribute-conflict-abort`

Both edit title under AbortOnHardConflict — the merge aborts and the workspace is left untouched.

| | |
| --- | --- |
| **You** | set `book.title` to "local" (was "orig") |
| **They** | set `book.title` to "incoming" (was "orig") |
| **Policy** | `AbortOnHardConflict` |
| **Result** | Stopped on 1 conflict for you to resolve. Nothing changed: your edits are still local and theirs are not applied. |

### `attribute-conflict-prefer-incoming`

Both edit title; PreferIncoming drops the local edit in favor of the incoming value.

| | |
| --- | --- |
| **You** | set `book.title` to "local" (was "orig") |
| **They** | set `book.title` to "incoming" (was "orig") |
| **Policy** | `PreferIncoming` |
| **Result** | Merged. The policy decided 1 conflict. |
| **The model afterwards** | `book.title` is "incoming" |
| **Left for you to commit** | nothing |

### `attribute-conflict-prefer-local`

Both edit title; PreferLocal keeps the local value and rebases it onto the incoming edit.

| | |
| --- | --- |
| **You** | set `book.title` to "local" (was "orig") |
| **They** | set `book.title` to "incoming" (was "orig") |
| **Policy** | `PreferLocal` |
| **Result** | Merged. The policy decided 1 conflict. |
| **The model afterwards** | `book.title` is "local" |
| **Left for you to commit** | set `book.title` to "local" (was "incoming") |

### `attribute-idempotent-convergence`

Both sides set the same attribute to the same new value — an idempotent edit converges, no hard conflict.

| | |
| --- | --- |
| **You** | set `book.title` to "same" (was "orig") |
| **They** | set `book.title` to "same" (was "orig") |
| **Policy** | `AbortOnHardConflict` |
| **Result** | Merged. Nothing collided, so the policy decided nothing. |
| **The model afterwards** | `book.title` is "same" |
| **Left for you to commit** | nothing |

### `attribute-independent-merge`

Local edits title, incoming edits a different attribute — a soft merge, no decision.

| | |
| --- | --- |
| **You** | set `book.title` to "local" (was "orig") |
| **They** | set `book.pages` to `200` (was `100`) |
| **Policy** | `PreferLocal` |
| **Result** | Merged. Nothing collided, so the policy decided nothing. |
| **The model afterwards** | `book.title` is "local"; `book.pages` is `200` |
| **Left for you to commit** | set `book.title` to "local" (was "orig") |

### `harvest-attribute-collision-prefer-local`

TestElement name edited on both sides; PreferLocal keeps local, rebased onto incoming.

| | |
| --- | --- |
| **You** | set `a.name` to "local" (was "old") |
| **They** | set `a.name` to "incoming" (was "old") |
| **Policy** | `PreferLocal` |
| **Result** | Merged. The policy decided 1 conflict. |
| **The model afterwards** | `a.name` is "local" |
| **Left for you to commit** | set `a.name` to "local" (was "incoming") |

### `harvest-attribute-uninvolved-edit-rides-along`

A name collision resolved to incoming, while an uninvolved description edit rides along untouched.

| | |
| --- | --- |
| **You** | set `a.name` to "local" (was "old"); set `a.description` to "note" |
| **They** | set `a.name` to "incoming" (was "old") |
| **Policy** | `PreferIncoming` |
| **Result** | Merged. The policy decided 1 conflict. |
| **The model afterwards** | `a.name` is "incoming"; `a.description` is "note" |
| **Left for you to commit** | set `a.description` to "note" |

## Something is deleted while someone else still uses it

One person deletes an element; the other edits it or points at it. The delete is already at the server when you merge, and a reference cannot bring an element back.

### `delete-vs-reference-abort`

Local references an element the incoming side deletes, under AbortOnHardConflict — the hard conflict aborts.

| | |
| --- | --- |
| **You** | point `book.writtenBy` at `author` |
| **They** | delete `author` |
| **Policy** | `AbortOnHardConflict` |
| **Result** | Stopped on 1 conflict for you to resolve. Nothing changed: your edits are still local and theirs are not applied. |

### `delete-vs-reference-prefer-incoming`

Local sets a reference to an element the incoming side deletes; PreferIncoming: delete wins, ref rejected.

| | |
| --- | --- |
| **You** | point `book.writtenBy` at `author` |
| **They** | delete `author` |
| **Policy** | `PreferIncoming` |
| **Result** | Merged. The policy decided 1 conflict. |
| **The model afterwards** | `author` is gone |
| **Left for you to commit** | nothing |

### `delete-vs-reference-prefer-local`

Local sets a reference to an element the incoming side deletes, under PreferLocal. The policy decides for local, but a reference cannot bring a deleted element back: the delete stands and the local reference is dropped, exactly as under PreferIncoming.

| | |
| --- | --- |
| **You** | point `book.writtenBy` at `author` |
| **They** | delete `author` |
| **Policy** | `PreferLocal` |
| **Result** | Merged. The policy decided 1 conflict. |
| **The model afterwards** | `author` is gone |
| **Left for you to commit** | nothing |

### `double-delete-converges`

Both sides delete the same element — a concurrent delete converges (the element is gone) with no decision.

| | |
| --- | --- |
| **You** | delete `author` |
| **They** | delete `author` |
| **Policy** | `AbortOnHardConflict` |
| **Result** | Merged. Nothing collided, so the policy decided nothing. |
| **The model afterwards** | `author` is gone |
| **Left for you to commit** | nothing |

### `featuremap-add-ref-vs-delete-target-abort`

Local adds a feature-map entry referencing an element the incoming side deletes — a hard conflict aborts.

| | |
| --- | --- |
| **You** | add the `borrowed` entry `b1` to `lib.content` at position 0 |
| **They** | delete `b1` |
| **Policy** | `AbortOnHardConflict` |
| **Result** | Stopped on 1 conflict for you to resolve. Nothing changed: your edits are still local and theirs are not applied. |

### `harvest-delete-vs-edit-prefer-incoming`

Local edits an element the incoming side deletes; PreferIncoming: the delete wins, the edit is dropped.

| | |
| --- | --- |
| **You** | set `x.name` to "local" (was "old") |
| **They** | delete `x` |
| **Policy** | `PreferIncoming` |
| **Result** | Merged. The policy decided 1 conflict. |
| **The model afterwards** | `x` is gone |
| **Left for you to commit** | nothing |

## A reference that holds one target

Two people point the same single-valued reference somewhere.

### `harvest-singleref-different-targets-prefer-local`

Each side points the 1:1 reference at a different target; PreferLocal keeps the local target.

| | |
| --- | --- |
| **You** | point `src.reference` at `p1` |
| **They** | point `src.reference` at `p2` |
| **Policy** | `PreferLocal` |
| **Result** | Merged. The policy decided 1 conflict. |
| **The model afterwards** | `src.reference` is `p1` |
| **Left for you to commit** | point `src.reference` at `p1` (was `p2`) |

### `harvest-singleref-same-target-converges`

Both sides set the same 1:1 reference target — converges with no policy needed.

| | |
| --- | --- |
| **You** | point `src.reference` at `t` |
| **They** | point `src.reference` at `t` |
| **Policy** | `PreferLocal` |
| **Result** | Merged. Nothing collided, so the policy decided nothing. |
| **The model afterwards** | `src.reference` is `t` |
| **Left for you to commit** | nothing |

## Lists of references and lists of values

Adds, removes and reorders of the same list. A list marked unique is merged as a set; position is kept where it can be.

### `harvest-multiref-adds-different-elements-automerge`

Concurrent adds of different targets to a 1:N reference auto-merge — no hard conflict, no decision.

| | |
| --- | --- |
| **You** | add `x` to `a.nonContained_1ToN` at position 0 |
| **They** | add `y` to `a.nonContained_1ToN` at position 0 |
| **Policy** | `AbortOnHardConflict` |
| **Result** | Merged. Nothing collided, so the policy decided nothing. |
| **The model afterwards** | `a.nonContained_1ToN` is [`x`, `y`] |
| **Left for you to commit** | add `x` to `a.nonContained_1ToN` at position 0 |

### `moveattr-reorder-vs-add`

Local reorders a multi-valued attribute while incoming appends to it — a reordering and an addition over the same indexed list, which is where an index recorded against the pre-merge state goes wrong if the rebase does not adjust it.

| | |
| --- | --- |
| **You** | move "a" in `list.tags` from position 0 to 1 |
| **They** | add "c" to `list.tags` at position 2 |
| **Policy** | `PreferLocal` |
| **Result** | Merged. Nothing collided, so the policy decided nothing. |
| **The model afterwards** | `list.tags` is ["b", "a", "c"] |
| **Left for you to commit** | move "a" in `list.tags` from position 0 to 1 |

### `moveref-concurrent-opposite-moves`

Both sides reorder the same multi-reference to different orders — and the merger COMPOSES them rather than reporting a conflict: [item,b1,author] becomes [author,b1,item], which is neither side's intended order but the result of rebasing the second move onto the first. The fixture exists to pin that, because it is a semantic choice rather than an obvious one, and nothing else in this corpus states it. Three entries, because over two every move yields the same permutation and the two sides would agree by accident.

| | |
| --- | --- |
| **You** | move `item` in `list.items` from position 0 to 2 |
| **They** | move `author` in `list.items` from position 2 to 0 |
| **Policy** | `PreferLocal` |
| **Result** | Merged. Nothing collided, so the policy decided nothing. |
| **The model afterwards** | `list.items` is [`author`, `b1`, `item`] |
| **Left for you to commit** | move `item` in `list.items` from position 1 to 2 |

### `multiattribute-concurrent-add-automerge`

Both sides add a distinct value to a unique multi-valued attribute — set-union rides both along, no decision.

| | |
| --- | --- |
| **You** | add "urgent" to `list.tags` at position 0 |
| **They** | add "review" to `list.tags` at position 0 |
| **Policy** | `PreferLocal` |
| **Result** | Merged. Nothing collided, so the policy decided nothing. |
| **The model afterwards** | `list.tags` is ["urgent", "review"] |
| **Left for you to commit** | add "urgent" to `list.tags` at position 0 |

### `multiref-concurrent-add-same-target`

Both add the same target to a unique multi-reference — set-union converges with no hard conflict.

| | |
| --- | --- |
| **You** | add `item` to `list.items` at position 0 |
| **They** | add `item` to `list.items` at position 0 |
| **Policy** | `PreferLocal` |
| **Result** | Merged. Nothing collided, so the policy decided nothing. |
| **The model afterwards** | `list.items` is [`item`] |
| **Left for you to commit** | nothing |

## Maps

Two people put into the same map. Different keys merge; the same key is a conflict.

### `map-element-keyed-disjoint-keys`

Both sides put into a map whose KEYS are elements, at different keys — the merger rides both along. The fixture exists for the key's wire shape as much as for the merge: a map key is encoded by encodeValue, so an element key travels as {k:"ref"} and not as the {ref:...} a reference-valued map ENTRY carries.

| | |
| --- | --- |
| **You** | put `b1` → "local" in `lib.byElement` (was "seed") |
| **They** | put `author` → "incoming" in `lib.byElement` (a new key) |
| **Policy** | `PreferLocal` |
| **Result** | Merged. Nothing collided, so the policy decided nothing. |
| **The model afterwards** | `lib.byElement` is [`b1` → "local", `author` → "incoming"] |
| **Left for you to commit** | put `b1` → "local" in `lib.byElement` (was "seed") |

### `map-element-keyed-same-key-conflict`

Both sides put a different value at the SAME element key — key equality is over ModelElementId rather than over a string, which is the part a string-keyed fixture cannot reach. PreferLocal decides it.

| | |
| --- | --- |
| **You** | put `b1` → "local" in `lib.byElement` (was "seed") |
| **They** | put `b1` → "incoming" in `lib.byElement` (was "seed") |
| **Policy** | `PreferLocal` |
| **Result** | Merged. The policy decided 1 conflict. |
| **The model afterwards** | `lib.byElement` is [`b1` → "local"] |
| **Left for you to commit** | put `b1` → "local" in `lib.byElement` (was "incoming") |

## Feature maps

Mixed-content lists, where each entry names the feature it belongs to.

### `featuremap-concurrent-add-datatype`

Both sides add a distinct datatype entry to the same feature map — the merger reconciles the two adds.

| | |
| --- | --- |
| **You** | add the `note` entry "a" to `lib.content` at position 0 |
| **They** | add the `note` entry "b" to `lib.content` at position 0 |
| **Policy** | `PreferLocal` |
| **Result** | Merged. Nothing collided, so the policy decided nothing. |
| **The model afterwards** | `lib.content` is [`note` "a", `note` "b"] |
| **Left for you to commit** | add the `note` entry "a" to `lib.content` at position 0 |

### `movefeaturemap-reorder-vs-add`

Local reorders a feature map while incoming appends an entry — the feature-map twin of moveattr-reorder-vs-add, over entries rather than plain values.

| | |
| --- | --- |
| **You** | move the `note` entry "n1" in `list.content` from position 0 to 1 |
| **They** | add the `note` entry "n3" to `list.content` at position 2 |
| **Policy** | `PreferLocal` |
| **Result** | Merged. Nothing collided, so the policy decided nothing. |
| **The model afterwards** | `list.content` is [`note` "n2", `note` "n1", `note` "n3"] |
| **Left for you to commit** | move the `note` entry "n1" in `list.content` from position 0 to 1 |

## Edits grouped into one action

Several operations recorded as one composite, which the merge keeps or drops together.

### `composite-independent-merge`

A composite wrapping two sub-operations on disjoint features, against an incoming edit to a third — the wrapper must rebase as a unit and BOTH sub-operations must land. A fixture reading only one of them would pass on a composite that lost half of what it wrapped.

| | |
| --- | --- |
| **You** | as one grouped edit: set `list.title` to "local" (was "orig"); add "z" to `list.tags` at position 2 |
| **They** | set `item.label` to "incoming" |
| **Policy** | `PreferLocal` |
| **Result** | Merged. Nothing collided, so the policy decided nothing. |
| **The model afterwards** | `list.title` is "local"; `list.tags` is ["a", "b", "z"]; `item.label` is "incoming" |
| **Left for you to commit** | as one grouped edit: set `list.title` to "local" (was "orig"); add "z" to `list.tags` at position 2 |

### `composite-vs-conflicting-edit`

A composite whose sub-operation edits the same attribute the incoming side edits — the conflict has to be detected through the wrapper, not merely on the ops beside it.

| | |
| --- | --- |
| **You** | as one grouped edit: set `list.title` to "local" (was "orig"); add "z" to `list.tags` at position 2 |
| **They** | set `list.title` to "incoming" (was "orig") |
| **Policy** | `PreferLocal` |
| **Result** | Merged. The policy decided 1 conflict. |
| **The model afterwards** | `list.title` is "local"; `list.tags` is ["a", "b", "z"] |
| **Left for you to commit** | as one grouped edit: set `list.title` to "local" (was "incoming"); add "z" to `list.tags` at position 2 |

## Values that have to arrive exactly

Not conflicts: these exist so that a decimal, a timestamp or an awkward string is the same value on the desktop, on the wire and in the browser. Each merges two unrelated edits.

### `attribute-arbitrary-precision`

An independent merge over BigDecimal and BigInteger values, chosen where toString is not the identity on its own input — trailing zeros, negative scale, and the adjusted-exponent threshold where the JDK switches to scientific notation. The fixture exists to hold J2CL's emulation of those rules to the JDK's, which nothing had ever checked.

| | |
| --- | --- |
| **You** | set `ledger.balance` to `1.100` (was `1.10`) |
| **They** | set `ledger.count` to `123456789012345678901234567890` (was `1`) |
| **Policy** | `PreferLocal` |
| **Result** | Merged. Nothing collided, so the policy decided nothing. |
| **The model afterwards** | `ledger.balance` is `1.100`; `ledger.count` is `123456789012345678901234567890` |
| **Left for you to commit** | set `ledger.balance` to `1.100` (was `1.10`) |

### `attribute-double-formatting`

An independent merge whose values are doubles chosen where Java's and JavaScript's number-to-string algorithms disagree, plus the non-finite and 64-bit values no JSON number could carry — the fixture exists to hold the numeric wire form to the transpiled engine, not to exercise the merger.

| | |
| --- | --- |
| **You** | set `sensor.fraction` to `0.30000000000000004` (was `0.1`) |
| **They** | set `sensor.scale` to `2.5` (was `2.0`) |
| **Policy** | `PreferLocal` |
| **Result** | Merged. Nothing collided, so the policy decided nothing. |
| **The model afterwards** | `sensor.scale` is `2.5`; `sensor.fraction` is `0.30000000000000004` |
| **Left for you to commit** | set `sensor.fraction` to `0.30000000000000004` (was `0.1`) |

### `attribute-float-narrowing`

An independent merge over float values. Encoding widens a float to double and decoding narrows it back, so this exists to hold J2CL's narrowing — implemented with Math.fround — to the JVM's, at the boundaries where the two could disagree.

| | |
| --- | --- |
| **You** | set `gauge.reading` to `0.2` (was `0.1`) |
| **They** | set `gauge.trim` to `1.5` (was `1.0`) |
| **Policy** | `PreferLocal` |
| **Result** | Merged. Nothing collided, so the policy decided nothing. |
| **The model afterwards** | `gauge.reading` is `0.2`; `gauge.trim` is `1.5` |
| **Left for you to commit** | set `gauge.reading` to `0.2` (was `0.1`) |

### `attribute-instant-precision`

An independent merge over Instant values, at each fractional-second width ISO-8601 prints differently and on both sides of the epoch — the analogue of BigDecimal's scale rules, and the one kind whose emulation might not exist at all.

| | |
| --- | --- |
| **You** | set `schedule.startedAt` to `2023-11-14T22:13:20.123456789Z` (was `1970-01-01T00:00:00Z`) |
| **They** | set `schedule.endedAt` to `1970-01-01T00:00:01.500Z` (was `1970-01-01T00:00:01Z`) |
| **Policy** | `PreferLocal` |
| **Result** | Merged. Nothing collided, so the policy decided nothing. |
| **The model afterwards** | `schedule.startedAt` is `2023-11-14T22:13:20.123456789Z`; `schedule.endedAt` is `1970-01-01T00:00:01.500Z` |
| **Left for you to commit** | set `schedule.startedAt` to `2023-11-14T22:13:20.123456789Z` (was `1970-01-01T00:00:00Z`) |

### `attribute-scalar-kinds`

An independent merge over the remaining scalar kinds — boolean, short, byte and element-id-as-value — at the boundaries where a narrowing cast could disagree.

| | |
| --- | --- |
| **You** | set `dials.editedFlag` to `false` (was `true`) |
| **They** | set `dials.editedShort` to `2` (was `1`) |
| **Policy** | `PreferLocal` |
| **Result** | Merged. Nothing collided, so the policy decided nothing. |
| **The model afterwards** | `dials.editedFlag` is `false`; `dials.editedShort` is `2` |
| **Left for you to commit** | set `dials.editedFlag` to `false` (was `true`) |

### `attribute-text-escaping`

An independent merge over strings and chars that exercise Json.writeString — every escape in its table, the control characters below 0x20 it spells as \u, and non-ASCII it emits raw. The corpus's 67 string values were ten lowercase ASCII words, so none of that code had ever crossed the boundary.

| | |
| --- | --- |
| **You** | set `text.editedLocal` to "a\"b" (was "a") |
| **They** | set `text.editedIncoming` to "a\\b" (was "b") |
| **Policy** | `PreferLocal` |
| **Result** | Merged. Nothing collided, so the policy decided nothing. |
| **The model afterwards** | `text.editedLocal` is "a\"b"; `text.editedIncoming` is "a\\b" |
| **Left for you to commit** | set `text.editedLocal` to "a\"b" (was "a") |

### `create-with-long-attributes`

Incoming creates an element holding long values, and sets a long that was unset — the shape of a File node's size. Every other long in the corpus replaced a long, so none had been compared with a missing value, and J2CL's Long.equals(null) throws where the JVM's returns false.

| | |
| --- | --- |
| **You** | nothing |
| **They** | create `file:attachment`; set `item.count` to `7` |
| **Policy** | `PreferLocal` |
| **Result** | Merged. Nothing collided, so the policy decided nothing. |
| **The model afterwards** | `item.count` is `7`; `file:attachment` is new |
| **Left for you to commit** | nothing |
