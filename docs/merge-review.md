# Merge review

Every pull request gets a merge review before it is merged. The reviewer is an agent with that one job, started fresh: it did not write any of the change.

## What the reviewer does

1. Reads the whole diff against the base branch, not the pull request description alone.
2. Checks that CI passed on the exact commit under review. A docs-only change (Markdown files only) may run no checks.
3. Looks hard for anything that can duplicate or destroy items, create coins, weaken login or admin access, break an existing database, or expose a secret or private detail.
4. Checks the requirements below.
5. Reports to the maintainer.

The Minecraft playthrough does not run on a pull request that changes the vault but not the mod or the test's own files: it runs on `main` after the merge. If such a change touches what the mod calls, run **Minecraft CI** on the branch first (Actions, **Run workflow**). After merging a vault change, check that the run on `main` passes, and report it if it does not.

The reviewer makes no commits and no approvals. It may merge only a clean review of a pull request from the maintainer's own agents, as set out under [Merging](#merging).

## Requirements check

- Tests cover the change.
- Database changes are new, numbered migrations. A shipped migration is never edited.
- A change to the API or to stored data works with the previous mod release, or says that it does not.
- Docs match the change: `README.md`, `AGENTS.md`, `RELEASING.md`, the design docs in `docs/superpowers/`, and the wiki. The wiki is a separate repository, so list the exact sentences that need to change.
- Related issues are linked, and have labels, a milestone and a place on the project board. The description says `Closes #N` for each issue the pull request finishes, so that GitHub closes it on merge, and `Refs #N` for one it only moves forward. Each needs its own keyword: `Closes #1, closes #2`.
- Anything that touches currency or server access is checked against [issue #120](https://github.com/nate-griff/MMO-CPG/issues/120) while that is open.

## Report

Keep it short, in this order:

1. **What is changing**, in a few plain sentences.
2. **Risks**, the most serious first. Say which were checked by running something and which only by reading.
3. **Docs and requirements**: what is up to date and what is missing, which issues the pull request finishes and what is left on the others.
4. **Recommendation**: go or no-go, with the reason.

## Merging

A review is clean when it is a go, finds nothing risky, and CI passed on that commit. A docs-only change can be clean with no checks run, though any that do run must pass. A change to code always needs passing checks.

The reviewer may merge a clean review without asking the maintainer only when the pull request comes from the maintainer's own agents. A pull request from anyone else, such as an outside contributor, goes to the maintainer even when its review is clean. So does anything that is not clean, and any design pull request with open decisions. Release tags and publishing stay with the maintainer.

## After the merge

Whether the reviewer or the maintainer merged it, the reviewer then deals with the issues the pull request touches:

- Check that each issue named with `Closes #N` closed, and close any other whose whole ask is now on `main`.
- Leave an issue open while any part of it is left, including real-world testing that it asks for, and tell the maintainer what remains.
- Security details stay out of public text.
