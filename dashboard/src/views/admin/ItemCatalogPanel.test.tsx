import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import ItemCatalogPanel from "./ItemCatalogPanel";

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

describe("ItemCatalogPanel", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it("loads existing mappings and saves an added row", async () => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() =>
        jsonResponse([
          { nativeItemId: "minecraft:coal", category: "Material", subcategory: "Coal", baseTier: 1 },
        ]),
      )
      .mockImplementationOnce(() => jsonResponse({}));
    globalThis.fetch = fetchMock;

    render(<ItemCatalogPanel gameId="minecraft" />);

    expect(await screen.findByDisplayValue("minecraft:coal")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: /add row/i }));
    // category/subcategory must be filled too -- issue #111's client-side
    // validation now rejects a row with either left blank, so a row added
    // via emptyRow() (which defaults both to "") needs them before Save
    // will actually issue the PUT.
    await user.type(screen.getByLabelText("catalog-nativeItemId-1"), "minecraft:iron_ingot");
    await user.type(screen.getByLabelText("catalog-category-1"), "Material");
    await user.type(screen.getByLabelText("catalog-subcategory-1"), "Ingot");
    await user.click(screen.getByRole("button", { name: /save item catalog/i }));

    expect(await screen.findByText("Item catalog saved.")).toBeInTheDocument();
    const [, putInit] = fetchMock.mock.calls[1];
    const body = JSON.parse(putInit.body);
    expect(body).toHaveLength(2);
    expect(body[1].nativeItemId).toBe("minecraft:iron_ingot");
  });

  it("offers the distinct categories already in the loaded rows as suggestions", async () => {
    globalThis.fetch = vi.fn().mockImplementationOnce(() =>
      jsonResponse([
        { nativeItemId: "minecraft:coal", category: "Material", subcategory: "Coal", baseTier: 1 },
        { nativeItemId: "minecraft:diamond_sword", category: "Weapon", subcategory: "Sword", baseTier: 3 },
        { nativeItemId: "minecraft:iron_ingot", category: "Material", subcategory: "Ingot", baseTier: 1 },
      ]),
    );

    render(<ItemCatalogPanel gameId="minecraft" />);

    const categoryInput = await screen.findByLabelText("catalog-category-0");
    const datalistId = categoryInput.getAttribute("list");
    expect(datalistId).toBeTruthy();

    // datalist <option>s aren't exposed via role/label queries, so query the DOM directly.
    const options = Array.from(document.querySelectorAll(`#${datalistId} option`)).map(
      (o) => (o as HTMLOptionElement).value,
    );
    expect(options).toEqual(["Material", "Weapon"]);
  });

  it("removes a row before saving once the confirmation is accepted", async () => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() =>
        jsonResponse([
          { nativeItemId: "minecraft:coal", category: "Material", subcategory: "Coal", baseTier: 1 },
        ]),
      )
      .mockImplementationOnce(() => jsonResponse({}));
    globalThis.fetch = fetchMock;
    const confirmSpy = vi.spyOn(window, "confirm").mockReturnValue(true);

    render(<ItemCatalogPanel gameId="minecraft" />);

    expect(await screen.findByDisplayValue("minecraft:coal")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: /remove/i }));
    expect(confirmSpy).toHaveBeenCalled();
    await user.click(screen.getByRole("button", { name: /save item catalog/i }));

    expect(await screen.findByText("Item catalog saved.")).toBeInTheDocument();
    const [, putInit] = fetchMock.mock.calls[1];
    expect(JSON.parse(putInit.body)).toEqual([]);
  });

  it("keeps the row when the removal confirmation is declined", async () => {
    const user = userEvent.setup();
    globalThis.fetch = vi.fn().mockImplementationOnce(() =>
      jsonResponse([
        { nativeItemId: "minecraft:coal", category: "Material", subcategory: "Coal", baseTier: 1 },
      ]),
    );
    vi.spyOn(window, "confirm").mockReturnValue(false);

    render(<ItemCatalogPanel gameId="minecraft" />);

    expect(await screen.findByDisplayValue("minecraft:coal")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: /remove/i }));

    expect(screen.getByDisplayValue("minecraft:coal")).toBeInTheDocument();
  });

  // Issue #111: non-empty required fields, checked before Save's PUT fires.
  it("shows an inline error and does not save when a required field is blank", async () => {
    const user = userEvent.setup();
    const fetchMock = vi.fn().mockImplementationOnce(() =>
      jsonResponse([
        { nativeItemId: "minecraft:coal", category: "Material", subcategory: "Coal", baseTier: 1 },
      ]),
    );
    globalThis.fetch = fetchMock;

    render(<ItemCatalogPanel gameId="minecraft" />);

    const categoryInput = await screen.findByLabelText("catalog-category-0");
    await user.clear(categoryInput);
    await user.click(screen.getByRole("button", { name: /save item catalog/i }));

    expect(await screen.findByText("Category is required.")).toBeInTheDocument();
    // Only the initial GET happened -- the blocked Save must never issue the PUT.
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  // Issue #111: numeric fields must be in a sane range -- baseTier mirrors
  // admincatalog.go's Replace, which rejects anything outside [1, 10].
  it("shows an inline error for a base tier outside the sane range", async () => {
    const user = userEvent.setup();
    const fetchMock = vi.fn().mockImplementationOnce(() =>
      jsonResponse([
        { nativeItemId: "minecraft:coal", category: "Material", subcategory: "Coal", baseTier: 1 },
      ]),
    );
    globalThis.fetch = fetchMock;

    render(<ItemCatalogPanel gameId="minecraft" />);

    const baseTierInput = await screen.findByLabelText("catalog-baseTier-0");
    await user.clear(baseTierInput);
    await user.type(baseTierInput, "99");
    await user.click(screen.getByRole("button", { name: /save item catalog/i }));

    expect(await screen.findByText("Base tier must be between 1 and 10.")).toBeInTheDocument();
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
        jsonResponse([
          { nativeItemId: "minecraft:coal", category: "Material", subcategory: "Coal", baseTier: 1 },
        ]),
      )
      .mockImplementationOnce(() => saveResponse);
    globalThis.fetch = fetchMock;

    render(<ItemCatalogPanel gameId="minecraft" />);
    await screen.findByDisplayValue("minecraft:coal");

    const saveButton = screen.getByRole("button", { name: /save item catalog/i });
    expect(saveButton).toBeEnabled();

    await user.click(saveButton);
    expect(saveButton).toBeDisabled();

    await user.click(saveButton);
    expect(fetchMock).toHaveBeenCalledTimes(2);

    resolveSave({ ok: true, status: 200, headers: new Headers(), json: async () => ({}), text: async () => "{}" });

    expect(await screen.findByText("Item catalog saved.")).toBeInTheDocument();
    expect(saveButton).toBeEnabled();
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  it("does not crash and still allows typing a new category when there are no rows", async () => {
    const user = userEvent.setup();
    globalThis.fetch = vi.fn().mockImplementationOnce(() => jsonResponse([]));

    render(<ItemCatalogPanel gameId="minecraft" />);

    expect(await screen.findByRole("button", { name: /add row/i })).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: /add row/i }));
    const categoryInput = screen.getByLabelText("catalog-category-0");
    await user.type(categoryInput, "BrandNewCategory");
    expect(categoryInput).toHaveValue("BrandNewCategory");
  });

  // Issue #112: the vault compares this version with what it holds now, so a
  // save from an old copy can't silently undo another admin's edits.
  it("sends back the version it loaded, then the version its own save produced", async () => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse([{ nativeItemId: "minecraft:item", category: "Material", subcategory: "Coal", baseTier: 1 }], 200, { ETag: '"v1"' }))
      .mockImplementationOnce(() => jsonResponse({}, 200, { ETag: '"v2"' }))
      .mockImplementationOnce(() => jsonResponse({}, 200, { ETag: '"v3"' }));
    globalThis.fetch = fetchMock;

    render(<ItemCatalogPanel gameId="minecraft" />);
    await screen.findByDisplayValue("Coal");
    const saveButton = screen.getByRole("button", { name: /save item catalog/i });

    await user.click(saveButton);
    expect(await screen.findByText("Item catalog saved.")).toBeInTheDocument();
    await user.click(saveButton);
    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(3));

    expect(fetchMock.mock.calls[1][1].headers["If-Match"]).toBe('"v1"');
    expect(fetchMock.mock.calls[2][1].headers["If-Match"]).toBe('"v2"');
  });

  it("keeps the admin's edits on a conflict and replaces them only when asked to reload", async () => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse([{ nativeItemId: "minecraft:item", category: "Material", subcategory: "Coal", baseTier: 1 }], 200, { ETag: '"v1"' }))
      .mockImplementationOnce(() => textResponse("changed after you loaded it", 409))
      .mockImplementationOnce(() => jsonResponse([{ nativeItemId: "minecraft:item", category: "Material", subcategory: "Theirs", baseTier: 1 }], 200, { ETag: '"v2"' }))
      .mockImplementationOnce(() => jsonResponse({}, 200, { ETag: '"v3"' }));
    globalThis.fetch = fetchMock;

    render(<ItemCatalogPanel gameId="minecraft" />);
    const subcategory = await screen.findByLabelText("catalog-subcategory-0");
    expect(screen.queryByRole("button", { name: /reload/i })).not.toBeInTheDocument();
    await user.clear(subcategory);
    await user.type(subcategory, "Mine");
    await user.click(screen.getByRole("button", { name: /save item catalog/i }));

    expect(await screen.findByText("changed after you loaded it")).toBeInTheDocument();
    expect(screen.getByDisplayValue("Mine")).toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: /reload/i }));
    expect(await screen.findByDisplayValue("Theirs")).toBeInTheDocument();
    expect(screen.queryByDisplayValue("Mine")).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /reload/i })).not.toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: /save item catalog/i }));
    expect(await screen.findByText("Item catalog saved.")).toBeInTheDocument();
    expect(fetchMock.mock.calls[3][1].headers["If-Match"]).toBe('"v2"');
  });

  it("doesn't leave a removed row's error on the row that takes its place", async () => {
    const user = userEvent.setup();
    globalThis.fetch = vi.fn().mockImplementationOnce(() =>
      jsonResponse([
        { nativeItemId: "minecraft:Coal", category: "Material", subcategory: "Coal", baseTier: 1 },
        { nativeItemId: "minecraft:Iron", category: "Material", subcategory: "Iron", baseTier: 1 },
      ]),
    );
    vi.spyOn(window, "confirm").mockReturnValue(true);

    render(<ItemCatalogPanel gameId="minecraft" />);

    await user.clear(await screen.findByLabelText("catalog-category-0"));
    await user.click(screen.getByRole("button", { name: /save item catalog/i }));
    expect(await screen.findByText("Category is required.")).toBeInTheDocument();

    await user.click(screen.getAllByRole("button", { name: /remove/i })[0]);

    expect(screen.getByLabelText("catalog-subcategory-0")).toHaveValue("Iron");
    expect(screen.queryByText("Category is required.")).not.toBeInTheDocument();
  });

  it("asks for whole numbers instead of submitting fractional ones", async () => {
    const user = userEvent.setup();
    const fetchMock = vi.fn().mockImplementationOnce(() =>
      jsonResponse([
        {
          nativeItemId: "minecraft:iron_sword",
          category: "Weapon",
          subcategory: "Sword",
          baseTier: 1.5,
          maxDurability: 250.5,
        },
      ]),
    );
    globalThis.fetch = fetchMock;

    render(<ItemCatalogPanel gameId="minecraft" />);

    await user.click(await screen.findByRole("button", { name: /save item catalog/i }));

    expect(await screen.findByText("Base tier must be a whole number.")).toBeInTheDocument();
    expect(screen.getByText("Max durability must be a whole number.")).toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it("trims names before saving", async () => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() =>
        jsonResponse([
          {
            nativeItemId: " minecraft:iron_sword",
            category: "Weapon ",
            subcategory: " Sword",
            baseTier: 5,
            material: "Iron ",
          },
        ]),
      )
      .mockImplementationOnce(() => jsonResponse({}));
    globalThis.fetch = fetchMock;

    render(<ItemCatalogPanel gameId="minecraft" />);

    await user.click(await screen.findByRole("button", { name: /save item catalog/i }));

    expect(await screen.findByText("Item catalog saved.")).toBeInTheDocument();
    expect(JSON.parse(fetchMock.mock.calls[1][1].body)).toEqual([
      { nativeItemId: "minecraft:iron_sword", category: "Weapon", subcategory: "Sword", baseTier: 5, material: "Iron" },
    ]);
  });
});
