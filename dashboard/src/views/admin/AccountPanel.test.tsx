import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import AccountPanel from "./AccountPanel";

const account = {
  id: "p1",
  username: "miner",
  joinedAt: "2026-12-30T12:00:00Z",
  suspension: null as { reason: string; at: string } | null,
  balance: 75,
  items: [{ id: "i1", category: "Weapon", subcategory: "Sword", material: "Iron", tier: 4, quantity: 1, originGame: "minecraft", state: "Stored" }],
  transactions: [
    { at: "2026-12-30T13:00:00Z", amount: -25, balanceAfter: 75, reason: "shop_buy", gameId: "minecraft", subcategory: "Coal", quantity: 3 },
  ],
  sessions: [],
};

const response = (body: unknown) => Promise.resolve({ ok: true, status: 200, json: async () => body, text: async () => "" });

describe("AccountPanel", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it("shows the vault and history, and suspends with a reason", async () => {
    const calls: [string, string | undefined][] = [];
    let suspended = false;
    globalThis.fetch = vi.fn((path: string, init?: RequestInit) => {
      calls.push([path, init?.body as string | undefined]);
      if (path.endsWith("/suspend")) suspended = true;
      return response({ ...account, suspension: suspended ? { reason: "griefing", at: account.joinedAt } : null });
    }) as unknown as typeof fetch;
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const onChange = vi.fn();
    const user = userEvent.setup();

    render(<AccountPanel playerId="p1" onClose={() => {}} onChange={onChange} />);

    expect(await screen.findByText(/Bought: 3 x Coal/)).toBeInTheDocument();
    expect(screen.getByText("Iron Sword")).toBeInTheDocument();
    await user.type(screen.getByLabelText(/Reason/), "griefing");
    await user.click(screen.getByRole("button", { name: "Suspend" }));

    expect(await screen.findByRole("button", { name: "Lift suspension" })).toBeInTheDocument();
    expect(calls[1]).toEqual(["/admin/accounts/p1/suspend", JSON.stringify({ reason: "griefing" })]);
    expect(onChange).toHaveBeenCalled();
  });
});
