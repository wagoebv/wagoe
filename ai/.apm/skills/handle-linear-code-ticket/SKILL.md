---
name: handle-linear-code-ticket
description: Take a Linear code ticket to a reviewed pull request with auto-merge on - claim it, implement in its own worktree, verify fast, open the PR, review beside CI, fix, enable auto-merge - then pick the next ticket. Use when the user says "handle BOU-123", "pick up a ticket" or "next ticket".
argument-hint: "[Linear issue id, e.g. BOU-123 — picks the next ticket of the active release when empty]"
allowed-tools: Bash, Read, Edit, Write, Grep, Glob, Agent, SendMessage, Skill
---

# Handle a Linear code ticket

Run one ticket to a pull request with auto-merge on, then take the next one. Every change goes through a PR (ADR-045); the merge queue runs the full suite and merges, and `approval-gate` waits for a core member's `approved` label unless the PR touches only docs and tests. See AGENTS.md "Pull request flow" and CONTRIBUTING.md.

## 0. Clean up merged work

From the main checkout, remove every worktree whose PR is merged, with its local branch. GitHub already deleted the remote branch.

```bash
git switch main && git pull --ff-only --prune
git worktree list --porcelain | awk '/^worktree /{w=$2} /^branch /{sub("refs/heads/","",$2); print w, $2}' |
  while read -r wt br; do
    [ "$br" = main ] && continue
    [ "$(gh pr view "$br" --json state -q .state 2>/dev/null)" = MERGED ] || continue
    git worktree remove "$wt" && git branch -D "$br"
  done
```

A worktree with uncommitted changes is refused: report it, never `--force`. A closed PR that did not merge stays; ask the user.

## 1. Pick and claim

1. With an id in `$ARGUMENTS`, take that ticket. Without one, find the active release: the open `Wagoe 1.x` project with the lowest version (`ListProjects`; not Completed or Canceled). From its code tickets in Backlog or Todo (`ListIssues`), take one that blocks others first, then the highest priority, then the oldest. Skip a ticket that is blocked, is assigned to someone else, or changes a stable port another open PR changes; say which you skipped.
2. Read it: `RetrieveEntities` with `description`, `comments` and `parentIssue` selected (images via `ExtractImages`). If it is not a code change or the ask is unclear, stop and ask.
3. Claim it: set it **In Progress**, assigned to me. Read it back; if someone else holds it, drop it and pick again.
4. Work in its own worktree, named after Linear's `gitBranchName`, so other tickets can run beside it:

```bash
git fetch origin main
git worktree add ../wagoe-<ticket> -b <gitBranchName> origin/main
cd ../wagoe-<ticket> && npm ci   # node_modules for the CSS build of a full bb check
```

A `cd` may not carry over between shell calls: start every later command with `cd ../wagoe-<ticket> &&` or use `git -C`.

## 2. Implement

Follow `AGENTS.md` and the guides it names for the task (scaffold first, FC/IS, i18n, migrations). Write the minimum change plus tests, and the `changes/<TICKET>.md` fragment for shipped code (CONTRIBUTING.md "Commits and the changelog"). Unfinished work follows "Unfinished work on main". One ticket, one PR: split a ticket that grows.

## 3. Verify fast

Local checks catch what CI would catch later, at a fraction of the wait. PR CI runs the touched libraries in parallel in minutes, and the merge queue runs everything, so do not run the full `bb check` after every fix.

```bash
bb check --gates                                   # lint, FC/IS, ports, changelog, docs: under a minute
clojure -M:test:test/all :<suite> [:<suite> …]     # the suites of the touched libraries
bb test:tools                                      # repo-wide gates; when the change adds source in a new place
```

- Add the PostgreSQL and MySQL runs only when the diff touches SQL, a migration or a persistence namespace: `WAGOE_TEST_DB=pg` (add `:test/pg-mac` on Apple Silicon) and `WAGOE_TEST_DB=mysql`. Otherwise the merge queue covers them.
- Run the full `bb check` when the change reaches far, such as `platform`, `core` or the build, or when you are unsure.

## 4. Open the PR

```bash
git commit -m "<what changed> (BOU-123)"
git fetch origin main && git rebase origin/main
git push -u origin <gitBranchName>
gh pr create --title "<what changed> (BOU-123)" --body "<what and why; Fixes BOU-123>"
```

PR CI starts now and runs beside the review. Do not enable auto-merge yet: a PR of only docs and tests passes `approval-gate` and would merge before its review.

Write short (AGENTS.md "Write short"); add no attribution footer or `Co-Authored-By`. The description says so when the change is breaking, touches a stable port, is security-sensitive or adds a migration.

## 5. Review beside CI

1. Write the diff to a file: `git diff origin/main...HEAD`. Launch the reviewers in parallel, in the background. Give each one the worktree, the diff path, the ticket's "Done when", the gate results from step 3 and a scratch directory. They know the rest from `ai/.apm/skills/references/reviewing-wagoe.md`:
   - `code-quality-reviewer`, always.
   - `test-coverage-reviewer`, when source files change: no CI job checks that changed behaviour has a test.
   - `security-reviewer`, when the diff touches authentication, sessions or cookies, tenancy, authorisation, crypto or secrets, an outbound request to a host from input, SQL built from input, dependencies or build files (`deps.edn`, `bb.edn`), or CI workflows (`.github/`).
   - `ui-reviewer`, when the diff changes what a user sees: Hiccup, CSS, client-side JavaScript or UI translations. It starts the app itself.

   A large change across several libraries may use the `review-pr local` skill instead. A trivial PR (a typo, one docs line) skips the review and says so in its description.
2. Watch PR CI meanwhile: `gh pr checks <n>`. A red check is fixed like a finding.
3. When the PR changes what a user sees (Hiccup, CSS, JS, a web handler), open the changed screen in the running app, on a phone width too, and walk each "Done when". Start it as `verify-pr` step 3.4 says, and stop it afterwards. A wrong screen is a blocking finding. Don't run `verify-pr` itself: it needs the developer.
4. Fix the blocking findings (CRITICAL, IMPORTANT, a red check). Fix each non-blocking one, file a Linear ticket for it, or reject it with a reason. Push the fixes.
5. Ask the reviewer that found it (`ui-reviewer` for a wrong screen, and look again) to re-review the fix only, through SendMessage with the diff since its review; if it cannot be resumed, launch a fresh reviewer of the same type on that diff. Do not review the whole PR again.
6. Post the findings and what became of them, and what you saw in the app, as a PR comment, with `gh pr comment --body-file`, so the approver reads them beside the diff.
7. Ask the developer for the `approved` label unless the PR is docs and tests only. A push after the label voids it, so ask once the fixes are in. Enable auto-merge with `gh pr merge --auto --merge` only when `approval-gate` on the current head is green (`gh pr checks <n>`), never straight after a push (BOU-1134). If auto-merge is refused, report the PR and leave the merge to the developer.

Never push to `main`, tag, run `bb release`, pass `--no-verify` or add the `approved` label.

## 6. While it is in the queue

- Linear follows GitHub: `Fixes BOU-123` moves the ticket to Done on merge. Check it did.
- The queue runs the full suite in about ten minutes. A PR the queue removed: fix it on the branch or rerun it, then queue it again with `gh pr merge --auto --merge` once `approval-gate` on the new head is green.
- Answer review comments, or fix them on the branch.
- After the merge, step 0 of the next round removes the worktree and its branch.

## 7. Next

Report in two or three lines: ticket, PR, what changed. With three of your PRs open, finish those first; if they only wait for the label, list them and stop. Otherwise go back to step 1 without waiting for the merge. Stop when the user says so or the release has no code ticket left.
