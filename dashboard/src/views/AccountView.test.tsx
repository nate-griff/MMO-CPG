import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { beforeEach, describe, expect, it, vi } from "vitest";
import AccountView from "./AccountView";

function reply(status: number, body: unknown) {
  return Promise.resolve({
    ok: status < 300,
    status,
    json: async () => body,
    text: async () => (typeof body === "string" ? body : JSON.stringify(body)),
  });
}

const passkey = { id: "cred", name: "Laptop", domain: "localhost", createdAt: "2026-12-30T12:00:00Z", lastUsedAt: null };

describe("AccountView", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
    sessionStorage.clear();
  });

  it("offers Discord to an account without it", async () => {
    globalThis.fetch = vi.fn().mockImplementationOnce(() => reply(200, { discord: false, passkeys: [passkey], recoveryCodesLeft: 8 }));

    render(<AccountView />);

    expect(await screen.findByRole("button", { name: "Add Discord" })).toBeInTheDocument();
    expect(screen.getByText("Laptop")).toBeInTheDocument();
    expect(screen.getByText(/8 unused codes/)).toBeInTheDocument();
  });

  it("shows the vault's reason when the last passkey cannot be removed", async () => {
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => reply(200, { discord: false, passkeys: [passkey], recoveryCodesLeft: 8 }))
      .mockImplementationOnce(() => reply(400, "this is your only way to sign in\n"));
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const user = userEvent.setup();

    render(<AccountView />);
    await user.click(await screen.findByRole("button", { name: "Remove Laptop" }));

    expect(await screen.findByRole("status")).toHaveTextContent("this is your only way to sign in");
  });

  it("shows new recovery codes once they are made", async () => {
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => reply(200, { discord: true, passkeys: [], recoveryCodesLeft: 0 }))
      .mockImplementationOnce(() => reply(200, { recoveryCodes: ["aaaa-bbbb"] }))
      .mockImplementationOnce(() => reply(200, { discord: true, passkeys: [], recoveryCodesLeft: 1 }));
    globalThis.fetch = fetchMock;
    const user = userEvent.setup();

    render(<AccountView />);
    await user.click(await screen.findByRole("button", { name: "Make new codes" }));

    expect(await screen.findByText("aaaa-bbbb")).toBeInTheDocument();
    expect(fetchMock.mock.calls[1][0]).toBe("/api/players/me/recovery-codes");
  });
});
