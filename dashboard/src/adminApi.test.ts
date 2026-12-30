import { describe, it, expect, vi, beforeEach } from "vitest";
import {
  AdminAccessDeniedError,
  AdminEditConflictError,
  AdminUnauthenticatedError,
  getEconomyConfig,
  putEconomyConfig,
  getAdminShopListings,
  putAdminShopListings,
  getGameItemMappings,
  putGameItemMappings,
  getLockedItems,
  resolveLockedItem,
  getPlayers,
  addPlayer,
  removePlayer,
  dismissAccessRequest,
  restoreBackup,
} from "./adminApi";

function jsonResponse(body: unknown, status = 200, headers: Record<string, string> = {}) {
  return Promise.resolve({
    ok: status >= 200 && status < 300,
    status,
    headers: new Headers(headers),
    json: async () => body,
    text: async () => (typeof body === "string" ? body : JSON.stringify(body)),
  });
}

function textResponse(text: string, status: number) {
  return Promise.resolve({
    ok: status >= 200 && status < 300,
    status,
    headers: new Headers(),
    text: async () => text,
    json: async () => {
      throw new Error("not json");
    },
  });
}

describe("adminApi", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it("fetches economy config from a plain relative path with credentials included", async () => {
    const fetchMock = vi.fn().mockImplementationOnce(() =>
      jsonResponse({
        startingSlots: 10,
        slotsPerBand: 2,
        bandBaseCost: 20,
        bandGrowthPercent: 10,
        maxSlots: 500,
      sellItemsPerMinute: 2000,
      sellItemsPerHour: 10000,
      sellCoinsPerHour: 500000,
      }),
    );
    globalThis.fetch = fetchMock;

    const { config, etag } = await getEconomyConfig();

    expect(config.startingSlots).toBe(10);
    expect(etag).toBeNull();
    const [url, init] = fetchMock.mock.calls[0];
    expect(url).toBe("/admin/economy-config");
    expect(init).toMatchObject({ credentials: "include" });
  });

  it("throws AdminAccessDeniedError on a 403 from an admin endpoint", async () => {
    globalThis.fetch = vi.fn().mockImplementationOnce(() => textResponse("forbidden", 403));

    await expect(getEconomyConfig()).rejects.toBeInstanceOf(AdminAccessDeniedError);
  });

  it("throws AdminUnauthenticatedError on a 401 from an admin endpoint", async () => {
    globalThis.fetch = vi.fn().mockImplementationOnce(() => textResponse("unauthenticated", 401));

    await expect(getEconomyConfig()).rejects.toBeInstanceOf(AdminUnauthenticatedError);
  });

  it("surfaces the vault's plain-text validation message on a 400", async () => {
    globalThis.fetch = vi.fn().mockImplementationOnce(() => textResponse("invalid economy config values", 400));

    await expect(putEconomyConfig({
      startingSlots: 0,
      slotsPerBand: 2,
      bandBaseCost: 20,
      bandGrowthPercent: 10,
      maxSlots: 500,
      sellItemsPerMinute: 2000,
      sellItemsPerHour: 10000,
      sellCoinsPerHour: 500000,
    }, null)).rejects.toThrow("invalid economy config values");
  });

  it("sends PUT with Content-Type: application/json and the serialized body for economy config", async () => {
    const fetchMock = vi.fn().mockImplementationOnce(() =>
      jsonResponse({ startingSlots: 5, slotsPerBand: 1, bandBaseCost: 10, bandGrowthPercent: 5, maxSlots: 100, sellItemsPerMinute: 2000, sellItemsPerHour: 10000, sellCoinsPerHour: 500000 }),
    );
    globalThis.fetch = fetchMock;

    await putEconomyConfig({ startingSlots: 5, slotsPerBand: 1, bandBaseCost: 10, bandGrowthPercent: 5, maxSlots: 100, sellItemsPerMinute: 2000, sellItemsPerHour: 10000, sellCoinsPerHour: 500000 }, null);

    const [url, init] = fetchMock.mock.calls[0];
    expect(url).toBe("/admin/economy-config");
    expect(init).toMatchObject({
      method: "PUT",
      credentials: "include",
      headers: { "Content-Type": "application/json" },
    });
    expect(JSON.parse(init.body)).toEqual({
      startingSlots: 5,
      slotsPerBand: 1,
      bandBaseCost: 10,
      bandGrowthPercent: 5,
      maxSlots: 100,
      sellItemsPerMinute: 2000,
      sellItemsPerHour: 10000,
      sellCoinsPerHour: 500000,
    });
  });

  it("sends the economy config's version as If-Match and raises a conflict on 409", async () => {
    const config = { startingSlots: 5, slotsPerBand: 1, bandBaseCost: 10, bandGrowthPercent: 5, maxSlots: 100, sellItemsPerMinute: 2000, sellItemsPerHour: 10000, sellCoinsPerHour: 500000 };
    const fetchMock = vi.fn().mockImplementationOnce(() => textResponse("changed, reload", 409));
    globalThis.fetch = fetchMock;

    await expect(putEconomyConfig(config, '"v1"')).rejects.toBeInstanceOf(AdminEditConflictError);
    expect(fetchMock.mock.calls[0][1].headers["If-Match"]).toBe('"v1"');
  });

  it("surfaces the vault's plain-text validation message for shop replace", async () => {
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => textResponse("buyPrice must exceed sellPrice for every listing", 400));

    await expect(
      putAdminShopListings("minecraft", [{ category: "Material", subcategory: "Coal", sellPrice: 10, buyPrice: 5 }], null),
    ).rejects.toThrow("buyPrice must exceed sellPrice for every listing");
  });

  it("fetches admin shop listings from the game-scoped relative path", async () => {
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() =>
        jsonResponse([{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }], 200, { ETag: '"v1"' }),
      );
    globalThis.fetch = fetchMock;

    const listings = await getAdminShopListings("minecraft");

    expect(listings.rows).toHaveLength(1);
    expect(listings.etag).toBe('"v1"');
    const [url] = fetchMock.mock.calls[0];
    expect(url).toBe("/admin/shop/minecraft");
  });

  it("sends PUT for game item mappings with credentials included", async () => {
    const fetchMock = vi.fn().mockImplementationOnce(() => jsonResponse([]));
    globalThis.fetch = fetchMock;

    await putGameItemMappings("minecraft", [
      { nativeItemId: "minecraft:coal", category: "Material", subcategory: "Coal", baseTier: 1 },
    ], null);

    const [url, init] = fetchMock.mock.calls[0];
    expect(url).toBe("/admin/game-item-mappings/minecraft");
    expect(init).toMatchObject({ method: "PUT", credentials: "include" });
    // No known version: the header is left out rather than sent empty.
    expect(init.headers).not.toHaveProperty("If-Match");
  });

  it("fetches game item mappings from the game-scoped relative path", async () => {
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() =>
        jsonResponse([{ nativeItemId: "minecraft:coal", category: "Material", subcategory: "Coal", baseTier: 1 }]),
      );
    globalThis.fetch = fetchMock;

    const mappings = await getGameItemMappings("minecraft");

    expect(mappings.rows).toHaveLength(1);
    expect(mappings.etag).toBeNull();
    const [url] = fetchMock.mock.calls[0];
    expect(url).toBe("/admin/game-item-mappings/minecraft");
  });

  it("sends the loaded version as If-Match and resolves to the saved one", async () => {
    const fetchMock = vi.fn().mockImplementationOnce(() => jsonResponse({}, 200, { ETag: '"v2"' }));
    globalThis.fetch = fetchMock;

    await expect(putAdminShopListings("minecraft", [], '"v1"')).resolves.toBe('"v2"');

    expect(fetchMock.mock.calls[0][1].headers).toEqual({ "Content-Type": "application/json", "If-Match": '"v1"' });
  });

  it("throws AdminEditConflictError with the vault's message on a 409 from a replace", async () => {
    globalThis.fetch = vi.fn().mockImplementation(() => textResponse("changed after you loaded it", 409));

    const save = putGameItemMappings("minecraft", [], '"v1"');

    await expect(save).rejects.toBeInstanceOf(AdminEditConflictError);
    await expect(save).rejects.toThrow("changed after you loaded it");
  });

  it("fetches locked items", async () => {
    const fetchMock = vi.fn().mockImplementationOnce(() => jsonResponse([]));
    globalThis.fetch = fetchMock;

    expect(await getLockedItems()).toEqual([]);
    expect(fetchMock.mock.calls[0][0]).toBe("/admin/locked-items");
  });

  it("posts the chosen action when resolving a locked item", async () => {
    const fetchMock = vi.fn().mockImplementationOnce(() => textResponse("", 200));
    globalThis.fetch = fetchMock;

    await resolveLockedItem("item-1", "discard");

    const [url, init] = fetchMock.mock.calls[0];
    expect(url).toBe("/admin/locked-items/item-1/resolve");
    expect(init).toMatchObject({ method: "POST", credentials: "include" });
    expect(JSON.parse(init.body)).toEqual({ action: "discard" });
  });

  it("fetches the player list", async () => {
    const fetchMock = vi.fn().mockImplementationOnce(() => jsonResponse({ players: [], requests: [] }));
    globalThis.fetch = fetchMock;

    expect(await getPlayers()).toEqual({ players: [], requests: [] });
    expect(fetchMock.mock.calls[0][0]).toBe("/admin/players");
    expect(fetchMock.mock.calls[0][1]).toMatchObject({ credentials: "include" });
  });

  it("resolves to null when the vault has no player list", async () => {
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => textResponse("404 page not found", 404))
      // What the Go vault really sends: its admin page, for any unknown path.
      .mockImplementationOnce(() =>
        jsonResponse("<!doctype html>", 200, { "Content-Type": "text/html; charset=utf-8" }),
      );

    expect(await getPlayers()).toBeNull();
    expect(await getPlayers()).toBeNull();
  });

  it.each([
    { name: "adds a player", call: () => addPlayer({ discordId: "123" }), url: "/admin/players", method: "POST" },
    { name: "removes a player", call: () => removePlayer("123"), url: "/admin/players/123", method: "DELETE" },
    {
      name: "dismisses a request",
      call: () => dismissAccessRequest("123"),
      url: "/admin/access-requests/123",
      method: "DELETE",
    },
  ])("$name, and surfaces the vault's message on failure", async ({ call, url, method }) => {
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => textResponse("", 200))
      .mockImplementationOnce(() => textResponse("no such player", 404));
    globalThis.fetch = fetchMock;

    await call();
    expect(fetchMock.mock.calls[0][0]).toBe(url);
    expect(fetchMock.mock.calls[0][1]).toMatchObject({ method, credentials: "include" });
    await expect(call()).rejects.toThrow("no such player");
  });
});

describe("restoreBackup", () => {
  const refusedWith = (message: string) => {
    globalThis.fetch = vi.fn().mockImplementation(async () => new Response(message + "\n", { status: 403 }));
  };

  it("asks for a fresh sign-in when the old one is too old", async () => {
    refusedWith("sign in again first, then restore");
    await expect(restoreBackup("{}", false)).rejects.toThrow("Log out, sign in again, then restore.");
  });

  it("still says an account without admin access has none", async () => {
    refusedWith("forbidden");
    await expect(restoreBackup("{}", false)).rejects.toBeInstanceOf(AdminAccessDeniedError);
  });
});
