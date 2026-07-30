# MMO CPG — Planning Docs

Working-title project: a mod-based, cross-game item (and eventually avatar/currency) interoperability layer. Read in this order:

1. **[VISION.md](VISION.md)** — the pitch, the four architectural layers, what's actually unsolved, and explicit non-goals.
2. **[ARCHITECTURE.md](ARCHITECTURE.md)** — requirements, component diagram, canonical item schema, checkout flow, self-hosting model, and trade-offs made along the way.
3. **[ROADMAP.md](ROADMAP.md)** — phased plan from repo scaffold through a working two-game demo to open-sourcing and expansion.
4. **[DECISIONS.md](DECISIONS.md)** — what's been decided, what's still open, and what's been deliberately deferred.
5. **[GAMES.md](GAMES.md)** — candidate games for the second adapter, compared by mod/server control model, dedicated server maturity, item depth, price, and legal risk.

## Where this came from

Distilled from an initial brainstorm plus a research pass mapping existing tools to each layer (Ready Player Me/VRM for avatars, OASIS API's provider pattern and OpenSimulator's Hypergrid as the closest real precedent for the vault/permission model, Forge/Fabric/SKSE/tModLoader for per-game modding) and a follow-up interview that locked in: Minecraft as the anchor game, a web-dashboard checkout flow for MVP, self-hostable-but-not-federated vault hosting, and Discord OAuth for identity.

## Next concrete step

Check your Steam library against the game-B shortlist in DECISIONS.md (Valheim / Terraria / Project Zomboid), then move into Phase 0 of ROADMAP.md — likely in Claude Code, per your plan.
