import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import CheckoutView from "./CheckoutView";

describe("CheckoutView", () => {
  beforeEach(() => vi.restoreAllMocks());

  it("lists eligible items and creates a session on selection", async () => {
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => [{ itemId: "item-1", eligible: true }, { itemId: "item-2", eligible: false, reason: "tier too high" }],
        }),
      )
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, json: async () => ({ id: "session-1" }) }));

    render(<CheckoutView />);

    expect(await screen.findByText("item-1")).toBeInTheDocument();
    expect(screen.getByText(/tier too high/)).toBeInTheDocument();

    await userEvent.click(screen.getByLabelText("item-1"));
    await userEvent.click(screen.getByRole("button", { name: /start checkout/i }));

    expect(await screen.findByText(/checkout started/i)).toBeInTheDocument();
  });
});
