import { describe, it, expect, vi, beforeEach } from "vitest";
import { getMe, getMyItems, setUnauthorizedHandler } from "./api";

describe("api unauthorized handling", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
    // Every function below routes through the shared apiFetch wrapper, which
    // reads this module-level callback — reset it between tests so one
    // test's handler can't leak into the next.
    setUnauthorizedHandler(() => {});
  });

  it("invokes the registered unauthorized handler on a 401 from an authenticated call", async () => {
    const handler = vi.fn();
    setUnauthorizedHandler(handler);
    globalThis.fetch = vi.fn().mockResolvedValue({
      ok: false,
      status: 401,
      text: async () => "",
      json: async () => null,
    });

    await expect(getMyItems()).rejects.toThrow(/401/);
    expect(handler).toHaveBeenCalledTimes(1);
  });

  it("still throws the normal per-call error alongside notifying the handler — the 401 hook is additive, not a replacement", async () => {
    const handler = vi.fn();
    setUnauthorizedHandler(handler);
    globalThis.fetch = vi.fn().mockResolvedValue({
      ok: false,
      status: 401,
      text: async () => "",
      json: async () => null,
    });

    await expect(getMyItems()).rejects.toThrow(
      "GET /api/players/me/items failed: 401",
    );
  });

  it("does not invoke the handler on a non-401 error", async () => {
    const handler = vi.fn();
    setUnauthorizedHandler(handler);
    globalThis.fetch = vi.fn().mockResolvedValue({
      ok: false,
      status: 500,
      text: async () => "",
      json: async () => null,
    });

    await expect(getMyItems()).rejects.toThrow(/500/);
    expect(handler).not.toHaveBeenCalled();
  });

  it("resolves normally on success without invoking the handler", async () => {
    const handler = vi.fn();
    setUnauthorizedHandler(handler);
    const items = [{ id: "item-1" }];
    globalThis.fetch = vi.fn().mockResolvedValue({
      ok: true,
      status: 200,
      json: async () => items,
    });

    await expect(getMyItems()).resolves.toEqual(items);
    expect(handler).not.toHaveBeenCalled();
  });

  it("getMe() still returns null on a 401 and does not invoke the unauthorized handler", async () => {
    // getMe()'s 401 is the normal "not logged in yet" signal on initial
    // load, not a mid-session expiry — it must keep its own special-cased
    // return-null behavior and must not trigger the same handler that a
    // real session expiry does.
    const handler = vi.fn();
    setUnauthorizedHandler(handler);
    globalThis.fetch = vi.fn().mockResolvedValue({
      ok: false,
      status: 401,
      text: async () => "",
      json: async () => null,
    });

    await expect(getMe()).resolves.toBeNull();
    expect(handler).not.toHaveBeenCalled();
  });

  it("getMe() still throws on a non-401, non-ok response", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue({
      ok: false,
      status: 500,
      text: async () => "",
      json: async () => null,
    });

    await expect(getMe()).rejects.toThrow("GET /api/players/me failed: 500");
  });
});
