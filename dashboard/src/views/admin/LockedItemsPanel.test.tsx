import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import LockedItemsPanel from "./LockedItemsPanel";

function jsonResponse(body: unknown, status = 200) {
  return Promise.resolve({ ok: status >= 200 && status < 300, status, json: async () => body, text: async () => JSON.stringify(body) });
}

function textResponse(text: string, status: number) {
  return Promise.resolve({ ok: status >= 200 && status < 300, status, text: async () => text });
}

const sword = {
  id: "item-1",
  ownerId: "player-2",
  ownerUsername: "miner",
  category: "Weapon",
  subcategory: "Sword",
  material: "Diamond",
  quantity: 1,
  originGame: "minecraft",
  sessionId: "session-1",
};

describe("LockedItemsPanel", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it("lists locked items with their owner and session", async () => {
    globalThis.fetch = vi.fn().mockImplementationOnce(() => jsonResponse([sword]));

    render(<LockedItemsPanel />);

    for (const text of ["miner", "Weapon", "Sword", "Diamond", "minecraft", "session-1"]) {
      expect(await screen.findByText(text)).toBeInTheDocument();
    }
  });

  it("says so when nothing is locked", async () => {
    globalThis.fetch = vi.fn().mockImplementationOnce(() => jsonResponse([]));

    render(<LockedItemsPanel />);

    expect(await screen.findByText("No locked items.")).toBeInTheDocument();
  });

  it.each([
    { button: "Return to vault", action: "return", warning: /still has this item in game, returning it creates a duplicate/ },
    { button: "Discard", action: "discard", warning: /deletes this item from the vault/ },
  ])("$button warns, then resolves the item and drops the row", async ({ button, action, warning }) => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse([sword]))
      .mockImplementationOnce(() => textResponse("", 200));
    globalThis.fetch = fetchMock;
    const confirmSpy = vi.spyOn(window, "confirm").mockReturnValue(true);

    render(<LockedItemsPanel />);
    await user.click(await screen.findByRole("button", { name: button }));

    expect(confirmSpy).toHaveBeenCalledWith(expect.stringMatching(warning));
    expect(await screen.findByText("No locked items.")).toBeInTheDocument();
    const [url, init] = fetchMock.mock.calls[1];
    expect(url).toBe("/admin/locked-items/item-1/resolve");
    expect(JSON.parse(init.body)).toEqual({ action });
  });

  it.each(["Return to vault", "Discard"])("%s sends nothing when the confirmation is declined", async (button) => {
    const user = userEvent.setup();
    const fetchMock = vi.fn().mockImplementationOnce(() => jsonResponse([sword]));
    globalThis.fetch = fetchMock;
    vi.spyOn(window, "confirm").mockReturnValue(false);

    render(<LockedItemsPanel />);
    await user.click(await screen.findByRole("button", { name: button }));

    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(screen.getByText("Sword")).toBeInTheDocument();
  });

  it("shows the vault's message and keeps the row when resolving fails", async () => {
    const user = userEvent.setup();
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse([sword]))
      .mockImplementationOnce(() => textResponse("item is no longer locked", 409));
    vi.spyOn(window, "confirm").mockReturnValue(true);

    render(<LockedItemsPanel />);
    await user.click(await screen.findByRole("button", { name: "Return to vault" }));

    expect(await screen.findByText("item is no longer locked")).toBeInTheDocument();
    expect(screen.getByText("Sword")).toBeInTheDocument();
  });
});
