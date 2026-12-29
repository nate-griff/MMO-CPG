# Self-Hosting

Running your own vault: what you need, the one `.env` file that configures it, how to put it on the internet safely, how to turn on the admin dashboard, and how to upgrade. The model behind this — one instance per community, no federation — is on [Architecture](Architecture#5-hosting--self-hosting-model).

## What you need

- **Docker** with Compose.
- **A Discord application**, for login — the vault has no accounts of its own. Create one in the [Discord developer portal](https://discord.com/developers/applications); you'll need its **Client ID** and **Client Secret** (OAuth2 section).
- **A public address with TLS**, but only if anyone other than you will use it. The vault serves plain HTTP; a public instance puts a reverse proxy in front to terminate TLS (see [Putting it on the internet](#putting-it-on-the-internet)). For a purely local install, `http://localhost:8080` is fine.

## Quick start

1. Clone the repo and copy the example config:

   ```
   git clone https://github.com/nate-griff/MMO-CPG.git
   cd MMO-CPG
   cp .env.example .env
   ```

2. Fill in `.env`. Four values are required — the vault refuses to start without them and tells you which are missing:

   | Variable | What it is |
   |---|---|
   | `DISCORD_CLIENT_ID` | From your Discord application. |
   | `DISCORD_CLIENT_SECRET` | From your Discord application. Keep it secret. |
   | `BASE_URL` | The public address players use to reach the vault, exactly as they type it — e.g. `http://localhost:8080` locally, `https://vault.example.com` in production. It's baked into the Discord login's redirect address, so it has to match what you register in step 3. |
   | `ADMIN_BASE_URL` | The admin dashboard's own address, e.g. `http://localhost:8081`. **Required even if you never use the admin dashboard**, because it's baked into that login's redirect address at startup. |

   Optional: `PORT` (default `8080`), `ADMIN_PORT` (default `8081`), `DB_PATH` (default `vault.db`, which is `/data/vault.db` inside the container), `ADMIN_DISCORD_IDS` (see [below](#exposing-the-admin-surface)), and the two [proxy settings](#putting-it-on-the-internet).

3. **Register the login address with Discord.** In your Discord application's OAuth2 settings, add this exact redirect: `<BASE_URL>/auth/discord/callback` (for example `http://localhost:8080/auth/discord/callback`). Discord rejects any redirect that isn't pre-registered, and a mismatch shows up as a "redirect_uri" error on login.

4. Start it:

   ```
   docker compose up --build -d
   ```

5. Open your `BASE_URL`, log in with Discord, and you should see your (empty) vault. `GET /healthz` answers `200` when the vault is up.

Your data lives in a Docker volume (`vault-data`, mounted at `/data`) that survives restarts and rebuilds. Everything — items, wallets, sessions, the catalog and shop — is in one SQLite file, so a backup is a copy of that file. Stop the vault first: it runs SQLite in WAL mode, so a copy taken while it's running can miss recent writes, and you should copy `vault.db` together with any `vault.db-wal` / `vault.db-shm` beside it.

## Connecting the Minecraft mod

Players install the mod from the [Releases page](https://github.com/nate-griff/MMO-CPG/releases) (see [Minecraft Adapter](Minecraft-Adapter)) and point it at your vault with the **Vault Settings** button on the Minecraft title screen. Use your `BASE_URL`; for anything on the internet that means an `https://` address.

Since `v0.2.0`, the same jar can also go on a dedicated Fabric server, so that players need no operator rights. Add the server under **Game servers** on the [Admin Dashboard](Admin-Dashboard#game-servers) and follow the [server setup](https://github.com/nate-griff/MMO-CPG/blob/main/docs/minecraft-server.md).

## Connecting the Stardew mod

Players install the early test build from the [Releases page](https://github.com/nate-griff/MMO-CPG/releases) and put your vault's address in its `config.json` ([Stardew Adapter](Stardew-Adapter#installing)). It works in singleplayer only.

## Putting it on the internet

The vault never speaks TLS itself. Put a reverse proxy (Caddy, nginx, a Cloudflare Tunnel, …) in front of it that terminates HTTPS and forwards to the vault's `PORT`. Two things to know:

- Set `BASE_URL` to the **public HTTPS address**, and register `<BASE_URL>/auth/discord/callback` with Discord.
- The mod talks HTTP/2 to `https://` addresses and HTTP/1.1 to `http://` ones. HTTP/2 is negotiated between the mod and *your proxy*; the proxy can speak plain HTTP/1.1 to the vault. The vault doesn't need to see HTTP/2 at all.

Since `v0.2.0`, browser writes from any address other than `BASE_URL` or `ADMIN_BASE_URL` (or the `Host` the vault receives) are refused with `403`. If your proxy rewrites `Host`, set those two to the addresses you actually use.

Behind a proxy or tunnel on the same machine, two optional settings help. Set them together:

- `PLAYER_PUBLISH=127.0.0.1:8080` (Docker Compose only) keeps the player port off the network, so the proxy is the only way in.
- `CLIENT_IP_HEADER` names the header your proxy puts the player's address in, such as `CF-Connecting-IP` for Cloudflare. It is only safe when nothing can reach the vault except through the proxy.

With the proxy on another machine, use a firewall instead, and note that [ports published by Docker bypass ufw](https://docs.docker.com/engine/network/packet-filtering-firewalls/). The details are in [RELEASING.md](https://github.com/nate-griff/MMO-CPG/blob/main/RELEASING.md#self-hosting-behind-a-reverse-proxy-or-tunnel). Neither setting has been tried with a real tunnel yet.

By default only port `8080` is published to the network. The admin port is published on the host's loopback interface only (`127.0.0.1:8081`).

Before running a public server, read [#120](https://github.com/nate-griff/MMO-CPG/issues/120): questions about Mojang's usage terms are still open.

## Exposing the admin surface

The [admin dashboard](Admin-Dashboard) is **off by default and unreachable from outside the host** — that's the intended state for most instances, not a bug. To reach it from elsewhere you need *all three* of these, and skipping any one leaves it private:

1. **Set `ADMIN_BASE_URL`** to the admin surface's own public origin — a *sibling hostname* of `BASE_URL`, such as `https://vault-admin.example.com`, not a path or a port on it. (A separate hostname is what keeps a player's session from ever being valid there.)
2. **Register a second Discord redirect** on the *same* Discord application: `<ADMIN_BASE_URL>/auth/discord/callback`. This is a one-time manual step per deployment.
3. **Point a reverse proxy at `ADMIN_PORT`** for that hostname, terminating TLS the same way as for the player side. Note that the shipped `docker-compose.yml` publishes the admin port on loopback only; a proxy on the same host reaches it there, while a proxy on another machine means editing the port mapping.

Then add your Discord user ID to `ADMIN_DISCORD_IDS` and restart. See [Admin Dashboard](Admin-Dashboard#getting-in).

## Upgrading

1. **Back up first** (stop the vault and copy the data volume, as above).
2. Get the new version — `git fetch` and check out the release tag — and rebuild: `docker compose up --build -d`.
3. Database changes apply **automatically at startup**, each exactly once. Migrations are tracked by number, not content, so a change to something an earlier release already shipped arrives as a *new* migration rather than an edit to the old one — an edited old migration would never run on a database that has already applied it.
4. To roll back, restore your backup and run the previous version. Don't count on reversing migrations in place.

Published images are also available at `ghcr.io/nate-griff/mmo-cpg-vault:<version>` for every tagged release; the `latest` tag only moves on full releases, never on alpha, beta, or release-candidate tags. The default `docker-compose.yml` builds from source rather than pulling the image.

### Upgrade notes

**Upgrading from `v0.2.1` to `v0.3.0`:** back up, then update the vault. The migration applies on start and keeps your items, coins and links. Update the Minecraft jar on your server and for your players when you like: the `v0.2.1` jar works with this vault. The new screens need the `v0.3.0` vault to show pictures of items waiting in the vault, and on a server, the `v0.3.0` jar there too. Coming from `v0.2.0` or earlier, follow the paragraphs below as well, using the `v0.3.0` files.

**Upgrading from `v0.2.0` to `v0.2.1`:** back up, then update the vault. Updating the mod is optional. Migration `00014` reprices crops by how long they take to grow ([Economy](Economy#stardew-valleys-default-table)); a crop you have edited, added or removed in any game keeps its old prices in every game. Coming from `v0.1.2`, follow the next paragraph with the `v0.2.1` files.

**Upgrading to `v0.2.0`: update the vault first, then servers and players.** At startup the vault applies migrations `00009` to `00013`. Older mods keep working against the new vault, and existing links become Minecraft links, so nobody has to link again. Players need the new mod to use a server's vault, and a server with the new mod needs the new vault. Stacks may take more slots, because items vouched for by different callers no longer join. A dedicated server now loads the mod's jar, so it needs Fabric API there too. If you changed the shop price of potatoes, beetroot, carrots, wheat or pumpkins, saving the Minecraft shop may now be refused because of the new Stardew Valley prices: pick Stardew Valley on the admin page, change that crop there, and save the Minecraft shop again. See [RELEASING.md](https://github.com/nate-griff/MMO-CPG/blob/main/RELEASING.md#upgrade-notes).

**Upgrading past `v0.1.2-rc.2`: update the vault before the mod**, and update every Minecraft install that uses it. At startup the newer vault applies migrations `00007` and `00008`; `00008` lowers the firework rocket's sell price from 44 to 31 if it is still at the shipped default. Existing game links carry over; one unused for 90 days has to be made again (on an older mod, delete `config/mmocpg/adapter-token.json` first, or update).

**Going to `v0.1.2-rc.2` or later: the vault fails to start with `CHECK constraint failed`.** Migration `00005` adds non-negativity constraints to the shop table by rebuilding it, and the rebuild aborts — rolling back cleanly and leaving the database untouched — if any existing row already violates them. If the vault won't start and its log shows something like `CHECK constraint failed: sell_price >= 0` (or `buy_price >= 0`), a shop listing has a negative price. That could only have been saved through the admin panel before `v0.1.2-rc.2`, which is when it started rejecting negative prices, so it's a narrow window — but possible on an instance that ran `v0.1.2-beta` or `v0.1.2-rc.1`. Stop the vault and find the offending row(s) in the database file:

```sql
SELECT * FROM shop_listings WHERE sell_price < 0 OR buy_price < 0;
```

Correct them — for example `UPDATE shop_listings SET sell_price = <non-negative>, buy_price = <higher than sell_price> WHERE id = '<id>';` — then start the vault again. Nothing is half-applied, so it picks up cleanly.

**Upgrading past `v0.1.2-rc.2`: the original eleven shop items are repriced.** The very first catalog (cobblestone, oak log, coal, copper/iron/gold ingots, redstone, lapis, emerald, diamond, netherite scrap) shipped with placeholder prices that didn't match the rest of the default table. Migration `00006` moves those eleven rows to the tuned table's prices and tiers — but only rows still at their original defaults. Anything you've retuned in the admin dashboard is left exactly as you set it.

One side effect on a vault that already has players' items in it: those items keep the tier they were created with, and an import only stacks onto an existing row with the *same* tier, so newly imported coal (for example) sits in its own stack beside a player's older coal. That can cost an already-populated vault up to one extra slot per affected item type until the older stack is used up. Shop purchases still merge into the existing row. A fresh install is unaffected.

## Troubleshooting

- **`missing required environment variables: …`** at startup — the named variables are unset in `.env`. `ADMIN_BASE_URL` is the one people forget.
- **Discord shows a `redirect_uri` error on login** — the address you registered doesn't exactly match `<BASE_URL>/auth/discord/callback` (scheme, host, and port all count), or `BASE_URL` in `.env` doesn't match how you're actually reaching the site.
- **The admin address doesn't load, or says "You don't have admin access"** — either the admin surface isn't exposed (see the three steps above), or your Discord *user ID* isn't in `ADMIN_DISCORD_IDS` (IDs, not usernames; restart after editing).
- **Port already in use** — something else holds `8080` or `8081` on the host; change the left side of the port mapping in `docker-compose.yml`.
- **Anything else** — `docker compose logs vault` is where to look first.
