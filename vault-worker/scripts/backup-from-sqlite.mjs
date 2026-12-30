// Turns a copy of the vault's SQLite database into a backup file that the admin
// page can restore. Cloudflare can hand out such a copy of any moment in the
// last 30 days: see docs/backups.md.
//
//   node scripts/backup-from-sqlite.mjs vault.sqlite [backup.json]
import { writeFileSync } from "node:fs";
import { DatabaseSync } from "node:sqlite";
import { makeBackup } from "../src/backupformat.ts";

const [from, to = "vault-backup.json"] = process.argv.slice(2);
if (!from) {
  console.error("usage: node scripts/backup-from-sqlite.mjs vault.sqlite [backup.json]");
  process.exit(1);
}

const file = new DatabaseSync(from, { readOnly: true });
const backup = makeBackup(
  {
    query(sql, ...params) {
      const statement = file.prepare(sql);
      const columns = statement.columns().map((c) => c.name);
      return { columns, rows: statement.all(...params).map((row) => columns.map((name) => row[name])) };
    },
    script: (sql) => file.exec(sql),
  },
  new Date(),
);
// Readable by its owner only: it names every player.
writeFileSync(to, JSON.stringify(backup), { mode: 0o600 });
const { players, items, units, coins } = backup.totals;
console.log(`${to}: ${players} players, ${items} items (${units} in all), ${coins} coins`);
