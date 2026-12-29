# MMO CPG — Wiki

*(working title — "MMO CPG," a Cross-Platform Game layer, riffing on "MMORPG")*

A mod-based, cross-game item interoperability layer. See the [repo README](https://github.com/nate-griff/MMO-CPG#readme) for the one-paragraph pitch and current status.

This wiki is the canonical home for the project's design. Read in this order:

1. **[Vision](Vision)** — the pitch, the four architectural layers, what's actually unsolved, and explicit non-goals.
2. **[Architecture](Architecture)** — requirements, component diagram, canonical item schema, checkout flow, self-hosting model, and trade-offs made along the way.
3. **[Roadmap](Roadmap)** — phased plan from repo scaffold through a working two-game demo to hardening and expansion.
4. **[Decisions](Decisions)** — what's been decided, what's still open, and what's been deliberately deferred.
5. **[Games](Games)** — candidate games for adapters: control model, session model, item depth, price, legal risk, plus the citizenship-tier framework and where each game stands (implemented, in development, planned, TBD, or excluded).
6. **[Economy](Economy)** — the vault currency, storage capacity, resource shop, and (long-term) auction house.

**Rules and specs in the repository** (marked as drafts, and more detailed than these pages):

- [Item custody and translation rules](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-item-custody-rules-design.md): how items move and how they are stored and translated.
- [Adapter requirements](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-adapter-requirements-design.md): what a new game adapter must do.
- [Stardew Valley adapter design](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-stardew-adapter-design.md): the second game's first version.
- [Cross-game translation notes](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-cross-game-translation-design.md): what comes after coins.

**Using and running it:**

- **[Minecraft Adapter](Minecraft-Adapter)** — the first adapter: installing the mod, linking your account, what each in-game tab does, and its known limitations.
- **[Stardew Adapter](Stardew-Adapter)** — the second adapter, an early test build: installing it, what the Vault tab does, and what has not been tried.
- **[Self-Hosting](Self-Hosting)** — running your own vault: setup, Discord login, exposing it safely, upgrading.
- **[Admin Dashboard](Admin-Dashboard)** — how an operator retunes the item catalog, shop prices, and vault-slot economy.

## Contributing

Have an idea, a bug, or want to propose a new game adapter? Start with [CONTRIBUTING.md](https://github.com/nate-griff/MMO-CPG/blob/main/CONTRIBUTING.md) and [AGENTS.md](https://github.com/nate-griff/MMO-CPG/blob/main/AGENTS.md) in the repo — together they cover repo structure, how to propose changes, the PR process, and review requirements.

Report security problems privately, as [SECURITY.md](https://github.com/nate-griff/MMO-CPG/blob/main/SECURITY.md) describes.

Concrete proposals and bugs belong in [Issues](https://github.com/nate-griff/MMO-CPG/issues). Open-ended conversation belongs in [Discussions](https://github.com/nate-griff/MMO-CPG/discussions), split into:

- 📣 **[Announcements](https://github.com/nate-griff/MMO-CPG/discussions/categories/announcements)** — updates from maintainers
- 💬 **[General](https://github.com/nate-griff/MMO-CPG/discussions/categories/general)** — chat about anything and everything
- 💡 **[Game Recommendations](https://github.com/nate-griff/MMO-CPG/discussions/categories/game-recommendations)** — informal pitches for games to add as adapters, before they're fleshed out enough for a formal "Game adapter proposal" issue
- 🗳️ **[Polls](https://github.com/nate-griff/MMO-CPG/discussions/categories/polls)** — community votes
- 🙏 **[Q&A](https://github.com/nate-griff/MMO-CPG/discussions/categories/q-a)** — ask for help (self-hosting, setup, "how do I…")
- 🙌 **[Show and tell](https://github.com/nate-griff/MMO-CPG/discussions/categories/show-and-tell)** — running your own vault instance, an adapter you built, a working item transfer

## Where this came from

Distilled from an initial brainstorm plus a research pass mapping existing tools to each layer (Ready Player Me/VRM for avatars, OASIS API's provider pattern and OpenSimulator's Hypergrid as the closest real precedent for the vault/permission model, Forge/Fabric/SKSE/tModLoader for per-game modding) and a follow-up interview that locked in: Minecraft as the anchor game, a web-dashboard checkout flow for MVP, self-hostable-but-not-federated vault hosting, and Discord OAuth for identity.
