import type { Database } from "./backupformat";

export type Row = Record<string, SqlStorageValue>;

/** Synchronous SQL on the object's storage. */
export class Db {
  constructor(private readonly sql: SqlStorage) {}

  all<T>(query: string, ...params: unknown[]): T[] {
    return this.sql.exec(query, ...params).toArray() as unknown as T[];
  }

  first<T>(query: string, ...params: unknown[]): T | undefined {
    return this.all<T>(query, ...params)[0];
  }

  run(query: string, ...params: unknown[]): void {
    this.sql.exec(query, ...params).toArray();
  }

  /** Runs a write and returns how many rows it changed. */
  change(query: string, ...params: unknown[]): number {
    this.run(query, ...params);
    return this.first<{ n: number }>("SELECT changes() AS n")!.n;
  }
}

/** The object's storage as backupformat.ts wants it. */
export function database(sql: SqlStorage): Database {
  return {
    query(query, ...params) {
      const cursor = sql.exec(query, ...params);
      const rows = Array.from(cursor.raw());
      return { columns: cursor.columnNames, rows };
    },
    script(query) {
      sql.exec(query).toArray();
    },
  };
}
