import { plain } from "./http";
import type { Env } from "./vault";

export { VaultDO } from "./vault";

async function sameKey(given: string | null, wanted: string): Promise<boolean> {
  const encode = new TextEncoder();
  const [a, b] = await Promise.all(
    [given ?? "", wanted].map((v) => crypto.subtle.digest("SHA-256", encode.encode(v))),
  );
  return crypto.subtle.timingSafeEqual(a!, b!);
}

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    // A throwaway trial holds test data only and answers nobody without the key.
    if (!env.TRIAL_KEY) return plain(503, "TRIAL_KEY is not set");
    if (!(await sameKey(request.headers.get("X-Trial-Key"), env.TRIAL_KEY))) return plain(404, "404 page not found");
    if (new URL(request.url).pathname === "/healthz") return new Response("ok");
    return env.VAULT.get(env.VAULT.idFromName("vault")).fetch(request);
  },
} satisfies ExportedHandler<Env>;
