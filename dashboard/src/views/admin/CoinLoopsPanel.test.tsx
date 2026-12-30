import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import CoinLoopsPanel from "./CoinLoopsPanel";

const response = (body: unknown) => Promise.resolve({ ok: true, status: 200, json: async () => body, text: async () => "" });

describe("CoinLoopsPanel", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it("checks only when asked, and lists what pays", async () => {
    const fetchMock = vi.fn(() =>
      response({ loops: [{ how: "Trade to a butcher", from: { rabbit: 4 }, to: { emerald: 1 }, cost: 56, paid: 220 }] }),
    );
    globalThis.fetch = fetchMock as unknown as typeof fetch;
    const user = userEvent.setup();

    render(<CoinLoopsPanel gameId="minecraft" />);
    expect(fetchMock).not.toHaveBeenCalled();
    await user.click(screen.getByRole("button", { name: "Check prices" }));

    expect(await screen.findByText("4 x rabbit")).toBeInTheDocument();
    expect(screen.getByText("220")).toBeInTheDocument();
  });
});
