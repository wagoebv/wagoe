# wagoe-config — Configuration Library

`com.wagoe/wagoe-config` — Aero-based configuration loading and the typed
accessors libraries read settings through.

---

## Overview

Loads `resources/conf/<env>/config.edn` and exposes what libraries need from it.
It does **not** assemble an Integrant system — that is the application's job, in
`wagoe.system-config` here or in the `system_config.clj` that `wagoe new`
generates.

### Key design decisions

- **Reading, not composing.** Every function takes a loaded config map and
  returns a section of it. Nothing in here knows which components an
  application runs.
- **No Wagoe dependencies.** aero, tools.logging and Clojure. Anything else
  would put this library above the ones that read configuration.
- **Absent optional sections default; a missing database does not.** Boot-time
  reads happen on every start, so throwing for an absent observability section
  would make every optional feature mandatory. An unconfigured database is the
  opposite: defaulting would boot against something nobody chose.

## Namespaces

| Namespace | Purpose |
|-----------|---------|
| `wagoe.config` | `load-config` and the typed accessors |
| `wagoe.config.secrets` | `#secret` reader, `ISecretSource`, `redact` / `unredact` |

The contract is the functions `docs/modules/libraries/pages/config.adoc` names,
plus `ISecretSource`; add only, as for a port. `declared-secret-sources` and
`db-spec-for-adapter` are public for other Wagoe code, not part of it.

## Accessors

| Function | Reads |
|----------|-------|
| `active-profile` / `named-profile` / `normalize-env` / `dev-like?` | The profile: `:profile`, else `WAG_ENV`, else dev |
| `db-adapter` / `db-spec` | Active database; one of `:wagoe/sqlite`, `:wagoe/h2`, `:wagoe/postgresql`, `:wagoe/mysql` |
| `http-config` | Port, host, server settings |
| `app-config` / `default-tenant-id` | Application identity, development tenant |
| `user-validation-config` | Password and profile rules for `wagoe-user` |
| `logging-config` / `metrics-config` / `tracing-config` / `error-reporting-config` | Observability adapters |

## Secrets (BOU-455, BOU-699)

`#secret "NAME"` reads the default source (`:env`, or `:default-secret-source`
in `load-config` opts); `#secret [:file "name"]` names one;
`#secret {:name "NAME" :source :file :default "dev"}` adds a default. `:file`
reads `WAGOE_SECRETS_DIR`, else `/run/secrets`, trimmed.

- More sources are declared in config.edn, top level:
  `:secret-sources {:vault my.app/vault-source}`, each symbol an `ISecretSource`
  or a no-arg fn returning one. `read-config-resource` reads that map in a first
  pass, so every reader through `wagoe.config` — app, migration and database
  CLIs — sees them. `:secret-sources` in opts win over declared ones.
- A missing or blank secret throws `:configuration-error` with `:secret` and
  `:source`, never the value, unless the form has `:default`. `#or` does not
  catch it: wrapping Aero's `#or` changed it for every Aero user in the JVM.
- `bb doctor` (`secret-refs`) reports missing `:env`/`:file` names without a
  default. It parses text, so it cannot ask custom sources.
- `bb doctor` (`plaintext-secrets`) fails on a literal string under a key naming a
  secret, outside the test profile.
- Resolved values are kept in a registry so `redact` can find them by value.
  Anything that prints config must pass it through `redact`; the devtools config
  page and `(config :section)` do.

## Why this is a library

Libraries that read configuration depend on this one instead of
`requiring-resolve`-ing a `wagoe.config` the app happens to provide: nothing
declares or checks that, and a hand-assembled app has no such namespace.
`bb check:isolation` fails a library that loads a namespace it neither owns nor
declares.
