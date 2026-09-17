import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import ItemCatalogPanel from "./ItemCatalogPanel";

function jsonResponse(body: unknown, status = 200) {
  return Promise.resolve({ ok: status >= 200 && status < 300, status, json: async () => body, text: async () => JSON.stringify(body) });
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
    await user.type(screen.getByLabelText("catalog-nativeItemId-1"), "minecraft:iron_ingot");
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
});
