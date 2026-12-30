// Headers the Worker sets on every answer. The dashboard loads only its own
// files, plus Discord avatars on the admin site's Players tab, so anything a
// later change loads from somewhere else has to be added to the policy.

const policy = [
  "default-src 'self'",
  "img-src 'self' https://cdn.discordapp.com",
  "object-src 'none'",
  "base-uri 'none'",
  "form-action 'self'",
  "frame-ancestors 'none'",
].join("; ");

export function setSecurityHeaders(headers: Headers): void {
  headers.set("Content-Security-Policy", policy);
  headers.set("X-Frame-Options", "DENY");
  headers.set("X-Content-Type-Options", "nosniff");
  headers.set("Referrer-Policy", "same-origin");
  // Browsers ignore this over plain http, so a vault without https is unaffected.
  headers.set("Strict-Transport-Security", "max-age=31536000");
}
