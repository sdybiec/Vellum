# The durability default

*Why `vellum.db.force-writes` defaults to `false`, what this repository's other seventy-two defaults say about
whether it should, and the discovery that the argument was about the wrong string.*

[The durability setting](the-durability-setting.md) §5 left one thing argued and unresolved: the default is
`false`, the case for `true` is stronger on the merits, and the position taken was that `false` is "defensible as
a migration stance and not as a destination". This note does the work that sentence deferred — and finds that
the reason `false` cannot simply be flipped is not the one §5 gave.

---

## 1. A default is a claim about deployments you have not met

Every default in a configuration schema is a sentence of the form *most people running this want X*, written by
somebody who has met none of them. It is the highest-leverage line in the system: a key nobody sets is a key
whose default **is** the behaviour, everywhere, forever.

That leverage is why a default deserves an argument rather than an inheritance, and why the interesting question
is never "which value?" on its own. It is: *what would have to be true for the other value to be right, and what
would it cost to find out?*

## 2. There are two defaults, and only one of them runs

Before arguing about the value, it is worth knowing where the value lives. It lives in two places.

The schema says one:

```java
ConfigKey.optional(DB_FORCE_WRITES, "false", "fsync every store write so a power cut cannot …")
```

The launcher says the other:

```java
cfg.getBoolean(VellumConfigKeys.DB_FORCE_WRITES, false)
```

`Config.getBoolean(key, fallback)` is `find(key).map(…).orElse(fallback)`. **It never consults the schema.**
`ConfigSchema` is read by `validate()` — which uses it for required-ness — and by `toMarkdown()`, which renders
[the config reference](../config-reference.md). Nothing else. So the schema's `defaultValue` is *documentation*,
and the effective default is the literal at each call site.

This was measured rather than reasoned: changing the schema entry to `"true"`, rebuilding and booting a node with
no configuration produced

```
Vellum node up — repository :8080 [plaintext], admin :8081 [plaintext] (standalone, in-memory)
```

— the same node, forcing nothing. The config reference would have said `true` and every deployment would have
gone on running with `false`.

> **A default stated twice is a default that can be changed once.** They agree today for every key that
> carries one, and they agree because people have kept them in step, not because anything requires it — one
> had already come apart, and [the schema fallback](the-config-schema-fallback.md) §3 is where it was found.

The practical consequence for §5's argument is sharper than it looks: the debate about whether the default
should be `true` was, strictly, a debate about a string in a generated document. Flipping *the default* means
changing the call site, and changing the schema so the documentation still tells the truth.

## 3. What this surface actually defaults to

The config surface is **78 keys** (the schema's own count, not the reference doc's tables — see §7). Of
those, 37 carry a stated default and 38 have none;
three are required and seven are runtime-mutable. Eight are booleans, and the split is the interesting part:

| Boolean key | Default |
|---|---|
| `vellum.cache.enabled` | `true` |
| `vellum.db.resilience` | `true` |
| `vellum.db.force-writes` | `false` |
| `vellum.events.enabled` | `false` |
| `vellum.presence.enabled` | `false` |
| `vellum.encryption.at-rest` | `false` |
| `vellum.admin.console` | `false` |
| `vellum.store.reencode-on-read` | `false` |

Six off, two on. Add the 35 keys with no default at all — TLS keystores, the rate limiter, the admission cap,
the WORM retention floor, the residency region — and the house pattern is plain: **this system ships permissive
and expects to be configured.** Defaults that are on are on because leaving them off would be a performance
cliff (`cache.enabled`) or a reliability one (`db.resilience`), not because they protect anything.

So `force-writes=false` is not an outlier. It is the pattern. The question is whether the pattern is right here,
and the schema itself contains the test.

## 4. The rule is already written down, in a key description

One key breaks the pattern deliberately, and says why in its own description:

> `vellum.request.max-bytes`, default 256 MiB — *"Unlike the other edge controls this defaults to ON: an RPC
> skeleton deserialises a call's whole argument graph before any guarded code runs, so **an absent ceiling is
> unbounded decoding rather than a neutral default**."*

That is the rule, and it generalises cleanly:

> **A setting may default to off when its absence is a neutral state. It must default to on when its absence is
> itself a choice with a cost.**

Applied to the other boolean defaults, the rule sorts them correctly and without special pleading. Absent
`events.enabled`, no one is subscribed to anything: neutral. Absent `presence.enabled`, no one sees a cursor:
neutral. Absent `admin.console`, nothing reads stdin: neutral. Absent `store.reencode-on-read`, old blobs stay
in their old format and are read correctly: neutral. `encryption.at-rest` is the one genuinely hard case, and
its default is not a judgement about safety — enabling it over a populated store makes that store unreadable, so
the key documents itself as an **irreversible direction of travel**. Off is the only value that can be a default
for a setting you cannot change later.

Absent `force-writes`, a file-backed node **acknowledges commits it can lose**. That is not a neutral state. By
the repository's own stated test, applied to the key beside it, `false` fails.

### It is not the only one that fails

`vellum.drain.timeout` defaults to `0s`, and its description says what that means:

> *"the default of 0s severs whatever is in flight, which for a large commit is a client-visible failure on
> every node restart."*

Two key descriptions in this schema argue against their own defaults. Neither is hiding anything — both are
unusually candid, and that candour is what makes them findable — but a description that explains why its default
is harmful is a note-to-self that was never actioned.

> A default nobody has argued for is not "the conservative choice". It is the choice nobody made.

## 5. Why `true` is not the mirror image of `false`

Here is the part §5 of the setting note got wrong by omission. It framed the cost of flipping as **latency**:
~3 ms a commit, re-priced across every existing file-backed deployment. That is a real cost and it is not the
blocking one.

The blocking one is that this key **refuses to boot** when it cannot be honoured. That is a deliberate design,
argued in [the SPI note](the-storage-durability-spi.md) §4: falling back would hand the operator the exact
configuration they configured against, and the first evidence would be a power cut. It puts this key in a small
group — `vellum.encryption.at-rest` refuses without a keyring or a datastore, `vellum.db.migrate=verify` refuses
against a schema that is not exactly current, and an auth provider chain refuses without the companion keys its
provider needs.

Refusing is right for a **request**. A default is not a request. A `true` default would mean that any deployment
without `repository-h2` on its classpath stops starting — on an upgrade, having changed nothing and asked for
nothing.

> **A setting that refuses to boot cannot have a safe default until it can tell "the operator asked for this"
> from "nobody said otherwise."** A boolean cannot tell those apart. That is the actual obstacle, and it is a
> property of the key's shape rather than of its value.

This also explains why §5's verdict was right for a reason §5 did not give. `false` is defensible as a migration
stance not because operators need time to absorb 3 ms, but because the key has no way to express the thing a
safe default would have to mean.

## 6. The shape that would work, and why it is available now

A boolean has two values and this key needs three states: *do not*, *do if you can*, *do or refuse*. The third
value is what a safe default requires:

| Value | Meaning |
|---|---|
| `off` | As today's `false` |
| `auto` **(the candidate default)** | Force where a provider can, no-op where the engine is already durable or there is no store, and **say which on boot** |
| `require` | As today's `true` — refuse rather than run unassured |

`auto` is the safe default because its failure mode is not a refusal and not a silent shortfall — it is a stated
posture. That distinction is doing all the work, and it is only available because of what was built last:

The startup banner now prints `[forced writes]` / `[engine-durable by default]` / `[no forced writes]` on every
boot, derived from the URL the node actually opened ([the durability setting](the-durability-setting.md) §6).
Without it, `auto` would be precisely the silent fallback the SPI note refuses — a node that quietly did less
than asked and told nobody. With it, a node that could not force writes says so, in the same line, every time it
starts.

> The banner was built to close a reporting gap. What it actually unlocked was a default: **you cannot safely
> degrade until you can announce that you degraded.**

**It is not built.** The reason is the one that applies to every default: changing what unconfigured deployments do
is the widest-blast-radius change available, and it belongs in a turn where that is the subject rather than as a
rider on a note about it.

## 7. Two findings, and what the one precedent cost

**The surface is 73 keys, not 78.** The setting note, the design index, the rendered index and the audit
ledger's row for it all said 78. The count included the config reference's *secret environment variables* table, whose five rows
— the database password, the three TLS passwords, the keyring master — are all keys already counted in the Keys
table above it. Checked two ways that do not share a failure: the generated table has 73 rows, and
`VellumConfigKeys.SCHEMA` holds 73 `ConfigKey` entries (1 required + 2 secret + 3 optional-secret + 60 optional +
7 mutable-optional). Those are the figures as measured on the day; the surface has grown since (75 at the
time of writing, the two soft-conflict keys), which is what the pins below exist to keep true rather than
something to re-edit here. Corrected in all four places, and `ConfigSurfaceClaimsTest` now holds the line
three ways: no document may state *more* keys than the schema holds — a partial count is never larger than the
whole, so that rule needs no exemption list; the four documents that state the total are pinned to the schema's
own count; and every row of the reference's secret table must name a key already in the Keys table. The third
goes after the mechanism rather than the symptom, because the wrong count was not carelessness — the page ends
with a second table whose rows look exactly like key rows, and counting the rows that look like keys is the
natural thing to do.

**The documented default is not the effective default** — §2, measured. The boolean half of that is now checked:
the same test asserts every boolean key's schema default against the literal its production call sites pass. It
proved itself immediately and by accident: the first run after it was written failed, reporting that
`vellum.db.force-writes` was documented `true` and passed `false` — the schema flip from §2 was still in an
installed jar after being reverted in the source. **The check's first catch was a real divergence nobody had
introduced on purpose**, which is the most it could have been asked to demonstrate. The
wider version — every key, including durations and byte budgets — is not, and the durable fix is to let `Config`
fall back to the schema so there is one statement rather than two. That changes how every defaulted key resolves at once, and
is taken up in [the config schema fallback](the-config-schema-fallback.md).

A further scan found nothing, which is worth saying rather than omitting: every key carrying a schema default is
read somewhere in production, so there is no default documenting a behaviour that does not exist.

### What changing a default actually cost, the one time it happened here

The snapshot cache moved from something you opted into in code to something on by default in configuration
(`vellum.cache.enabled=true`, a 256 MB budget). The cost that showed up was not a re-priced deployment. It was
that `docs/snapshot-cache.md` went on describing the old world — *"opt-in — wrap the store with a
`CachingPersistenceProvider`"*, options table reading **Enabled: off** — until an audit caught it. An operator
sizing heap from that page would have under-budgeted by exactly 256 MB, from the page written to stop them doing
that.

> **The cost of changing a default is paid in documentation, not in latency.** Everything that reads the old
> value is a sentence somewhere, and nothing fails when a sentence goes stale.

## 8. If you are choosing a default

1. **Ask whether absence is neutral.** If the unset state is itself a choice with a cost, the default is wrong
   and the key description should say so out loud rather than explaining itself.
2. **Write the argument down beside the key.** Both of this schema's candid descriptions became findable because
   somebody wrote the cost into the entry; the ones that inherited a value are the ones nobody can now review.
3. **Check where the default actually lives.** In this codebase it is the call site, not the schema — so a
   change in the schema alone is a documentation change wearing a behaviour change's clothes.
4. **A fail-fast key cannot have a safe default.** Not until it can distinguish a request from an inheritance;
   until then the safe value is unreachable, however right it is.
5. **Make degradation announceable before you make it automatic.** A default that silently does less is worse
   than one that does nothing, because it also removes the reason to look.
6. **Budget the documentation, not the milliseconds.** Count the sentences that state the old value; that is the
   real size of the change.
