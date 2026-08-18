import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import EconomyConfigPanel from "./EconomyConfigPanel";
import { _resetAdminBaseUrlCacheForTests } from "../../adminApi";

const initialConfig = { startingSlots: 10, slotsPerBand: 2, bandBaseCost: 20, bandGrowthPercent: 10, maxSlots: 500 };

function jsonResponse(body: unknown, status = 200) {
  return Promise.resolve({ ok: status >= 200 && status < 300, status, json: async () => body, text: async () => JSON.stringify(body) });
}

function textResponse(text: string, status: number) {
  return Promise.resolve({ ok: status >= 200 && status < 300, status, text: async () => text });
}

describe("EconomyConfigPanel", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
    _resetAdminBaseUrlCacheForTests();
  });

  it("saves edited values and shows a success message", async () => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse({ port: "8081" }))
      .mockImplementationOnce(() => jsonResponse({ ...initialConfig, startingSlots: 15 }));
    globalThis.fetch = fetchMock;

    render(<EconomyConfigPanel initialConfig={initialConfig} />);

    const input = screen.getByLabelText("Starting slots");
    await user.clear(input);
    await user.type(input, "15");
    await user.click(screen.getByRole("button", { name: /save economy config/i }));

    expect(await screen.findByText("Economy config saved.")).toBeInTheDocument();
    const [, putInit] = fetchMock.mock.calls[1];
    expect(JSON.parse(putInit.body)).toMatchObject({ startingSlots: 15 });
  });

  it("surfaces the vault's plain-text validation error", async () => {
    const user = userEvent.setup();
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse({ port: "8081" }))
      .mockImplementationOnce(() => textResponse("invalid economy config values", 400));

    render(<EconomyConfigPanel initialConfig={initialConfig} />);

    await user.click(screen.getByRole("button", { name: /save economy config/i }));

    expect(await screen.findByText("invalid economy config values")).toBeInTheDocument();
  });
});
