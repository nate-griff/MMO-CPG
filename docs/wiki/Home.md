# MMO CPG — Wiki

*(Working title: a Cross-Platform Game layer, riffing on "MMORPG".)*

A mod-based, cross-game item interoperability layer. The [repo README](https://github.com/nate-griff/MMO-CPG#readme) has the pitch and current status.

**Play and run it**

- [Minecraft Adapter](Minecraft-Adapter): install the mod, link your account, use the vault screen.
- [Stardew Adapter](Stardew-Adapter): the second mod, an early test build.
- [Self-Hosting](Self-Hosting): run your own vault, on Cloudflare or in Docker.
- [Admin Dashboard](Admin-Dashboard): approve and manage players, tune prices and items, recover Locked items, add game servers, back up the vault.

**Design**

- [Vision](Vision): the idea, its layers and non-goals.
- [Architecture](Architecture): requirements, data model, checkout flow and API.
- [Economy](Economy): coins, vault slots and the resource shop.
- [Games](Games): candidate games and citizenship tiers.
- [Roadmap](Roadmap): phases and where each one stands.
- [Decisions](Decisions): what is settled and what is open.

**Rules and specs in the repository** (more detailed than these pages; some are drafts)

- [Item custody and translation rules](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-item-custody-rules-design.md)
- [Adapter requirements](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-adapter-requirements-design.md) and [conformance checks](https://github.com/nate-griff/MMO-CPG/blob/main/docs/adapter-conformance.md)
- [Stardew Valley adapter design](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-stardew-adapter-design.md)
- [Cross-game translation notes](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-cross-game-translation-design.md)

## Contributing

[CONTRIBUTING.md](https://github.com/nate-griff/MMO-CPG/blob/main/CONTRIBUTING.md) and [AGENTS.md](https://github.com/nate-griff/MMO-CPG/blob/main/AGENTS.md) cover the repo layout and PR process. Report security problems privately, as [SECURITY.md](https://github.com/nate-griff/MMO-CPG/blob/main/SECURITY.md) describes.

Concrete proposals and bugs go in [Issues](https://github.com/nate-griff/MMO-CPG/issues). Open-ended conversation, including game suggestions, goes in [Discussions](https://github.com/nate-griff/MMO-CPG/discussions).
