# The config schema fallback

*Making a default true by stating it once — where the fallback belongs, the one key that proves it is needed,
and why the fix for a wrong default is harder than writing the right one.*

[The durability default](the-durability-default.md) §2 found that every default in this system is written down
twice: once in `VellumConfigKeys.SCHEMA`, which is documentation, and once as the literal beside each read,
which is what runs. It recorded the obvious remedy — let `Config` fall back to the schema — as owed, on the
grounds that it changes how many keys resolve at once. This note is about that remedy: what it actually costs,
where it must not go, and the key that shows what happens when nobody does it.

---

## 1. The change is one method, and it is already written

`Config`'s accessors are three lines each:

```java
public String get(String key, String defaultValue)        { return find(key).orElse(defaultValue); }
public boolean getBoolean(String key, boolean defaultValue) { return find(key).map(…).orElse(defaultValue); }
```

The fallback would put the schema between the sources and the caller's literal: *layered sources, then the
schema's declared default, then the caller's.* One statement of a default instead of two, with the caller's
literal surviving only for keys the schema does not declare.

**This is not a new idea here. It exists, once, and has since the mutable-config surface was built:**

```java
out.add(new Entry(k.key(), find(k.key()).orElse(k.defaultValue()), k.defaultValue(), …));
```

`MutableConfig.entries()` — the thing behind `GET /admin/config` and the operator CLI's `config` — resolves a
key's *effective value* exactly this way. So the repository already believes the schema default is the value a
key has when nobody sets it. It believes it in the one place where the belief only affects a **report**.

> The proposal is not to introduce a concept. It is to stop having one place that already means it and
> seventy-odd that do not.

And because the report and the subsystem resolve defaults independently, they can disagree: `GET /admin/config`
can tell an operator that `vellum.ratelimit.window` is `1s` while the rate limiter runs on whatever literal its
own call site passes. They agree today for all three mutable keys that carry a default — checked — and nothing
makes them.

## 2. Where the fallback must not go, and why that is a design constraint rather than a caveat

The tempting place to put it is `find(key)`, because everything else routes through there. That would be wrong,
and the reason is worth stating precisely: **`find` answers two different questions with one `Optional`.**

- *What is this key's value?* — an empty result means "use a default".
- *Did anybody set this key?* — an empty result means **off**.

Thirty-eight of the 78 keys use the second reading. `vellum.hessian.port` absent means the port does not open;
`vellum.retention.interval` absent means no scheduled sweep; `vellum.governance.region` absent means residency
enforcement is off entirely. Those keys have no schema default precisely *because* absence is their meaning, so
a fallback would not fire for them — but the seam would now be one careless `ConfigKey.optional(KEY, "0", …)`
away from turning a feature on in every deployment that never asked for it.

So the fallback belongs in the typed accessors, which are asking the first question, and `find` stays a question
about presence. Stated as a rule:

> **A lookup that can answer "unset" must not also be the lookup that hides it.**

That boundary is measurable rather than notional. Scanning every production read, exactly **two** keys carrying
a schema default were read through `find` — and both turned out to matter.

| Key | Schema said | Read as | What it means |
|---|---|---|---|
| `vellum.auth.oidc.username-claim` | `preferred_username` | `find(…).orElse(null)` | null is handled downstream as "use the documented claim", so the fallback would make the documented value arrive by the documented route |
| `vellum.db.user` | `sa` | `find(…).orElse(null)` | it did not. **§3** |

The second no longer carries a schema default, because of what §3 found. Two is now one.

## 3. The key that proves the point

`vellum.db.user` was documented with a default of `sa`. The launcher reads it as
`cfg.find(DB_USER).orElse(null)`, and `DriverManagerDataSource` treats null as *no credentials at all*:

```java
if (user == null) {
    return DriverManager.getConnection(url);   // not getConnection(url, "sa", password)
}
```

So the documented default never happened. A node with `vellum.db.url` set and `vellum.db.user` unset creates its
store connected as nobody.

That is more than an inaccurate table, because **H2 binds a file store to the identity that created it**.
Measured, both directions, on a real store:

```
created with NO user: ok        created as sa: ok
reopened with NO user: ok       reopened with NO user: FAILED
reopened as sa: FAILED          Wrong user name or password [28000-224]
```

Which gives the trap its shape. An operator writing a production config from the reference sees that
`vellum.db.user` defaults to `sa` and writes `VELLUM_DB_USER=sa` — the most ordinary thing anyone does with a
documented default, making the implicit explicit and changing nothing. On an existing file-backed node it
changes everything: the node can no longer open its own database.

> A wrong default is not inert. **It is an instruction, and somebody will eventually follow it.**

### What was done about it, and what was not

The schema entry now declares **no default** and says what absence means, so the reference describes what the
system does. That is the conservative half, and it is deliberately the half that changes no behaviour.

The other half — making the launcher connect as `sa`, so the more defensible default becomes the real one — is
exactly the migration this note is about, and §4 is why it is not in this commit.

## 4. The fix is harder than the right answer, because the wrong default has been shipping

Turn on the schema fallback and `vellum.db.user` would have resolved to `sa` — the documented value, arriving
at last. Every existing file-backed store created by an unconfigured node would then stop opening, on upgrade,
with `Wrong user name or password`, from a change whose entire purpose was to make configuration honest.

> **A default that has been wrong for long enough stops being a documentation bug and becomes a data format.**

This is the general hazard, not a quirk of one key. A fallback that fires is a behaviour change for every
deployment that was relying — without knowing it — on the call-site literal. The keys where the two agree are
free; the keys where they differ are migrations; and until something checks, *nobody knows which key is which*.
That is the argument for doing the checking before the change, and
[`ConfigSurfaceClaimsTest`](../../repository-integration-tests/src/test/java/com/humanfactor/emf/repository/it/docs/ConfigSurfaceClaimsTest.java)
covers the boolean keys today.

## 5. Not every call-site literal is a default

A useful discovery while measuring: six keys are read with a literal while the schema declares none.

| Key | Literal at the call site |
|---|---|
| `vellum.hessian.port` | `-1` |
| `vellum.audit.worm.retention` | `Duration.ZERO` |
| `vellum.retention.interval` | `Duration.ZERO` |
| `vellum.cache.disabled-tenants` | `null` |
| `vellum.ratelimit.max` | `rateLimiter.maxPerWindow()` |
| `vellum.admission.max-concurrent` | `loadShedder.maxConcurrent()` |

The first four are not undocumented defaults. They are **the spelling of absence** — `-1` is how "no port" is
written in an `int`, `Duration.ZERO` is how "no sweep" is written in a `Duration`. The schema's `—` and the
call site's `-1` say the same thing in two type systems, and a fallback has nothing to do there.

The last two are a genuinely different animal: their fallback is *the value the subsystem currently holds*,
because those reads happen on the runtime-mutable path where a reset means "go back to what you were running".
That is a third kind of default — not documented, not literal, but **live** — and a schema fallback must not
reach it. Resetting a rate limit to a schema value the node has never used would be a surprise dressed as a
revert.

> Three kinds of default share one word: what the documentation promises, what the code falls back to, and what
> the system is currently doing. The fallback unifies the first two. **It must not touch the third.**

## 6. What it would take

1. **Add the schema to `Config`** as an optional field — `Config.of(sources).withSchema(SCHEMA)` — so a config
   built without one behaves exactly as today. Every existing test constructs one without.
2. **Put the lookup in the typed accessors only.** `find` keeps answering about presence (§2).
3. **Audit every key whose schema default and call-site literal differ before flipping it on**, not after. The
   boolean third is checked; durations, byte budgets and strings are not, because their call sites are
   expressions rather than literals — which is itself a reason the two statements drifted.
4. **Treat each disagreement as a migration with a named owner**, the way `vellum.db.user` is one. There is no
   generic answer: the right resolution depends on which value existing deployments have been living with.
5. **Delete the call-site literals last**, once the schema is authoritative — and not before, because a
   half-migrated key with neither statement is worse than one with two that agree.

## 7. What it does not fix

The fallback makes a default *stated once*. It does not make it *right*, and the distinction matters because the
work looks the same from a distance.

`vellum.db.force-writes` would still default to `false`, `vellum.drain.timeout` to `0s`, and both would still be
[defaults their own descriptions argue against](the-durability-default.md). Nor does it help the thirty-six
keys that have no default at all — for those, absence is the design and there is nothing to unify.

What it removes is a specific and recurring failure: a reference that documents a value the system does not use.
That failure has no symptom. Nothing fails, no test goes red, and the only person who finds out is the operator
who trusted the page.

## 8. If you are doing this

1. **Make the schema optional on `Config`**, so nothing that exists today changes until it opts in.
2. **Never let a defaulting lookup answer a presence question.** Keep `find` honest; put the fallback above it.
3. **Measure the disagreements first.** A fallback is only safe where the two statements already agree, and the
   set where they do is a fact, not an assumption.
4. **Leave the live fallbacks alone.** A mutable key's reset target is the running value, not the schema's.
5. **Fix a wrong default in the direction that changes nothing, first.** Correcting the document is always safe;
   correcting the behaviour is a migration, and doing them in one commit hides which one broke the deployment.
6. **Expect the oldest wrong defaults to be the expensive ones.** The longer a default has been wrong, the more
   deployments depend on the wrongness.
