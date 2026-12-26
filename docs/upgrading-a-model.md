# Upgrade a model

When an application's metamodel gets a new version, the projects stored under the old one have to be upgraded. This is
how to do that on a running server: try the upgrade, close the projects, back the store up, upgrade every branch, and open
the projects again. Everything here is for an [operator](admin-control.md), over the admin port or at the server's console.

## What your users see

- **While a project is closed**, they can read it, update their copies and go on editing. A commit is refused with the
  reason you gave, and their edits are kept.
- **Afterwards**, an update from an old copy is refused, because no list of changes leads across an upgrade. A copy without
  uncommitted edits is taken again: a browser workspace does it by itself. A Java application can carry uncommitted edits
  across; a browser cannot.

So before you start, ask everyone to commit. Nothing is lost if someone does not, but it saves them work.

## 1. Give the server the upgrade

An upgrade is code: it turns a project's content under one metamodel into content under the next. Your application's
developers write it, as a `MigrationStrategy`; for an EMF model, `CambiumMigrationStrategy` runs a Cambium upgrade.

For a packaged server, put it in a jar with a `MigrationProvider` that names it:

```java
public final class LibraryMigrations implements MigrationProvider {
    @Override
    public Map<String, MigrationStrategy> migrations() {
        return Map.of("library-2", new LibraryTo2());
    }
}
```

List the class in the jar's `META-INF/services/com.humanfactor.emf.repository.migration.MigrationProvider`, put the jar and
whatever it needs in the server's `lib` directory, and restart it. In a fleet, do so on the node you will run the upgrade
from. A program that embeds the server calls `node.admin().withMigration("library-2", …)` instead.

The strategy should say which metamodel it upgrades from (`sourceMetamodelId`) and to (`targetMetamodelId`), and supply the
new `.ecore` (`targetMetamodelContent`). Without the target it cannot be run on a whole project. Without the source you have
to name the projects.

Set [`vellum.backup.dir`](config-reference.md) to a directory with room for a copy of the whole store.

## 2. Try it

```
> migrations
library-2  http://example.org/library/1.0.0 -> http://example.org/library/2.0.0
> upgrade-preview library-2 all
fiction feature at v14: 1204 -> 1204 elements
    gone  Book.title (1180)
    new   Book.name (1180)
fiction trunk at v41: 1310 -> 1310 elements
    gone  Book.title (1286)
    new   Book.name (1286)
```

This runs the upgrade on every branch and writes nothing. Read three things in it:

- **`gone` without a matching `new`** is information the upgrade drops. Make sure that is meant.
- **`WRONG`** lines are what the new metamodel would refuse in the result. They need the new `.ecore`, and a server
  assembled with a validator for it; the packaged server has none, and says that it did not check.
- **"not the same twice"** means the upgrade makes something up each time, new ids usually, and then nobody can carry
  uncommitted edits across.

## 3. Run it

```
> upgrade library-2 all
started upgrade-6f1c… over 3 project(s); see jobs
> jobs
upgrade-6f1c… upgrade:library-2 COMPLETED 3/3 (completed 3 items)
```

`all` is every project with a branch under the metamodel the upgrade is from; or name them. It runs in the background:

1. It closes all of the projects to changes, waiting for any commit that is still being written.
2. It backs the whole store up into `vellum.backup.dir` and reads the backup back. If either fails, it stops there.
   `--no-backup` skips this, for when you have a backup of your own.
3. It upgrades the projects one after another. Each is tried on all its branches before the first is written.
4. It opens them again, whatever happened, except one that is half done.

`job-cancel` stops it between two projects.

### On the admin page

The admin port's web page does the same, for an operator who signs in to it. Under **Model upgrade**, choose the upgrade and
name projects one per line, or none for every one that needs it. **Preview** shows section 2's findings as a table, and only
then can **Upgrade** be pressed, for the projects the preview found ready. The backup is on unless you untick it. Progress,
and why a run failed, are under **Jobs**. **Project maintenance** lists the closed projects, and closes or opens one.

## If it stops

- **It failed on a project**: that project is unchanged and open, and so are those after it. `jobs` says why.
- **It stopped in the middle of a project**, or the server did: the project stays closed, because some of its branches are
  upgraded and some are not. Run the same `upgrade` again. It skips what is done, finishes the rest and opens the project.
- **To go back**: restore the backup into an empty server, as in
  [backup, restore and disaster recovery](backup-restore-dr.md). Projects that were not being upgraded were not closed, so
  what was committed to them since is not in it.

## Closing a project yourself

```
> maintenance-enter fiction moving to new shelves, back at noon
closed fiction to changes
> maintenance
fiction since 2026-12-25T11:02:09Z by op: moving to new shelves, back at noon
> maintenance-exit fiction
opened fiction
```

A closed project refuses commits, new branches, and changes to its metamodel file and containment declaration. It is closed
on every server that shares the database, and stays closed over a restart. An upgrade leaves a project you closed closed.
In a fleet, first bring every server to a version that has this: an older one does not look.

## From another machine

The same over the admin port, with an operator's session. `AdminHttpClient` has a method for each.

| Route | What it does |
| --- | --- |
| `GET /admin/migrations` | the upgrades this server can run |
| `POST /admin/migrations/{name}/preview` | tries one: `{"projects": ["fiction"]}`, or `{}` for all that need it |
| `POST /admin/migrations/{name}/upgrade` | starts one: `{"backup": true}`, and `projects` as above; answers with the job's id |
| `GET /admin/jobs` | how it is doing |
| `GET /admin/maintenance` | the closed projects, by whom and why |
| `POST /admin/maintenance/{project}/enter` · `/exit` | closes it, `{"reason": "back at noon"}` · opens it |

The preview answers when it has run, which on a large store takes a while; name one project at a time then.
