import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import ShopView from "./ShopView";

describe("ShopView", () => {
  beforeEach(() => vi.restoreAllMocks());

  it("lists listings and sells one on click", async () => {
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => [{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }] }),
      )
      .mockImplementationOnce(() => Promise.resolve({ ok: true, status: 200, text: async () => "" }));

    render(<ShopView />);

    expect(await screen.findByRole("button", { name: /sell 1 coal/i })).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: /sell 1 coal/i }));

    expect(await screen.findByText(/sold/i)).toBeInTheDocument();
  });
});
