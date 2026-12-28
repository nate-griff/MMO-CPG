import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import ShopListingsPanel from "./ShopListingsPanel";

function jsonResponse(body: unknown, status = 200, headers: Record<string, string> = {}) {
  return Promise.resolve({
    ok: status >= 200 && status < 300,
    status,
    headers: new Headers(headers),
    json: async () => body,
    text: async () => JSON.stringify(body),
  });
}

function textResponse(text: string, status: number) {
  return Promise.resolve({ ok: status >= 200 && status < 300, status, headers: new Headers(), text: async () => text });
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

    resolveSave({ ok: true, status: 200, headers: new Headers(), json: async () => ({}), text: async () => "{}" });

    expect(await screen.findByText("Shop listings saved.")).toBeInTheDocument();
    expect(saveButton).toBeEnabled();
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  // Issue #112: the vault compares this version with what it holds now, so a
  // save from an old copy can't silently undo another admin's edits.
  it("sends back the version it loaded, then the version its own save produced", async () => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse([{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }], 200, { ETag: '"v1"' }))
      .mockImplementationOnce(() => jsonResponse({}, 200, { ETag: '"v2"' }))
      .mockImplementationOnce(() => jsonResponse({}, 200, { ETag: '"v3"' }));
    globalThis.fetch = fetchMock;

    render(<ShopListingsPanel gameId="minecraft" />);
    await screen.findByDisplayValue("Coal");
    const saveButton = screen.getByRole("button", { name: /save shop listings/i });

    await user.click(saveButton);
    expect(await screen.findByText("Shop listings saved.")).toBeInTheDocument();
    await user.click(saveButton);
    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(3));

    expect(fetchMock.mock.calls[1][1].headers["If-Match"]).toBe('"v1"');
    expect(fetchMock.mock.calls[2][1].headers["If-Match"]).toBe('"v2"');
  });

  it("keeps the admin's edits on a conflict and replaces them only when asked to reload", async () => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse([{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }], 200, { ETag: '"v1"' }))
      .mockImplementationOnce(() => textResponse("changed after you loaded it", 409))
      .mockImplementationOnce(() => jsonResponse([{ category: "Material", subcategory: "Theirs", sellPrice: 3, buyPrice: 7 }], 200, { ETag: '"v2"' }))
      .mockImplementationOnce(() => jsonResponse({}, 200, { ETag: '"v3"' }));
    globalThis.fetch = fetchMock;

    render(<ShopListingsPanel gameId="minecraft" />);
    const subcategory = await screen.findByLabelText("shop-subcategory-0");
    expect(screen.queryByRole("button", { name: /reload/i })).not.toBeInTheDocument();
    await user.clear(subcategory);
    await user.type(subcategory, "Mine");
    await user.click(screen.getByRole("button", { name: /save shop listings/i }));

    expect(await screen.findByText("changed after you loaded it")).toBeInTheDocument();
    expect(screen.getByDisplayValue("Mine")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: /reload/i }));
    expect(await screen.findByDisplayValue("Theirs")).toBeInTheDocument();
    expect(screen.queryByDisplayValue("Mine")).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /reload/i })).not.toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: /save shop listings/i }));
    expect(await screen.findByText("Shop listings saved.")).toBeInTheDocument();
    expect(fetchMock.mock.calls[3][1].headers["If-Match"]).toBe('"v2"');
  });

  it("doesn't leave a removed row's error on the row that takes its place", async () => {
    const user = userEvent.setup();
    globalThis.fetch = vi.fn().mockImplementationOnce(() =>
      jsonResponse([
        { category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 },
        { category: "Material", subcategory: "Iron", sellPrice: 3, buyPrice: 7 },
      ]),
    );
    vi.spyOn(window, "confirm").mockReturnValue(true);

    render(<ShopListingsPanel gameId="minecraft" />);

    await user.clear(await screen.findByLabelText("shop-category-0"));
    await user.click(screen.getByRole("button", { name: /save shop listings/i }));
    expect(await screen.findByText("Category is required.")).toBeInTheDocument();

    await user.click(screen.getAllByRole("button", { name: /remove/i })[0]);

    expect(screen.getByLabelText("shop-subcategory-0")).toHaveValue("Iron");
    expect(screen.queryByText("Category is required.")).not.toBeInTheDocument();
  });

  it("asks for a whole number instead of submitting a fractional price", async () => {
    const user = userEvent.setup();
    const fetchMock = vi.fn().mockImplementationOnce(() =>
      jsonResponse([{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }]),
    );
    globalThis.fetch = fetchMock;

    render(<ShopListingsPanel gameId="minecraft" />);

    fireEvent.change(await screen.findByLabelText("shop-sellPrice-0"), { target: { value: "3.5" } });
    await user.click(screen.getByRole("button", { name: /save shop listings/i }));

    expect(await screen.findByText("Sell price must be a whole number.")).toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it("trims names before saving", async () => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() =>
        jsonResponse([{ category: " Material ", subcategory: "Coal ", sellPrice: 3, buyPrice: 7 }]),
      )
      .mockImplementationOnce(() => jsonResponse({}));
    globalThis.fetch = fetchMock;

    render(<ShopListingsPanel gameId="minecraft" />);

    await user.click(await screen.findByRole("button", { name: /save shop listings/i }));

    expect(await screen.findByText("Shop listings saved.")).toBeInTheDocument();
    expect(JSON.parse(fetchMock.mock.calls[1][1].body)).toEqual([
      { category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 },
    ]);
  });
});
