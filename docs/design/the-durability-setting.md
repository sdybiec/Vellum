# The durability setting

*One boolean out of seventy-three, why it behaves unlike the rest of them, and the question its default is
quietly answering.*

`vellum.db.force-writes` turns on the mechanism in [the forcing filesystem](the-forcing-filesystem.md), through
the seam in [the storage-durability SPI](the-storage-durability-spi.md). This note is about the *setting* — the
part an operator actually touches, and the only part most of them will ever see.

---

## 1. A durability key is unlike the other seventy-two

Vellum's config surface is 78 keys. Almost all of them change something an operator can observe: a port opens, a
budget binds, a cache holds more, a campaign runs faster. Get one wrong and the system tells you, usually
immediately and usually loudly.

This one is different in a way that decides everything else about its design:

> **It changes a guarantee rather than a behaviour.** A node with it off and a node with it on are
> indistinguishable — same throughput to within a few milliseconds a commit, same API, same metrics, same test
> results — until a machine loses power, which may be never.

So the ordinary config affordances do not help here. There is no "try it and see", no canary that reveals the
difference, and no failing request to investigate. Everything below follows from having to make an invisible
setting legible by other means — the two places it is now visible, the startup banner (§6) and the forced-write
counter (§7), are both there deliberately, because nothing about the setting would surface either on its own.

## 2. One boolean, three outcomes

The key is a boolean because the operator's intent is binary: *I want acknowledged commits to survive a power
cut.* What is not binary is the engine's situation, so the setting resolves three ways:

| Situation | Outcome |
|---|---|
| A provider can force writes (file-backed H2) | Forced — the URL is routed through the forcing filesystem |
| The engine is already durable (PostgreSQL) | **No-op, with a reason** — nothing added, nothing refused |
| Nothing can assure this datastore | **Refuses to start** |

Keeping the *key* binary while the *answer* has three cases is deliberate. An operator asking for durability
should not have to know which engine needs what — that is the system's job, and encoding it in the key
(`force-writes=filesystem|engine|none`) would make every deployment restate a fact the code already knows.

The third row is the unusual one. Refusing to boot rather than falling back is rare here: the only other
settings that do it are `vellum.encryption.at-rest` without a keyring or a datastore,
`vellum.db.migrate=verify` against a schema that is not exactly current, and an auth provider chain missing the
companion keys its provider needs.

The reasoning is [the SPI note](the-storage-durability-spi.md) §4: falling back would hand the operator the
exact configuration they configured *against*, and the first evidence would be a power cut.

## 3. Why it is not hot-reloadable

Seven of the 73 keys are mutable at runtime. This is not one, and should not become one.

The forcing filesystem is selected by a scheme in the JDBC URL, which is read once when the datasource is built.
Flipping the setting live would mean rebuilding the datasource and reopening the store underneath a running
node — and the honest version of that is a restart.

The temptation is to mark it mutable anyway and quietly apply it to *new* connections. That would be worse than
not supporting it: an operator who set it at 3 a.m. during an incident would see the key change, see no error,
and still be running a store opened without it.

> **A setting that reports itself changed and is not is the only thing worse than one that cannot change.**

## 4. The cost lives in the key's own description

The schema entry says what it costs, in the schema, not only in a note:

> *fsync every store write so a power cut cannot lose an acknowledged commit. H2 does not fsync on commit at any
> WRITE_DELAY, so a file-backed node is process-crash durable and not power-loss durable without this. Costs
> ~3.2 fsyncs per commit; needs a StorageDurability provider on the classpath (repository-h2 for H2) and refuses
> to start without one.*

That is long for a key description and it is the right length. The description is rendered into
[the config reference](../config-reference.md), which is where somebody decides — and a decision about trading
commit latency for a durability guarantee cannot be made from the word `false`. **Putting the price anywhere
else means the person paying it reads the price after choosing.**

## 5. The default is the undurable one, and that is a choice

`false`. It is worth being honest that this is arguable rather than obvious.

**For `false`.** Turning it on costs about 3 ms of commit latency on a device where an fsync is ~1 ms, and
flipping a default silently re-prices every existing file-backed deployment. A new capability that changes
performance should be opted into.

**For `true`, which is the stronger case.** The safe default for a durability setting is the durable one. And
there is an internal inconsistency that settles it on the merits: **the client already fsyncs its pending log
per record** — `DurablePendingLog`'s sync-each policy, at the same ~1 ms — so a default-`false` server discards,
on power loss, exactly the durability the client has been paying for. The two halves of the same product
disagree about whether an acknowledged edit should survive a power cut.

> A system whose client pays for a guarantee its server then drops is not making a performance trade-off. It is
> making the trade-off twice, in opposite directions, and getting the cost of one with the benefit of neither.

The position this note takes: `false` is defensible as a *migration* stance and not as a destination. What it
should not be is unexamined — which is what a default becomes the moment nobody writes down why it is what it
is.

[The durability default](the-durability-default.md) takes that argument further and reaches a different
obstacle: the reason `false` cannot simply be flipped is not the latency, it is that this key refuses to boot
when it cannot be honoured, and a default is not a request.

## 6. The banner announces which posture you are in

A node's startup banner already reported its **security** posture in plain language, per port, on every boot,
and said nothing about its **durability** posture — so an operator had to already know the setting existed in
order to discover they did not have it.

> `[plaintext]` is on the banner because shipping unencrypted by accident is a thing that happens to people.
> Shipping non-durable by accident is also a thing that happens to people, and it is quieter.

It now carries a durability marker beside the ports' own, in the same bracketed form:

```
Vellum node up — repository :8080 [TLS], admin :8081 [plaintext] (fleet, shared database (pool 10)) [no forced writes]
```

| Marker | What it claims |
|---|---|
| `[forced writes]` | A provider is fsyncing every store write |
| `[engine-durable by default]` | The engine acknowledges after a durable write **in its default configuration** |
| `[no forced writes]` | Vellum is adding nothing — a statement about Vellum, not a verdict on the engine |
| *(none)* | No datastore; the banner already says `standalone, in-memory` |

The last row is a choice rather than an omission. `standalone, in-memory` says more than any durability marker
could, and `[no forced writes]` there would imply that forcing writes was the missing piece. Every node with a
datastore carries a marker and only those do, so absence reads as "nothing to sync" rather than "not checked".

Three further things about the design were not obvious before writing it.

**It reads the outcome, not the setting.** The posture is decided by comparing the URL the operator configured
against the URL the node actually opened — a provider that forced writes did so by rewriting the URL, so the
rewrite *is* the evidence. A banner that re-read `vellum.db.force-writes` instead would be capable of announcing
a setting that failed to take effect, which is the §3 failure wearing a different hat. It also keeps the
launcher from knowing what a rewrite looks like: it knows only that something changed.

**It cannot ask the SPI what the posture is.** A forcing provider's `assure` *installs* its remedy, so resolving
the posture through the provider chain would change the posture by printing it. The banner asks the driver-free
fact table (`AlreadyDurableEngines.durableByDefault`) instead, which is a lookup rather than a mechanism.

> **A report that alters what it reports is not a report.**

**"by default" is load-bearing.** A PostgreSQL running `synchronous_commit=off` is not power-loss durable and
looks identical from a JDBC URL. `[engine-durable]` would turn an assumption into a claim; the longer marker
says what was assumed, which is §7 of [the SPI note](the-storage-durability-spi.md) in four words.

The one thing the marker deliberately does not claim is that forcing is *happening* — that is §7, and no line
printed at boot could answer it.

## 7. Enabled is not engaged

Even with the key set, a provider present, and `[forced writes]` on the banner, "configured" and "working" are
different claims. The H2 provider counts forced writes for exactly this reason: a filesystem that registered and
is never reached looks identical — from the config *and from the banner* — to one doing its job.

The banner closes the first gap and not the second, and it is worth being precise about which. It answers *did
this node boot with a durability provider installed?* It cannot answer *is that provider being reached?*,
because it is printed once, before the store has done any work.

That counter is the only way to answer *is it actually happening?* without cutting power to a machine. It is the
same discipline as §1 — an invisible property needs a deliberate window, because the default state of an
invisible property is "assumed".

## 8. If you are setting it

1. **Set it on any file-backed deployment you would be unhappy to lose commits from.** The cost is latency, not
   throughput, and it is a few milliseconds.
2. **Keep `;WRITE_DELAY=0` as well.** The two are orthogonal — one governs when H2 hands bytes to the
   filesystem, the other what happens to them next — and there is a guard on the first because documentation
   drifted off it once.
3. **Expect a restart**, not a reload.
4. **Setting it on PostgreSQL is harmless and honest.** It resolves to a no-op with a stated reason rather than
   a refusal, which is what makes one configuration shareable between a development box and production.
5. **Check the forced-write counter**, not the config, when you want to know it is working.
6. **Read the banner, but do not read it as proof of work.** `[no forced writes]` on boot is how you find out
   you do not have it; `[forced writes]` tells you a provider is installed, not that it is being reached. For
   that, rule 5.
