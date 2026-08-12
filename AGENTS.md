# AGENTS.md

Repo map and workflow rules for anyone (human or AI coding agent) working in this repository. Read this before opening an issue or PR. This complements [CONTRIBUTING.md](CONTRIBUTING.md), which covers the contribution process in more prose; this file is the quick-reference map plus the rules an automated agent specifically needs to follow.

## What this repo is

MMO CPG is a mod-based, cross-game item interoperability layer — see the [wiki](../../wiki) for the full design, starting with [Vision](../../wiki/Vision). Read [Vision](../../wiki/Vision), [Architecture](../../wiki/Architecture), [Roadmap](../../wiki/Roadmap), and [Economy](../../wiki/Economy) before proposing anything non-trivial. Most core design decisions (anchor game, checkout flow, hosting model, identity provider, game sequencing) are already locked — see [Decisions](../../wiki/Decisions) for what's settled vs. still open. Reopening a "Confirmed" decision needs a genuinely new argument, not just a preference.

## Repo structure

```
README.md              landing page, points to wiki + contributing
LICENSE                GPL-3.0
CONTRIBUTING.md         contribution process (issue-first policy, PR process)
CODE_OF_CONDUCT.md      Contributor Covenant
AGENTS.md               this file
RELEASING.md            version-tagging convention, what a tag publishes (see .github/workflows/release.yml)
vault/                  vault service (Go), SQLite via sqlc+goose, go:embed's the dashboard build
dashboard/              web dashboard (React/Vite SPA)
adapters/
  minecraft/             Minecraft adapter (Fabric mod, Java)
docs/
  superpowers/
    specs/               per-phase/feature implementation-design docs, written before coding starts
    plans/               task-by-task implementation plans generated from an approved spec
.github/
  CODEOWNERS            approval requirements (currently: @nate-griff for everything)
  PULL_REQUEST_TEMPLATE.md
  ISSUE_TEMPLATE/       bug report, feature request, game adapter proposal, design decision
  workflows/             per-area CI (ci-vault.yml, ci-dashboard.yml, ci-minecraft.yml,
                         each path-filtered to only run on changes to its own area) and
                         tagged-release (release.yml)
```

The wiki (Vision, Architecture, Roadmap, Decisions, Games, Economy) is a **separate git repository** (`<repo>.wiki.git`), not part of this tree — it's the canonical design reference (what the product is), not mirrored into repo root.

`docs/superpowers/specs/` and `docs/superpowers/plans/` are a different tier: specs are implementation-design docs for how a specific phase or feature gets built (stack choices, repo layout, issue mapping), one file per phase/feature, dated (`YYYY-MM-DD-<topic>-design.md`). Plans are the task-by-task breakdown generated from an approved spec (`YYYY-MM-DD-<topic>.md`), meant to be followed literally by whoever (human or agent) implements it. Specs were originally attempted as nested wiki pages, but GitHub wiki doesn't support multi-level page paths reliably (breaks on the second directory segment) — so both specs and plans live in-repo instead. Don't move them to the wiki; don't mistake them for Vision/Architecture-level canonical docs.

**Application code exists.** `vault/` (Go vault service), `dashboard/` (React web dashboard), and `adapters/minecraft/` (Fabric mod) all have real code and test suites (`go test ./...`, `npm test`, `./gradlew test`) — don't assume the repo is still empty scaffolding. Check open issues under the current milestone for what's currently being built.

## Current priorities

- Phase 1 (Minecraft: Vault Round-Trip) is substantially built and stabilized: `v0.1.0-beta` is tagged and released, and [PR #19](https://github.com/nate-griff/MMO-CPG/pull/19) is open, pending a live in-game + CI testing pass before merge.
- Open **Milestones** (Phase 0 through Phase 6, one per [Roadmap](../../wiki/Roadmap) phase) show what's active vs. future.
- The [Project board](https://github.com/users/nate-griff/projects/1) shows per-issue status.
- Issues tagged `status:needs-decision` are open design questions — don't build against them until resolved.

## Workflow rules

1. **Design-shaping work first goes through an issue, not straight to a PR.** This means anything touching the `CanonicalItem`/`ImportRule` schema, the checkout/session flow, or adding a new game adapter. Use the "Design decision" or "Game adapter proposal" issue template. The project's hard problem is the semantic translation + governance layer — changes there need discussion before code.
2. **Small, self-contained fixes** can go straight to a PR.
3. **One change per PR.** Keep it scoped and reviewable.
4. Branch off `main`, PR back into `main`. Fill out the PR template, including which Roadmap phase / milestone / Decisions entry it relates to.
5. **Branch protection on `main` requires 1 approval from a code owner** (see `.github/CODEOWNERS`) before merge, review conversations must be resolved, and force-pushes/deletion are blocked. This is enforced by GitHub, not a suggestion — don't attempt to bypass it, self-approve, or ask for an exception. If you're an agent operating with elevated repo permissions, do not use them to skip required review on someone else's behalf.
6. Squash merge is the repo convention (keeps history readable).
7. No enforced coding-standards doc exists. Match whatever conventions are already established in the area you're touching (`vault/`, `dashboard/`, `adapters/minecraft/`) rather than inventing new ones.

## Labels & milestones, quick reference

- `type:feature` / `type:bug` / `type:docs` / `type:chore` / `type:design`
- `area:vault-service` / `area:web-dashboard` / `area:adapter-minecraft` / `area:adapter-stardew` / `area:adapter-rust` / `area:adapter-fallout4` / `area:adapter-proposal` / `area:schema` / `area:infra` / `area:economy`
- `priority:high` / `priority:medium` / `priority:low`
- `status:blocked` / `status:needs-decision`
- Milestones map to Roadmap phases; use them instead of a redundant phase label. Phases 0–6 are the original set, with half-numbered phases (0.5, 5.5, ...) inserted later between them — see [Roadmap](../../wiki/Roadmap) for the current full list.

## Issues vs. Discussions vs. Wiki

- **Issues** — concrete bugs, ready-to-work proposals, and open design questions. PR-reviewed indirectly (they gate what code gets written).
- **[Discussions](../../discussions)** — open-ended conversation, not authoritative and not PR-reviewed: Announcements (maintainer updates), General, Game Recommendations (informal game-adapter pitches before they're issue-ready), Polls, Q&A, Show and tell.
- **[Wiki](../../wiki)** — canonical design docs. Currently editable only by repo collaborators (not PR-reviewed). If you don't have wiki write access, propose changes via an issue rather than expecting to edit it directly.

## Rules specific to automated coding agents

- Don't edit `LICENSE`, `.github/CODEOWNERS`, or branch protection settings — these are governance decisions, not implementation details.
- Don't treat a "Confirmed" entry in [Decisions](../../wiki/Decisions) as up for silent reinterpretation in code. If you think one is wrong, open a "Design decision" issue and explain why — don't just implement it differently and let review catch it.
- Don't duplicate wiki content back into repo root docs. The root README stays a thin pointer by design (see [Decisions](../../wiki/Decisions) #8) — Vision/Architecture/Roadmap/Decisions/Games stay wiki-only. Per-phase implementation-design docs belong in `docs/superpowers/specs/` instead (see above), not the wiki and not scattered elsewhere in-repo.
- Don't invent conventions (commit style, test framework, folder layout) where none exist yet — flag the gap in your PR description instead, or raise it as a `type:design` issue if it's a decision worth making deliberately.
- Contributions are made under this repo's GPL-3.0 license (see [LICENSE](LICENSE) and [CONTRIBUTING.md](CONTRIBUTING.md)).
