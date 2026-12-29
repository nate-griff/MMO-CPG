// Discord sign-in. The Worker talks to Discord; the object decides who gets in.
import { cookie } from "./auth";
import type { Env, Surface } from "./env";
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

const baseUrl = (env: Env, surface: Surface) => (surface === "admin" ? env.ADMIN_BASE_URL : env.BASE_URL);
const redirectUri = (env: Env, surface: Surface) => `${baseUrl(env, surface)}/auth/discord/callback`;

function setCookie(env: Env, surface: Surface, name: string, value: string, maxAge: number): string {
  const secure = baseUrl(env, surface).startsWith("https://") ? "; Secure" : "";
  return `${name}=${value}; Path=/; HttpOnly; SameSite=Lax; Max-Age=${maxAge}${secure}`;
}

export function login(env: Env, surface: Surface, endpoints: Endpoints): Response {
  const state = randomHex(16);
  const url = new URL(endpoints.authorize);
  url.search = new URLSearchParams({
    client_id: env.DISCORD_CLIENT_ID,
    redirect_uri: redirectUri(env, surface),
    response_type: "code",
    scope: "identify",
    state,
  }).toString();
  return new Response(null, {
    status: 302,
    headers: { Location: url.toString(), "Set-Cookie": setCookie(env, surface, "oauth_state", state, 600) },
  });
}

export async function callback(
  request: Request,
  env: Env,
  surface: Surface,
  endpoints: Endpoints,
  signIn: (profile: Profile, previousToken: string) => Promise<SignIn>,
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

  const result = await signIn(
    {
      id: user.id,
      username: user.username ?? "",
      avatarUrl: user.avatar ? `https://cdn.discordapp.com/avatars/${user.id}/${user.avatar}.png` : "",
    },
    cookie(request, "session"),
  );
  const headers = new Headers({ "Content-Type": "text/plain; charset=utf-8" });
  headers.append("Set-Cookie", setCookie(env, surface, "oauth_state", "", 0));
  if ("pending" in result) {
    return new Response(
      "Waiting for approval. Ask the person who runs this vault to approve you, then sign in again.\n",
      { status: 403, headers },
    );
  }
  headers.append("Set-Cookie", setCookie(env, surface, "session", result.token, 86_400));
  headers.set("Location", "/");
  return new Response(null, { status: 302, headers });
}

export function logoutCookie(env: Env, surface: Surface): string {
  return setCookie(env, surface, "session", "", 0);
}
