import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import BackupPanel from "./BackupPanel";

const totals = { players: 2, items: 3, units: 40, coins: 500 };
const backup = { format: "mmo-cpg-vault-backup", madeAt: "2026-12-30T12:00:00Z", totals: { ...totals, coins: 90 } };

function response(body: unknown, status = 200) {
  return Promise.resolve({
    ok: status >= 200 && status < 300,
    status,
    json: async () => body,
    text: async () => String(body),
    blob: async () => new Blob([JSON.stringify(body)]),
    headers: new Headers(),
  });
}

const file = () => new File([JSON.stringify(backup)], "vault-backup.json", { type: "application/json" });

describe("BackupPanel", () => {
  let calls: string[];
  let empty: boolean;
  let restoreAnswer: () => ReturnType<typeof response>;

  beforeEach(() => {
    vi.restoreAllMocks();
    calls = [];
    empty = false;
    restoreAnswer = () => response({ totals: backup.totals });
    globalThis.fetch = vi.fn((path: string) => {
      calls.push(path);
      if (path === "/admin/backup/status") return response({ totals, empty });
      if (path === "/admin/backup") return response(backup);
      return restoreAnswer();
    }) as unknown as typeof fetch;
    URL.createObjectURL = vi.fn(() => "blob:x");
    URL.revokeObjectURL = vi.fn();
    vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => {});
  });

  it("downloads what is there, then replaces it, once replace is typed", async () => {
    const user = userEvent.setup();
    render(<BackupPanel />);

    await user.upload(screen.getByLabelText(/Backup file/), file());
    const restore = await screen.findByRole("button", { name: "Restore" });
    expect(restore).toBeDisabled();
    await user.type(screen.getByRole("textbox"), "replace");
    await user.click(restore);

    expect(await screen.findByText(/Everyone has to sign in again/)).toBeInTheDocument();
    expect(calls.filter((c) => c !== "/admin/backup/status")).toEqual(["/admin/backup", "/admin/restore?replace=yes"]);
  });

  it("restores straight into an empty vault", async () => {
    empty = true;
    const user = userEvent.setup();
    render(<BackupPanel />);

    await user.upload(screen.getByLabelText(/Backup file/), file());
    await user.click(await screen.findByRole("button", { name: "Restore" }));

    await waitFor(() => expect(calls).toContain("/admin/restore"));
    expect(calls).not.toContain("/admin/backup");
  });

  it("says why the vault refused a file", async () => {
    empty = true;
    restoreAnswer = () => response("nothing was restored: this backup was made by a newer vault", 400);
    const user = userEvent.setup();
    render(<BackupPanel />);

    await user.upload(screen.getByLabelText(/Backup file/), file());
    await user.click(await screen.findByRole("button", { name: "Restore" }));

    expect(await screen.findByText(/made by a newer vault/)).toBeInTheDocument();
  });

  it("refuses a file that is not a backup", async () => {
    const user = userEvent.setup();
    render(<BackupPanel />);

    await user.upload(screen.getByLabelText(/Backup file/), new File(["{}"], "x.json", { type: "application/json" }));

    expect(await screen.findByText("That file is not a vault backup.")).toBeInTheDocument();
  });
});
