// What a host other than Cloudflare has to do for the Worker.
import type { Env } from "../src/env";
import { plain } from "../src/http";

export type HostEnv = Env & {
  /** The disk directory that holds the built dashboard. */
  FILES: Fetcher;
  /** The header a reverse proxy puts the client's address in. Empty: the address that connected. */
  CLIENT_ADDRESS_HEADER?: string | null;
};

/** The address that rate limits go by. */
function clientAddress(request: Request, header: string | null | undefined): string {
  // A proxy adds what it saw last, so anything before that is the client's own claim.
  const forwarded = header ? request.headers.get(header)?.split(",").pop()?.trim() : "";
  if (forwarded) return forwarded;
  // workerd gives the connecting address with its port: 203.0.113.7:51000 or [2001:db8::1]:51000.
  const peer = (request.cf as { clientIp?: string } | undefined)?.clientIp ?? "";
  return peer.replace(/:\d+$/, "").replace(/^\[(.*)\]$/, "$1");
}

const types: Record<string, string> = {
  css: "text/css; charset=utf-8",
  html: "text/html; charset=utf-8",
  ico: "image/x-icon",
  js: "text/javascript; charset=utf-8",
  json: "application/json",
  png: "image/png",
  svg: "image/svg+xml",
  txt: "text/plain; charset=utf-8",
  webmanifest: "application/manifest+json",
  woff2: "font/woff2",
};

/** Cloudflare's asset binding, as wrangler.jsonc sets it up, over a disk directory. */
function assets(files: Fetcher): Fetcher {
  return {
    async fetch(request: Request): Promise<Response> {
      if (request.method !== "GET" && request.method !== "HEAD") return new Response(null, { status: 405 });
      const path = new URL(request.url).pathname;
      // An encoded slash could leave the player's or the administrator's folder.
      if (/%2f|%5c/i.test(path)) return plain(404, "404 page not found");
      const file = await files.fetch(new Request(`http://files${path}`, { method: request.method }));
      // A directory answers with a listing, typed as JSON. A file never has that type.
      if (!file.ok || file.headers.get("Content-Type") === "application/json") return plain(404, "404 page not found");
      const headers = new Headers(file.headers);
      headers.set("Content-Type", types[path.slice(path.lastIndexOf(".") + 1).toLowerCase()] ?? "application/octet-stream");
      headers.set("Cache-Control", "public, max-age=0, must-revalidate");
      return new Response(file.body, { headers });
    },
  } as Fetcher;
}

export function selfHosted<E extends Env>(worker: { fetch(request: Request, env: E): Promise<Response> }) {
  return {
    fetch(request: Request, env: E & HostEnv): Promise<Response> {
      const address = clientAddress(request, env.CLIENT_ADDRESS_HEADER);
      const headers = new Headers(request.headers);
      // Never the client's own value.
      headers.delete("CF-Connecting-IP");
      if (address) headers.set("CF-Connecting-IP", address);
      return worker.fetch(new Request(request, { headers }), { ...env, ASSETS: assets(env.FILES) });
    },
  };
}
