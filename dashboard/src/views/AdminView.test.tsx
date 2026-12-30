import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import AdminView from "./AdminView";

function jsonResponse(body: unknown, status = 200) {
  return Promise.resolve({
    ok: status >= 200 && status < 300,
    status,
    headers: new Headers(),
    json: async () => body,
    text: async () => JSON.stringify(body),
  });
}

function textResponse(text: string, status: number) {
  return Promise.resolve({ ok: status >= 200 && status < 300, status, text: async () => text });
}

const economyConfig = { startingSlots: 10, slotsPerBand: 2, bandBaseCost: 20, bandGrowthPercent: 10, maxSlots: 500, sellItemsPerMinute: 2000, sellItemsPerHour: 10000, sellCoinsPerHour: 500000 };

describe("AdminView", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it("loads and shows every panel for an admin", async () => {
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse(economyConfig))
      .mockImplementationOnce(() =>
        jsonResponse([{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }]),
      )
      .mockImplementationOnce(() =>
        jsonResponse([{ nativeItemId: "minecraft:coal", category: "Material", subcategory: "Coal", baseTier: 1 }]),
      )
      .mockImplementationOnce(() => jsonResponse([]))
      .mockImplementationOnce(() => jsonResponse([]))
      .mockImplementationOnce(() => jsonResponse([]));

    render(<AdminView />);

    expect(await screen.findByText("Economy config")).toBeInTheDocument();
    expect(await screen.findByText("Shop listings")).toBeInTheDocument();
    expect(await screen.findByText("Item catalog")).toBeInTheDocument();
    expect(await screen.findByText("Locked items")).toBeInTheDocument();
    expect(await screen.findByText("Game servers")).toBeInTheDocument();
    expect(await screen.findByText("Refused Stardew Valley mods")).toBeInTheDocument();
    expect(screen.getByLabelText("Starting slots")).toHaveValue(10);
  });

  it("opens the Players tab and keeps unsaved edits on the Vault tab", async () => {
    const user = userEvent.setup();
    const fetchMock = vi.fn((path: string) => {
      if (path === "/admin/economy-config") return jsonResponse(economyConfig);
      if (path === "/admin/players") return jsonResponse({ players: [], requests: [] });
      return jsonResponse([]);
    });
    globalThis.fetch = fetchMock as unknown as typeof fetch;

    render(<AdminView />);
    const slots = await screen.findByLabelText("Starting slots");
    await user.clear(slots);
    await user.type(slots, "25");
    expect(fetchMock.mock.calls.map(([path]) => path)).not.toContain("/admin/players");

    await user.click(screen.getByRole("button", { name: "Players" }));
    expect(await screen.findByText("No allowed players.")).toBeInTheDocument();
    expect(slots).not.toBeVisible();

    await user.click(screen.getByRole("button", { name: "Vault" }));
    expect(screen.getByLabelText("Starting slots")).toBeVisible();
    expect(screen.getByLabelText("Starting slots")).toHaveValue(25);
    expect(screen.queryByText("No allowed players.")).not.toBeInTheDocument();
  });

  it("shows an access-denied message on a 403, not a crash", async () => {
    globalThis.fetch = vi.fn().mockImplementationOnce(() => textResponse("forbidden", 403));

    render(<AdminView />);

    expect(await screen.findByText("You don't have admin access.")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Log out" })).toBeInTheDocument();
  });

  it("shows a generic error message on a non-403 failure", async () => {
    globalThis.fetch = vi.fn().mockImplementationOnce(() => textResponse("internal error", 500));

    render(<AdminView />);

    expect(await screen.findByText(/Error:/)).toBeInTheDocument();
  });

  it("shows a login link on a 401, not a generic error", async () => {
    globalThis.fetch = vi.fn().mockImplementationOnce(() => textResponse("unauthenticated", 401));

    render(<AdminView />);

    const link = await screen.findByRole("link", { name: "Log in with Discord" });
    expect(link).toHaveAttribute("href", "/auth/discord/login");
    expect(screen.queryByText(/Error:/)).not.toBeInTheDocument();
  });
});
