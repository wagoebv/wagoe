# Reviewing Wagoe code

What every reviewer agent needs before it judges a change: what the gates already prove, how to prove the rest, and what goes wrong in this repository. The agents in `ai/.apm/agents/` read this first.

## Read first

1. The root `AGENTS.md` and the `libs/<lib>/AGENTS.md` of every library the diff touches. The library guide says what is intended there.
2. The whole changed file, not the hunk, and the callers of a changed function.
3. The tests of the changed namespace: `libs/<lib>/test/wagoe/<lib>/…` mirrors `src/`; tests that cross libraries are in the root `test/`.

## What the gates prove

Do not re-derive these by reading. Run the ones that fit the diff and have no result in the prompt, from the root of the checkout under review: each takes seconds and changes no tracked file. `bb check --gates` runs them in about a minute, without the `i18n` checks and `check:css`. Read `check:css` from CI or run it in a copy: it rebuilds the committed bundles. A red gate is a CRITICAL finding with its output quoted.

| Gate | Proves | Cannot see, so review it |
|---|---|---|
| `bb check:fcis` | `core/` requires only pure namespaces, does not throw, holds no state, knows no SQL. Warns on printing and on clock or random reads | A business decision made in `shell/`; a throw inside a function core calls; an exemption (`^:wagoe/allow-*`, `.wagoe/check-fcis.edn`) whose reason does not hold |
| `bb check:ports` | Every module has `ports.clj`; no cross-module `shell` require; handlers do not reach persistence | A port shaped like its SQL adapter; an adapter that breaks what the port's docstring promises |
| `bb check:ports-diff`, `bb check:tier` | Stable protocols keep their methods and arities; stable libraries have contract suites and docs; what it lists for an incubating library is information, not a failure | A changed return value, default or `:type` behind an unchanged signature |
| `bb check:error-shape` | Literal `ex-info` in a shell has a `:type`; literal `{:success? false}` and 4xx/5xx bodies have the one shape | Computed values: `(assoc r :success? false)`, `:type (or (:reason x) :forbidden)`; whether the type is the right one |
| `bb check:deps`, `bb check:isolation` | Library dependencies are declared, used and acyclic | Whether the dependency should exist |
| `bb check:placeholder-tests`, `bb check:test-tags`, `bb check:test-meta` | Every `deftest` asserts something and has one of `^:unit`, `^:integration`, `^:contract` | Whether the assertion would notice the bug; a missing `^:security` |
| `bb check:lint` | clj-kondo on every path CI lints | |
| `bb check:admin`, `bb i18n:scan`, `bb i18n:missing` | Admin entity configs hold; capitalised text in `core/ui` of six libraries is a key; an English key has a Dutch one | Text in shell handlers, other libraries or lowercase; whether the text is right |
| `bb i18n:unused` | Nothing: it lists keys it does not find literally in six libraries, and never fails on them | A use in another library, or a key built in code: search before you call one unused |
| `bb docs:lint` | A documented command names an alias that exists; no ticket id on a published page | A `bb` task that does not exist; its broken links and unknown namespaces do not fail |
| `bb check:css` | The committed CSS bundles match their sources; needs `npm ci` | How it looks, also at 390 px and in the dark theme: `ui-reviewer` runs the app |
| `bb check:changelog` | A shipped change has a `changes/` entry | Whether the entry names what a user must do |

## Prove it by running

A claim about behaviour is best shown by running it. A Clojure script on the test classpath starts in seconds:

```bash
java -cp "$(clojure -Spath -M:test:test/all)" clojure.main <scratch>/probe.clj
```

`(support.test-db/with-db "probe" (fn [ctx] …))` gives a fresh H2 database, or the engine in `WAGOE_TEST_DB`: `pg` (embedded; use `-M:test:test/all:test/pg-mac` on Apple Silicon) or `mysql` (needs `bb test:services up`, and `WAGOE_TEST_MYSQL_PORT` when it is not on 3306). It has no SQLite: use `(factory/db-context (factory/sqlite-config <file>))` from `wagoe.platform.shell.adapters.database.factory`. Make the tables from the migration, `(db/execute-migration-ddl! ctx "wagoe/<lib>/migrations/<id>.up.sql")`: a table a test writes by hand can differ from what ships. Rows come back with kebab-case keys. Need a clean slate? Take a second fresh database instead of dropping tables. The first form of a script requires what it uses; the last is `(System/exit 0)`, since a thread pool in the code under review keeps the process alive.

One suite or namespace: `clojure -M:test:test/all :<lib> --focus <test-namespace>` with `JWT_SECRET` set to at least 32 characters.

To see whether a test notices a bug, break the code and run the test, in a copy: `git worktree add --detach <scratch>/mutant <commit>`, and `git worktree remove --force <scratch>/mutant` when done. For uncommitted work, apply `git diff HEAD` there first.

Limits:

- Never write to the checkout under review (what `clojure` and the gates put in the ignored `.cpcache/` and `build/docs-lint/` is fine), commit, push, or post to GitHub or Linear. Scripts and output go in the scratch directory the prompt names, or in one from `mktemp -d`.
- Do not run `bb test:tools`, `bb test:all`, `bb e2e` or a full `bb check` unless the prompt asks: they collide with a run beside yours. Do not start or stop `bb test:services`; when it is down, say what you could not check.
- Say what you ran and what you did not. "Read only, not run" is an honest answer.

## Search so that nothing found means nothing there

A search that matches nothing because it was wrong looks like proof.

- `git grep -n '<name>' -- 'libs/*/src/*'` needs the trailing `/*`; `'libs/*/src'` matches nothing.
- Search the bare name, not `alias/name`: every namespace picks its own alias. Look for keywords, `requiring-resolve` symbols, Integrant keys and EDN config too.
- Before you conclude "no callers", run the same search for a name you know exists.
- Generated or copied text has a source. `AGENTS.md` blocks come from `knowledge.edn`; some rules live twice, such as an admin schema and its copy in `libs/ai`. When one side changed, look for the other.

## What goes wrong here

Found in reviews of this repository, most of them more than once:

- **One engine tested, four supported.** PostgreSQL refuses a boolean in an `INTEGER`; H2, SQLite and MySQL store it, so a green H2 test does not show it. `:in []` is a SQL error everywhere but on SQLite. `= NULL` in raw SQL matches nothing (HoneySQL turns `[:= col nil]` into `IS NULL`). H2 reports `TEXT` as a large object. SQLite has no real timestamp type. MySQL has no tenant schemas, and a unique key there ignores case.
- **nil is not absent, and false is not nil.** `(or (:x opts) default)` drops an explicit `false`; `(get m :k default)` returns an explicit `nil`; a blank string from a form or environment variable is neither.
- **An unknown key silently ignored.** A filter, sort or option the code does not know is dropped, so a count or an export covers every row.
- **A rule applied in one place only.** A hidden field left out of the form but not of search, export, the API, the picker label or the audit log.
- **A binding gone when the work runs.** `db/*tenant-id*` and the open transaction are dynamic vars; the locale travels on the request. `future` and `bound-fn` carry them; an executor, a `Thread`, and a lazy seq realised after the `binding` do not.
- **Docs, docstring, `UPGRADING.md` or changelog that say what the code does not do.**
- **A migration only tried forwards.** An SQL `….up.sql` has a `….down.sql` beside it, an EDN one a `:down-fn` or a reason why not. Run up, down, up.
- **An existing app after the upgrade.** Its old config, its stored rows and its own `reify` of a port must still work, or `UPGRADING.md` says what to change.

## Intended here, not a finding

- Core returning `{:error {:type … :message …}}` or `{:valid? false :errors {…}}` instead of throwing.
- A shell letting an `ex-info` with a `:type` go up without a `try`: the HTTP boundary maps it (`wagoe.core.http.error-status`), and an unmapped type is a 500 on purpose.
- Outbound adapters (email, push, jobs, external) returning `{:success? false :error {…}}` instead of throwing.
- No type hints, no docstring on a private helper, and long `let` chains, as long as they read well.
- `requiring-resolve` for an optional library, when `.wagoe/check-deps.edn` or a comment says so.

## Findings

- **Zero findings is the best outcome.** Never lower the bar to have something to report.
- Report what this diff introduces or makes worse. What was there before goes under boy scout opportunities.
- Every CRITICAL or IMPORTANT finding names an input or state, the code path, and the wrong result. If you cannot, it is a SUGGESTION or nothing.
- Look for a sibling before you call a pattern wrong, and show the search. A pattern used in two or more other places is the convention. If the convention itself is harmful, make it a convention note.
- Drop a finding your own analysis calls negligible, or one the language, Integrant, next.jdbc or HTMX makes impossible.
- **HIGH** confidence: you read the path or ran it. **MEDIUM**: part of it is out of reach; put it in the appendix. Anything less is not reported.
- A contradiction with the story contract, when one is supplied, is evidence enough. Quote the item.
- Asked to re-review a fix: judge the fix and what it could break, not the whole change again. Say per earlier finding whether it is closed.
- Write short. The reader wants the finding and its proof.
