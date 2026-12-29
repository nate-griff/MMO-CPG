import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import RefusedModsPanel from "./RefusedModsPanel";

function jsonResponse(body: unknown, status = 200) {
  return Promise.resolve({ ok: status >= 200 && status < 300, status, json: async () => body, text: async () => JSON.stringify(body) });
}

function textResponse(text: string, status: number) {
  return Promise.resolve({ ok: status >= 200 && status < 300, status, text: async () => text });
}

const quickSave = { id: "DLX.QuickSave", name: "Quick Save", reason: "Saves on a key press.", blocked: true };

describe("RefusedModsPanel", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it("lists each mod with why it is refused and what unblocking risks", async () => {
    globalThis.fetch = vi.fn().mockImplementationOnce(() => jsonResponse([quickSave]));

    render(<RefusedModsPanel />);

    expect(await screen.findByText("Quick Save")).toBeInTheDocument();
    expect(screen.getByText("Saves on a key press.")).toBeInTheDocument();
    expect(screen.getByText("Blocked")).toBeInTheDocument();
    expect(screen.getByText(/items or coins count wrongly/)).toBeInTheDocument();
  });

  it("unblocks and blocks again with one click each", async () => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse([quickSave]))
      .mockImplementation(() => textResponse("", 200));
    globalThis.fetch = fetchMock;
    render(<RefusedModsPanel />);

    await user.click(await screen.findByRole("button", { name: "Unblock Quick Save" }));

    expect(await screen.findByText("Unblocked")).toBeInTheDocument();
    expect(fetchMock).toHaveBeenLastCalledWith(
      "/admin/mods/stardew/DLX.QuickSave/unblock",
      expect.objectContaining({ method: "POST" }),
    );

    await user.click(screen.getByRole("button", { name: "Block again Quick Save" }));

    expect(await screen.findByText("Blocked")).toBeInTheDocument();
    expect(fetchMock).toHaveBeenLastCalledWith(
      "/admin/mods/stardew/DLX.QuickSave/block",
      expect.objectContaining({ method: "POST" }),
    );
  });

  it("keeps the row as it was when the vault refuses the change", async () => {
    const user = userEvent.setup();
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse([quickSave]))
      .mockImplementationOnce(() => textResponse("failed to change the mod", 500));
    render(<RefusedModsPanel />);

    await user.click(await screen.findByRole("button", { name: "Unblock Quick Save" }));

    expect(await screen.findByText("failed to change the mod")).toBeInTheDocument();
    expect(screen.getByText("Blocked")).toBeInTheDocument();
  });
});
