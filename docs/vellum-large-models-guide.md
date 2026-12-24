# Large EMF models with Vellum — opening, keeping and moving them

For a client whose model is hundreds of thousands of elements: a desktop application that opens the same project
at every launch, a tool that moves a whole project from one server to another. Everything here was found by
measuring one such client — Sonoteca, whose 100,000-track library is 628,146 elements — and is held by the
benchmark in [§6](#6-measuring-your-own). The design record is the
[audit ledger](design/design-note-audit-ledger.md), entries of 26 and 27 November 2026.

**The short version.**

1. Open with `EmfWorkspace.resume` from the copy `KeptCopies` kept at the last clean close, and keep a copy at
   every clean close. It is the difference between a checkout and a resume, and it is safe by construction.
2. Checkout over HTTP is already the fast route: `RepositoryHttpClient.checkout` asks for `checkout-binary` and
   falls back to JSON only on an older server. Nothing to configure.
3. Move a whole project with `exportHistory` and `importHistory`. The import has its own size ceiling,
   `vellum.import.max-bytes`, which the operator raises if a history is bigger.

## What it costs

Measured with [`LargeModelOpenBenchmarkTest`](../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/server/LargeModelOpenBenchmarkTest.java)
at 628,146 elements over loopback, an H2 file store, medians of three rounds after a warm one:

| phase | time |
|---|---|
| `client.checkout` (the binary route) | 4.2 s |
| `client.checkoutStream` (the JSON route, streamed) | 5.5 s |
| `EmfWorkspace.checkout` (the route plus building the EMF model) | 6.7 s |
| `KeptCopies.keep` at close | 1.5 s |
| **`EmfWorkspace.resume` from the kept copy** | **3.6 s** |
| each question a resume asks the server: the root's digest, a history chain, an update | 45–48 ms |
| `exportHistory` (the binary route) | 1.5 s |
| `importHistory` (the binary route) | 1.3 s |

The benchmark's model is plain: books with four attributes, shelves referencing them, no containment. **Yours
will cost more.** Sonoteca's library — containment, more features, and its own indexes built over the handle —
took 12.2–15.2 s to check out over HTTP and 4.7–5.9 s to resume, at the same element count. Measure your own
model ([§6](#6-measuring-your-own)) before you plan around either figure.

## 1. Open from what the last session kept

A checkout fetches and builds the whole project. A resume reads the copy the last session wrote, asks the server
whether its history is still the one the copy came from, and fetches only what was committed since.

```java
EmfWorkspace workspace = EmfWorkspace.of(ServerConnection.http(client), clientId, Clock.systemUTC());
KeptCopies kept = KeptCopies.in(dataDirectory.resolve("kept"));

EmfWorkspaceProject project = kept.take(projectId)
        .map(copy -> {
            Resumed resumed = workspace.resume(projectId, metamodel, copy);
            resumed.fullCheckoutBecause().ifPresent(why -> log.info("Checked out in full: " + why));
            return resumed.project();
        })
        .orElseGet(() -> workspace.checkout(projectId, metamodel));

// ... the session ...

// At a clean close, after the last push. A reason is returned, not thrown: the close has still closed.
kept.keep(project).ifPresent(why -> log.info("No copy kept: " + why));
project.close();
```

A runnable version, with a clock around each step, is
[`LargeModelSample`](../repository-clientkit-samples/src/main/java/com/humanfactor/emf/repository/clientkit/samples/LargeModelSample.java):
pointed at a server, it shares a synthetic library and launches twice, printing a checkout and then a resume.

**Why it is safe to do at every launch.**

- **`KeptCopies` keeps the order right.** A copy is two files, `<projectId>.xmi` and `<projectId>.version`, and the
  record is what says a copy exists.
  - `keep` deletes the record before it writes the copy, and writes the record last, atomically. A close cut off
    half-way leaves no copy.
  - `take` deletes the record as it reads it. A copy is offered to one launch, and a session that crashes leaves
    the next launch a checkout. That costs one slow launch, never a project.
- **`keep` refuses uncommitted work**, and says so. Keep after your last push, not instead of it.
- **`resume` refuses a copy it cannot trust**, takes a whole checkout instead, and says why in
  `fullCheckoutBecause`. That covers:
  - a copy of another project;
  - a file that cannot be read;
  - a version the server does not have;
  - a server whose history at that version is not the one the copy was kept from.
- **What the history check is for.** Version ids are a counter, so `v41` on a restored or different server can
  be another model entirely. The record's second line is the *lineage*: the digest stored with the project's
  first version, and the history chain at the kept version. Resume compares it with what the server says. A
  record with no lineage, written before lineages were kept, is never resumed from.
- **A server that cannot be reached postpones the history check; it does not skip it.** The copy opens from the
  file alone, at its own version and without catching up, and `historyUnconfirmed()` is true. The handle's first
  sync verb asks the server before anything is sent or applied, and throws `KeptHistoryDiffersException`,
  changing nothing, if the history is not the copy's. A record with no lineage still needs the server.
- **`openKept` opens a copy the same way when you ask for it.** Use it when `resume` can't help and the user has
  uncommitted work in the copy, such as when the project was deleted from the server: `resume` would try to check
  the project out, and fail. There is no checkout to fall back to, so a copy that can't be read fails.
- **Nothing read from the copy is recorded as an edit.** The catch-up applies through the same path an open
  handle uses for somebody else's commits.

**The directory is derived state.** Throw it away whenever you like, for example on restoring a server from a
backup; the next launch checks out.

**`dirty()` is the question to ask before a close that wants to keep.** A handle with uncommitted work keeps
nothing, and a resumed handle starts clean.

## 2. The checkout route

`RepositoryHttpClient.checkout` — and so `EmfWorkspace.checkout` over `ServerConnection.http` — asks for
`GET /projects/{id}/checkout-binary`. The body is the JSON wire's structure in tagged binary, so it is neither
formatted nor parsed. Against an older server, which answers `no route:`, it asks for `/checkout` instead. Any
other refusal is the answer and is thrown.

- **It is not smaller.** At 628,146 elements the binary form was 348 MB against the JSON's 292, because keys are
  still strings with a length each. What it saves is time on both sides.
- **It is gzipped at the fastest level when the client accepts gzip:** 39.3 MB on the wire, against 32.2 MB at
  the default level. That saves about 2 s of compression for 7 MB more. The trade suits a server on its clients'
  network, and is the wrong one below about 30 Mbit/s.
- **`checkoutVersion` stays JSON.** It is not on any launch path.
- **The browser client takes `checkoutStream`**, whose NDJSON it already parses.

## 3. Moving a whole project between servers

`exportHistory` returns a project's whole history as one bundle, and `importHistory` puts it on another server,
where the importer becomes the owner. Both go as raw bytes: the client asks for
`GET /projects/{id}/exportHistoryBinary` and sends the bundle as the body of
`POST /projects/{id}/importHistoryBinary`. Against an older server each falls back to its JSON route, which wraps
the bundle in base64, and the import's JSON body is capped by `vellum.request.max-bytes`.

- **The binary route has its own ceiling, `vellum.import.max-bytes`**, 1 GiB by default. A bundle over it is
  refused with `PayloadTooLargeException`. Tell your user that the server's operator can raise it, rather than
  only that the import failed.
- **The session is checked before the body is read**, so reading up to the ceiling is a cost only an
  authenticated caller can impose.
- **The bundle is read whole into one array** before it is decoded. The server's memory for an import is the
  bundle plus its decode; 1 GiB is a backstop, not a measured safe size.
- **Export went from 5.9 s to 1.5 s over HTTP** when it got its binary route. The server makes the bundle in
  about a second, and the base64 round trip was the rest. About half of that second is the server decoding every
  stored version and encoding each again, though the stored blob is already in the codec's format; copying it
  would have to decrypt where encryption at rest is on, so it is not done.

## 4. What a resume asks the server, and why it is cheap

A resume and every `update` ask the server for the stored digest of a version and its history chain. Both are
stored with the version, and on a store migrated to V16 both are read from columns (`state_digest`,
`history_chain`) without touching the version's blob.

**Why this matters on a store from before V16.** The blob writes the digest after the snapshot, so a row with no
`state_digest` decodes the whole snapshot to answer. The root always carries a snapshot, and the lineage asks
about the root. At 628,146 elements that was 1.4 s a question, and four questions a resume.

**Such a row is decoded once.** The first question that falls back to the blob writes the row's columns from that
decode, so on a store upgraded across V16 the first resume of each project is slow and the next is not.
`vellum_store_blob_fallbacks_total{question}` counts the fallbacks. Until Sonoteca D-1034 nothing filled the
columns, and an old root decoded on every question for good.

## 5. Rules for Vellum contributors, each from a defect this work found

- **Never decode a whole version to read one field.**
  - `PersistenceProvider` has `headerOf`, `carriesSnapshot`, `stateDigestOf` and `branchOf` for exactly this.
  - A new field a hot path needs gets a column, written in the INSERT that writes the blob, with null meaning
    "ask the blob". A row from before the column then answers right, only slowly.
  - **And the fallback fills the column from its decode**, or the old row is slow for good: a store's oldest
    rows are its roots, and its roots are what every lineage asks about. Count the fallbacks on `/metrics`, so
    an operator can see the fill land.
  - Three paths did this decode: the lineage questions, `update`, and `createBranch`'s existence check.
- **Build a per-resource index once.** `EmfElementIds.forResource` returns the memo already attached to a
  resource. A project and its recorders each walking the whole resource for ids was a fifth of a model build.
- **On a single-threaded hot path, do not read or write through the JDK's buffered or byte-array streams.**
  - Since Java 19, `BufferedInputStream` and `BufferedOutputStream` take a lock on every call, and
    `ByteArrayInputStream.read` is synchronized. A codec makes one call per tag, length and string.
  - The lock was most of the binary checkout's read, a fifth of the server's checkout, and 47% of writing the
    workspace snapshot stream.
  - Use `WireCodec`'s `UnlockedBufferedInput` and `UnlockedBufferedOutput`, or the server codec's
    `UnlockedByteArrayInput`.
- **A test that counts decodes through a proxy cannot see a provider fall back to its own blob.**
  - The provider's fallback calls its own `version()`, which no proxy sees, and two mutants passed every counted
    test that way.
  - Ask the question again with every blob destroyed (`UPDATE versions SET data = X'00'`). A column that answers
    reads no blob, and a fallback fails loudly.
- **Some speed changes can only be held by a measurement.** Putting the locked streams back changes no behaviour,
  so no test catches it. The benchmark tables are what hold it, so say so in the ledger rather than claim a test.
- **Compare two jars by running them alternately on the same machine.**
  - This machine's timings moved a tenth between runs, and once by half after a container restart.
  - A before-and-after taken an hour apart measures the machine.
  - The harnesses' H2 databases are large; delete them after every run, or the disk fills and the timings lie.

## 6. Measuring your own

```
mvn -q -pl repository-integration-tests test -Dtest=LargeModelOpenBenchmarkTest -Dvellum.bench=true \
    -Dvellum.bench.elements=628146 -Dvellum.bench.rounds=3 -DargLine=-Xmx12g
```

It prints a table of every phase above, min, median and max. It asserts that every resume resumed, every route
and handle held the whole project, the root carries a digest, and an import held what was exported. It asserts
no time, because a threshold picked to pass would assert the machine.

To measure your own model, change `metamodel()` and `aLargeProject()` to its shape. The element count matters
less than the features each element has and what you build over the handle.

## What is not solved

- **The EMF model build is most of a checkout**, and scales with your metamodel, not with Vellum.
- **Export re-encodes every stored version**, about half a second at 628,146 elements.
- **A whole-version decode** is as slow as ever where one is really needed, a checkout's resolve among them; the
  codec no longer locks, but it still decodes.
- **The operation codec** and the history bundle's import read through the JDK's streams. Both were measured
  and found not worth changing: 3.2 µs an operation, and no lock in the import's samples.
- **Nothing here** was measured over a real network or on Windows.
