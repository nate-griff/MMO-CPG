# Backups and restore

The vault keeps everything in one database: players, items, coins, prices, links
and the admin log.

## Make a backup

On the admin site, open **Backup** and choose **Download backup**. You get one
JSON file.

- Keep it private: it names every player, with their Discord ID if they have
  one. It holds no passwords or secrets, only hashes of the links that mods and
  game servers use and of recovery codes, and the public halves of passkeys.
- Open sign-ins and one-time link codes are left out.
- Do it before every update, and on whatever schedule you can live with losing:
  a restore takes the vault back to the moment of the file.

## Restore

1. On the admin site, open **Backup**, choose the file and compare the totals it
   shows with the vault's.
2. If the vault holds anything, type `replace`. A copy of the vault as it is now
   downloads first, so a restore of the wrong file can be undone.
3. Choose **Restore** (it asks you to sign in again first if your last sign-in
   was more than ten minutes ago), then sign in again. An administrator without Discord
   can only do that if the file holds their passkey.
4. Check the totals on the **Backup** tab, and look at the locked items on the
   **Vault** tab: whatever was checked out when the file was made ends up there.

A backup from an older release restores into a newer one. One from a newer
release is refused: update the vault first. Files up to 32 MiB are accepted.

### What a restore cannot undo

Games keep what they have. An item or coins spent in a game after the backup was
made come back in the vault while the game still has them. Players removed since
then are back on the list, and links ended or passkeys removed since then work
again, so check the **Players** tab. A backup file decides who can sign in after
it is restored, so restore only files you made and have kept to yourself.

## Into a new vault

Deploy it, sign in as an administrator and restore. A new vault holds nothing, so
it asks for no confirmation. Mods stay linked if the new vault has the same
address. This also moves a vault between Cloudflare and
[a self-hosted container](../vault-worker/selfhost/README.md).

## Without a backup, on Cloudflare

Cloudflare keeps 30 days of history of the database. You can take a copy of any
moment in that time with [Cloudflare's CLI](https://developers.cloudflare.com/durable-objects/observability/export-database/),
turn it into a backup file and restore it:

```
cf durable-objects export --worker mmo-cpg-vault --class VaultDO --name vault --timestamp 2027-01-02T15:00:00Z -o vault.sqlite
cd vault-worker
node scripts/backup-from-sqlite.mjs vault.sqlite backup.json
```

`--timestamp` needs version 1.2.0 of the CLI or later. Delete `vault.sqlite`
afterwards: it also holds sign-in hashes.
