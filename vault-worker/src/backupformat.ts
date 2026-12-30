// A vault backup: every table worth keeping, as one JSON file. Nothing here
// needs Workers, so scripts/backup-from-sqlite.mjs writes the same file.

export const backupFormat = "mmo-cpg-vault-backup";
export const backupVersion = 1;

/** Sign-ins and one-time codes. All are short-lived, and no copy should hold them. */
const left = new Set(["schema_migrations", "web_sessions", "sessions", "device_links", "server_link_codes", "auth_challenges"]);

export interface Database {
  /** One statement. Rows are arrays in column order. */
  query(sql: string, ...params: unknown[]): { columns: string[]; rows: unknown[][] };
  /** One or more statements, such as a migration. */
  script(sql: string): void;
}

export interface Migration {
  version: number;
  up: string;
}

type Value = string | number | null | { $blob: string };

export interface Table {
  columns: string[];
  rows: Value[][];
}

export interface Totals {
  players: number;
  items: number;
  /** The quantities of all items added up. */
  units: number;
  coins: number;
}

export interface Backup {
  format: typeof backupFormat;
  version: typeof backupVersion;
  madeAt: string;
  /** The last migration the vault had run. */
  schema: number;
  totals: Totals;
  tables: Record<string, Table>;
}

/** Why a file cannot be restored. The message is for the administrator. */
export class BadBackup extends Error {}

const quote = (name: string) => `"${name.replace(/"/g, '""')}"`;

/**
 * The vault's own tables. SQLite's start with sqlite_, and those Cloudflare and
 * the local runtime add start with an underscore, such as __miniflare_do_name.
 */
function allTables(db: Database): string[] {
  return db
    .query("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name")
    .rows.map((row) => String(row[0]))
    .filter((name) => !name.startsWith("sqlite_") && !name.startsWith("_"));
}

export function schemaVersion(db: Database): number {
  return Number(db.query("SELECT MAX(version) FROM schema_migrations").rows[0]![0] ?? 0);
}

export function totals(db: Database): Totals {
  const [players, items, units, coins] = db.query(
    `SELECT (SELECT COUNT(*) FROM players),
       (SELECT COUNT(*) FROM canonical_items WHERE vault_state != 'Consumed'),
       (SELECT COALESCE(SUM(quantity), 0) FROM canonical_items WHERE vault_state != 'Consumed'),
       (SELECT COALESCE(SUM(balance), 0) FROM wallets)`,
  ).rows[0]!;
  return { players: Number(players), items: Number(items), units: Number(units), coins: Number(coins) };
}

function encode(value: unknown): Value {
  if (value === null || typeof value === "string" || typeof value === "number") return value;
  if (typeof value === "bigint") return Number(value);
  const bytes = new Uint8Array(value as ArrayBuffer);
  return { $blob: btoa(Array.from(bytes, (byte) => String.fromCharCode(byte)).join("")) };
}

function decode(value: unknown): string | number | null | ArrayBuffer {
  if (value === null || typeof value === "string" || typeof value === "number") return value;
  const blob = (value as { $blob?: unknown } | undefined)?.$blob;
  if (typeof blob !== "string") throw new BadBackup("a value in the file is not text, a number or empty");
  return Uint8Array.from(atob(blob), (char) => char.charCodeAt(0)).buffer as ArrayBuffer;
}

export function makeBackup(db: Database, now: Date): Backup {
  const tables: Record<string, Table> = {};
  for (const name of allTables(db)) {
    if (left.has(name)) continue;
    const { columns, rows } = db.query(`SELECT * FROM ${quote(name)}`);
    tables[name] = { columns, rows: rows.map((row) => row.map(encode)) };
  }
  return {
    format: backupFormat,
    version: backupVersion,
    madeAt: now.toISOString(),
    schema: schemaVersion(db),
    totals: totals(db),
    tables,
  };
}

/** Runs the migrations not yet run, up to and including `upTo`. */
export function migrate(db: Database, migrations: Migration[], upTo: number, tx: (work: () => void) => void): void {
  db.script("CREATE TABLE IF NOT EXISTS schema_migrations (version INTEGER PRIMARY KEY)");
  const applied = new Set(db.query("SELECT version FROM schema_migrations").rows.map((row) => Number(row[0])));
  for (const migration of migrations) {
    if (migration.version > upTo || applied.has(migration.version)) continue;
    tx(() => {
      db.script(migration.up);
      db.query("INSERT INTO schema_migrations (version) VALUES (?)", migration.version);
    });
  }
}

function check(value: unknown, migrations: Migration[]): Backup {
  const backup = value as Partial<Backup> | null;
  if (typeof backup !== "object" || backup === null || backup.format !== backupFormat) {
    throw new BadBackup("this file is not a vault backup");
  }
  if (backup.version !== backupVersion) throw new BadBackup("this backup is in a format this vault does not know");
  if (!migrations.some((m) => m.version === backup.schema)) {
    throw new BadBackup("this backup was made by a newer vault: update the vault first");
  }
  if (typeof backup.tables !== "object" || backup.tables === null || !backup.tables.players) {
    throw new BadBackup("this backup holds no tables");
  }
  return backup as Backup;
}

/**
 * Replaces everything in the vault with the backup. Call it inside one
 * transaction: a throw must undo all of it. The tables are rebuilt as they were
 * when the backup was made, filled, and then brought up to date, so that a
 * later migration treats the old rows as it would have on the live vault.
 */
export function restoreBackup(db: Database, migrations: Migration[], value: unknown): void {
  const backup = check(value, migrations);
  db.script("PRAGMA defer_foreign_keys = true");

  const before = allTables(db);
  // Emptied first, so that no drop trips over a row that points at another.
  for (const name of before) db.script(`DELETE FROM ${quote(name)}`);
  for (const name of before) db.script(`DROP TABLE ${quote(name)}`);
  const inPlace = (work: () => void) => work();
  migrate(db, migrations, backup.schema, inPlace);

  const tables = allTables(db).filter((name) => name !== "schema_migrations");
  // The rows the migrations seeded give way to those in the file.
  for (const name of tables) db.script(`DELETE FROM ${quote(name)}`);
  for (const [name, table] of Object.entries(backup.tables)) {
    if (left.has(name)) continue;
    if (!tables.includes(name)) throw new BadBackup(`this vault has no table called ${name}`);
    const known = db.query(`SELECT * FROM ${quote(name)} LIMIT 0`).columns;
    if (!Array.isArray(table?.columns) || !Array.isArray(table.rows) || table.columns.some((c) => !known.includes(c))) {
      throw new BadBackup(`the ${name} table in the file does not fit this vault`);
    }
    const insert = `INSERT INTO ${quote(name)} (${table.columns.map(quote).join(", ")})
      VALUES (${table.columns.map(() => "?").join(", ")})`;
    for (const row of table.rows) {
      if (!Array.isArray(row) || row.length !== table.columns.length) {
        throw new BadBackup(`a row of the ${name} table is incomplete`);
      }
      db.query(insert, ...row.map(decode));
    }
  }

  migrate(db, migrations, Infinity, inPlace);
  if (db.query("PRAGMA foreign_key_check").rows.length > 0) {
    throw new BadBackup("the file has rows that point at rows it does not hold");
  }
}
