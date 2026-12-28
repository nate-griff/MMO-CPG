import { render, screen, fireEvent } from "@testing-library/react";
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

  // Issue #111: non-empty required fields, checked before Save's PUT fires.
  it("shows an inline error and does not save when a required field is blank", async () => {
    const user = userEvent.setup();
    const fetchMock = vi.fn().mockImplementationOnce(() =>
      jsonResponse([{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }]),
    );
    globalThis.fetch = fetchMock;

    render(<ShopListingsPanel gameId="minecraft" />);

    const categoryInput = await screen.findByLabelText("shop-category-0");
    await user.clear(categoryInput);
    await user.click(screen.getByRole("button", { name: /save shop listings/i }));

    expect(await screen.findByText("Category is required.")).toBeInTheDocument();
    // Only the initial GET happened -- the blocked Save must never issue the PUT.
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  // Issue #111: numeric fields must be in a sane range -- non-negative
  // prices, mirroring adminshop.go's Replace (and the migration's
  // CHECK (sell_price >= 0)).
  it("shows an inline error for a negative price instead of submitting", async () => {
    const user = userEvent.setup();
    const fetchMock = vi.fn().mockImplementationOnce(() =>
      jsonResponse([{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }]),
    );
    globalThis.fetch = fetchMock;

    render(<ShopListingsPanel gameId="minecraft" />);

    const sellPriceInput = await screen.findByLabelText("shop-sellPrice-0");
    // fireEvent.change sets the value directly rather than typing character
    // by character -- typing "-" into a number input one keystroke at a time
    // hits a jsdom/HTML5 quirk where the DOM value snaps back to "" after an
    // unaccompanied "-" (not yet a valid number per the type=number value
    // IDL spec), which the controlled re-render then can't recover from.
    fireEvent.change(sellPriceInput, { target: { value: "-1" } });
    await user.click(screen.getByRole("button", { name: /save shop listings/i }));

    expect(await screen.findByText("Sell price must be zero or greater.")).toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  // Issue #113 follow-up (review finding on #111): Number("") coerces to 0 in
  // JavaScript, so clearing sellPrice/buyPrice must not silently submit a 0
  // -- the same bug class fixed in EconomyConfigPanel.tsx for
  // bandGrowthPercent. Fixed by tracking each row's sellPrice/buyPrice as raw
  // text (see ShopListingsPanel.tsx's RawRow) and only parsing at Save time,
  // so a cleared field is rejected as "required" instead.
  it("treats a cleared sellPrice as invalid instead of silently submitting 0", async () => {
    const user = userEvent.setup();
    const fetchMock = vi.fn().mockImplementationOnce(() =>
      jsonResponse([{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }]),
    );
    globalThis.fetch = fetchMock;

    render(<ShopListingsPanel gameId="minecraft" />);

    const sellPriceInput = await screen.findByLabelText("shop-sellPrice-0");
    await user.clear(sellPriceInput);
    await user.click(screen.getByRole("button", { name: /save shop listings/i }));

    expect(await screen.findByText("Sell price is required.")).toBeInTheDocument();
    // Only the initial GET happened -- the blocked Save must never issue the PUT.
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it("treats a cleared buyPrice as invalid instead of silently submitting 0", async () => {
    const user = userEvent.setup();
    const fetchMock = vi.fn().mockImplementationOnce(() =>
      jsonResponse([{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }]),
    );
    globalThis.fetch = fetchMock;

    render(<ShopListingsPanel gameId="minecraft" />);

    const buyPriceInput = await screen.findByLabelText("shop-buyPrice-0");
    await user.clear(buyPriceInput);
    await user.click(screen.getByRole("button", { name: /save shop listings/i }));

    expect(await screen.findByText("Buy price is required.")).toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  // Issue #113's in-flight save guard test, matching the pattern
  // CheckoutView/ShopView already use for this: the Save button must already
  // be disabled while its PUT is pending, and a second click while disabled
  // must not fire a second request.
  it("disables Save while a save is in flight, and re-enables it once the request settles", async () => {
    const user = userEvent.setup();
    let resolveSave: (value: unknown) => void = () => {};
    const saveResponse = new Promise((resolve) => {
      resolveSave = resolve;
    });
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() =>
        jsonResponse([{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }]),
      )
      .mockImplementationOnce(() => saveResponse);
    globalThis.fetch = fetchMock;

    render(<ShopListingsPanel gameId="minecraft" />);
    await screen.findByDisplayValue("Coal");

    const saveButton = screen.getByRole("button", { name: /save shop listings/i });
    expect(saveButton).toBeEnabled();

    await user.click(saveButton);
    expect(saveButton).toBeDisabled();

    await user.click(saveButton);
    expect(fetchMock).toHaveBeenCalledTimes(2);

    resolveSave({ ok: true, status: 200, json: async () => ({}), text: async () => "{}" });

    expect(await screen.findByText("Shop listings saved.")).toBeInTheDocument();
    expect(saveButton).toBeEnabled();
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });
});
