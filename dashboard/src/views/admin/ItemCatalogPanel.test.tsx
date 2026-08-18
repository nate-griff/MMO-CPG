import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import ItemCatalogPanel from "./ItemCatalogPanel";
import { _resetAdminBaseUrlCacheForTests } from "../../adminApi";

function jsonResponse(body: unknown, status = 200) {
  return Promise.resolve({ ok: status >= 200 && status < 300, status, json: async () => body, text: async () => JSON.stringify(body) });
}

describe("ItemCatalogPanel", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
    _resetAdminBaseUrlCacheForTests();
  });

  it("loads existing mappings and saves an added row", async () => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse({ port: "8081" }))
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
    const [, putInit] = fetchMock.mock.calls[2];
    const body = JSON.parse(putInit.body);
    expect(body).toHaveLength(2);
    expect(body[1].nativeItemId).toBe("minecraft:iron_ingot");
  });
});
