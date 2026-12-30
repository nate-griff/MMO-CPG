import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import App from "./App";

describe("App", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
    localStorage.clear();
  });

  it("shows a login link when logged out", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue({
      ok: false,
      status: 401,
      json: async () => null,
    });
    render(<App />);

    expect(await screen.findByText("Log in with Discord")).toBeInTheDocument();
  });

  it("shows an empty items state when logged in with no items", async () => {
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => ({ id: "p1", username: "tester" }),
        }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => [],
        }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => ({ balance: 0 }) }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => ({ slots: 25, used: 0, nextBandCost: 50, atMax: false, slotsPerBand: 5 }),
        }),
      );

    render(<App />);

    expect(await screen.findByText("Welcome, tester")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Log out" })).toBeInTheDocument();
    expect(screen.getByText("No items yet.")).toBeInTheDocument();
    expect(screen.getByText("Coins: 0")).toBeInTheDocument();
    expect(screen.getByText("Vault: 0/25 slots")).toBeInTheDocument();
  });

  it("shows items when logged in with a non-empty item list", async () => {
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => ({ id: "p1", username: "tester" }),
        }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => [
            {
              id: "item-1",
              ownerId: "p1",
              category: "Weapon",
              subcategory: "Sword",
              tier: 1,
              stats: {},
              quantity: 1,
              originGame: "minecraft",
              originItemId: "sword-1",
              tags: [],
              vaultState: "Stored",
            },
          ],
        }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => ({ balance: 0 }) }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => ({ slots: 25, used: 0, nextBandCost: 50, atMax: false, slotsPerBand: 5 }),
        }),
      );

    render(<App />);

    expect(await screen.findByText("Welcome, tester")).toBeInTheDocument();
    expect(screen.getByText("Items")).toBeInTheDocument();
    expect(screen.getByText("Your items")).toBeInTheDocument();
    expect(screen.getByRole("listitem")).toBeInTheDocument();
    expect(screen.getByText("Sword")).toBeInTheDocument();
  });

  it("names checkout rows from the item list it already fetched", async () => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => ({ id: "p1", username: "tester" }) }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => [
            {
              id: "item-1",
              ownerId: "p1",
              category: "Weapon",
              subcategory: "Sword",
              tier: 10,
              material: "Netherite",
              stats: {},
              quantity: 1,
              originGame: "minecraft",
              originItemId: "minecraft:netherite_sword",
              tags: ["enchant:sharpness:5"],
              vaultState: "Stored",
            },
          ],
        }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => ({ balance: 0 }) }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => ({ slots: 25, used: 1, nextBandCost: 50, atMax: false, slotsPerBand: 5 }),
        }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => [{ itemId: "item-1", eligible: true }],
        }),
      );
    globalThis.fetch = fetchMock;

    render(<App />);

    await user.click(await screen.findByRole("button", { name: "Checkout" }));

    expect(
      await screen.findByText("Enchanted Netherite Sword (Sharpness V)"),
    ).toBeInTheDocument();
    // App's own getMyItems result is reused, so checkout costs one fetch only.
    expect(fetchMock).toHaveBeenCalledTimes(5);
  });

  it("shows an error message when fetch fails with a server error", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue({
      ok: false,
      status: 500,
      json: async () => null,
    });
    render(<App />);

    expect(await screen.findByText(/Error:/)).toBeInTheDocument();
  });

  it("buys slots and updates balance and capacity on success", async () => {
    const user = userEvent.setup();
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ id: "p1", username: "tester" }) }))
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => [] }))
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ balance: 100 }) }))
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => ({ slots: 25, used: 0, nextBandCost: 50, atMax: false, slotsPerBand: 5 }),
        }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => ({ slots: 30, used: 0, balance: 50 }) }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => ({ slots: 30, used: 0, nextBandCost: 58, atMax: false, slotsPerBand: 5 }),
        }),
      );

    render(<App />);

    const buyButton = await screen.findByRole("button", { name: /Buy \+5 slots \(50 coins\)/ });
    await user.click(buyButton);

    expect(await screen.findByText("Coins: 50")).toBeInTheDocument();
    expect(screen.getByText("Vault: 0/30 slots")).toBeInTheDocument();
    expect(
      await screen.findByRole("button", { name: /Buy \+5 slots \(58 coins\)/ }),
    ).toBeInTheDocument();
  });

  it("still reports the purchase when only the refresh after it fails", async () => {
    const user = userEvent.setup();
    vi.spyOn(console, "error").mockImplementation(() => {});
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ id: "p1", username: "tester" }) }))
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => [] }))
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ balance: 100 }) }))
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => ({ slots: 25, used: 0, nextBandCost: 50, atMax: false, slotsPerBand: 5 }),
        }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => ({ slots: 30, used: 0, balance: 50 }) }),
      )
      .mockImplementationOnce(() => Promise.resolve({ ok: false, status: 500, text: async () => "" }));

    render(<App />);

    await user.click(await screen.findByRole("button", { name: /Buy \+5 slots \(50 coins\)/ }));

    expect(await screen.findByText(/slots bought/i)).toBeInTheDocument();
    expect(screen.getByText("Coins: 50")).toBeInTheDocument();
    expect(screen.getByText("Vault: 0/30 slots")).toBeInTheDocument();
  });

  it("shows the rejection message when a purchase fails", async () => {
    const user = userEvent.setup();
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ id: "p1", username: "tester" }) }))
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => [] }))
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ balance: 0 }) }))
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => ({ slots: 25, used: 0, nextBandCost: 50, atMax: false, slotsPerBand: 5 }),
        }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: false, status: 400, text: async () => "insufficient balance" }),
      );

    render(<App />);

    const buyButton = await screen.findByRole("button", { name: /Buy \+5 slots \(50 coins\)/ });
    await user.click(buyButton);

    expect(await screen.findByText("insufficient balance")).toBeInTheDocument();
  });

  it("updates the visible balance after a shop buy without an extra wallet fetch", async () => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ id: "p1", username: "tester" }) }))
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => [] }))
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ balance: 100 }) }))
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => ({ slots: 25, used: 0, nextBandCost: 50, atMax: false, slotsPerBand: 5 }),
        }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => [{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }],
        }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => ({ balance: 93 }) }),
      )
      // The buy also triggers an items and capacity refetch (onItemsChanged) —
      // no wallet fetch is added.
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => [] }))
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => ({ slots: 25, used: 1, nextBandCost: 50, atMax: false, slotsPerBand: 5 }),
        }),
      );
    globalThis.fetch = fetchMock;

    render(<App />);

    expect(await screen.findByText("Coins: 100")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Shop" }));
    await user.click(await screen.findByRole("button", { name: /buy 1 coal/i }));

    expect(await screen.findByText("Coins: 93")).toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledTimes(8);
  });

  it("updates the visible balance after a shop sell", async () => {
    const user = userEvent.setup();
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ id: "p1", username: "tester" }) }))
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => [] }))
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ balance: 10 }) }))
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => ({ slots: 25, used: 0, nextBandCost: 50, atMax: false, slotsPerBand: 5 }),
        }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => [{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }],
        }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => ({ balance: 13 }) }),
      )
      // The sell also triggers an items and capacity refetch (onItemsChanged).
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => [] }))
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => ({ slots: 25, used: 0, nextBandCost: 50, atMax: false, slotsPerBand: 5 }),
        }),
      );

    render(<App />);

    expect(await screen.findByText("Coins: 10")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Shop" }));
    await user.click(await screen.findByRole("button", { name: /sell 1 coal/i }));

    expect(await screen.findByText("Coins: 13")).toBeInTheDocument();
  });

  it("refetches items after a shop buy so the Items tab reflects the updated list", async () => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ id: "p1", username: "tester" }) }))
      // Initial getMyItems: empty vault.
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => [] }))
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ balance: 100 }) }))
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => ({ slots: 25, used: 0, nextBandCost: 50, atMax: false, slotsPerBand: 5 }),
        }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => [{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }],
        }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => ({ balance: 93 }) }),
      )
      // Refetch triggered by onItemsChanged: a genuinely different list from
      // the empty one returned above, not just a second identical fetch.
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => [
            {
              id: "item-coal",
              ownerId: "p1",
              category: "Material",
              subcategory: "Coal",
              tier: 1,
              stats: {},
              quantity: 5,
              originGame: "minecraft",
              originItemId: "minecraft:coal",
              tags: [],
              vaultState: "Stored",
            },
          ],
        }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => ({ slots: 25, used: 1, nextBandCost: 50, atMax: false, slotsPerBand: 5 }),
        }),
      );
    globalThis.fetch = fetchMock;

    render(<App />);

    expect(await screen.findByText("Coins: 100")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Shop" }));
    await user.click(await screen.findByRole("button", { name: /buy 1 coal/i }));
    expect(await screen.findByText(/bought/i)).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Items" }));

    // The newly-rendered state reflects the second getMyItems call, not the
    // first — the item that didn't exist at initial load now shows up
    // without a page reload.
    expect(await screen.findByText("Coal")).toBeInTheDocument();
    expect(screen.queryByText("No items yet.")).not.toBeInTheDocument();
    expect(await screen.findByText("Vault: 1/25 slots")).toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledTimes(8);
  });

  it("refetches items after a checkout so the Items tab reflects the new vault state", async () => {
    const user = userEvent.setup();
    const storedItem = {
      id: "item-1",
      ownerId: "p1",
      category: "Weapon",
      subcategory: "Sword",
      tier: 1,
      stats: {},
      quantity: 1,
      originGame: "minecraft",
      originItemId: "minecraft:sword",
      tags: [],
      vaultState: "Stored",
    };
    // The refetch's list isn't a fresh copy of the first — the same row now
    // carries the state the checkout mutation actually produces server-side.
    const checkedOutItem = { ...storedItem, vaultState: "CheckedOut" };

    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ id: "p1", username: "tester" }) }))
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => [storedItem] }))
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ balance: 0 }) }))
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => ({ slots: 25, used: 1, nextBandCost: 50, atMax: false, slotsPerBand: 5 }),
        }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => [{ itemId: "item-1", eligible: true }] }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => ({ id: "session-1" }) }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => [checkedOutItem] }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => ({ slots: 25, used: 1, nextBandCost: 50, atMax: false, slotsPerBand: 5 }),
        }),
      );
    globalThis.fetch = fetchMock;

    render(<App />);

    await user.click(await screen.findByRole("button", { name: "Checkout" }));
    await user.click(await screen.findByLabelText("Sword"));
    await user.click(screen.getByRole("button", { name: /start checkout/i }));
    expect(await screen.findByText(/checkout started/i)).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Items" }));

    expect(await screen.findByText("CheckedOut")).toBeInTheDocument();
    expect(screen.queryByText("Stored")).not.toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledTimes(8);
  });

  it("drops back to the login screen when an authenticated call 401s after a successful initial load", async () => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ id: "p1", username: "tester" }) }))
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => [] }))
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ balance: 100 }) }))
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => ({ slots: 25, used: 0, nextBandCost: 50, atMax: false, slotsPerBand: 5 }),
        }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => [{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }],
        }),
      )
      // The session expired mid-use: this authenticated call (not getMe) 401s.
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: false, status: 401, text: async () => "" }),
      );
    globalThis.fetch = fetchMock;

    render(<App />);

    expect(await screen.findByText("Coins: 100")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Shop" }));
    await user.click(await screen.findByRole("button", { name: /buy 1 coal/i }));

    expect(await screen.findByText("Log in with Discord")).toBeInTheDocument();
    // Not a dead-end inline error left over from the failed request.
    expect(screen.queryByText(/failed: 401/)).not.toBeInTheDocument();
  });

  it("persists the selected view to localStorage and restores it on a fresh render", async () => {
    const user = userEvent.setup();
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ id: "p1", username: "tester" }) }))
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => [] }))
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ balance: 0 }) }))
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => ({ slots: 25, used: 0, nextBandCost: 50, atMax: false, slotsPerBand: 5 }),
        }),
      );

    const { unmount } = render(<App />);

    await user.click(await screen.findByRole("button", { name: "Shop" }));
    expect(await screen.findByText("Minecraft Resource Shop")).toBeInTheDocument();
    expect(localStorage.getItem("mmo-cpg:view")).toBe("shop");
    unmount();

    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ id: "p1", username: "tester" }) }))
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => [] }))
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ balance: 0 }) }))
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => ({ slots: 25, used: 0, nextBandCost: 50, atMax: false, slotsPerBand: 5 }),
        }),
      )
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => [] }));

    render(<App />);

    expect(await screen.findByText("Welcome, tester")).toBeInTheDocument();
    expect(await screen.findByText("Minecraft Resource Shop")).toBeInTheDocument();
  });

  it("falls back to the items view when localStorage holds an invalid value", async () => {
    localStorage.setItem("mmo-cpg:view", "garbage");
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ id: "p1", username: "tester" }) }))
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => [] }))
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ balance: 0 }) }))
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => ({ slots: 25, used: 0, nextBandCost: 50, atMax: false, slotsPerBand: 5 }),
        }),
      );

    render(<App />);

    expect(await screen.findByText("Welcome, tester")).toBeInTheDocument();
    expect(await screen.findByText("Your items")).toBeInTheDocument();
  });
});
