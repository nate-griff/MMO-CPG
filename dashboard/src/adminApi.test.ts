import { describe, it, expect, vi, beforeEach } from "vitest";
import {
  AdminAccessDeniedError,
  AdminUnauthenticatedError,
  getEconomyConfig,
  putEconomyConfig,
  getAdminShopListings,
  putAdminShopListings,
  getGameItemMappings,
  putGameItemMappings,
  getLockedItems,
  resolveLockedItem,
} from "./adminApi";

function jsonResponse(body: unknown, status = 200) {
  return Promise.resolve({
    ok: status >= 200 && status < 300,
    status,
    json: async () => body,
    text: async () => (typeof body === "string" ? body : JSON.stringify(body)),
  });
}

function textResponse(text: string, status: number) {
  return Promise.resolve({
    ok: status >= 200 && status < 300,
    status,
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
      }),
    );
    globalThis.fetch = fetchMock;

    const cfg = await getEconomyConfig();

    expect(cfg.startingSlots).toBe(10);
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
    })).rejects.toThrow("invalid economy config values");
  });

  it("sends PUT with Content-Type: application/json and the serialized body for economy config", async () => {
    const fetchMock = vi.fn().mockImplementationOnce(() =>
      jsonResponse({ startingSlots: 5, slotsPerBand: 1, bandBaseCost: 10, bandGrowthPercent: 5, maxSlots: 100 }),
    );
    globalThis.fetch = fetchMock;

    await putEconomyConfig({ startingSlots: 5, slotsPerBand: 1, bandBaseCost: 10, bandGrowthPercent: 5, maxSlots: 100 });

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
    });
  });

  it("surfaces the vault's plain-text validation message for shop replace", async () => {
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => textResponse("buyPrice must exceed sellPrice for every listing", 400));

    await expect(
      putAdminShopListings("minecraft", [{ category: "Material", subcategory: "Coal", sellPrice: 10, buyPrice: 5 }]),
    ).rejects.toThrow("buyPrice must exceed sellPrice for every listing");
  });

  it("fetches admin shop listings from the game-scoped relative path", async () => {
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() =>
        jsonResponse([{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }]),
      );
    globalThis.fetch = fetchMock;

    const listings = await getAdminShopListings("minecraft");

    expect(listings).toHaveLength(1);
    const [url] = fetchMock.mock.calls[0];
    expect(url).toBe("/admin/shop/minecraft");
  });

  it("sends PUT for game item mappings with credentials included", async () => {
    const fetchMock = vi.fn().mockImplementationOnce(() => jsonResponse([]));
    globalThis.fetch = fetchMock;

    await putGameItemMappings("minecraft", [
      { nativeItemId: "minecraft:coal", category: "Material", subcategory: "Coal", baseTier: 1 },
    ]);

    const [url, init] = fetchMock.mock.calls[0];
    expect(url).toBe("/admin/game-item-mappings/minecraft");
    expect(init).toMatchObject({ method: "PUT", credentials: "include" });
  });

  it("fetches game item mappings from the game-scoped relative path", async () => {
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() =>
        jsonResponse([{ nativeItemId: "minecraft:coal", category: "Material", subcategory: "Coal", baseTier: 1 }]),
      );
    globalThis.fetch = fetchMock;

    const mappings = await getGameItemMappings("minecraft");

    expect(mappings).toHaveLength(1);
    const [url] = fetchMock.mock.calls[0];
    expect(url).toBe("/admin/game-item-mappings/minecraft");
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
});
