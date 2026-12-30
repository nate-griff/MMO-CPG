export class HttpError extends Error {
  constructor(
    readonly status: number,
    message: string,
    readonly body?: unknown,
  ) {
    super(message);
  }

  response(): Response {
    return this.body === undefined ? plain(this.status, this.message) : json(this.body, this.status);
  }
}

/** As Go's http.Error: plain text with a trailing newline. */
export function plain(status: number, message: string): Response {
  return new Response(message + "\n", {
    status,
    headers: { "Content-Type": "text/plain; charset=utf-8", "X-Content-Type-Options": "nosniff" },
  });
}

export function json(value: unknown, status = 200, headers: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(value) + "\n", {
    status,
    headers: { "Content-Type": "application/json", ...headers },
  });
}

export function empty(status = 200, headers: Record<string, string> = {}): Response {
  return new Response(null, { status, headers });
}

export const maxBodyBytes = 1 << 20;
export const invalidBody = () => new HttpError(400, "invalid request body");

/** The request body as text, refused past `limit` bytes. */
export async function readText(request: Request, limit = maxBodyBytes): Promise<string> {
  if (Number(request.headers.get("Content-Length") ?? 0) > limit) throw invalidBody();
  const chunks: Uint8Array[] = [];
  let size = 0;
  if (request.body) {
    for await (const chunk of request.body) {
      size += chunk.byteLength;
      if (size > limit) throw invalidBody();
      chunks.push(chunk);
    }
  }
  return new Blob(chunks).text();
}

export function parseJson(text: string): unknown {
  try {
    return JSON.parse(text);
  } catch {
    throw invalidBody();
  }
}

/** A JSON object body. A literal null reads as {}, as it does to Go's decoder. */
export function asObject(value: unknown): Record<string, unknown> {
  if (value === null) return {};
  if (typeof value !== "object" || Array.isArray(value)) throw invalidBody();
  return value as Record<string, unknown>;
}

export async function readObject(request: Request): Promise<Record<string, unknown>> {
  return asObject(parseJson(await readText(request)));
}

type Check<T> = (value: unknown) => value is T;

export const isString: Check<string> = (v): v is string => typeof v === "string";
export const isNumber: Check<number> = (v): v is number => typeof v === "number" && Number.isFinite(v);
export const isInteger: Check<number> = (v): v is number => Number.isSafeInteger(v);
export const isBoolean: Check<boolean> = (v): v is boolean => typeof v === "boolean";

/** A missing or null field is absent, as it is to Go's decoder. A wrong type is a 400. */
export function field<T>(object: Record<string, unknown>, name: string, check: Check<T>): T | undefined {
  const value = object[name];
  if (value === undefined || value === null) return undefined;
  if (!check(value)) throw invalidBody();
  return value;
}

export function list(object: Record<string, unknown>, name: string): unknown[] {
  return field(object, name, (v): v is unknown[] => Array.isArray(v)) ?? [];
}
