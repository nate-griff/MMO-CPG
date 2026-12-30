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
    globalThis.fetch = vi.fn().mockImplementationOnce(() => reply(200, { discord: false, passkeys: [passkey], recoveryCodesLeft: 8, recentSignIn: true }));

    render(<AccountView />);

    expect(await screen.findByRole("button", { name: "Add Discord" })).toBeInTheDocument();
    expect(screen.getByText("Laptop")).toBeInTheDocument();
    expect(screen.getByText(/8 unused codes/)).toBeInTheDocument();
  });

  it("shows the vault's reason when the last passkey cannot be removed", async () => {
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => reply(200, { discord: false, passkeys: [passkey], recoveryCodesLeft: 8, recentSignIn: true }))
      .mockImplementationOnce(() => reply(400, "this is your only way to sign in\n"));
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const user = userEvent.setup();

    render(<AccountView />);
    await user.click(await screen.findByRole("button", { name: "Remove Laptop" }));

    expect(await screen.findByRole("status")).toHaveTextContent("this is your only way to sign in");
  });

  it("unlinks Discord from an account with a passkey", async () => {
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => reply(200, { discord: true, passkeys: [passkey], recoveryCodesLeft: 8, recentSignIn: true }))
      .mockImplementationOnce(() => reply(200, ""))
      .mockImplementationOnce(() => reply(200, { discord: false, passkeys: [passkey], recoveryCodesLeft: 8, recentSignIn: true }));
    globalThis.fetch = fetchMock;
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const user = userEvent.setup();

    render(<AccountView />);
    await user.click(await screen.findByRole("button", { name: "Unlink Discord" }));

    expect(await screen.findByRole("button", { name: "Add Discord" })).toBeInTheDocument();
    expect(fetchMock.mock.calls[1][0]).toBe("/api/players/me/discord");
    expect(fetchMock.mock.calls[1][1].method).toBe("DELETE");
  });

  it("does not offer to unlink Discord without a passkey", async () => {
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => reply(200, { discord: true, passkeys: [], recoveryCodesLeft: 0, recentSignIn: true }));

    render(<AccountView />);

    expect(await screen.findByText(/add a passkey first/)).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Unlink Discord" })).not.toBeInTheDocument();
  });

  it("shows new recovery codes once they are made", async () => {
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => reply(200, { discord: true, passkeys: [], recoveryCodesLeft: 0, recentSignIn: true }))
      .mockImplementationOnce(() => reply(200, { recoveryCodes: ["aaaa-bbbb"] }))
      .mockImplementationOnce(() => reply(200, { discord: true, passkeys: [], recoveryCodesLeft: 1, recentSignIn: true }));
    globalThis.fetch = fetchMock;
    const user = userEvent.setup();

    render(<AccountView />);
    await user.click(await screen.findByRole("button", { name: "Make new codes" }));

    expect(await screen.findByText("aaaa-bbbb")).toBeInTheDocument();
    expect(fetchMock.mock.calls[1][0]).toBe("/api/players/me/recovery-codes");
  });

  it("asks for a new sign-in before changing how an older session signs in", async () => {
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => reply(200, { discord: true, passkeys: [], recoveryCodesLeft: 3, recentSignIn: false }))
      .mockImplementationOnce(() => reply(400, "that recovery code is not valid\n"));
    globalThis.fetch = fetchMock;
    const user = userEvent.setup();

    render(<AccountView />);

    expect(await screen.findByRole("link", { name: "Sign in with Discord" })).toHaveAttribute("href", "/auth/discord/login");
    expect(screen.getByRole("button", { name: "Make new codes" })).toBeDisabled();
    await user.type(screen.getByLabelText("Recovery code"), "nope");
    await user.click(screen.getByRole("button", { name: "Sign in with a recovery code" }));
    expect(await screen.findByRole("status")).toHaveTextContent("that recovery code is not valid");
    expect(fetchMock.mock.calls[1][0]).toBe("/auth/recovery");
  });
});
