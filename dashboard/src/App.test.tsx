import { render, screen } from "@testing-library/react";
import { describe, it, expect, vi, beforeEach } from "vitest";
import App from "./App";

describe("App", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it("shows a login link when logged out", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue({
      ok: false,
      status: 401,
      json: async () => null,
    });
    render(<App />);

    expect(await screen.findByText("Log in with Discord")).toBeInTheDocument();
  });

  it("shows an empty items state when logged in with no items", async () => {
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => ({ id: "p1", username: "tester" }),
        }),
      )
      .mockImplementationOnce(() =>
        Promise.resolve({
          ok: true,
          status: 200,
          json: async () => [],
        }),
      );

    render(<App />);

    expect(await screen.findByText("Welcome, tester")).toBeInTheDocument();
    expect(screen.getByText("No items yet.")).toBeInTheDocument();
  });

  it("shows an error message when fetch fails with a server error", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue({
      ok: false,
      status: 500,
      json: async () => null,
    });
    render(<App />);

    expect(await screen.findByText(/Error:/)).toBeInTheDocument();
  });
});
