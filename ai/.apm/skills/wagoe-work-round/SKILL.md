---
name: wagoe-work-round
description: Plan and run a round of up to three Linear tickets side by side - clean up merged work, check the candidates against the code, propose tickets that do not touch the same files, wait for the developer's yes, then run each to a reviewed pull request and close the round. Use when the user says "start a round", "next round" or "which tickets can go together".
argument-hint: "[Linear issue ids, e.g. BOU-123 BOU-124 — proposes three when empty]"
allowed-tools: Bash, Read, Edit, Write, Grep, Glob, Agent, SendMessage, Skill
---

# Run a round of tickets

A round is at most three tickets that can go in parallel. This skill picks, spreads and watches them. The work on one ticket, from claim to merge, is `handle-linear-code-ticket` ("the ticket skill"): read it first and follow it for each ticket. Linear and GitHub hold the state; keep no progress file.

## 1. Clean up

1. Run step 0 of the ticket skill. Report a worktree, stash or branch that is left, and never remove one with work in it.
2. Check that the tickets of the last round are Done in Linear, except those kept open on purpose.
3. Look at CI on `main` and at the nightly runs: `gh run list --branch main --status failure --limit 10`. A failure nobody has a ticket for is a candidate.

## 2. Check the candidates

Take the ids in `$ARGUMENTS`, or five or six candidates picked as step 1 of the ticket skill says. For each one, read the ticket and then the code it names:

- **Is it still true?** Code moves on after a ticket is written. Name an outdated ticket and what changed, and leave it out.
- **Which files will it touch?** Name the libraries, and the shared files where tickets collide: `modules-catalogue.edn`, `.wagoe/*.edn`, `stability.adoc`, `UPGRADING.md`, `tests.edn`, the i18n catalogues.
- **How big is it?** And does it need a decision, a release or another ticket first?

## 3. Propose, then stop

Choose three that share no files, with at most one large ticket. Two that both need the same shared file go in different rounds, unless one edits a line the other leaves alone. Show:

- a table with ticket, what it does, size and the files it touches;
- one or two reserves, and why the others wait;
- what the developer has to decide.

**Stop here until the developer agrees.** Claim nothing and start nothing before that yes.

## 4. Run them side by side

1. Claim all three and give each its own worktree, as the ticket skill says.
2. Do the small tickets yourself. Give a large one to a `general-purpose` agent with the worktree, the ticket's text and its "Done when", the guides to read, and the rules below. It commits but does not push, open a PR or touch Linear, and it reports a real design choice instead of guessing.
3. Run `bb test:services up` before the first suite: adapter tests fail without MySQL and Redis, and that looks like a broken change.
4. Run suites of different libraries at the same time, but never two `bb test:tools`: they break each other. Let the agents and yourself share one lock for it.

## 5. Review and ask for labels

Review each PR as step 5 of the ticket skill says. In a round, also:

- Read the whole diff of an agent's ticket yourself before you push it.
- Wait for every reviewer of a PR, then push all fixes at once. Each push restarts CI and voids the label.
- For a changed screen, run `main` beside the branch on another port and compare. Stop both servers afterwards.
- Ask for a label when nothing more will be pushed to that PR, and say what the approver should know first, such as a gate that will now fail in existing apps.
- Enable auto-merge only once `approval-gate` is green.

A merged ticket can change the files of one still open: check that the open ones still merge cleanly.

## 6. Close the round

When all three are merged: clean up as in step 1, and check that each ticket has the state it should have. A ticket whose PR did only part of it says "Part of BOU-123", and stays open. Then report, briefly: what merged, what stays open and why, and what the reviews found that needs a ticket. File follow-up tickets once the developer agrees, and propose the next round from step 2.

## Rules

- The repository is public. No customer name, customer context or unreleased plan goes into code, tests, docs, commits, PRs or tickets. Use made-up names in test data.
- A yes to a round covers that round: not a release, a label, a new ticket or the next round.
- Report what was not run or did not pass as such.
