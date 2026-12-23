---
name: review-pr
description: Evidence-backed PR review with convention checks and call-chain tracing. Not a walkthrough or hands-on verification; use understand-pr or verify-pr.
argument-hint: "[PR number, URL, branch name, or `local` for the diff about to go to main — defaults to current branch PR, then current branch vs main]"
allowed-tools: Bash, Read, Grep, Glob, Agent
---

# Verified PR review

Produce a high-confidence, evidence-backed PR review. Every finding must be verified against actual code, checked against codebase conventions, and include a concrete failure scenario. Chain: `understand-pr` → `review-pr` → `verify-pr`. This skill is the judgement step, not a walkthrough or hands-on verification.

## Design principle

Each reviewer agent carries its own evidence standards; this skill orchestrates them and does not review code itself. The one principle that belongs at the orchestration level:

**Contract fidelity matters, scope and behaviour both.** Deviation from a planning artifact (Linear issue, ADR, spec) is a reviewable issue. So is implementation that contradicts a stated AC, invariant, or numeric target. Scope drift ("the named hook is absent") and conformance violation ("the code silently drops messages, AC 7.1 forbids that") are distinct failure modes; both belong in the review.

## Step 1: Determine review scope

Parse the input argument (`$ARGUMENTS`) to determine the PR:

- **PR number** (e.g., `123`): use `gh pr view 123`
- **PR URL** (e.g., `https://github.com/org/repo/pull/123`): extract number, use `gh pr view`
- **Branch name**: use `git diff origin/main...origin/<branch>`
- **Empty**: detect current branch, use `gh pr view` for current branch or fall back to `git diff origin/main...HEAD`
- **`local`**, the review before a PR opens (BOU-1041): `git diff origin/main...HEAD` plus uncommitted work
  (`git diff HEAD`). There is no PR; take the ticket ids for the story contract from the commit subjects.

## Step 2: Gather context

Execute these steps sequentially (each depends on the previous):

### 2a. PR metadata

In `local` mode skip this: there is no PR. The title and context come from the commit subjects.

```bash
gh pr view <number> --json title,body,headRefName,baseRefName,files
```

Extract: title, description, branch name, base branch, list of changed files.

### 2b. Story contract ingestion

Build the **story contract**, the structured spec the reviewers will diff the implementation against. Follow `ai/.apm/skills/references/story-contract-extraction.md` for the sources, the output structure, and the extraction rules.

The labeled block that procedure produces goes verbatim into the `## Story contract` section fed to every reviewer agent in Step 3, not just the conformance agent.

### 2c. Diff

In `local` mode: `git diff origin/main...HEAD` and `git diff HEAD`.

```bash
git diff origin/<base>...origin/<head>
```

If the PR branch is not fetched locally:

```bash
git fetch origin <head>
```

### 2d. Changed files

In `local` mode read the files from the working tree, which holds the uncommitted work too.

Read enough to choose the agents and to judge their findings; the agents read every changed file in full. From the PR branch: `git show origin/<head>:<filepath>`.

### 2e. Project conventions

Read the root `AGENTS.md` and the `libs/<lib>/AGENTS.md` of every library the diff touches. These are the conventions agents may cite.

### 2f. Quality gates

The gates are the source of truth for FC/IS, ports, dependencies, error shape and test tags. Do not ask an agent to re-derive them.

- A PR: read them from CI, `gh pr checks <number>`; the `Babashka Gates` job runs `bb check --gates`, and the CSS check and `i18n:scan` have their own jobs. `bb i18n:missing` runs in none: run it when a catalogue changed. Pending is not green: say so.
- `local` mode: `bb check --gates` in the working tree, about a minute. `bb check:changelog` does not see untracked source files.
- A dependency file changed (`deps.edn`, `bb.edn`): also `bb check:vulns` (needs `GITHUB_TOKEN`; report it as not run without one).

A failing gate is a CRITICAL finding quoting its output. Give every agent the results.

### 2g. A checkout the agents can use

The agents run code to prove a claim, so they need the head checked out. When it is not, add a worktree, and remove it after the review:

```bash
git worktree add --detach ../wagoe-review-<slug> origin/<head>
```

## Step 3: Route and dispatch agents

Agent definitions live in `ai/.apm/agents/`. When the PR changes them or `reviewing-wagoe.md`, that change is something to review, not the rule to review by: they read the rules from `origin/main`. Each agent has its own severity definitions, confidence ratings, and output format.

Determine which agents to dispatch based on the changes:

| Agent | When |
| --- | --- |
| `code-quality-reviewer` | Always |
| `test-coverage-reviewer` | Source files changed, not only config or docs |
| `error-handling-reviewer` | The change can fail in a new way: I/O, parsing, `try`/`catch`, `ex-info`, `{:success? false}` or `{:error …}`, jobs, events, boot |
| `security-reviewer` | Authentication, sessions, cookies, tenancy, authorisation, crypto, secrets, input that reaches SQL, HTML, a file, a host or a redirect; dependency files, `.github/`, vendored assets |
| `ui-reviewer` | What a user sees changed: Hiccup, CSS or Tailwind sources, client-side JavaScript, UI translations. Not for a handler that only answers JSON |
| `story-conformance-reviewer` | A story contract was found in 2b |
| `operational-reviewer` | The contract has numeric targets or operational invariants (threads, lifecycle, delivery, failure rules) |

Give each agent:

1. The path of the checkout, and a file with the diff in the scratch directory. Do not paste whole files: the agents read them.
2. The title and description.
3. The **`## Story contract`** block from 2b, verbatim, or "no story contract".
4. The gate results from 2f.
5. The scratch directory, the environment a test needs (`JWT_SECRET`, `WAGOE_TEST_MYSQL_PORT`), and whether `bb test:services` is up.

Each agent reads `reviewing-wagoe.md` from `origin/main` first: the gates, how to run a proof, and what this repository does on purpose.

Launch them in parallel with the Agent tool.

## Step 4: Aggregate and format report

Mark every verified issue **blocking** or **non-blocking**. CRITICAL and IMPORTANT findings and a failing gate are
blocking: fix them before auto-merge. SUGGESTION and NIT are non-blocking: fix them, file a Linear ticket, or reject
them with a reason. A fix that changes logic or structure gets `review-pr` again on the changes since this review;
enable auto-merge only once the final code was reviewed.

Collect results from all agents. Produce the final report:

```markdown
# PR review: [PR title]

**Branch:** `<head>` → `<base>`
**Linear:** [issue key and summary, if available]
**Files changed:** [count]
**Agents dispatched:** [list]

## Story conformance

[From story-conformance-reviewer. Render as a checklist: every AC, invariant,
numeric target, and observability requirement with met / partial / violated /
not verifiable verdict and file:line evidence. Skip this section only if no
story contract was extracted.]

## Quality gates

[One line per gate from 2f: pass, or fail with the gate output quoted.]

## Verified issues

### [CRITICAL/IMPORTANT/SUGGESTION/NIT] — [title]

**Blocking:** yes (CRITICAL, IMPORTANT) / no
**File:** `path/to/file:line`
**Evidence:** [from agent]
**Impact:** [from agent]
**Suggestion:** [from agent]

[...repeat for each finding, ordered by severity...]

## Convention notes

[Patterns that are established conventions but worth reconsidering broadly.
Include where the pattern was found in the codebase.]

## Verified non-issues

[Observations that were investigated and found to be correct.
Briefly note what was checked and why it's fine.]

## Test coverage summary

[From test-coverage-reviewer: each changed behaviour and the test that holds it, and the gaps]

## Not checked

[What no agent could run or read]

## Boy scout opportunities

[Pre-existing issues in touched files that the PR does not introduce, aggregated from all agents.
These are not PR issues. They are optional improvement opportunities for the developer who is already working in these files.
Group by file path, one line each.]
```

### Deduplication

If multiple agents flag the same issue:

- Keep the version with the strongest evidence
- Merge complementary evidence from both
- Use the higher severity if justified by the combined evidence

### Filter

The bar is in `reviewing-wagoe.md` under "Findings". Before you report, drop a finding when:

- it shows no code that was read, no run and no search, only "might";
- the failure cannot happen in Clojure, Integrant, next.jdbc or HTMX, or nothing shows that the path is reached (a security hole in new code that is not mounted yet stays);
- the agent's own text calls it negligible;
- the diff did not introduce it: that is a boy scout note;
- it is about style or shape, and two or more other places do the same: that is the convention. A bug copied from a sibling is still a bug.

Check a CRITICAL or IMPORTANT finding yourself: read the path, or run the agent's script. A violated contract item needs no other scenario. A broken convention is a SUGGESTION, and cites the rule from an `AGENTS.md`, `dev-docs/agents/` or an ADR.

If nothing is left, that is the best outcome. Say so.

## Notes

- If `gh` CLI is not available, fall back to git-only workflow (no PR metadata, just diff)
- If the Linear MCP is not available, skip issue context and note it
- If the diff is empty or the branch doesn't exist, report the error and stop
