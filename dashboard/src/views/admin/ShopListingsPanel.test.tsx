import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import ShopListingsPanel from "./ShopListingsPanel";

function jsonResponse(body: unknown, status = 200) {
  return Promise.resolve({ ok: status >= 200 && status < 300, status, json: async () => body, text: async () => JSON.stringify(body) });
}

function textResponse(text: string, status: number) {
  return Promise.resolve({ ok: status >= 200 && status < 300, status, text: async () => text });
}

describe("ShopListingsPanel", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it("loads existing listings and adds a new row", async () => {
    const user = userEvent.setup();
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() =>
        jsonResponse([{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }]),
      );

    render(<ShopListingsPanel gameId="minecraft" />);

    expect(await screen.findByDisplayValue("Coal")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: /add row/i }));

    expect(screen.getByLabelText("shop-category-1")).toBeInTheDocument();
  });

  it("surfaces the vault's buyPrice/sellPrice validation error on save", async () => {
    const user = userEvent.setup();
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse([{ category: "Material", subcategory: "Coal", sellPrice: 10, buyPrice: 5 }]))
      .mockImplementationOnce(() => textResponse("buyPrice must exceed sellPrice for every listing", 400));

    render(<ShopListingsPanel gameId="minecraft" />);

    await screen.findByDisplayValue("Coal");
    await user.click(screen.getByRole("button", { name: /save shop listings/i }));

    expect(await screen.findByText("buyPrice must exceed sellPrice for every listing")).toBeInTheDocument();
  });

  it("removes a row before saving once the confirmation is accepted", async () => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() =>
        jsonResponse([{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }]),
      )
      .mockImplementationOnce(() => jsonResponse({}));
    globalThis.fetch = fetchMock;
    const confirmSpy = vi.spyOn(window, "confirm").mockReturnValue(true);

    render(<ShopListingsPanel gameId="minecraft" />);

    await screen.findByDisplayValue("Coal");
    await user.click(screen.getByRole("button", { name: /remove/i }));
    expect(confirmSpy).toHaveBeenCalled();
    await user.click(screen.getByRole("button", { name: /save shop listings/i }));

    expect(await screen.findByText("Shop listings saved.")).toBeInTheDocument();
    const [, putInit] = fetchMock.mock.calls[1];
    expect(JSON.parse(putInit.body)).toEqual([]);
  });

  it("keeps the row when the removal confirmation is declined", async () => {
    const user = userEvent.setup();
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() =>
        jsonResponse([{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }]),
      );
    vi.spyOn(window, "confirm").mockReturnValue(false);

    render(<ShopListingsPanel gameId="minecraft" />);

    await screen.findByDisplayValue("Coal");
    await user.click(screen.getByRole("button", { name: /remove/i }));

    expect(screen.getByDisplayValue("Coal")).toBeInTheDocument();
  });
});
