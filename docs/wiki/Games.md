# MMO CPG — Candidate Games

A singleplayer world is a valid adapter target ([Decisions](Decisions) #5), so almost every moddable game with an inventory is a "when", not an "if". Games are compared on control of mods, session model, item depth and price.

The control that matters most is whether mods are **files you place yourself**. Steam Workshop or CurseForge dependence is workable but less yours; publisher-locked platforms are the one thing to avoid.

## Citizenship tiers

How deeply an adapter joins the [Economy](Economy):

| Tier | Items | Selling | In-game vault screen |
|---|---|---|---|
| **First** | Common items fully categorized and maintained | Curated, balanced resource shop | Yes, stable |
| **Second** | At least the common items transfer | A decent way to sell or trade value | Yes, may be rough |
| **Third** | No transfer needed | At least currency conversion | Not needed; web dashboard is enough |

A tier is earned by passing the checks in the [adapter requirements](https://github.com/nate-griff/MMO-CPG/blob/main/docs/superpowers/specs/2026-12-28-adapter-requirements-design.md). Third class can't be earned until the vault has currency conversion. No game has been graded yet.

## Built or in development

| Game | Roadmap | Mods | Status |
|---|---|---|---|
| **[Minecraft](Minecraft-Adapter)** | Phase 1, 1.5 | Forge/Fabric | Released: import, checkout, shop, server mode. Targets first class |
| **[Stardew Valley](Stardew-Adapter)** | Phase 2 | SMAPI | Early test build: sells and buys crops, forage, fish, animal goods, ores, gems and building goods. Targets first class; the first version stores no items, so it may not yet count as second |

## Planned

| Game | Roadmap | Mods | Sessions | Why this slot |
|---|---|---|---|---|
| Terraria | Phase 3 | TShock | Server | Close to Minecraft in theme. Starts once Stardew Valley works well |
| Rust | Phase 5 | Oxide/uMod or Carbon | Server only | A persistent PvP server, very different item pool |
| Subnautica | Phase 6 | BepInEx | Single only | A shop first; coins must move without copying items on reload |
| Fallout 4 | Phase 7 | Nexus, F4SE, Creation Kit | Singleplayer | Very deep item system; newer and more stable than New Vegas |
| Dune: Awakening | Phase 8 | Modloaders started without BattlEye | Single player and self-hosted only | Only where items can be added and removed safely |

Order and reasons: [Decisions](Decisions) #6. Stardew and Fallout 4 run in the player's own game, so their vault has to trust what they report.

## Not scheduled

Prices are approximate, from July 2026.

| Game | Mods | Sessions | Item depth | Price | Notes |
|---|---|---|---|---|---|
| 7 Days to Die | Manual files | Single or server | Deep | ~$45 | |
| Don't Starve Together | Folder mods | Multiplayer-first, can solo-host | Moderate | ~$15 | |
| Valheim | BepInEx | Single or server | Deep | ~$20 | |
| Skyrim SE | Nexus, SKSE | Single | Very deep | ~$40 | Deepest mod ecosystem |
| Grim Dawn | Official editors | Single or LAN | Very deep | ~$10–20 | Loot already looks like our item schema |
| Baldur's Gate 3 | Official toolkit | Single or co-op | Very deep | ~$45–60 | Great fit; the toolkit is a big lift |
| Fallout: New Vegas | GECK, NVSE | Single | Very deep | ~$10 | Needs stability patching |
| RimWorld | Workshop or manual | Single | Deep | ~$35 | |
| Vintage Story | C# API | Single or server | Deep | ~$20 | Closest to Minecraft in philosophy |
| Cyberpunk 2077 | REDmod (official) | Single | Deep | Varies | |
| Project Zomboid | Workshop or Lua folders | Single or server | Very deep | ~$15 | |
| Palworld | PAK, UE4SS | Single or server | Deep | ~$30 | Server-side mods currently need Windows |
| ARK: Survival Ascended | CurseForge | Single or server | Very deep | ~$45 | Young platform |
| Conan Exiles | Steam Workshop | Single or server | Deep | ~$40 | Most Workshop-locked |
| Eco | C# ModKit | Server-first, has sandbox | Deep | ~$20–30 | Already has an in-game economy; a useful reference |

## Not implementing

| Game | Why |
|---|---|
| RuneScape | No offline or self-hostable client, and Jagex acts against private servers |
| GTA V | The publisher controls which mod platforms may exist and does not allow outside content |
