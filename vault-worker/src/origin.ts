// Cross-site writes, as Go's http.CrossOriginProtection refuses them. The mods
// send neither header.

export function crossOriginAllowed(request: Request, baseUrl: string): boolean {
  if (["GET", "HEAD", "OPTIONS"].includes(request.method)) return true;
  const origin = request.headers.get("Origin") ?? "";
  let trusted = "";
  try {
    trusted = new URL(baseUrl).origin;
  } catch {
    // A bad base URL trusts nothing extra.
  }
  if (origin !== "" && origin === trusted) return true;
  const site = request.headers.get("Sec-Fetch-Site") ?? "";
  if (site !== "") return site === "same-origin" || site === "none";
  if (origin === "") return true;
  try {
    return new URL(origin).host === (request.headers.get("Host") ?? new URL(request.url).host);
  } catch {
    return false;
  }
}
