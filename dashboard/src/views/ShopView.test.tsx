import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import ShopView from "./ShopView";

describe("ShopView", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
    localStorage.clear();
  });

  it("shows and trades the chosen game's shop", async () => {
    const fetchMock = vi.fn().mockImplementation((url: string) =>
      Promise.resolve({
        ok: true,
        status: 200,
        json: async () =>
          url.includes("stardew")
            ? [{ category: "Material", subcategory: "Parsnip", sellPrice: 2, buyPrice: 6 }]
            : [{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }],
      }),
    );
    globalThis.fetch = fetchMock;

    render(<ShopView />);
    await screen.findByRole("button", { name: /buy 1 coal/i });
    await userEvent.selectOptions(screen.getByLabelText("Game"), "stardew");

    await screen.findByRole("button", { name: /buy 1 parsnip/i });
    expect(screen.queryByRole("button", { name: /buy 1 coal/i })).not.toBeInTheDocument();
    expect(fetchMock.mock.calls.some(([url]) => String(url).includes("/api/shop/stardew"))).toBe(true);
  });

  it("lists listings and sells one on click", async () => {
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => [{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }] }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => ({ balance: 10 }) }),
      );

    render(<ShopView />);

    expect(await screen.findByRole("button", { name: /sell 1 coal/i })).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: /sell 1 coal/i }));

    expect(await screen.findByText(/sold/i)).toBeInTheDocument();
  });

  it("offers no sale of a good the shop only sells", async () => {
    globalThis.fetch = vi.fn().mockImplementation(() =>
      Promise.resolve({ ok: true, status: 200, json: async () => [{ category: "Material", subcategory: "ParsnipSeeds", sellPrice: 0, buyPrice: 9 }] }),
    );

    render(<ShopView />);

    expect(await screen.findByRole("button", { name: /buy 1 parsnip seeds/i })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /sell 1/i })).not.toBeInTheDocument();
    expect(screen.getByText("— buy 9")).toBeInTheDocument();
  });

  it("calls onBalanceChange with the new balance after a buy", async () => {
    const onBalanceChange = vi.fn();
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => [{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }] }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => ({ balance: 93 }) }),
      );

    render(<ShopView onBalanceChange={onBalanceChange} />);

    await userEvent.click(await screen.findByRole("button", { name: /buy 1 coal/i }));

    expect(await screen.findByText(/bought/i)).toBeInTheDocument();
    expect(onBalanceChange).toHaveBeenCalledWith(93);
  });

  it("disables the Sell button while a sell is in flight, and re-enables it once the request settles", async () => {
    let resolveSell: (value: unknown) => void = () => {};
    const sellResponse = new Promise((resolve) => {
      resolveSell = resolve;
    });

    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => [{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }],
        }),
      )
      .mockImplementationOnce(() => sellResponse);

    render(<ShopView />);

    const sellButton = await screen.findByRole("button", { name: /sell 1 coal/i });
    expect(sellButton).toBeEnabled();

    await userEvent.click(sellButton);

    // Pending, not yet resolved: the button must already be disabled.
    expect(sellButton).toBeDisabled();

    // A second click while disabled is a no-op — no second sell fires.
    await userEvent.click(sellButton);
    expect(globalThis.fetch).toHaveBeenCalledTimes(2);

    resolveSell({ ok: true, status: 200, json: async () => ({ balance: 10 }) });

    expect(await screen.findByText(/sold/i)).toBeInTheDocument();
    expect(sellButton).toBeEnabled();
    expect(globalThis.fetch).toHaveBeenCalledTimes(2);
  });

  it("blocks Buy on a different row while a Sell on another row is still in flight (view-wide guard)", async () => {
    let resolveSell: (value: unknown) => void = () => {};
    const sellResponse = new Promise((resolve) => {
      resolveSell = resolve;
    });

    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => [
            { category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 },
            { category: "Material", subcategory: "Iron", sellPrice: 5, buyPrice: 12 },
          ],
        }),
      )
      .mockImplementationOnce(() => sellResponse);

    render(<ShopView />);

    const sellCoal = await screen.findByRole("button", { name: /sell 1 coal/i });
    const buyIron = screen.getByRole("button", { name: /buy 1 iron/i });
    expect(buyIron).toBeEnabled();

    await userEvent.click(sellCoal);

    // Deliberate, view-wide guard (not a per-row one): every other row's
    // buttons are disabled too while any one trade is in flight.
    expect(buyIron).toBeDisabled();

    // Clicking the unrelated row's Buy button while disabled must not fire —
    // only the one sell request (plus the initial listing fetch) happened.
    await userEvent.click(buyIron);
    expect(globalThis.fetch).toHaveBeenCalledTimes(2);

    resolveSell({ ok: true, status: 200, json: async () => ({ balance: 10 }) });

    expect(await screen.findByText(/sold/i)).toBeInTheDocument();
    expect(buyIron).toBeEnabled();
    expect(globalThis.fetch).toHaveBeenCalledTimes(2);
  });

  it("calls onBalanceChange with the new balance after a sell", async () => {
    const onBalanceChange = vi.fn();
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => [{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }] }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => ({ balance: 17 }) }),
      );

    render(<ShopView onBalanceChange={onBalanceChange} />);

    await userEvent.click(await screen.findByRole("button", { name: /sell 1 coal/i }));

    expect(await screen.findByText(/sold/i)).toBeInTheDocument();
    expect(onBalanceChange).toHaveBeenCalledWith(17);
  });

  it("calls onItemsChanged after a successful sell", async () => {
    const onItemsChanged = vi.fn();
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => [{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }] }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => ({ balance: 17 }) }),
      );

    render(<ShopView onItemsChanged={onItemsChanged} />);

    expect(onItemsChanged).not.toHaveBeenCalled();

    await userEvent.click(await screen.findByRole("button", { name: /sell 1 coal/i }));

    expect(await screen.findByText(/sold/i)).toBeInTheDocument();
    expect(onItemsChanged).toHaveBeenCalledTimes(1);
  });

  it("calls onItemsChanged after a successful buy", async () => {
    const onItemsChanged = vi.fn();
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => [{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }] }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => ({ balance: 93 }) }),
      );

    render(<ShopView onItemsChanged={onItemsChanged} />);

    await userEvent.click(await screen.findByRole("button", { name: /buy 1 coal/i }));

    expect(await screen.findByText(/bought/i)).toBeInTheDocument();
    expect(onItemsChanged).toHaveBeenCalledTimes(1);
  });

  it("does not call onItemsChanged when a sell fails", async () => {
    const onItemsChanged = vi.fn();
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: true, status: 200, json: async () => [{ category: "Material", subcategory: "Coal", sellPrice: 3, buyPrice: 7 }] }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({ ok: false, status: 400, text: async () => "insufficient stock" }),
      );

    render(<ShopView onItemsChanged={onItemsChanged} />);

    await userEvent.click(await screen.findByRole("button", { name: /sell 1 coal/i }));

    expect(await screen.findByText("insufficient stock")).toBeInTheDocument();
    expect(onItemsChanged).not.toHaveBeenCalled();
  });
});
