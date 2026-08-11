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
      );
    globalThis.fetch = fetchMock;

    render(<App />);

    expect(await screen.findByText("Coins: 100")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Shop" }));
    await user.click(await screen.findByRole("button", { name: /buy 1 coal/i }));

    expect(await screen.findByText("Coins: 93")).toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledTimes(6);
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
      );

    render(<App />);

    expect(await screen.findByText("Coins: 10")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Shop" }));
    await user.click(await screen.findByRole("button", { name: /sell 1 coal/i }));

    expect(await screen.findByText("Coins: 13")).toBeInTheDocument();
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
