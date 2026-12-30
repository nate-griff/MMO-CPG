// The headers every answer carries.
import assert from "node:assert/strict";
import { test } from "node:test";
import { api } from "./harness.mjs";

test("pages, API answers and refusals all carry the security headers", async () => {
  const answers = [
    await api("GET", "/"),
    await api("GET", "/", { admin: true }),
    await api("GET", "/healthz"),
    await api("GET", "/api/nothing"),
    await api("GET", "/admin/log", { admin: true }),
    await api("GET", "/auth/discord/login"),
  ];
  for (const response of answers) {
    const policy = response.headers.get("content-security-policy");
    for (const rule of ["default-src 'self'", "frame-ancestors 'none'", "object-src 'none'", "base-uri 'none'"]) {
      assert.ok(policy.includes(rule), `${response.status}: ${policy}`);
    }
    assert.equal(response.headers.get("x-frame-options"), "DENY");
    assert.equal(response.headers.get("x-content-type-options"), "nosniff");
    assert.equal(response.headers.get("referrer-policy"), "same-origin");
    assert.equal(response.headers.get("strict-transport-security"), "max-age=31536000");
  }
});
