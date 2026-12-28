import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import CheckoutView from "./CheckoutView";
import type { CanonicalItem } from "../api";

function makeItem(overrides: Partial<CanonicalItem> = {}): CanonicalItem {
  return {
    id: "item-1",
    ownerId: "p1",
    category: "Weapon",
    subcategory: "Sword",
    tier: 10,
    stats: {},
    quantity: 1,
    originGame: "minecraft",
    originItemId: "minecraft:netherite_sword",
    tags: [],
    vaultState: "Stored",
    ...overrides,
  };
}

describe("CheckoutView", () => {
  beforeEach(() => vi.restoreAllMocks());

  it("lists eligible items by name and creates a session on selection", async () => {
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => [
            { itemId: "item-1", eligible: true },
            { itemId: "item-2", eligible: false, reason: "tier too high" },
          ],
        }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => ({ id: "session-1" }) }),
      );

    const items = [
      makeItem({ id: "item-1", material: "Netherite", tags: ["enchant:sharpness:5"] }),
      makeItem({ id: "item-2", subcategory: "Pickaxe", material: "Diamond", tier: 8 }),
    ];

    render(<CheckoutView items={items} />);

    expect(
      await screen.findByText("Enchanted Netherite Sword (Sharpness V)"),
    ).toBeInTheDocument();
    expect(screen.getByText("Diamond Pickaxe")).toBeInTheDocument();
    expect(screen.getByText(/tier too high/)).toBeInTheDocument();
    // The tier stays visible so a cross-game item still reads as a tier-N thing.
    expect(screen.getByText("T10")).toBeInTheDocument();
    // The raw id is exactly what this view used to show and must be gone.
    expect(screen.queryByText("item-1")).not.toBeInTheDocument();

    await userEvent.click(
      screen.getByLabelText("Enchanted Netherite Sword (Sharpness V)"),
    );
    await userEvent.click(screen.getByRole("button", { name: /start checkout/i }));

    expect(await screen.findByText(/checkout started/i)).toBeInTheDocument();
  });

  it("falls back to the raw id when eligibility mentions an item the list does not have", async () => {
    globalThis.fetch = vi.fn().mockImplementationOnce(() =>
      Promise.resolve({
        ok: true,
        status: 200,
        json: async () => [{ itemId: "ghost-item", eligible: true }],
      }),
    );

    // An item can be checked out by another action between the item fetch and
    // this eligibility fetch — the row must still render, not crash or vanish.
    render(<CheckoutView items={[]} />);

    expect(await screen.findByText("ghost-item")).toBeInTheDocument();
    expect(screen.getByRole("checkbox")).toBeEnabled();
  });

  it("disables Start Checkout while a checkout is in flight, and drops the checked-out row once it succeeds", async () => {
    let resolveSession: (value: unknown) => void = () => {};
    const sessionResponse = new Promise((resolve) => {
      resolveSession = resolve;
    });

    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => [{ itemId: "item-1", eligible: true }],
        }),
      )
      .mockImplementationOnce(() => sessionResponse);

    render(<CheckoutView items={[makeItem({ id: "item-1" })]} />);

    await userEvent.click(await screen.findByLabelText("Sword"));
    const checkoutButton = screen.getByRole("button", { name: /start checkout/i });
    expect(checkoutButton).toBeEnabled();

    await userEvent.click(checkoutButton);

    // The request is still pending: the button must already be disabled, not
    // just momentarily busy during the synchronous part of the handler.
    expect(checkoutButton).toBeDisabled();

    // A second click while disabled must not fire a second request — native
    // disabled buttons don't dispatch click events at all.
    await userEvent.click(checkoutButton);
    expect(globalThis.fetch).toHaveBeenCalledTimes(2);

    resolveSession({ ok: true, status: 200, json: async () => ({ id: "session-1" }) });

    expect(await screen.findByText(/checkout started/i)).toBeInTheDocument();
    // The item has left the vault: nothing to select, so nothing to submit.
    expect(screen.queryByLabelText("Sword")).not.toBeInTheDocument();
    expect(checkoutButton).toBeDisabled();
    expect(globalThis.fetch).toHaveBeenCalledTimes(2);
  });

  it("calls onItemsChanged after a successful checkout", async () => {
    const onItemsChanged = vi.fn();
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => [{ itemId: "item-1", eligible: true }],
        }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => ({ id: "session-1" }) }),
      );

    render(
      <CheckoutView
        items={[makeItem({ id: "item-1" })]}
        onItemsChanged={onItemsChanged}
      />,
    );

    await userEvent.click(await screen.findByLabelText("Sword"));
    expect(onItemsChanged).not.toHaveBeenCalled();

    await userEvent.click(screen.getByRole("button", { name: /start checkout/i }));

    expect(await screen.findByText(/checkout started/i)).toBeInTheDocument();
    expect(onItemsChanged).toHaveBeenCalledTimes(1);
  });

  it("does not call onItemsChanged when checkout fails", async () => {
    const onItemsChanged = vi.fn();
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => [{ itemId: "item-1", eligible: true }],
        }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: false, status: 400, text: async () => "item no longer stored" }),
      );

    render(
      <CheckoutView
        items={[makeItem({ id: "item-1" })]}
        onItemsChanged={onItemsChanged}
      />,
    );

    await userEvent.click(await screen.findByLabelText("Sword"));
    await userEvent.click(screen.getByRole("button", { name: /start checkout/i }));

    expect(await screen.findByText("item no longer stored")).toBeInTheDocument();
    // The selection survives a failure, so the player can try again.
    expect(screen.getByLabelText("Sword")).toBeChecked();
    expect(screen.getByRole("button", { name: /start checkout/i })).toBeEnabled();
    expect(onItemsChanged).not.toHaveBeenCalled();
  });

  it("shows the stack size for stacked items", async () => {
    globalThis.fetch = vi.fn().mockImplementationOnce(() =>
      Promise.resolve({
        ok: true,
        status: 200,
        json: async () => [{ itemId: "item-3", eligible: true }],
      }),
    );

    render(
      <CheckoutView
        items={[
          makeItem({ id: "item-3", category: "Resource", subcategory: "Coal", tier: 1, quantity: 64 }),
        ]}
      />,
    );

    expect(await screen.findByText("Coal")).toBeInTheDocument();
    expect(screen.getByText("x64")).toBeInTheDocument();
  });
});
