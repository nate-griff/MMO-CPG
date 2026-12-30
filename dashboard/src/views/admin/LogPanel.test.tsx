import { render, screen } from "@testing-library/react";
import { describe, it, expect, vi, beforeEach } from "vitest";
import LogPanel from "./LogPanel";

function jsonResponse(body: unknown, status = 200) {
  return Promise.resolve({ ok: status >= 200 && status < 300, status, json: async () => body, text: async () => JSON.stringify(body) });
}

const entry = {
  id: 1,
  at: "2026-12-30T12:00:00Z",
  adminDiscordId: "123",
  adminUsername: "nate",
  action: "Saved the minecraft shop listings",
  detail: "changed Coal (buyPrice 7 -> 8)",
};

describe("LogPanel", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it("shows who changed what", async () => {
    globalThis.fetch = vi.fn().mockImplementationOnce(() => jsonResponse([entry]));

    render(<LogPanel />);

    expect(await screen.findByText("Saved the minecraft shop listings")).toBeInTheDocument();
    expect(screen.getByText("changed Coal (buyPrice 7 -> 8)")).toBeInTheDocument();
    expect(screen.getByText("nate")).toBeInTheDocument();
  });

  it("says so when nothing has changed yet", async () => {
    globalThis.fetch = vi.fn().mockImplementationOnce(() => jsonResponse([]));

    render(<LogPanel />);

    expect(await screen.findByText("No changes yet.")).toBeInTheDocument();
  });
});
