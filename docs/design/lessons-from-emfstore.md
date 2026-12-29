# Design note — What EMFStore's design would have prevented

*For the owner, deciding what to change after a week of client-visible fixes, and for whoever builds it.*

**Status:** §2, §3 and most of §4 built, 2026-12-29. The measurements in §2 and §4 were made for it.

The short version: several of the Vellum bugs fixed since 1.2.0 cannot occur in EMFStore's design. Three of its choices
can be taken over. Two are built, one of them by other means than EMFStore's. The third, project ids that nobody chooses, is an API change; most of what
it would give is built another way (§4).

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

**The header is not used.** This note proposed it for servers that say they honour it. Three questions were open, and the first
answer decided it:

- **Something in between that ignores the header.** The JDK's client then waits for an answer that does not come: the request
  ended at its timeout of 4 s in the probe, and was answered in 9 ms without the header. A server that announces its support through such
  a proxy makes it worse, not better.
- **HTTP/2** with Jetty works: 5 of 5 refused with a 401.
- **The browser** cannot set the header and does not sign in again by itself. Nothing changes there.

**Built.** `RepositoryHttpClient` makes a small request before it sends 1 MiB or more, if it can sign in again: one lookup by key on
a route that looks at the session first. On a 401 it signs in, and then sends the content, once. If signing in fails, the content is not
sent and the caller gets the 401; before, a large upload ended in a broken connection. This needs nothing from the server, so it
works with either server, older ones, and any proxy.

**Cost.** One round trip for each large request. Smaller ones go out at once, as before. The start of a streamed upload, up to 1 MiB, is
read before the first byte goes out, to know its size. `againIfTheSessionHadExpired` stays, for a session that expires in between.

## 3. A token on every commit

A token lets the server recognise a commit it already has. `ProjectSpace` makes one for each commit, so a workspace is covered.
`commit(...)` without a token is not, and neither is a browser commit without `idempotencyKey`. When the answer is lost, their caller
cannot tell a landed commit from a refused one.

**Built, 2026-12-29.** The Java client makes a token when the caller gives none. Its own second attempt then gets the version of the
first, and a commit whose answer breaks off is sent again. The server forgets a token after 30 days
(`vellum.commit.token-retention`), because each commit now costs a row. The setting should be longer than any workspace is offline:
one that asks again later is told that its base is stale, and its own change comes back to it in an update.

**What it does not do.** A caller that calls `commit` a second time gets a second token, and "stale base" as before. For that the
exception would have to carry the token. The browser and Hessian clients never send a commit twice on their own, so a token made
there would help nobody; a caller that retries passes `idempotencyKey`. EMFStore needs none of it, because every operation has an id
that the next update compares; Vellum's operations have no such id, and adding one would change the wire and the store.

## 4. Project ids that nobody chooses

A caller of `share(projectId, …)` picks the id, and it is also the name people see. So an id can come back after a delete and mean
another project. Versions start again at `v0`, which makes the old and the new one look alike.

1.8.0 repairs this on the server: grants, tags and tokens go when an id is reused, and each node compares a random token,
`projects.incarnation`. **Clients were not told.** Measured on `ffd5d1ee` over HTTP: a client has a project open at `v1`; it is deleted,
and another is shared under its id.

| the new project's head | what the open client got |
| --- | --- |
| `v0` | update fails: "v1 is not an ancestor of v0" |
| `v1` | **update succeeds.** The client still shows the deleted project's content |
| `v2` | **update succeeds**, base `v2`, still with the deleted project's content |

A commit that edits an old element was refused in all three: at `v0` as stale, in the others because the new project has no such
element. **A commit that only adds an element was accepted** (new head `v1`, without an update first): the edit meant for the deleted
project is now `v2` of the new one, and nobody was told. A copy that is reopened with `resume` or `openKept` has its history confirmed and is not
affected.

**Built, 2026-12-29: a version number is never given twice under one id.** The first version of a project shared under a deleted one's
id gets the number after the deleted one's last. The base that an old copy sends is then a version the project does not have, and
the checks that were always there refuse it: a commit is stale, and an update says that the project may have been deleted and shared
again and is to be checked out. The database keeps the count in `version_numbers` (schema V21).

This note first proposed to tell clients the incarnation and have them send it back. That would have changed the checkout, share,
update and commit of two transports, the copies kept on disk, the browser client and every application that makes a
`ProjectSpace`, and protected none of the clients already in use. Clients already say which version they are on, so it is
enough that the version belongs to one project only.

It also closed a hole next to it. The next number was the count of the versions, and retention removes versions one by one. After that the
count was a number in use, and on a database every commit failed until it had passed them.

**What it does not cover.** A project deleted before V21 left no record, so the first one under such an id starts at `v0`. An
imported history keeps its numbers, so an old copy fits it up to its head, which is right when it is the same project's. A backup does
not carry the numbers of projects that were deleted before it was made.

**Still open: ids made by the server.** A new `createProject(name, …)` returns an id, and a project gets a name that can change.
`share(projectId, …)` stays, deprecated. Every place that shows an id would show the name: the workbench, the console, the command line, and
applications such as Bindery, whose `vellum:` addresses hold it. With the numbers fixed, what this would add is names that can change
and a history that cannot be mistaken in an audit. That is for a 2.0, if at all.

## 5. What not to take over

- **One server for each data folder.** It spares EMFStore the stale cache of 1.8.0's fix, and is a limit Vellum exists without.
- **EMF on both ends.** It spares EMFStore the translation in which value types, reference order and moves of several objects went wrong. Vellum's
  neutral model is what its browser client and its server without EMF rest on. The answer there is more tests that compare both sides:
  the reference order, the wrong role, and new elements without a key reported as duplicates were found through Bindery, not by Vellum's
  tests.

## 6. Order, and what is for the owner

| | step | size | release |
| --- | --- | --- | --- |
| 1 | no version number twice (§4) | built | next minor |
| 2 | a token on every commit (§3) | built | next minor |
| 3 | ask before sending (§2) | built | next minor |
| 4 | ids made by the server (§4) | large | 2.0, if at all |

To decide: whether 2.0 takes step 4.
