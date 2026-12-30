# The pending log

*For anyone implementing the durability seam on a new platform, and for anyone reasoning about what a crash
costs a user.*

An offline Vellum client holds two durable things, and keeping them apart is the design:

| | Is | Changes |
|---|---|---|
| **The base snapshot** | The state as of a committed version | On sync |
| **The pending log** | The uncommitted operations recorded since | On every edit |

Local state is the first replayed through the second. That separation is why a corrupt base is repairable
without losing uncommitted work, why two branches need two slots, and why the log is the piece with the hard
durability requirements — it is the only record of work nobody else has.

The full offline architecture is [the offline-client specification](vellum-offline-client.md). This is about the
log.

---

## 1. The contract, which is narrower than "it persists"

Three sentences do most of the work:

- **`append` makes an operation durable across a process restart before it returns.**
- The fsync policy — per-record or batched — is the implementation's concern, surfaced only through an explicit
  `flush`.
- **`readAll` must drop a torn trailing record, never half-apply it.**

The first is a *synchronous* obligation, and §4 is about how much that one word decides.

The third is the one people under-specify. A crash during an append leaves a partial record, and there are three
things an implementation could do with it: return it, fail, or discard it. Only discarding is right — the
operation was never acknowledged to the user, so losing it loses nothing anyone was promised, while returning
half of it corrupts the replay.

## 2. Framing is what makes "torn" detectable

Each operation is one **length-prefixed record**: a four-byte big-endian length, then the serialized bytes.
`append` always writes a whole record.

That is the entire mechanism. A length prefix or body running past end-of-file is a partial write, unambiguously,
and recovery stops there. The store never interprets an operation's structure — it frames and unframes opaque
bytes, and the engine on either side produces them.

The browser port matches the framing **byte for byte**, and the reason is worth stating: a log written by one
side is readable by the other. That is not a portability nicety in a system whose engine is the same engine
transpiled; it is what makes the two implementations one implementation with two backings.

## 3. The log and the header are one seam

Alongside the operations sits a small header: the space's project id, its base version, and **the in-flight
commit token**.

They are co-persisted at one location and always written together, deliberately. Recovery needs both, and a
header that disagrees with its log is worse than having neither — it describes a state that never existed.

The commit token is the interesting field. It is what makes recovery **exactly-once** when a commit was
acknowledged by the server but the acknowledgement never arrived: on reopen the client re-commits with the same
token and the server deduplicates. Without it in the durable header, a crash in that window either loses the
commit or applies it twice, and a client cannot tell which case it is in. (The two shapes that window takes —
an idempotent operation the algebra can absorb, and a bag add that only the token can save — are in
[the browser torture tiers](the-browser-torture-tiers.md).)

While a merge of another branch waits for its commit, the header also names the version merged
([branching](branching-and-tagging.md#merging-before-committing)). A log that cannot record it must refuse the merge and not drop the
name, because the commit would then look like ordinary edits and the next merge would bring the same changes in again. The
field is absent the rest of the time, so a header without one reads and is written as before.

## 4. Two fsync policies, and a measured cost

| | `append` does | A power loss can drop |
|---|---|---|
| **Per-record** | Write **and fsync** — the record survives power loss before it returns | Nothing |
| **Group commit** | Write only — durable across a *process* restart, since the bytes are in the file | Records written since the last `flush` |

Per-record is correct and costs roughly a millisecond per record, so **an offline edit burst is fsync-bound**.
Group commit amortises one fsync over many records and moves the exposure to a window the *caller* bounds, by
flushing at save points — idle, application close, before a sync.

Torn-record handling is identical under both, because `append` always writes a whole record. That is what lets
the policy be a genuine dial rather than a correctness choice: the two modes differ in *how much recent work a
power cut costs*, and not in whether recovery is sound.

> Note what the group-commit guarantee actually says. "Durable across a process restart" and "durable across a
> power loss" are different claims, and the distinction is the whole reason there are two modes. A document that
> says only "durable" has not said which.

## 5. The contract chooses the browser's storage, not the other way round

This is the part most worth carrying to another platform.

The seam is free of any filesystem type — that is what lets the offline engine transpile. But the *synchronous*
durable-before-return obligation is not negotiable, and in a browser exactly one primitive satisfies it:

> An **OPFS synchronous access handle** is the browser's `FileChannel` equivalent. **IndexedDB is async-only and
> cannot honour this contract**, so it backs the coarser, asynchronous snapshot store instead — not this log.

Two consequences follow that look like unrelated architecture until you see this:

- **The offline engine runs in a Web Worker**, because sync access handles exist only there. The worker boundary
  is not a performance decision.
- **The browser tier uses two different storage technologies for two kinds of durable state**, and the split is
  not arbitrary: the log needs synchronous durability, the snapshot does not.

Opening the handles is asynchronous; every subsequent operation is synchronous, mirroring the desktop
implementation — including both fsync policies.

One further signal falls out for free. OPFS refuses a second sync access handle on the same file, so that
specific rejection **is** the detection of another live worker holding this workspace's log. A platform
constraint doubles as the single-writer check.

## 6. Recovery, and what it reconstructs

Reopening a durable space reads the header and the log, replays the pending operations onto the base state to
reconstruct the pre-crash local state, and re-attaches the log.

Three properties of that sequence are worth naming:

1. **The replay input is the base, not the previous local state.** There is nothing to trust from before the
   crash except two durable artefacts, which is exactly why the split in the opening table exists.
2. **A recovered space is not a special mode.** It re-attaches the same log and carries on; nothing downstream
   knows it was recovered.
3. **The recovered pending must equal what was durable pre-crash** — asserted directly by the torture harness's
   crash axis, on every substrate.

## 7. Implementing the seam elsewhere

1. **Honour the synchronous obligation or say you cannot.** A store that returns before the bytes are durable
   has changed the contract, and the change is invisible until a crash.
2. **Keep the framing byte-identical.** It costs nothing and buys cross-implementation readability.
3. **Discard a torn tail. Never return it, never fail on it.**
4. **Write the header with the log**, at one location.
5. **Offer both fsync policies**, and document which claim each makes — process restart or power loss.
6. **Do not interpret the records.** The store frames opaque bytes; the engine owns their meaning.
