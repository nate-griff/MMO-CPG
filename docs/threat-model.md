# Vault threat model

Who the vault trusts, with what, and what it does so that nobody gets more than
that. It describes the vault as it is now: one vault, run by one person, for
people that person approves. To report a problem, see [SECURITY.md](../SECURITY.md).

## Who is involved

| Who | Trusted with | Not trusted with |
|---|---|---|
| The person running the vault | Everything: the database, the settings, the backups | |
| Administrators (named in the settings) | Prices, the item list, game servers, players, backups | Changing who is an administrator from the site |
| A player's dashboard session | That player's items, coins, links and ways of signing in | Other players' anything |
| A player's linked mod (a token) | That player's items and coins, in that one game | Other games, linking or unlinking, the dashboard's account settings |
| A game server a player approved (a secret, plus the approval) | The same, for each player who approved it, in that one game | Players who did not approve it |
| Anyone else | The shop's price list, asking to sign up, asking for a link code | Any vault |

Cloudflare, or whoever hosts the vault, can read all of it. Discord is trusted to
say who a Discord sign-in belongs to.

## What a game tells the vault

What happens inside a game happens on a machine the vault does not control. When
a mod or a game server says that an item left the game, the vault believes it.
This is the main limit of the design.

- Items record who vouched for them: the vault itself, a named game server, or a
  player's own mod. Stacks from different sources stay apart.
- Only items in the catalog are accepted, in bounded quantities and with bounded
  item data.
- Vault space is limited, and so is how fast one player can sell.
- A game server an administrator adds is trusted to report truthfully for the
  players who approve it. Add only servers run by people you trust.
- Administrators can see a player's history, suspend them and revoke a server.

A vault is for people who accept that about each other.

## Signing in and links

- Passkeys require a fingerprint, face or PIN. Recovery codes are single use.
  New accounts wait for an administrator.
- Sessions last a day, in cookies that scripts cannot read. Changing how an
  account signs in, and restoring a backup, take a sign-in from the last ten
  minutes.
- Link codes last ten minutes and work once. The dashboard shows what a code would
  approve before the player confirms it. Never enter a code somebody sent you.
- Tokens, secrets and codes are random, and the vault keeps only hashes of
  tokens and secrets. Links unused for 90 days stop working.

## The web pages and the admin site

- The admin site has its own address, and every admin request checks the
  account against the settings.
- Writes from another site are refused. Pages load only their own files (and
  Discord avatars), and cannot be framed.
- Administrators' changes are recorded in the **Log** tab.

## Abuse limits

Sign-in, sign-up, link and selling requests are rate limited, and so are writes by
one player. Request sizes are bounded. Floods are left to the host.

## Running it yourself

Behind a proxy, set `CLIENT_ADDRESS_HEADER` to a header the proxy overwrites on
every request, or the rate limits can be dodged. Serve both sites over https
before anyone outside your own machine uses them.
