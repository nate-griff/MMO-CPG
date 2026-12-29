# Contributing to MMO CPG

Thanks for your interest in contributing. This project is a protocol plus a set of community-maintained game adapters, so outside contribution is the point, not an afterthought — this doc explains how to get involved productively.

## Before you start

Read the [wiki](../../wiki) first, especially **Vision**, **Architecture**, and **Roadmap**. Game sequencing and most core design decisions (anchor game, checkout flow, hosting model, identity provider) are already locked — see **Decisions** for what's settled vs. still open. Proposals that revisit a locked decision need a strong, new argument to be worth reopening.

## Ways to contribute

- **Code** — an adapter for a locked-in game (see the Roadmap for the current phase), vault service work, or the web dashboard.
- **New game proposals** — use the "Game adapter proposal" issue template. Evaluate the game against the same criteria as the existing candidate list (mod/server control model, session model, item/inventory depth, price, legal risk) — see the **Games** wiki page for the format.
- **Design/decision input** — open a "Design decision" issue for anything in Decisions marked as open, or for a new open question you've found.
- **Docs** — the wiki is the canonical reference; propose edits by opening an issue describing the change (wiki pages themselves aren't PR-reviewed, so significant changes should be discussed first).
- **Bug reports** once code exists — use the "Bug report" template.
- **Cutting a release** — see [RELEASING.md](RELEASING.md) for the version-tagging convention and what tagging a release publishes.

## Proposing a change

1. **Design-shaping work** (new adapters, schema changes, anything touching the checkout/vault flow): open an issue first and get alignment before writing code. This project's hard problem is the semantic translation + governance layer — changes there need discussion, not just a diff.
2. **Small, self-contained fixes**: a PR without a prior issue is fine.
3. Reference the relevant Roadmap phase and/or Decisions entry in your issue or PR description.

## Pull request process

1. Fork the repo and branch off `main`.
2. Keep PRs scoped to one change — easier to review, easier to revert if something's wrong.
3. Open the PR against `main`. Fill out the PR template.
4. At least one approval from a code owner (see `.github/CODEOWNERS`) is required before merge. Review from someone other than the author is required for all external contributions.
5. Resolve review conversations before merge; keep the branch up to date if `main` moves under you.
6. Squash merge is used to keep history readable.

## Coding standards

No formal style guide exists. The vault service (TypeScript, on Cloudflare Workers), web dashboard (React), Minecraft adapter (Java/Fabric) and Stardew Valley adapter (C#/SMAPI) each have their own test suite (`npm test`, `npm test`, `./gradlew test`, `dotnet test`) — match the conventions already established in whatever area you're touching rather than inventing new ones.

## Communication

- **Issues** — bugs, concrete proposed changes, tracked work.
- **Discussions** — open-ended design conversation, questions, ideas that aren't yet a concrete proposal.

## Code of Conduct

This project follows the [Code of Conduct](CODE_OF_CONDUCT.md). Participation implies agreement to it.

## License of contributions

By contributing, you agree that your contribution is licensed under the same license as the part of the project it changes (see the License section of the README).
