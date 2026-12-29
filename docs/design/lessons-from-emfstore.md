# Design note — What EMFStore's design would have prevented

*For the owner, deciding what to change after a week of client-visible fixes, and for whoever builds it.*

**Status:** a proposal, nothing built, 2026-12-29. The measurements in §2 and §4 were made for it.

The short version: several of the Vellum bugs fixed since 1.2.0 cannot occur in EMFStore's design. Three of its choices
can be taken over. The first two are small. The third, project ids that nobody chooses, is an API change; a small step
towards it closes a hole that is open now (§4).

---

## 1. The comparison

Read in EMFStore 2.11.0's source. No Vellum failure was run against EMFStore.

| what went wrong in Vellum | what EMFStore does |
| --- | --- |
| a new project had the access, tags and, on another node, the content of a deleted one with the same id | a project's id is a random UUID made by the server; the name is a label. Deleting a project removes its roles |
| a large upload, import or metamodel upload failed on an expired session, and a small streamed one stored an empty blob | the session is in a header, and the client sends a large body only after the server has said to go on |
| a commit that had landed was reported as stale, because the client sent it again | a request is never sent again after a broken connection; the next update finds the client's own operations by their ids |
| a role went to `Zoe+Example` | names are in the body, never in a path |
| a type of value had no wire form; two-way references came back in another order | EMF objects are serialized by EMF |

EMFStore is not the more reliable system for it. Its 2.0.0 stored commits that were empty after a restart, and it had twelve
releases between 24 and 29 December. The point is narrower: these kinds of bug were designed out.

## 2. Ask before sending a large body

`Expect: 100-continue` makes a client send the headers and wait. A server that refuses the session answers at once, and the body
is never sent. EMFStore's client does this for a change package, a project and a file chunk.

Measured with the JDK's client over HTTP/1.1, 20 requests of 5 MB each, to a server that answers 401 without reading:

| server | without | with |
| --- | --- | --- |
| Jetty 12.0.41, Vellum's default | 18 got the 401, 2 a broken connection | 20 got the 401; none of the body was read |
| the JDK's `HttpServer` | 18 and 2 | 5 got the 401, **15 a broken connection** |

The JDK's server answers `100 Continue` by itself, before Vellum's handler runs. So the header helps with Jetty and harms with the
fallback.

**Proposed.** `RepositoryHttpClient` sends the header for a blob, a history import, a metamodel and a large commit, if the server
says that it honours it, for example in a header on the login answer that only `JettyHttpServer` sets. `againIfTheSessionHadExpired`
stays for the other servers and older ones. On Jetty, the commit routes would resolve the session before they read; today they read
first, which is why a commit always recovers, after its whole body was sent for nothing.

**Cost.** One round trip for each large request. **To find out first:** what a proxy that drops the header does, since the client then
waits; HTTP/2, which was not measured; and the browser, which cannot set this header and does not sign in again by itself.

## 3. A token on every commit

A token lets the server recognise a commit it already has. `ProjectSpace` makes one for each commit, so a workspace is covered.
`commit(...)` without a token is not, and neither is a browser commit without `idempotencyKey`. When the answer is lost, their caller
cannot tell a landed commit from a refused one.

**Proposed.** The client makes a token when the caller gives none. Its own second attempt then gets the version of the first, and a
commit whose answer breaks off can be sent again like one with a token.

**What it does not do.** A caller that calls `commit` a second time gets a second token, and "stale base" as today. For that the
exception would have to carry the token. EMFStore needs none of it, because every operation has an id that the next update compares;
Vellum's operations have no such id, and adding one would change the wire and the store.

**Cost.** One row in the token store for each such commit. Rows go only with their project, in memory as in the database, so
a server with many scripted commits should get a limit first.

## 4. Project ids that nobody chooses

A caller of `share(projectId, …)` picks the id, and it is also the name people see. So an id can come back after a delete and mean
another project. Versions start again at `v0`, which makes the old and the new one look alike.

1.8.0 repairs this on the server: grants, tags and tokens go when an id is reused, and each node compares a random token,
`projects.incarnation`. **Clients are not told.** Measured on `ffd5d1ee` over HTTP: a client has a project open at `v1`; it is deleted,
and another is shared under its id.

| the new project's head | what the open client gets |
| --- | --- |
| `v0` | update fails: "v1 is not an ancestor of v0" |
| `v1` | **update succeeds.** The client still shows the deleted project's content |
| `v2` | **update succeeds**, base `v2`, still with the deleted project's content |

A commit that edits an old element was refused in all three: at `v0` as stale, in the others because the new project has no such
element. **A commit that only adds an element was accepted** (new head `v1`, without an update first): the edit meant for the deleted
project is now `v2` of the new one, and nobody was told. A copy that is reopened with `resume` or `openKept` has its history confirmed and is not
affected.

**Proposed in two steps.**

1. **Tell clients the incarnation.** A checkout, share and update return it, and a client sends the one it has with an update and a
   commit. The server refuses another one with a type of its own, as it does across a model upgrade
   ([clients-across-a-model-upgrade.md](clients-across-a-model-upgrade.md)). Clients that send nothing work as before. This closes the
   hole, needs no new schema, and is worth doing whatever becomes of step 2.
2. **Ids made by the server.** A new `createProject(name, …)` returns an id, and a project gets a name that can change. `share(projectId, …)`
   stays, deprecated. Every place that shows an id would show the name: the workbench, the console, the command line, and applications such as
   Bindery, whose `vellum:` addresses hold it. That is for a 2.0.

Refusing to reuse a deleted id is simpler than either. It takes away something that works, and a project could not be deleted and
imported again from its history, which operators do.

## 5. What not to take over

- **One server for each data folder.** It spares EMFStore the stale cache of 1.8.0's fix, and is a limit Vellum exists without.
- **EMF on both ends.** It spares EMFStore the translation in which value types, reference order and moves of several objects went wrong. Vellum's
  neutral model is what its browser client and its server without EMF rest on. The answer there is more tests that compare both sides:
  the reference order, the wrong role, and new elements without a key reported as duplicates were found through Bindery, not by Vellum's
  tests.

## 6. Order, and what is for the owner

| | step | size | release |
| --- | --- | --- | --- |
| 1 | clients learn the incarnation (§4, step 1) | medium: server, Java and browser clients | next minor |
| 2 | a token on every commit (§3) | small, with a limit on the store | next minor |
| 3 | ask before sending (§2) | small, after the three questions | next minor |
| 4 | ids made by the server (§4, step 2) | large | 2.0 |

To decide: whether steps 1 to 3 go into one release; how long a token should be kept; and whether 2.0 takes step 4 at all.
