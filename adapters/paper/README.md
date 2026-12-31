# MMO CPG for Paper

A Paper plugin that offers the vault on one server to players with the
[client mod](../minecraft) and without it. It adds no blocks or items.

- **With the mod:** press V or type `/vault`. The plugin speaks the same messages as the
  Fabric server mod, so the mod's screen works as it is.
- **Without it:** `/vault` (or `/mmocpg`) opens chest screens with the balance, the shop,
  sending or selling items, checking out and claiming.

It needs Paper 26.4.1 (still in beta when this was written) and Java 25. It replaces the
Fabric server mod; a server runs one or the other.

**Switching a world from the Fabric server mod:** first let every waiting send or sale
finish on the Fabric server, with the vault reachable. Players with one join, and press
**Check again** if the screen offers it. The plugin cannot read the entries the mod keeps in
player data, so one still waiting at the switch would be lost.

## Set up

1. Put `mmo-cpg-paper-<version>.jar` in the server's `plugins` folder.
2. Add a game server on your vault's admin page and copy its secret.
3. Write `plugins/mmocpg/server.json`, then start the server:

   ```json
   { "vaultUrl": "https://vault.example.com", "secret": "<the secret>" }
   ```

   The file takes the same settings as the Fabric server mod's
   ([server guide](../../docs/minecraft-server.md)): `allowOfflineMode` for a server
   behind a proxy that forwards real identities, and `dashboardUrl` if players enter
   link codes somewhere other than `vaultUrl`.

## Linking

A player without the mod runs `/vault link` (or presses **Link your vault**), and enters
the code on the vault's site while signed in. A player with the mod uses its Link button.

## What the chest screens leave out

- Armor and the off hand cannot be chosen; move the item into the inventory first.
- The shop buys and sells 1 (click) or 64 (shift click) at a time.

As with the mod, a stack is only taken if the vault can keep everything on it: its wear and
vanilla enchantments. Anything else, such as a custom name or another plugin's data, stays
with the player.

## Build and test

```sh
../minecraft/gradlew -p . build
```

The server logic is compiled from `../minecraft/src/main/java` (see `build.gradle`).
`net/Payloads.java` here is the Paper copy of the mod's message format; a change to one
has to be made in the other. CI plays the mod's server test and the chest screens against
a real Paper server (`.github/workflows/ci-paper.yml`).
