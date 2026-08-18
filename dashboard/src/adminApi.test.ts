import { describe, it, expect, vi, beforeEach } from "vitest";
import {
  AdminAccessDeniedError,
  getEconomyConfig,
  putEconomyConfig,
  getAdminShopListings,
  putAdminShopListings,
  getGameItemMappings,
  putGameItemMappings,
  _resetAdminBaseUrlCacheForTests,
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
    _resetAdminBaseUrlCacheForTests();
    // window.location in jsdom defaults to http://localhost:3000
  });

  it("fetches the admin port and builds the admin base URL from it", async () => {
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse({ port: "8081" }))
      .mockImplementationOnce(() =>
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
    expect(fetchMock).toHaveBeenNthCalledWith(1, "/api/admin-port", { credentials: "include" });
    const [url, init] = fetchMock.mock.calls[1];
    expect(url).toBe(`${window.location.protocol}//${window.location.hostname}:8081/admin/economy-config`);
    expect(init).toMatchObject({ credentials: "include" });
  });

  it("fetches the admin port only once across multiple admin calls", async () => {
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse({ port: "8081" }))
      .mockImplementationOnce(() =>
        jsonResponse([{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }]),
      )
      .mockImplementationOnce(() => jsonResponse([]));
    globalThis.fetch = fetchMock;

    await getAdminShopListings("minecraft");
    await getGameItemMappings("minecraft");

    const portCalls = fetchMock.mock.calls.filter(([url]) => url === "/api/admin-port");
    expect(portCalls).toHaveLength(1);
    expect(fetchMock).toHaveBeenCalledTimes(3);
  });

  it("throws AdminAccessDeniedError on a 403 from an admin endpoint", async () => {
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse({ port: "8081" }))
      .mockImplementationOnce(() => textResponse("forbidden", 403));

    await expect(getEconomyConfig()).rejects.toBeInstanceOf(AdminAccessDeniedError);
  });

  it("surfaces the vault's plain-text validation message on a 400", async () => {
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse({ port: "8081" }))
      .mockImplementationOnce(() => textResponse("invalid economy config values", 400));

    await expect(putEconomyConfig({
      startingSlots: 0,
      slotsPerBand: 2,
      bandBaseCost: 20,
      bandGrowthPercent: 10,
      maxSlots: 500,
    })).rejects.toThrow("invalid economy config values");
  });

  it("sends PUT with Content-Type: application/json and the serialized body for economy config", async () => {
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse({ port: "8081" }))
      .mockImplementationOnce(() =>
        jsonResponse({ startingSlots: 5, slotsPerBand: 1, bandBaseCost: 10, bandGrowthPercent: 5, maxSlots: 100 }),
      );
    globalThis.fetch = fetchMock;

    await putEconomyConfig({ startingSlots: 5, slotsPerBand: 1, bandBaseCost: 10, bandGrowthPercent: 5, maxSlots: 100 });

    const [, init] = fetchMock.mock.calls[1];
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
      .mockImplementationOnce(() => jsonResponse({ port: "8081" }))
      .mockImplementationOnce(() => textResponse("buyPrice must exceed sellPrice for every listing", 400));

    await expect(
      putAdminShopListings("minecraft", [{ category: "Material", subcategory: "Coal", sellPrice: 10, buyPrice: 5 }]),
    ).rejects.toThrow("buyPrice must exceed sellPrice for every listing");
  });

  it("sends PUT for game item mappings with credentials included", async () => {
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse({ port: "8081" }))
      .mockImplementationOnce(() => jsonResponse([]));
    globalThis.fetch = fetchMock;

    await putGameItemMappings("minecraft", [
      { nativeItemId: "minecraft:coal", category: "Material", subcategory: "Coal", baseTier: 1 },
    ]);

    const [url, init] = fetchMock.mock.calls[1];
    expect(url).toContain("/admin/game-item-mappings/minecraft");
    expect(init).toMatchObject({ method: "PUT", credentials: "include" });
  });

  it("clears the cached admin base URL after a failed port fetch, so a later call retries", async () => {
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => textResponse("server error", 500))
      .mockImplementationOnce(() => jsonResponse({ port: "8081" }))
      .mockImplementationOnce(() =>
        jsonResponse({ startingSlots: 1, slotsPerBand: 1, bandBaseCost: 1, bandGrowthPercent: 0, maxSlots: 1 }),
      );
    globalThis.fetch = fetchMock;

    await expect(getEconomyConfig()).rejects.toThrow();
    const cfg = await getEconomyConfig();
    expect(cfg.startingSlots).toBe(1);
    expect(fetchMock).toHaveBeenCalledTimes(3);
  });
});
