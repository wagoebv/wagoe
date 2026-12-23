---
name: wagoe-work-round
description: Plan and run a round of up to three Linear tickets side by side - clean up merged work, check the candidates against the code, propose tickets that do not touch the same files, wait for the developer's yes, then run each to a reviewed pull request and close the round. Use when the user says "start a round", "next round" or "which tickets can go together".
argument-hint: "[Linear issue ids, e.g. BOU-123 BOU-124 — proposes three when empty]"
allowed-tools: Bash, Read, Edit, Write, Grep, Glob, Agent, SendMessage, Skill
---

# Run a round of tickets

A round is at most three tickets that can go in parallel. This skill picks, spreads and watches them. The work on one ticket, from claim to merge, is `handle-linear-code-ticket` ("the ticket skill"): read it first and follow it for each ticket. Linear and GitHub hold the state; keep no progress file.

In a round three things differ from the ticket skill: report a ticket that turns out to be taken, and replace it only after the developer agrees; keep follow-up tickets for step 6 instead of filing them; and skip its last step, "Next".

## 1. Clean up

1. Run step 0 of the ticket skill, and report a stash or branch that is left. Check in Linear that the tickets of the worktrees it removed are Done, except those kept open on purpose.
2. List your open PRs: `gh pr list --author @me`. They count towards the three.
3. Look for what is broken now: `gh issue list --state open` shows a red `main` or nightly. One nobody has a ticket for is a candidate.

## 2. Check the candidates

Take the ids in `$ARGUMENTS`, or five or six candidates picked as step 1 of the ticket skill says. For each one, read the ticket and then the code it names:

- **Is it still true?** Code moves on after a ticket is written. Name an outdated ticket and what changed, and leave it out.
- **Which files will it touch?** Name the libraries, and the shared files where tickets collide: `modules-catalogue.edn`, `.wagoe/*.edn`, `stability.adoc`, `UPGRADING.md`, `tests.edn`, the i18n catalogues.
- **How big is it?** And does it need a decision, a release or another ticket first?

## 3. Propose, then stop

Choose up to three, minus your open PRs, with at most one large ticket. They share no files with each other or with an open PR; two that need the same shared file go in different rounds. Fewer that fit is a fine round. This holds for ids the developer gave too: say which clash. Show:

- a table with ticket, what it does, size and the files it touches;
- one or two reserves, and why the others wait;
- what the developer has to decide.

**Stop here until the developer agrees.** Claim nothing and start nothing before that yes.

## 4. Run them side by side

1. Claim each ticket and give it its own worktree, as the ticket skill says. A PR that does only part of its ticket says "Part of BOU-123" instead of "Fixes", so the ticket stays open.
2. Do the small tickets yourself. Give a large one to a `general-purpose` agent with the worktree, the ticket's text and its "Done when", the guides to read, and the rules below. It commits but does not push, open a PR or touch Linear, and it reports a real design choice instead of guessing.
3. Run `bb test:services up` before the first suite: adapter tests fail without MySQL and Redis, and that looks like a broken change.
4. Run suites of different libraries at the same time, but never two of `bb test:tools`, `bb test:all` or a full `bb check`: their fixtures collide. Give every agent the same lock: `lockf -k <scratchpad>/heavy.lock <command>` on macOS, `flock` on Linux.

## 5. Review and ask for labels

Review each PR as step 5 of the ticket skill says. In a round, also:

- Read the whole diff of an agent's ticket yourself before you push it.
- Wait for every reviewer of a PR, then push all fixes at once.
- For a changed screen, run `main` beside the branch on another port and compare. Stop both servers afterwards.
- With the request for a label, say what the approver should know first, such as a gate that will now fail in existing apps.

A merged ticket can change the files of one still open: check that the open ones still merge cleanly.

## 6. Close the round

If PRs only wait for a label, list them and stop. Once every ticket is merged or set aside with the developer, clean up as in step 1. Then report, briefly: what merged, what stays open and why, and what the reviews found that needs a ticket. File follow-up tickets once the developer agrees, and propose the next round from step 2.

## Rules

- The repository is public. No customer name, customer context or unannounced plan goes into code, tests, docs, commits, PRs or GitHub issues. Keep customer names out of tickets too. Use made-up names in test data.
- A yes to a round covers that round: not a release, a label, a new ticket or the next round.
- Report what was not run or did not pass as such.
