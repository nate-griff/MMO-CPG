// The front of the vault: picks the surface by hostname, refuses cross-site
// writes, runs the Discord sign-in, passes sign-ins and API calls to the object and serves
// the two dashboard apps.
import { cookie } from "./auth";
import { linkStatePrefix } from "./accounts";
import { authorization, callback, login, logoutCookie, type Endpoints } from "./discord";
import { baseUrl, missingSettings, type Env, type Surface } from "./env";
import { randomHex } from "./hash";
import { setSecurityHeaders } from "./headers";
import { json, plain } from "./http";
import { crossOriginAllowed } from "./origin";

const host = (value: string) => {
  try {
    return new URL(value).host;
  } catch {
    return "";
  }
};

const vault = (env: Env) => env.VAULT.get(env.VAULT.idFromName("vault"), { locationHint: "enam" });

async function asset(env: Env, surface: Surface, url: URL, request: Request): Promise<Response> {
  const get = (path: string) => env.ASSETS.fetch(new Request(new URL(`/${surface}${path}`, url), request));
  if (url.pathname !== "/" && !url.pathname.endsWith("/")) {
    const file = await get(url.pathname);
    if (file.status !== 404) return file;
  }
  return get("/index.html");
}

export function makeWorker(endpoints: (env: Env) => Endpoints) {
  async function route(request: Request, env: Env, surface: Surface, url: URL): Promise<Response> {
    const path = url.pathname;
    if (!crossOriginAllowed(request, baseUrl(env, surface))) return plain(403, "cross-origin request refused");

    if (path === "/healthz" && surface === "player") {
      if (request.method !== "GET") return new Response(null, { status: 405 });
      return new Response("ok", { headers: { "X-Vault-Version": env.VERSION ?? "dev" } });
    }
    // Lets the admin site, on its own host name, use passkeys made for the player site.
    if (path === "/.well-known/webauthn" && request.method === "GET") {
      return json({ origins: [new URL(env.BASE_URL).origin, new URL(env.ADMIN_BASE_URL).origin] });
    }
    if (path === "/auth/discord/link" && surface === "player") {
      if (request.method !== "POST") return new Response(null, { status: 405 });
      const state = linkStatePrefix + randomHex(16);
      const refused = await vault(env).startDiscordLink(cookie(request, "session"), state);
      if (refused) return plain(refused.status, refused.error);
      const { url: to, cookie: stateCookie } = authorization(env, surface, endpoints(env), state);
      // Not a redirect: the content security policy stops a form that leads off the site.
      return json({ url: to }, 200, { "Set-Cookie": stateCookie });
    }
    if (path.startsWith("/auth/passkey/") || path === "/auth/recovery") {
      return (await vault(env).handle(request, surface)) ?? plain(404, "404 page not found");
    }
    const authRoutes: Record<string, string> = {
      "/auth/discord/login": "GET",
      "/auth/discord/callback": "GET",
      "/auth/logout": "POST",
    };
    const method = authRoutes[path];
    if (method) {
      if (request.method !== method) return new Response(null, { status: 405 });
      if (path === "/auth/discord/login") return login(env, surface, endpoints(env));
      if (path === "/auth/discord/callback") {
        if (!(await vault(env).allowSignIn(request.headers.get("CF-Connecting-IP") ?? ""))) return plain(429, "too many requests");
        return callback(request, env, surface, endpoints(env), (profile, previousToken, state) =>
          vault(env).finishDiscord({ profile, previousToken, state }),
        );
      }
      const token = cookie(request, "session");
      if (token) await vault(env).signOut(token);
      return new Response(null, { status: 204, headers: { "Set-Cookie": logoutCookie(env, surface) } });
    }

    const api = path === "/api" || path.startsWith("/api/");
    if (api || (surface === "admin" && path.startsWith("/admin/"))) {
      const response = await vault(env).handle(request, surface);
      if (response) return response;
      // Only the admin host gets here with an /api path: it has none.
      if (api) return plain(404, "404 page not found");
    }
    return asset(env, surface, url, request);
  }

  async function answer(request: Request, env: Env): Promise<Response> {
    const url = new URL(request.url);
    const missing = missingSettings(env);
    if (missing.length > 0) return plain(503, `missing settings: ${missing.join(", ")}`);
    const surface: Surface | undefined =
      url.host === host(env.BASE_URL) ? "player" : url.host === host(env.ADMIN_BASE_URL) ? "admin" : undefined;
    if (!surface) return plain(404, "404 page not found");

    let response: Response;
    try {
      response = await route(request, env, surface, url);
    } catch (error) {
      console.error(`${request.method} ${url.pathname}: ${error}`);
      response = plain(500, "internal error");
    }
    // The mods believe only an answer that carries this, so every one does.
    response = new Response(response.body, response);
    response.headers.set("X-Request-Keys", "1");
    return response;
  }

  return {
    async fetch(request: Request, env: Env): Promise<Response> {
      // A new Response, because the headers of a static file's answer are fixed.
      const from = await answer(request, env);
      const response = new Response(from.body, from);
      setSecurityHeaders(response.headers);
      return response;
    },
  } satisfies ExportedHandler<Env>;
}
