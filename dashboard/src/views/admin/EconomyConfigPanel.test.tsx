import { render, screen, fireEvent } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import EconomyConfigPanel from "./EconomyConfigPanel";

const initialConfig = { startingSlots: 10, slotsPerBand: 2, bandBaseCost: 20, bandGrowthPercent: 10, maxSlots: 500, sellItemsPerMinute: 2000, sellItemsPerHour: 10000, sellCoinsPerHour: 500000 };

function jsonResponse(body: unknown, status = 200, etag?: string) {
  return Promise.resolve({
    ok: status >= 200 && status < 300,
    status,
    headers: new Headers(etag ? { ETag: etag } : {}),
    json: async () => body,
    text: async () => JSON.stringify(body),
  });
}

function textResponse(text: string, status: number) {
  return Promise.resolve({ ok: status >= 200 && status < 300, status, text: async () => text });
}

describe("EconomyConfigPanel", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it("saves edited values and shows a success message", async () => {
    const user = userEvent.setup();
    const fetchMock = vi.fn().mockImplementationOnce(() => jsonResponse({ ...initialConfig, startingSlots: 15 }));
    globalThis.fetch = fetchMock;

    render(<EconomyConfigPanel initialConfig={initialConfig} initialEtag={'"v1"'} />);

    const input = screen.getByLabelText("Starting slots");
    await user.clear(input);
    await user.type(input, "15");
    await user.click(screen.getByRole("button", { name: /save economy config/i }));

    expect(await screen.findByText("Economy config saved.")).toBeInTheDocument();
    const [, putInit] = fetchMock.mock.calls[0];
    expect(JSON.parse(putInit.body)).toMatchObject({ startingSlots: 15 });
  });

  it("surfaces the vault's plain-text validation error", async () => {
    const user = userEvent.setup();
    globalThis.fetch = vi.fn().mockImplementationOnce(() => textResponse("invalid economy config values", 400));

    render(<EconomyConfigPanel initialConfig={initialConfig} initialEtag={'"v1"'} />);

    await user.click(screen.getByRole("button", { name: /save economy config/i }));

    expect(await screen.findByText("invalid economy config values")).toBeInTheDocument();
  });

  // Issue #113: Number("") coerces to 0 in JavaScript, so the previous
  // version of handleChange (`Number.isNaN(n) ? prev[key] : n`) silently
  // turned a cleared field into a submitted 0 -- a real bug, since a 0
  // startingSlots would either sail past validation somewhere it shouldn't
  // or fail with a vault error the admin never asked for by clearing a
  // field mid-edit. Fixed (not merely locked in) by tracking each field's
  // raw text and validating it as "required" before it's ever parsed -- see
  // EconomyConfigPanel.tsx's validateEconomyConfig.
  it("treats a cleared required field as invalid instead of silently submitting 0", async () => {
    const user = userEvent.setup();
    const fetchMock = vi.fn();
    globalThis.fetch = fetchMock;

    render(<EconomyConfigPanel initialConfig={initialConfig} initialEtag={'"v1"'} />);

    const input = screen.getByLabelText("Starting slots");
    await user.clear(input);
    await user.click(screen.getByRole("button", { name: /save economy config/i }));

    expect(await screen.findByText("Starting slots is required.")).toBeInTheDocument();
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it("shows an inline error for a value outside the sane range instead of submitting", async () => {
    const user = userEvent.setup();
    const fetchMock = vi.fn();
    globalThis.fetch = fetchMock;

    render(<EconomyConfigPanel initialConfig={initialConfig} initialEtag={'"v1"'} />);

    const input = screen.getByLabelText("Band growth percent");
    // fireEvent.change sets the value directly rather than typing character
    // by character -- typing "-" into a number input one keystroke at a time
    // hits a jsdom/HTML5 quirk where the DOM value snaps back to "" after an
    // unaccompanied "-" (not yet a valid number per the type=number value
    // IDL spec), which the controlled re-render then can't recover from.
    fireEvent.change(input, { target: { value: "-5" } });
    await user.click(screen.getByRole("button", { name: /save economy config/i }));

    expect(await screen.findByText("Band growth percent cannot be negative.")).toBeInTheDocument();
    expect(fetchMock).not.toHaveBeenCalled();
  });

  // Issue #113's in-flight save guard test, matching the pattern
  // CheckoutView/ShopView already use for this (see e.g.
  // CheckoutView.test.tsx's "disables Start Checkout while a checkout is in
  // flight" test): the Save button must already be disabled while its PUT is
  // pending, not merely re-render disabled sometime later, and a second
  // click while disabled must not fire a second request.
  it("disables Save while a save is in flight, and re-enables it once the request settles", async () => {
    const user = userEvent.setup();
    let resolveSave: (value: unknown) => void = () => {};
    const saveResponse = new Promise((resolve) => {
      resolveSave = resolve;
    });
    const fetchMock = vi.fn().mockImplementationOnce(() => saveResponse);
    globalThis.fetch = fetchMock;

    render(<EconomyConfigPanel initialConfig={initialConfig} initialEtag={'"v1"'} />);

    const saveButton = screen.getByRole("button", { name: /save economy config/i });
    expect(saveButton).toBeEnabled();

    await user.click(saveButton);

    // The request is still pending: the button must already be disabled, not
    // just momentarily busy during the synchronous part of the handler.
    expect(saveButton).toBeDisabled();

    // A second click while disabled must not fire a second request.
    await user.click(saveButton);
    expect(fetchMock).toHaveBeenCalledTimes(1);

    resolveSave({ ok: true, status: 200, headers: new Headers(), json: async () => initialConfig, text: async () => JSON.stringify(initialConfig) });

    expect(await screen.findByText("Economy config saved.")).toBeInTheDocument();
    expect(saveButton).toBeEnabled();
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it("sends the loaded version as If-Match, then the saved one", async () => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse(initialConfig, 200, '"v2"'))
      .mockImplementationOnce(() => jsonResponse(initialConfig, 200, '"v3"'));
    globalThis.fetch = fetchMock;

    render(<EconomyConfigPanel initialConfig={initialConfig} initialEtag={'"v1"'} />);

    const save = screen.getByRole("button", { name: /save economy config/i });
    await user.click(save);
    await screen.findByText("Economy config saved.");
    await user.click(save);

    expect(fetchMock.mock.calls[0][1].headers["If-Match"]).toBe('"v1"');
    expect(fetchMock.mock.calls[1][1].headers["If-Match"]).toBe('"v2"');
  });

  it("keeps the edits on a conflict and reloads only when asked", async () => {
    const user = userEvent.setup();
    const theirs = { ...initialConfig, bandBaseCost: 99 };
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => textResponse("The economy config was changed after you loaded it.", 409))
      .mockImplementationOnce(() => jsonResponse(theirs, 200, '"v2"'))
      .mockImplementationOnce(() => jsonResponse(theirs, 200, '"v3"'));
    globalThis.fetch = fetchMock;

    render(<EconomyConfigPanel initialConfig={initialConfig} initialEtag={'"v1"'} />);

    const input = screen.getByLabelText("Band base cost");
    await user.clear(input);
    await user.type(input, "30");
    await user.click(screen.getByRole("button", { name: /save economy config/i }));

    expect(await screen.findByText("The economy config was changed after you loaded it.")).toBeInTheDocument();
    expect(input).toHaveValue(30);

    await user.click(screen.getByRole("button", { name: /discard my changes and reload/i }));

    expect(await screen.findByText("Loaded the latest economy config.")).toBeInTheDocument();
    expect(input).toHaveValue(99);
    expect(screen.queryByRole("button", { name: /discard my changes/i })).not.toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: /save economy config/i }));
    await screen.findByText("Economy config saved.");
    expect(fetchMock.mock.calls[2][1].headers["If-Match"]).toBe('"v2"');
  });
});
