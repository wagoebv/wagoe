---
name: rebase
description: Rebase the current feature branch onto main and resolve conflicts, including when a PR conflicts with main.
---

# Rebase onto main

Rebase the current feature branch onto `origin/main`, resolve conflicts using project conventions, regenerate **only the derived files that actually conflicted**, and verify the result.

## Conflict resolution rules

When conflicts arise during rebase, apply these rules **automatically** — do not ask the user:

| File pattern | Resolution | Regenerate after? |
|---|---|---|
| `CHANGELOG.md` | **Merge manually**: keep both sides' entries under `[Unreleased]`, the branch's below main's; new entries belong in `changes/<TICKET>.md` instead | No |
| `libs/i18n/resources/wagoe/i18n/translations/*.edn` | **Merge manually**: keep both sides' keys, sorted as the file is | No |
| `libs/tools/resources/wagoe/agents/knowledge.edn`, `modules-catalogue.edn` | **Merge manually**: these are the sources | Yes — `bb agents:gen` |
| Generated blocks (`<!-- gen:… -->`) in root `AGENTS.md`, `dev-docs/agents/pitfalls.md`, `dev-docs/agents/maintenance.md`, `libs/wagoe-cli/resources/wagoe/cli/templates/AGENTS.md.tmpl` | Pick **main** (`--ours`) | Yes — `bb agents:gen` |
| `examples/shop/**` | Pick **main** (`--ours`) | Yes — `bb example:regen`. It keeps `examples/shop/README.md` and `examples/shop/dev/seeds/demo.edn`, which no generator writes: merge those two manually |
| `docs/modules/libraries/pages/admin-config-reference.adoc` | Pick **main** (`--ours`) | Yes — `bb admin:reference` |
| `libs/ui-style/resources/public/css/daisy-admin.css`, `wagoe-admin.css` | Pick **main** (`--ours`) | Yes — `npm ci && npm run build:css` |
| `apm.lock.yaml` | Pick **main** (`--ours`) | Yes — `apm install` |
| `test/snapshots/**` | Pick **main** (`--ours`) | Yes — rerun the snapshot test with `UPDATE_SNAPSHOTS=true` |
| `UPGRADING.md`, `docs/modules/ROOT/pages/stability.adoc`, `.wagoe/*.edn`, `tests.edn` | **Merge manually**: keep both sides' entries | No |
| SQL migrations | **Merge manually**. Two migrations with one id: the branch's gets a new, later id that ends in an odd second; never rename main's | No |
| Source code (`.clj`, `.cljc`, `.edn`, `.adoc`, `ci.yml`, etc.) | **Merge manually** — keep both sides | No |

`--ours` means main here: a rebase replays your commits onto main, so main is "ours" and your own commit is "theirs". It is the other way round in a merge.

Only the generated blocks of these files come from `knowledge.edn`. If the branch changed the prose around them, merge that part manually instead of taking main's copy, then run `bb agents:gen`.

For source code conflicts: both sides typically add new functions, tests or config keys that need to coexist. Keep both, and check that they still agree: main may have renamed a function, changed a return value or added an arity that the branch's code calls. Two entries that both compile can still be wrong together, such as two `defmethod`s for one key or one Integrant key wired twice. After resolving a Clojure file, run `clj-paren-repair <file>`; never fix delimiters by hand.

## Steps

### 1. Rebase

```bash
git fetch origin main
git rebase origin/main
```

### 2. Resolve conflicts

For each conflict round:
1. Check which files are conflicted: `git diff --name-only --diff-filter=U`
2. Apply the resolution rules above
3. Stage resolved files: `git add <files>`
4. Continue: `git -c core.editor=true rebase --continue`
5. Repeat until rebase completes

Remember which file patterns conflicted — step 3 only regenerates those.

### 3. Regenerate what conflicted

- AGENTS sources or outputs: `bb agents:gen`, then `bb check:agents`
- `examples/shop`: `bb example:regen`, then `bb example:regen --check`
- The admin reference: `bb admin:reference`
- CSS: `npm ci && npm run build:css`; `bb check:css` compares with the last commit, so run it after step 5
- Agent sources: `apm install`
- Snapshots: `UPDATE_SNAPSHOTS=true clojure -M:test:test/all --focus <snapshot-test-ns>`, then review the snapshot diff — a changed snapshot is a behaviour change, not noise

### 4. Check the result

```bash
bb check --gates
```

Then run the suites of the libraries the branch touches: `clojure -M:test:test/all :<lib>`, with `:test/pg-mac` added on Apple Silicon. Run `bb test:all` if the conflicts touched shared code.

### 5. Commit regenerated files

Only if step 3 produced changes:

```bash
git add <the regenerated files>
git commit -m "Regenerate derived files after rebase (BOU-123)"
```

### 6. Hand off to user

Tell the user to review the rebase result and push when satisfied:

> Rebase complete. Please review the changes with `git log --oneline origin/main..HEAD` to verify no work was lost, then push the branch with `git push --force-with-lease`.

Do **not** push — the user must confirm, unless another skill runs this one on a branch it may push. Never push to `main` (ADR-045). A push voids the `approved` label: say so when the PR has one.

## Troubleshooting

### Rebase conflict in a commit that only modifies generated files

A commit consisting purely of generated file changes can be skipped, because step 3 regenerates them anyway. First confirm that is actually what the commit contains:

```bash
git show --stat REBASE_HEAD
```

Every path listed must be in a "Pick **main**" row of the table, and in a file with `<!-- gen:… -->` blocks only those blocks may differ. `knowledge.edn`, `modules-catalogue.edn` and the two shop files named there are hand-written. If even one hand-written file appears, do not skip: `git rebase --skip` discards the whole commit and that work is gone silently.

```bash
git rebase --skip
```
