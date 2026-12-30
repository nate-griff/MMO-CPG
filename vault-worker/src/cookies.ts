import { baseUrl, type Env, type Surface } from "./env";

export function setCookie(env: Env, surface: Surface, name: string, value: string, maxAge: number): string {
  const secure = baseUrl(env, surface).startsWith("https://") ? "; Secure" : "";
  return `${name}=${value}; Path=/; HttpOnly; SameSite=Lax; Max-Age=${maxAge}${secure}`;
}

export const sessionCookie = (env: Env, surface: Surface, token: string) => setCookie(env, surface, "session", token, 86_400);
