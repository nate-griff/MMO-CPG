# Self-Hosting

How to run your own vault. Each community runs its own; vaults don't connect to each other ([Architecture](Architecture#5-hosting--self-hosting-model)).

The vault is one Cloudflare Worker with a SQLite Durable Object. Run it one of two ways. The repository's guides have the full steps and are the place to follow.

| Way | What you need | Guide |
|---|---|---|
| **Cloudflare Workers** (first-party) | A Cloudflare account, a domain, a GitHub fork and a Discord application | [vault-worker/README.md](https://github.com/nate-griff/MMO-CPG/blob/main/vault-worker/README.md#deploying) |
| **Docker**, without Cloudflare | Docker with Compose 2.18 or newer and a Discord application | [vault-worker/selfhost/README.md](https://github.com/nate-griff/MMO-CPG/blob/main/vault-worker/selfhost/README.md) |

On Cloudflare, pushing a `v*` tag deploys the vault. For Docker you build the image from source; none is published. Docker runs the same vault code on [workerd](https://github.com/cloudflare/workerd), which calls its on-disk storage experimental, so keep backups. Run only one container per database.

The older Go vault and its published Docker images stop at `v0.3.0`.

## Addresses and settings

- A vault has two sites with **different host names**: the player dashboard (`BASE_URL`) and the [admin site](Admin-Dashboard) (`ADMIN_BASE_URL`).
- In your [Discord application](https://discord.com/developers/applications), add `<address>/auth/discord/callback` as a redirect for both.
- Name yourself in `ADMIN_DISCORD_IDS` (your numeric Discord user ID) or `ADMIN_PLAYER_IDS` (your account ID). With neither set, nobody is an administrator.
- Serve both sites over HTTPS before anyone outside your own machine uses them.
- On Cloudflare, keep Bot Fight Mode off for the player host name, or the mods are blocked. An access rule, if you add one, goes on the admin host name only.
- Behind your own proxy (Docker), follow the [proxy notes](https://github.com/nate-griff/MMO-CPG/blob/main/vault-worker/selfhost/README.md#with-your-own-reverse-proxy): the proxy must pass the `Host` header and set the client's address, or everyone shares one rate limit.

## Accounts and signing in

- Players sign in with **Discord, a passkey, or both**. A new account, either way, waits for an administrator to approve it on the **Players** tab.
- Passkey accounts get **recovery codes** for a lost passkey.
- The **Account** tab adds or removes passkeys, adds Discord and makes new recovery codes. These need a sign-in from the last ten minutes.
- A player with a passkey can **unlink Discord**. The name stays, the Discord picture is removed and other browsers are signed out. An administrator named only in `ADMIN_DISCORD_IDS` adds their account ID to `ADMIN_PLAYER_IDS` first.
- Both sites have a **Log out** button.
- A passkey is tied to a domain, so read [Sign-in](https://github.com/nate-griff/MMO-CPG/blob/main/vault-worker/README.md#sign-in) before you change your address. Passkeys need HTTPS or `localhost`.

Passkeys are covered by automated tests; they have not been tried with a real phone or password manager, or in Safari or Firefox.

## Connecting the game mods

- **Minecraft:** players set your `BASE_URL` under **Vault Settings** on the title screen ([Minecraft Adapter](Minecraft-Adapter)). To let players use a dedicated server without operator rights, add it under [Game servers](Admin-Dashboard#game-servers) and follow the [server setup](https://github.com/nate-griff/MMO-CPG/blob/main/docs/minecraft-server.md).
- **Stardew Valley:** players put your address in the mod's `config.json` ([Stardew Adapter](Stardew-Adapter#installing)).

Before running a public server, read [#120](https://github.com/nate-griff/MMO-CPG/issues/120): questions about Mojang's usage terms are still open. The [threat model](https://github.com/nate-griff/MMO-CPG/blob/main/docs/threat-model.md) says who the vault trusts with what.

## Backups

The admin site's **Backup** tab downloads the whole vault as one file and restores it, including into a new vault, on Cloudflare or in Docker. Keep the file private. A restore takes the vault back to the moment of the file but cannot take items back out of games. Read [Backups and restore](https://github.com/nate-griff/MMO-CPG/blob/main/docs/backups.md) before your first one.

## Upgrading

Back up first. Update the vault before the mods; database changes apply when it starts. Read the [upgrade notes](https://github.com/nate-griff/MMO-CPG/blob/main/RELEASING.md#upgrade-notes).

| Coming from | What to know |
|---|---|
| `v0.3.0` or older (Go vault) | The new vault **starts empty**: no items, coins or links carry over. Take items out of the old vault first, then set the new address in each mod and link again |
| `v0.4.x` | A Minecraft mod release works with one Minecraft version ([which](Minecraft-Adapter#requirements)). Update the mod along with the vault, because of the [selling limits](Economy#selling-limits). Some shipped sell prices are lower, to close villager trading loops |

## Troubleshooting

- **Discord `redirect_uri` error:** the registered redirect must match `<address>/auth/discord/callback` exactly, for both addresses.
- **The admin site denies you:** check that `ADMIN_DISCORD_IDS` holds your numeric ID, or `ADMIN_PLAYER_IDS` your account ID.
- **Waiting for approval:** approve the account on the admin site's **Players** tab.
