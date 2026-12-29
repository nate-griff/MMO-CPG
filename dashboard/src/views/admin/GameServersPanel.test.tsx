import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import GameServersPanel from "./GameServersPanel";

function jsonResponse(body: unknown, status = 200) {
  return Promise.resolve({ ok: status >= 200 && status < 300, status, json: async () => body, text: async () => JSON.stringify(body) });
}

function textResponse(text: string, status: number) {
  return Promise.resolve({ ok: status >= 200 && status < 300, status, text: async () => text });
}

const survival = { id: "server-1", name: "Survival", gameId: "minecraft", createdAt: "2026-12-28T12:00:00Z" };
const secret = "ab".repeat(32);

describe("GameServersPanel", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it("adds a server and shows its secret with a copy button", async () => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse([]))
      .mockImplementationOnce(() => jsonResponse({ id: "server-1", secret }))
      .mockImplementationOnce(() => jsonResponse([survival]));
    globalThis.fetch = fetchMock;

    render(<GameServersPanel />);
    expect(await screen.findByText("No game servers.")).toBeInTheDocument();
    await user.type(screen.getByLabelText("Server name"), "Survival");
    await user.click(screen.getByRole("button", { name: "Add server" }));

    expect(await screen.findByText(secret)).toBeInTheDocument();
    expect(await screen.findByText("Survival")).toBeInTheDocument();
    const [url, init] = fetchMock.mock.calls[1];
    expect(url).toBe("/admin/servers");
    expect(init.method).toBe("POST");
    expect(JSON.parse(init.body)).toEqual({ name: "Survival", gameId: "minecraft" });

    await user.click(screen.getByRole("button", { name: "Copy secret" }));
    expect(await screen.findByText("Copied.")).toBeInTheDocument();
    expect(await navigator.clipboard.readText()).toBe(secret);
  });

  it("still shows a new secret when reloading the list fails", async () => {
    const user = userEvent.setup();
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse([]))
      .mockImplementationOnce(() => jsonResponse({ id: "server-1", secret }))
      .mockImplementationOnce(() => textResponse("failed to load servers", 500));

    render(<GameServersPanel />);
    await user.type(await screen.findByLabelText("Server name"), "Survival");
    await user.click(screen.getByRole("button", { name: "Add server" }));

    expect(await screen.findByText("failed to load servers")).toBeInTheDocument();
    expect(screen.getByText(secret)).toBeInTheDocument();
  });

  it("changes a secret after a confirmation", async () => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse([survival]))
      .mockImplementationOnce(() => jsonResponse({ id: "server-1", secret }));
    globalThis.fetch = fetchMock;
    const confirmSpy = vi.spyOn(window, "confirm").mockReturnValue(true);

    render(<GameServersPanel />);
    await user.click(await screen.findByRole("button", { name: "Change secret" }));

    expect(confirmSpy).toHaveBeenCalledWith(expect.stringMatching(/old one stops working at once/));
    expect(await screen.findByText(secret)).toBeInTheDocument();
    expect(fetchMock.mock.calls[1][0]).toBe("/admin/servers/server-1/rotate");
  });

  it("revokes a server after a confirmation", async () => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse([survival]))
      .mockImplementationOnce(() => textResponse("", 200));
    globalThis.fetch = fetchMock;
    vi.spyOn(window, "confirm").mockReturnValue(true);

    render(<GameServersPanel />);
    await user.click(await screen.findByRole("button", { name: "Revoke" }));

    expect(await screen.findByText("Revoked Survival.")).toBeInTheDocument();
    expect(fetchMock.mock.calls[1][0]).toBe("/admin/servers/server-1/revoke");
    expect(screen.queryByRole("button", { name: "Change secret" })).not.toBeInTheDocument();
  });

  it.each(["Change secret", "Revoke"])("%s sends nothing when the confirmation is declined", async (button) => {
    const user = userEvent.setup();
    const fetchMock = vi.fn().mockImplementationOnce(() => jsonResponse([survival]));
    globalThis.fetch = fetchMock;
    vi.spyOn(window, "confirm").mockReturnValue(false);

    render(<GameServersPanel />);
    await user.click(await screen.findByRole("button", { name: button }));

    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it("shows the vault's message when a change is refused", async () => {
    const user = userEvent.setup();
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse([survival]))
      .mockImplementationOnce(() => textResponse("server not found or revoked", 404));
    vi.spyOn(window, "confirm").mockReturnValue(true);

    render(<GameServersPanel />);
    await user.click(await screen.findByRole("button", { name: "Revoke" }));

    expect(await screen.findByText("server not found or revoked")).toBeInTheDocument();
  });
});
