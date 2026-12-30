# MMO CPG

*(working title — "MMO CPG," a Cross-Platform Game layer, riffing on "MMORPG")*

A mod-based, cross-game item interoperability layer. Your Minecraft diamonds, your Fallout caps, your Skyrim loot — none of it currently means anything outside the game it was earned in. MMO CPG lets a player's items move between participating games, translated into whatever form makes sense in the destination game, so you can choose which grind you do and carry the payoff everywhere else.

It's not a new game and not a single studio's product — it's a protocol plus a set of community-maintained mods, so no original developer's cooperation is required.

## Status

**Phase 1 (Minecraft: vault round-trip) is built and on `main`**, with `v0.1.2` as its first full release. The latest is `v0.4.1`, on the [Releases page](../../releases). See the [Roadmap](../../wiki/Roadmap) for the phased build-out.

**Supported Minecraft versions:** a release's mod jar works with one Minecraft minor version. `v0.4.1` is for 26.2. From `v0.4.2` it is 26.4, built and tested on 26.4.1.

The vault runs on Cloudflare Workers. To run your own there, or to develop it, see [vault-worker/README.md](vault-worker/README.md). To run it in Docker without Cloudflare, see [vault-worker/selfhost/README.md](vault-worker/selfhost/README.md).

Running a Minecraft server? The same mod works there too, so that players need no operator rights: [server setup](docs/minecraft-server.md) (Phase 1.5, from `v0.2.0`; not yet tried with real accounts).

**Check a download:** releases after `v0.4.1` come with a checksum and a signed record of the build. [How to check them](RELEASING.md) before you install a mod.

## Learn more — start with the wiki

The full design lives on the [wiki](../../wiki):

1. **[Vision](../../wiki/Vision)** — the pitch, the four architectural layers, what's actually unsolved, and non-goals.
2. **[Architecture](../../wiki/Architecture)** — requirements, component diagram, canonical item schema, checkout flow, self-hosting model.
3. **[Roadmap](../../wiki/Roadmap)** — phased plan from repo scaffold through a working two-game demo to open-sourcing and expansion.
4. **[Decisions](../../wiki/Decisions)** — what's been decided, what's still open, what's been deliberately deferred.
5. **[Games](../../wiki/Games)** — candidate games for future adapters, compared by mod/server control model, item depth, price, and legal risk, plus the citizenship-tier framework.
6. **[Economy](../../wiki/Economy)** — vault currency, storage capacity, resource shop, and (long-term) auction house.

## Contributing

Start with [CONTRIBUTING.md](CONTRIBUTING.md) (how to propose changes, PR process, review requirements) and [AGENTS.md](AGENTS.md) (repo structure and workflow rules, for humans and coding agents alike).

Concrete proposals and bugs go in [Issues](../../issues). Open-ended conversation goes in [Discussions](../../discussions) — Announcements, General, Game Recommendations, Polls, Q&A, and Show and tell.

## Disclaimer

**NOT AN OFFICIAL MINECRAFT PRODUCT. NOT APPROVED BY OR ASSOCIATED WITH MOJANG OR MICROSOFT.**

Vault coins are an in-project score with no monetary value. They cannot be bought, sold or cashed out.

## License

The vault service and web dashboard are licensed under [GPL-3.0](LICENSE). The adapters are licensed under LGPL-3.0 ([Minecraft](adapters/minecraft/LICENSE), [Stardew Valley](adapters/stardew/LICENSE)).
