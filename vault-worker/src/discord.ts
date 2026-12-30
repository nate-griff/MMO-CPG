// Discord sign-in, and adding Discord to an account. The Worker talks to
// Discord; the object decides who gets in.
import { cookie } from "./auth";
import { sessionCookie, setCookie } from "./cookies";
import { baseUrl, type Env, type Surface } from "./env";
import { randomHex } from "./hash";
import { plain } from "./http";

export interface Endpoints {
  authorize: string;
  token: string;
  user: string;
}

export const discordEndpoints: Endpoints = {
  authorize: "https://discord.com/api/oauth2/authorize",
  token: "https://discord.com/api/oauth2/token",
  user: "https://discord.com/api/users/@me",
};

export interface Profile {
  id: string;
  username: string;
  avatarUrl: string;
}

export type SignIn = { token: string } | { pending: true };
/** What the object made of a Discord answer. */
export type Outcome = SignIn | { linked: true } | { error: string; status: number };

const redirectUri = (env: Env, surface: Surface) => `${baseUrl(env, surface)}/auth/discord/callback`;

/** Discord's page to send the browser to, and the cookie that must come back with it. */
export function authorization(env: Env, surface: Surface, endpoints: Endpoints, state: string): { url: string; cookie: string } {
  const url = new URL(endpoints.authorize);
  url.search = new URLSearchParams({
    client_id: env.DISCORD_CLIENT_ID,
    redirect_uri: redirectUri(env, surface),
    response_type: "code",
    scope: "identify",
    state,
  }).toString();
  return { url: url.toString(), cookie: setCookie(env, surface, "oauth_state", state, 600) };
}

export function login(env: Env, surface: Surface, endpoints: Endpoints): Response {
  const { url, cookie } = authorization(env, surface, endpoints, randomHex(16));
  return new Response(null, { status: 302, headers: { Location: url, "Set-Cookie": cookie } });
}

export async function callback(
  request: Request,
  env: Env,
  surface: Surface,
  endpoints: Endpoints,
  finish: (profile: Profile, previousToken: string, state: string) => Promise<Outcome>,
): Promise<Response> {
  const url = new URL(request.url);
  const wanted = cookie(request, "oauth_state");
  if (!wanted || url.searchParams.get("state") !== wanted) return plain(400, "invalid oauth state");

  let accessToken: string;
  try {
    const exchange = await fetch(endpoints.token, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({
        client_id: env.DISCORD_CLIENT_ID,
        client_secret: env.DISCORD_CLIENT_SECRET,
        grant_type: "authorization_code",
        code: url.searchParams.get("code") ?? "",
        redirect_uri: redirectUri(env, surface),
      }),
      signal: AbortSignal.timeout(10_000),
    });
    const body = (await exchange.json()) as { access_token?: string };
    if (!exchange.ok || !body.access_token) {
      console.log(`discord token exchange: ${exchange.status}`);
      return plain(502, "oauth exchange failed");
    }
    accessToken = body.access_token;
  } catch (error) {
    console.log(`discord token exchange: ${error}`);
    return plain(502, "oauth exchange failed");
  }

  let user: { id?: string; username?: string; avatar?: string | null };
  try {
    const response = await fetch(endpoints.user, {
      headers: { Authorization: `Bearer ${accessToken}` },
      signal: AbortSignal.timeout(10_000),
    });
    if (!response.ok) {
      console.log(`discord user fetch: ${response.status}`);
      return plain(502, "discord user fetch failed");
    }
    user = await response.json();
  } catch (error) {
    console.log(`discord user fetch: ${error}`);
    return plain(502, "failed to reach discord");
  }
  if (!user.id) return plain(502, "invalid discord response");

  const result = await finish(
    {
      id: user.id,
      username: user.username ?? "",
      avatarUrl: user.avatar ? `https://cdn.discordapp.com/avatars/${user.id}/${user.avatar}.png` : "",
    },
    cookie(request, "session"),
    wanted,
  );
  const headers = new Headers({ "Content-Type": "text/plain; charset=utf-8" });
  headers.append("Set-Cookie", setCookie(env, surface, "oauth_state", "", 0));
  if ("error" in result) return new Response(result.error + "\n", { status: result.status, headers });
  if ("linked" in result) {
    headers.set("Location", "/");
    return new Response(null, { status: 302, headers });
  }
  if ("pending" in result) {
    return new Response(
      "Waiting for approval. Ask the person who runs this vault to approve you, then sign in again.\n",
      { status: 403, headers },
    );
  }
  headers.append("Set-Cookie", sessionCookie(env, surface, result.token));
  headers.set("Location", "/");
  return new Response(null, { status: 302, headers });
}

export function logoutCookie(env: Env, surface: Surface): string {
  return setCookie(env, surface, "session", "", 0);
}
