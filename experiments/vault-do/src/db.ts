export interface Meter {
  rowsRead: number;
  rowsWritten: number;
}

export type Row = Record<string, SqlStorageValue>;

/** Every statement goes through here so that billable rows can be counted. */
export class Db {
  constructor(
    private readonly sql: SqlStorage,
    readonly meter: Meter,
  ) {}

  all<T>(query: string, ...params: unknown[]): T[] {
    const cursor = this.sql.exec(query, ...params);
    const rows = cursor.toArray() as unknown as T[];
    this.meter.rowsRead += cursor.rowsRead;
    this.meter.rowsWritten += cursor.rowsWritten;
    return rows;
  }

  first<T>(query: string, ...params: unknown[]): T | undefined {
    return this.all<T>(query, ...params)[0];
  }

  run(query: string, ...params: unknown[]): void {
    this.all(query, ...params);
  }
}
