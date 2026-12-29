# Releasing

This project publishes three artifacts per tagged release: the Minecraft mod's distributable jar and the Stardew Valley mod's zip (as GitHub Release assets), and the vault service's Docker image (to GHCR). All are produced automatically by `.github/workflows/release.yml` when a matching git tag is pushed — there is no manual build/upload step.

## Version scheme

Tags follow semver: `vMAJOR.MINOR.PATCH`, optionally with a pre-release suffix.

| Kind | Tag format | Example |
| --- | --- | --- |
| Full release | `vMAJOR.MINOR.PATCH` | `v1.0.0` |
| Alpha | `vMAJOR.MINOR.PATCH-alpha` | `v0.2.0-alpha` |
| Beta | `vMAJOR.MINOR.PATCH-beta` | `v0.2.0-beta` |
| Release candidate | `vMAJOR.MINOR.PATCH-rc.N` | `v0.2.0-rc.1` |

Release candidates are numbered (`-rc.1`, `-rc.2`, ...) since a version can go through more than one candidate before it ships. Alpha and beta are not numbered.

## Cutting a release

1. **Bump `mod_version` in [`adapters/minecraft/gradle.properties`](adapters/minecraft/gradle.properties)** to the version you're releasing, *without* the `v` prefix and *without* the pre-release suffix — `gradle.properties` only ever holds the bare `MAJOR.MINOR.PATCH`. For example, if you're tagging `v0.2.0-beta`, set `mod_version=0.2.0` (the same value you'd use for `v0.2.0-alpha`, `v0.2.0-rc.1`, or the eventual `v0.2.0`).
2. **Commit that bump.** The release workflow (`.github/workflows/release.yml`) triggers purely on a `v*` tag push (`on: push: tags:`) — it has no branch restriction and checks out whatever commit the tag itself points to, so this commit does **not** need to be on `main` first. In practice: alpha/beta/rc tags are commonly cut directly from a long-running phase branch (see [AGENTS.md's workflow rules](AGENTS.md#workflow-rules) on phases living on one long-running draft PR, e.g. Phase 1's PR #19) while that phase is still being stabilized through live testing — only the eventual plain, no-suffix release should be cut from `main`, after that phase's PR has actually merged. `main` is treated as the release branch: don't merge a phase's PR into it until it's genuinely ready for that final tag.
3. **Write release notes (optional)** in `docs/releases/<tag>.md` and commit them before tagging. The workflow uses that file as the release description; without it, GitHub generates one.
4. **Tag the commit and push the tag** with git (not the Releases page, which would create the release before the workflow can), e.g.:
   ```
   git tag v0.2.0-beta
   git push origin v0.2.0-beta
   ```
   Pushing the tag is what triggers the release workflow — nothing happens on the commit itself, only on `v*` tag pushes.

The workflow's first job checks that `mod_version` matches the version encoded in the tag (suffix stripped) and fails fast if they've drifted — the most common mistake here is tagging without bumping `gradle.properties` first, so double-check step 1 before pushing the tag.

## What gets published

For any tag matching `v*`:

- A **GitHub Release** for the tag, with the mod's distributable jar (`mmo-cpg-minecraft-<version>.jar`, not the `-sources.jar`) attached. Releases for pre-release tags (`-alpha`/`-beta`/`-rc.N`) are marked as a GitHub "prerelease"; plain `vMAJOR.MINOR.PATCH` tags are published as full releases.
- The **Stardew Valley mod** on the same release, as `mmo-cpg-stardew-<version>.zip`. Unzip it into the game's `Mods` folder. It is compiled against the [StardewModders reference assemblies](https://github.com/StardewModders/mod-reference-assemblies) by [`adapters/stardew/package.sh`](adapters/stardew/package.sh), holds no game or SMAPI files, and its manifest takes the tag's version, so `Mod/manifest.json` needs no bump. The adapter is an early test build.
- A **Docker image** for the vault service, pushed to `ghcr.io/nate-griff/mmo-cpg-vault`, tagged with the exact version string from the tag (leading `v` stripped) — e.g. `ghcr.io/nate-griff/mmo-cpg-vault:0.2.0-beta`.

Only a full release (no pre-release suffix) additionally moves the `ghcr.io/nate-griff/mmo-cpg-vault:latest` tag. Alpha, beta, and rc tags publish their version-tagged image but never touch `latest`.

## Iterating on a pre-release during active testing

A phase under live testing (see the [PR workflow](AGENTS.md#workflow-rules) note on long-running phase PRs) usually needs several rounds of fixes before it's ready to leave beta. Two different moves cover that, and they're not interchangeable:

- **Re-cut the same tag** (delete the release, delete the tag, re-tag the same version at the new commit, push) when a round of fixes is small/iterative and you don't need the previous cut to remain independently addressable — e.g. a same-day follow-up after one testing pass. This is destructive to the old release/tag; only do it when nothing depends on the old one still existing.
  ```
  gh release delete v0.2.0-beta --yes
  git push origin --delete v0.2.0-beta
  git tag -d v0.2.0-beta
  git tag v0.2.0-beta <commit>
  git push origin v0.2.0-beta
  ```
- **Cut a new PATCH version instead** (bump `mod_version`, new tag, old release/tag untouched) once a round of fixes is substantial enough that testers should be able to tell the two apart, or you want the old build to stay available for comparison. A batch of bug fixes with no new features is exactly what a PATCH bump is for, even under a pre-1.0 (`0.x`) version — SemVer's "anything may change" carve-out for `0.x` doesn't mean you shouldn't still use PATCH/MINOR meaningfully once the project has settled into treating them that way.

Either way, **verify the release is genuinely fresh before telling anyone to test it — job success alone isn't enough.** After the workflow completes: `gh release view <tag> --json publishedAt,assets` and confirm both a new `publishedAt` timestamp and a new asset digest, not just that the jobs went green (a workflow can succeed against stale/cached inputs). For a change you want extra confidence in, go a level deeper: download the actual release asset and inspect it directly — for the mod jar, `unzip` the relevant `.class` files and run them through `javap -p -c` to confirm the compiled bytecode actually reflects the source change (e.g. a new field, a changed constant value in a static initializer), rather than trusting that "built from the right commit" implies "contains the right code."

## Self-hosting: exposing the admin surface

The vault's `docker-compose.yml` / Docker image runs two independent HTTP listeners: the player-facing surface (`PORT`, default `8080`) and the admin surface (`ADMIN_PORT`, default `8081`). The admin surface is a genuinely separate origin, with its own static SPA build and its own Discord OAuth login — not a view inside the player-facing SPA, and not reachable cross-origin from it (see `docs/superpowers/specs/2026-08-18-admin-subdomain-design.md` for the full rationale). By default it's unreachable from anywhere but `localhost`, and getting it working outside that requires all three of the following:

1. **Set `ADMIN_BASE_URL`** to the admin surface's own public origin, e.g. `https://mmo-cpg-admin.example.com` — a sibling hostname to `BASE_URL`, not a path or port suffix on it. This is required at startup (the vault fails to boot without it, the same as `BASE_URL`) because it's baked into the admin OAuth redirect URI at construction time; there's no default since guessing wrong here just produces a redirect URI mismatch that Discord will reject.
2. **Register a second Discord OAuth redirect URI** on the *same* Discord application/client ID already used for the player-facing login: `<ADMIN_BASE_URL>/auth/discord/callback` (e.g. `https://mmo-cpg-admin.example.com/auth/discord/callback`), in the [Discord developer portal](https://discord.com/developers/applications) under that app's OAuth2 settings. This is a one-time manual step per deployment — Discord requires every redirect URI an app will ever use to be pre-registered, and the admin surface's callback URL is a new one even though it shares the player surface's client ID/secret.
3. **Point a reverse proxy at `ADMIN_PORT`** for the admin hostname, terminating TLS there the same way it does for the player-facing hostname (the vault itself never speaks TLS on either listener — see `main.go`'s h2c comment).

Skip any one of these three and the admin surface simply stays unreachable outside `localhost` — that's the intended behavior for an operator who doesn't want an admin surface exposed at all, not a bug to work around. There's no partial/degraded state: either all three are done and the admin surface works end to end, or none of them are and it's fully private.

## Self-hosting: behind a reverse proxy or tunnel

By default the player port is published on every interface and the vault reads no proxy headers, which suits players connecting to it directly. Behind a reverse proxy or a tunnel (for example Cloudflare Tunnel), two optional settings in `.env` change that. Remove them to go back.

| Setting | Default | Behind a proxy or tunnel on the same machine |
|---|---|---|
| `PLAYER_PUBLISH` (Docker Compose only) | `8080` | `127.0.0.1:8080` |
| `CLIENT_IP_HEADER` | unset | `CF-Connecting-IP` (Cloudflare), or the header your proxy sets, such as `X-Real-IP` |

- **Set them together.** `CLIENT_IP_HEADER` is only safe when nothing can reach the vault except through the proxy, because a direct caller can send any address and avoid the rate limit on device linking. Without Docker, use a firewall to get the same effect.
- **Docker's published ports bypass `ufw`.** A `ufw` rule on the Docker host does not block the player port ([Docker's notes](https://docs.docker.com/engine/network/packet-filtering-firewalls/)). If the proxy is on another machine, publish the port only on a private or VPN address the proxy reaches (for example `PLAYER_PUBLISH=10.0.0.5:8080`), and filter it with a firewall outside this host or with rules in Docker's `DOCKER-USER` chain.
- **The header must be one your proxy sets itself.** A proxy that only passes on what the client sent gives no protection. For a list such as `X-Forwarded-For`, the vault reads the last entry, so it expects one proxy in front of it. With more than one, pick a header that holds the player's own address.
- **A proxy in another container** reaches the vault over the Compose network, not through the published port.
- **Cloudflare:** point the tunnel at `http://localhost:8080`, set `BASE_URL` to the public `https://` address, and register `<BASE_URL>/auth/discord/callback` with Discord. Leave Bot Fight Mode off for that hostname, since it can challenge the game mod's requests.
- **Admin surface:** Compose already publishes it on this machine only. To expose it, see the section above.

## Self-hosting: a Minecraft server

The released jar is for players and for dedicated servers alike. How to register a server with the vault and set it up is in [docs/minecraft-server.md](docs/minecraft-server.md).

## Upgrade notes

### Upgrading past v0.2.1: update the vault

Migration `00015` adds the vault's list of unblocked Stardew Valley mods. The v0.2.1 Minecraft mod keeps working with the new vault. A newer Stardew mod works with an older vault, but refuses every listed mod.

### Upgrading past v0.2.0: crop prices change

Migration `00014` reprices the shared and Stardew Valley crops by how long they take to grow ([method and prices](docs/economy/crop-pricing.md)). A crop you have edited, added or removed in any game keeps its old prices in every game. Only the vault needs updating.

### Upgrading past v0.1.2: update the vault first, then servers and players

- **Order.** A server with the new mod needs a vault with the `/api/server` routes. With an older vault, players cannot link and nothing is moved. Older mods keep working with the new vault.
- **Shop saves check prices across games.** If you changed the price of potatoes, beetroot, carrots, wheat or pumpkins, saving the Minecraft shop may be refused until you change that crop's Stardew Valley price too.
- **Links now belong to one game.** Existing links become Minecraft links, so nobody has to link again.
- **Players need the new mod to use the server's vault.** An older mod does not know that the server can do the work, and still needs operator rights there.
- **Put the jar on a server only when you mean to.** Older versions of the mod were ignored by a dedicated server. This one is loaded, and without `config/mmocpg/server.json` it does nothing.
- **Stacks may take more slots.** The vault now records who vouched for an item, and stacks join only with the same answer. Items a server imports do not join those a player's own mod imported, or those bought in the shop.

### Upgrading past v0.1.2-rc.2: update the vault before the mod

The new mod previews an import and claims a checkout session in the vault before it moves any item. A vault without those endpoints does not confirm either one, so the new mod imports and gives nothing until the vault is updated. Older mods keep working against the new vault, but they do not take part in the claim lock, so two game windows on an old mod can still give the same items. Update every Minecraft install that uses the vault, not only one.

The vault matters the other way round too: an item whose claim was never seen to arrive is Locked only by a vault that knows the `unconfirmed` report. An older vault returns it to the owner's vault, where it can duplicate. An administrator settles Locked items under **Locked items** on the admin site. On start the vault applies migrations `00007` and `00008`; `00008` lowers the firework rocket's sell price from 44 to 31 if it is still at the shipped default.

### v0.1.2-rc.2: vault fails to start with a `CHECK constraint failed` error

Migration `00005_shop_price_guards_and_economy_expansion.sql` (shipped in `v0.1.2-rc.2`) adds non-negativity constraints to `shop_listings` by rebuilding the table, and that rebuild aborts — rolling back cleanly, leaving the database at version 4 — if any existing row already violates them. If the vault won't start after upgrading and the log shows something like `CHECK constraint failed: sell_price >= 0` (or `buy_price >= 0`), a pre-existing `shop_listings` row has a negative price. A negative price could only have been saved through the admin panel before `v0.1.2-rc.2`, which is when the admin shop-replace endpoint started rejecting negative prices — so it's a narrow window, but possible for a deployment that ran `v0.1.2-beta` or `v0.1.2-rc.1`.

To fix it, find the offending row(s) directly in the SQLite database file (with the vault stopped):

```sql
SELECT * FROM shop_listings WHERE sell_price < 0 OR buy_price < 0;
```

Correct the row — via the admin panel's shop editor once the vault is back up on the old version, or with a direct `UPDATE shop_listings SET sell_price = <non-negative>, buy_price = <non-negative, greater than sell_price> WHERE id = '<id>'` against the database file — then start the vault again. The migration is fully transactional, so retrying after the fix picks up cleanly from version 4 with no partial state to clean up.

### Upgrading past v0.1.2-rc.2: the 11 original shop items are repriced to the tuned economy values

Migration `00006_reprice_original_seed_items.sql` (the next release after `v0.1.2-rc.2`) reprices the 11 items seeded by the original Phase 1 catalog (Cobblestone, OakLog, Coal, CopperIngot, Redstone, LapisLazuli, IronIngot, GoldIngot, Emerald, Diamond, NetheriteScrap) to their rows in `docs/economy/initial-economy-table.csv` (#117), so they sit on the same price scale as the 150 items `v0.1.2-rc.2` added — e.g. Diamond goes from 25 / 50 to 2200 / 11000 (sell / buy). It also re-derives their catalog `base_tier` with the same `clamp(floor(2 * ln(sell_price)), 1, 10)` formula the 150 new items use (e.g. Diamond from 6 to 10).

The migration only touches rows that are still at their original shipped defaults. A shop listing an admin has already retuned in the shop editor, or a tier already changed in the catalog editor, is left exactly as it was set; the other rows are still updated. Only newly created rows get the new tiers: items already in a player's vault keep the tier they were minted with. Importing stacks onto an existing vault row only when the tiers match, so newly imported Coal (for example) lands in its own stack next to a player's pre-upgrade Coal — an already-populated vault can use up to one extra slot per item type until the older stack is used up. (Shop purchases merge into an existing shop-bought row regardless of tier, so they keep that row's tier.) A fresh install is unaffected.
