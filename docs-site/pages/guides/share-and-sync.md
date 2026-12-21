# Share a model and sync it

Two librarians, Ada and Bob, keep one Extended Library model. Each works in a workspace of their own and can edit
while offline. Vellum records what each of them *does* to the model, operation by operation, and merges the two
histories when they sync. This guide walks the core loop: seed a model, share it, check it out, edit on both sides,
and converge.

The code is the Golden Paths sample's, quoted from [`ExtendedLibraryGoldenPathsTour`](../../../vellum-sdk-emf-goldenpaths-sample/src/main/java/com/humanfactor/emf/repository/sample/extlibrary/goldenpaths/ExtendedLibraryGoldenPathsTour.java).
[`ExtendedLibraryGoldenPathsTourTest`](../../../vellum-sdk-emf-goldenpaths-sample/src/test/java/com/humanfactor/emf/repository/sample/extlibrary/goldenpaths/ExtendedLibraryGoldenPathsTourTest.java) runs the whole tour on every build, and every `require(...)` in it is
an assertion, so what this page shows is code that runs.

!!! tip "Run it yourself"

    From the repository root, after [building](../getting-started/build.md):

    ```sh
    mvn -q -pl vellum-sdk-emf-goldenpaths-sample -am compile exec:java   # the narrated tour
    mvn -q -pl vellum-sdk-emf-goldenpaths-sample -am test                # the same scenes, asserted
    ```

## The loop

```mermaid
sequenceDiagram
    autonumber
    participant A as Ada's workspace
    participant S as Vellum server
    participant B as Bob's workspace
    A->>S: share(library)
    S-->>B: checkout(library)
    Note over A,B: both edit offline: Ada retitles a book, Bob adds one
    A->>S: push("retitle Foundation")
    B->>S: push("add Second Foundation", PreferLocalPolicy)
    Note over B,S: Bob's base is stale, so his edits rebase onto Ada's head
    S-->>A: update()
    Note over A,B: one head, both books, Ada's title kept
```

The sample runs everything against an in-memory `LocalServer` in the same JVM, reached through an
`InProcessServerConnection`. Each librarian's workspace is an `EmfWorkspace`, opened with
`EmfWorkspace.of(conn, user, clock)`. The same calls work over HTTP against a real server.

## 1. Seed a model

A model is ordinary, type-safe EMF, built with the generated `EXTLibraryFactory`. The only Vellum-specific step is
the last: `EmfModelMapper` turns the resource into the neutral project Vellum stores.

<!-- source: vellum-sdk-emf-goldenpaths-sample/src/main/java/com/humanfactor/emf/repository/sample/extlibrary/goldenpaths/ExtendedLibraryGoldenPathsTour.java#seed -->
```java
ResourceSet rs = mapper.newResourceSet(EXTLibraryPackage.eINSTANCE);
XMIResource res = (XMIResource) rs.createResource(URI.createURI("extlibrary-seed.xmi"));
EXTLibraryFactory f = EXTLibraryFactory.eINSTANCE;

Library library = f.createLibrary();
library.setName("Metropolitan Central Library");
Writer writer = f.createWriter();
writer.setName("Isaac Asimov");
Book book = f.createBook();
book.setTitle("Foundation");
book.setPages(255);
book.setAuthor(writer);                       // eOpposite: writer.getBooks() now contains book

library.getWriters().add(writer);
library.getStock().add(book);
res.getContents().add(library);
res.setID(library, "lib");
res.setID(writer, "w0");
res.setID(book, "b0");
return mapper.toProject(res);
```

!!! note "Ids are part of the model"

    Each object gets an XMI id (`lib`, `w0`, `b0`). Vellum addresses model elements by id in every operation it
    records, so the ids are what lets two workspaces agree on *which* book was retitled.

## 2. Share it

Ada shares the seeded project. Vellum stores it as the project's first version, and Ada's workspace now records
every change she makes.

<!-- source: vellum-sdk-emf-goldenpaths-sample/src/main/java/com/humanfactor/emf/repository/sample/extlibrary/goldenpaths/ExtendedLibraryGoldenPathsTour.java#share -->
```java
EmfWorkspaceProject ada = emf(conn, "ada")
        .share(PROJECT, buildSeed(), EXTLibraryPackage.eINSTANCE, "seed the library");
```

## 3. Check it out

Bob checks out the project at its head, into his own write-through workspace.

<!-- source: vellum-sdk-emf-goldenpaths-sample/src/main/java/com/humanfactor/emf/repository/sample/extlibrary/goldenpaths/ExtendedLibraryGoldenPathsTour.java#checkout -->
```java
EmfWorkspaceProject bob = emf(conn, "bob")
        .checkout(PROJECT, EXTLibraryPackage.eINSTANCE);
```

## 4. Edit, offline

Both edit at once, with nothing sent to the server. Ada retitles the book. Bob adds a second book and sets its
author, which also updates the `Writer.books` opposite. Each `edit` is plain EMF; the workspace records the
operations as they happen.

<!-- source: vellum-sdk-emf-goldenpaths-sample/src/main/java/com/humanfactor/emf/repository/sample/extlibrary/goldenpaths/ExtendedLibraryGoldenPathsTour.java#edit-offline -->
```java
ada.edit(res -> book(res, "b0").setTitle("Foundation and Empire"));          // scalar retitle
bob.edit(res -> {                                                            // create + containment + eOpposite
    Library lib = (Library) res.getContents().get(0);
    Book second = EXTLibraryFactory.eINSTANCE.createBook();
    second.setTitle("Second Foundation");
    second.setCategory(BookCategory.SCIENCE_FICTION_LITERAL);
    lib.getStock().add(second);
    second.setAuthor((Writer) res.getEObject("w0"));                          // Book.author ↔ Writer.books
});
```

## 5. Push and update

Ada pushes first, so her commit becomes the head. Bob's push finds his base out of date. Under
`PreferLocalPolicy` his pending operations are rebased onto Ada's head, since the two edits touch different
things, and his commit lands on top. Ada then updates, and Bob's new book arrives in her model.

<!-- source: vellum-sdk-emf-goldenpaths-sample/src/main/java/com/humanfactor/emf/repository/sample/extlibrary/goldenpaths/ExtendedLibraryGoldenPathsTour.java#converge -->
```java
ada.push("retitle Foundation");
bob.push("add Second Foundation", new PreferLocalPolicy());
ada.update(); // recorder auto-suspended around the apply — Bob's new book lands without echoing
require(ada.baseVersion().equals(bob.baseVersion()), "both replicas converged to one head");
```

Both workspaces now sit at one version: two books, and Ada's new title intact.

## When edits collide

If Ada and Bob both retitle the *same* book offline, the edits conflict. A plain `update` detects that and applies
nothing:

<!-- source: vellum-sdk-emf-goldenpaths-sample/src/main/java/com/humanfactor/emf/repository/sample/extlibrary/goldenpaths/ExtendedLibraryGoldenPathsTour.java#detect -->
```java
UpdateResult attempt = bob.update();
require(attempt.status() == UpdateResult.Status.CONFLICT, "the collision is detected, not silently merged");
```

To settle it, Bob chooses a policy. `PreferLocalPolicy` keeps his title, rebased onto the head, and he pushes again:

<!-- source: vellum-sdk-emf-goldenpaths-sample/src/main/java/com/humanfactor/emf/repository/sample/extlibrary/goldenpaths/ExtendedLibraryGoldenPathsTour.java#resolve -->
```java
bob.resolve(new PreferLocalPolicy());
bob.push("bob retitles (resolved)");
```

!!! info "Choosing per element"

    A blanket policy picks one side for every conflict. The tour's later scenes walk a conflict inbox instead,
    choosing a side per element with an `InteractiveMergePolicy`, and plug in a declarative policy of their own.

![Base v10 has title Foundation; Ada commits Dune as v11; Bob keeps his Solaris with Keep Mine, and his rebased edit is committed as v12](../../../docs/guide/illustrations/svg/09-interactive-conflict-resolution.svg){ .diagram }

## Next

- The [sample's README](../../../vellum-sdk-emf-goldenpaths-sample/README.md) lists all twenty-nine scenes: live updates, undo, attachments, history, branches,
  access control and more.
- [How sync works](../concepts/how-sync-works.md) explains what `push` and `update` do on the server.
- [The Golden Paths sample, explained](../../../docs/design/rendered/emf-goldenpaths-sample.html): why the sample is
  shaped the way it is, and how it generates its type-safe model from the `.genmodel`.
- [Golden Paths for the Workspace SDK](../../../docs/design/rendered/vellum-sdk-golden-paths.html): the convenience
  layer this guide's `share`, `checkout`, `edit`, `push` and `update` belong to.

!!! contributors "For contributors"

    The [design note](../../../docs/design/emf-goldenpaths-sample.md) behind the sample records each decision and
    the alternatives weighed. It is in the source repository, which needs access.
