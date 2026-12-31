# AGENTS.md

Repo map and workflow rules for anyone (human or AI coding agent) working in this repository. Read this before opening an issue or PR. This complements [CONTRIBUTING.md](CONTRIBUTING.md), which covers the contribution process in more prose; this file is the quick-reference map plus the rules an automated agent specifically needs to follow.

## What this repo is

MMO CPG is a mod-based, cross-game item interoperability layer — see the [wiki](../../wiki) for the full design, starting with [Vision](../../wiki/Vision). Read [Vision](../../wiki/Vision), [Architecture](../../wiki/Architecture), [Roadmap](../../wiki/Roadmap), and [Economy](../../wiki/Economy) before proposing anything non-trivial. Most core design decisions (anchor game, checkout flow, hosting model, identity provider, game sequencing) are already locked — see [Decisions](../../wiki/Decisions) for what's settled vs. still open. Reopening a "Confirmed" decision needs a genuinely new argument, not just a preference.

## Repo structure

```
README.md              landing page, points to wiki + contributing
LICENSE                GPL-3.0 (vault and dashboard; each adapter has its own LGPL-3.0 LICENSE)
CONTRIBUTING.md         contribution process (issue-first policy, PR process)
CODE_OF_CONDUCT.md      Contributor Covenant
AGENTS.md               this file
RELEASING.md            version-tagging convention, what a tag publishes (see .github/workflows/release.yml)
vault-worker/           vault service (TypeScript): a Cloudflare Worker and one SQLite Durable Object;
                        also serves the dashboard build. vault-worker/selfhost/ runs it in
                        Docker without Cloudflare
dashboard/              web dashboard (React/Vite SPA)
adapters/
  minecraft/             Minecraft adapter (Fabric mod, Java)
  paper/                 Minecraft server plugin (Paper, Java); compiles the server logic from minecraft/
  stardew/               Stardew Valley adapter (SMAPI mod, C#); early test build
docs/
  superpowers/
    specs/               per-phase/feature implementation-design docs, written before coding starts
    plans/               task-by-task implementation plans generated from an approved spec
.github/
  CODEOWNERS            approval requirements (currently: @nate-griff for everything)
  PULL_REQUEST_TEMPLATE.md
  ISSUE_TEMPLATE/       bug report, feature request, game adapter proposal, design decision
  workflows/             per-area CI (ci-worker.yml, ci-dashboard.yml, ci-minecraft.yml,
                         ci-stardew.yml, each path-filtered to only run on changes to its own area),
                         the self-hosted image's CI (ci-selfhost.yml),
                         tagged-release (release.yml), the vault's deploy (deploy-worker.yml)
                         and the dev site's deploy from main (deploy-dev.yml)
```

The wiki (Vision, Architecture, Roadmap, Decisions, Games, Economy) is a **separate git repository** (`<repo>.wiki.git`), not part of this tree — it's the canonical design reference (what the product is), not mirrored into repo root.

`docs/superpowers/specs/` and `docs/superpowers/plans/` are a different tier: specs are implementation-design docs for how a specific phase or feature gets built (stack choices, repo layout, issue mapping), one file per phase/feature, dated (`YYYY-MM-DD-<topic>-design.md`). Plans are the task-by-task breakdown generated from an approved spec (`YYYY-MM-DD-<topic>.md`), meant to be followed literally by whoever (human or agent) implements it. Specs were originally attempted as nested wiki pages, but GitHub wiki doesn't support multi-level page paths reliably (breaks on the second directory segment) — so both specs and plans live in-repo instead. Don't move them to the wiki; don't mistake them for Vision/Architecture-level canonical docs.

**Application code exists.** `vault-worker/` (the vault), `dashboard/` (React web dashboard), `adapters/minecraft/` (Fabric mod) and `adapters/stardew/` (SMAPI mod) all have real code and test suites (`npm test`, `npm test`, `./gradlew test`, `dotnet test`) — don't assume the repo is still empty scaffolding. Check open issues under the current milestone for what's currently being built.

## Current priorities

- Order agreed on 2026-12-28: finish and release Phase 1; Phase 1.1 (adapter requirements), with Phase 1.5 possibly alongside; cross-game design ([notes](docs/superpowers/specs/2026-12-28-cross-game-translation-design.md)); Phase 2 (Stardew Valley); then Phases 1.6, 3 and 4. Automated in-game testing and going public are done.
- Phase 1 (Minecraft: Vault Round-Trip) is built and merged to `main` ([PR #19](https://github.com/nate-griff/MMO-CPG/pull/19)). What remains is the release work under its milestone. Check the latest tagged pre-release (`gh release list`) rather than assuming a specific version (see [RELEASING.md](RELEASING.md#iterating-on-a-pre-release-during-active-testing)).
- Open **Milestones** (Phase 0 through Phase 6, one per [Roadmap](../../wiki/Roadmap) phase) show what's active vs. future.
- The [Project board](https://github.com/users/nate-griff/projects/1) shows per-issue status.
- Issues tagged `status:needs-decision` are open design questions — don't build against them until resolved.

## Workflow rules

1. **Design-shaping work first goes through an issue, not straight to a PR.** This means anything touching the `CanonicalItem`/`ImportRule` schema, the checkout/session flow, or adding a new game adapter. Use the "Design decision" or "Game adapter proposal" issue template. The project's hard problem is the semantic translation + governance layer — changes there need discussion before code.
2. **Small, self-contained fixes** can go straight to a PR.
3. **One change per PR.** Keep it scoped and reviewable.
4. Branch off `main`, PR back into `main`. Fill out the PR template, including which Roadmap phase / milestone / Decisions entry it relates to.
   - **Exception, used for Phase 1**: a phase's implementation can live on one long-running draft PR (as [PR #19](https://github.com/nate-griff/MMO-CPG/pull/19) did for Phase 1) rather than one PR per fix, when the work is a single cohesive phase being stabilized through live testing rather than independent changes. That PR carries one pinned top-of-thread comment — an in-game testing guide with checkboxes — that gets **updated in place**, not duplicated: fetch its current body (`gh api repos/<repo>/issues/comments/<id> --jq '.body'`), edit it, and `PATCH` it back (write the new body to a file, wrap it as JSON with a small script rather than inline shell escaping — markdown with backticks/quotes breaks naive shell quoting — then `gh api repos/<repo>/issues/comments/<id> -X PATCH --input <file>`; read the result back to confirm). Structure: a "New — unconfirmed, highest priority" section listing what just shipped and needs a live retest, and a "previously confirmed, still expected to hold" section for what's already been verified and shouldn't need re-testing unless something looks off. Don't let old, resolved checklist items pile up at the top — move them down once confirmed.
5. **Branch protection on `main` requires 1 approval from a code owner** (see `.github/CODEOWNERS`) before merge, review conversations must be resolved, and force-pushes/deletion are blocked. This is enforced by GitHub, not a suggestion — don't attempt to bypass it, self-approve, or ask for an exception. If you're an agent operating with elevated repo permissions, do not use them to skip required review on someone else's behalf.
6. Squash merge is the repo convention (keeps history readable).
   Before a merge, a separate agent does a [merge review](docs/merge-review.md) and reports to the maintainer. That reviewer may merge a clean review of a pull request from the maintainer's own agents; otherwise, including any pull request from an outside contributor, the maintainer makes the go/no-go call. No other agent merges. Release tags and publishing stay with the maintainer.
7. No enforced coding-standards doc exists. Match whatever conventions are already established in the area you're touching (`vault-worker/`, `dashboard/`, `adapters/minecraft/`) rather than inventing new ones.

## Labels, milestones & project board — apply these on every issue, not just some

Every issue gets all three, at creation time, not backfilled later:

- **Labels** — at minimum one `type:*` and one `area:*`, plus `priority:*` once you have a sense of severity/urgency. Add `status:blocked` / `status:needs-decision` when applicable.
  - `type:feature` / `type:bug` / `type:docs` / `type:chore` / `type:design`
  - `area:vault-service` / `area:web-dashboard` / `area:adapter-minecraft` / `area:adapter-stardew` / `area:adapter-rust` / `area:adapter-fallout4` / `area:adapter-proposal` / `area:schema` / `area:infra` / `area:economy`
  - `priority:high` / `priority:medium` / `priority:low`
  - `status:blocked` / `status:needs-decision`
- **Milestone** — maps to the Roadmap phase the issue belongs to; use it instead of a redundant phase label. Phases 0–6 are the original set, with half-numbered phases (0.5, 5.5, ...) inserted later between them — see [Roadmap](../../wiki/Roadmap) for the current full list. `gh issue edit <n> --milestone "<exact title>"` matches on the milestone's title string.
- **Project board** ([MMO CPG Roadmap](https://github.com/users/nate-griff/projects/1), project `1`, owner `nate-griff`) — add the issue with `gh project item-add 1 --owner nate-griff --url <issue-url>`. New items default to Status `Todo`; move to `In Progress` once you (or a dispatched implementer) actually start work, using `gh project item-edit` with the item id (`gh project item-list 1 --owner nate-griff --format json`) and the Status field/option ids (`gh project field-list 1 --owner nate-griff --format json`). Closing the issue moves it to `Done` automatically — don't set that manually.

If you're fixing a batch of issues that were filed without all three (e.g. inherited from an earlier session), backfill them before moving on rather than leaving the gap for later.

## Issues vs. Discussions vs. Wiki

- **Issues** — concrete bugs, ready-to-work proposals, and open design questions. PR-reviewed indirectly (they gate what code gets written).
- **[Discussions](../../discussions)** — open-ended conversation, not authoritative and not PR-reviewed: Announcements (maintainer updates), General, Game Recommendations (informal game-adapter pitches before they're issue-ready), Polls, Q&A, Show and tell.
- **[Wiki](../../wiki)** — canonical design docs. Currently editable only by repo collaborators (not PR-reviewed). If you don't have wiki write access, propose changes via an issue rather than expecting to edit it directly.

## Rules specific to automated coding agents

- Don't edit `LICENSE`, `.github/CODEOWNERS`, or branch protection settings — these are governance decisions, not implementation details.
- Don't treat a "Confirmed" entry in [Decisions](../../wiki/Decisions) as up for silent reinterpretation in code. If you think one is wrong, open a "Design decision" issue and explain why — don't just implement it differently and let review catch it.
- Before changing how items are held, stored or translated, read the [item custody and translation rules](docs/superpowers/specs/2026-12-28-item-custody-rules-design.md) (draft).
- Before writing or changing a game adapter, read the [adapter requirements](docs/superpowers/specs/2026-12-28-adapter-requirements-design.md) (draft).
- Don't duplicate wiki content back into repo root docs. The root README stays a thin pointer by design (see [Decisions](../../wiki/Decisions) #8) — Vision/Architecture/Roadmap/Decisions/Games stay wiki-only. Per-phase implementation-design docs belong in `docs/superpowers/specs/` instead (see above), not the wiki and not scattered elsewhere in-repo.
- The [Minecraft-Adapter](../../wiki/Minecraft-Adapter) page (and any later per-adapter equivalent) is a user-facing product doc — what's implemented, how to install it, known caveats — not a changelog. Don't touch it for a routine bug fix. Do propose an update (via issue, per the wiki-access note above, or directly if you have write access) when a batch of work changes what's actually true on that page: a caveat that got fixed, a requirement that changed, a feature that's now real instead of planned.
- Don't invent conventions (commit style, test framework, folder layout) where none exist yet — flag the gap in your PR description instead, or raise it as a `type:design` issue if it's a decision worth making deliberately.
- Contributions are licensed like the part of the project they change: GPL-3.0 for the vault and dashboard ([LICENSE](LICENSE)), LGPL-3.0 for the adapters ([adapters/minecraft/LICENSE](adapters/minecraft/LICENSE), [adapters/stardew/LICENSE](adapters/stardew/LICENSE)). See [CONTRIBUTING.md](CONTRIBUTING.md).

### Bug-fix workflow when you're driving multiple sub-agents against live test reports

This is how Phase 1's stabilization pass (issues #41-#57) was actually run, and the pattern to repeat for later phases' equivalent hardening work:

1. **File one issue per distinct bug**, even when several show up in one testing-notes comment. Each gets a real root-cause writeup (file/line citations once you've read the code, not just a restatement of the symptom), not just a copy of the report — do the investigation before opening the issue, not after. Label/milestone/project-board it immediately (see above).
2. **Write an implementer brief before dispatching anyone.** Do your own root-cause investigation first (read the actual code, don't guess), then write a brief that states the confirmed cause, cites exact files/lines, says what's explicitly out of scope and why, and says what "done" looks like including what to verify. A brief that makes the implementer re-derive the root cause from scratch wastes the investigation you already did.
3. **Briefs and reports belong in `sdd/` inside the worktree's `.git/worktrees/<name>/sdd/` path — the git-common-dir location — not `sdd/` in the working tree.** The working-tree copy is untracked and gets wiped by a workspace reset/rewind; the common-dir copy survives one. Read an existing brief/report file before overwriting it if you're updating rather than creating.
4. **One implementer subagent at a time per worktree, always — even across unrelated files.** Concurrent implementers in the same worktree race each other's edits and git state. Dispatch, wait for completion, review, commit, then dispatch the next.
5. **Scale the model to the task, not a fixed default.** A small, unambiguous, well-scoped fix (a missing null check, a one-line off-by-one) doesn't need your most capable model. A real investigation, a multi-file architectural change, or anything touching threading/async correctness does. Reserve your most expensive tier for problems that have already resisted a normal pass.
6. **Never trust an implementer's self-report as verification.** After it reports done: read the actual diff yourself, run the actual test suite yourself, and only then decide whether it's ready for review. An agent's summary describes what it intended to do, not necessarily what it did.
7. **Get an independent review before committing anything non-trivial**, especially: multi-file changes, anything touching concurrency/async state, and any "no bug found" conclusion (that deserves exactly as much scrutiny as a fix would — don't rubber-stamp "not reproduced"). Give the reviewer pointed questions about the specific risk areas you're least sure of, not just "review this."
8. **Commit in small, logically separate units.** If a review pass covered two unrelated fixes bundled in one investigation, split them into separate commits rather than one commit that mixes concerns — this repo's history should read as one change per commit even when the *investigation* that produced them didn't split as cleanly.
9. If you're using an agent framework with a worktree-isolation feature (e.g. Claude Code's `isolation: "worktree"` Agent parameter): don't use it for this workflow. It creates a **new, separate** worktree off `main`, not the existing one you're actually working in — an easy, confusing mistake. Pass the existing worktree's absolute path explicitly instead, and have the dispatched agent `cd` into it for every command.
