import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import SignIn from "./SignIn";

const bytes = (text: string) => new TextEncoder().encode(text).buffer;

function reply(status: number, body: unknown) {
  const json = typeof body !== "string";
  return Promise.resolve({
    ok: status < 300,
    status,
    headers: new Headers({ "Content-Type": json ? "application/json" : "text/plain" }),
    json: async () => body,
    text: async () => (json ? JSON.stringify(body) : body),
  });
}

/** Stands in for the browser and its passkey. */
function browser(credential: unknown) {
  const create = vi.fn().mockResolvedValue(credential);
  const get = vi.fn().mockResolvedValue(credential);
  vi.stubGlobal("PublicKeyCredential", function PublicKeyCredential() {});
  Object.defineProperty(navigator, "credentials", { configurable: true, value: { create, get } });
  return { create, get };
}

describe("SignIn", () => {
  beforeEach(() => vi.restoreAllMocks());
  afterEach(() => vi.unstubAllGlobals());

  it("offers no passkey where the browser has none", () => {
    render(<SignIn title="MMO CPG" canCreate />);

    expect(screen.getByRole("link", { name: "Log in with Discord" })).toHaveAttribute("href", "/auth/discord/login");
    expect(screen.queryByRole("button", { name: /passkey/i })).not.toBeInTheDocument();
  });

  it("makes no accounts on the admin site", () => {
    browser(null);
    render(<SignIn title="MMO CPG Admin" />);

    expect(screen.getByRole("button", { name: "Sign in with a passkey" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /create an account/i })).not.toBeInTheDocument();
  });

  it("creates an account, shows its recovery codes and says it waits", async () => {
    const { create } = browser({
      id: "cred",
      response: {
        clientDataJSON: bytes("client"),
        getAuthenticatorData: () => bytes("data"),
        getPublicKey: () => bytes("key"),
        getPublicKeyAlgorithm: () => -7,
      },
    });
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => reply(200, { challenge: "YWJj", rpId: "localhost", userId: "dXNlcg", username: "Pat" }))
      .mockImplementationOnce(() => reply(200, { accountId: "acc-1", recoveryCodes: ["aaaa-bbbb", "cccc-dddd"] }));
    globalThis.fetch = fetchMock;
    const user = userEvent.setup();

    render(<SignIn title="MMO CPG" canCreate />);
    await user.click(screen.getByRole("button", { name: "Create an account with a passkey" }));
    await user.type(screen.getByLabelText("Your name"), "Pat");
    await user.click(screen.getByRole("button", { name: "Create account" }));

    expect(await screen.findByText("acc-1")).toBeInTheDocument();
    expect(screen.getByText("aaaa-bbbb")).toBeInTheDocument();
    expect(create.mock.calls[0][0].publicKey.authenticatorSelection.userVerification).toBe("required");
    expect(JSON.parse(fetchMock.mock.calls[1][1].body)).toEqual({
      id: "cred",
      clientDataJSON: "Y2xpZW50",
      authenticatorData: "ZGF0YQ",
      publicKey: "a2V5",
      publicKeyAlgorithm: -7,
    });
  });

  it("says an unapproved account waits", async () => {
    browser({ id: "cred", response: { clientDataJSON: bytes("c"), authenticatorData: bytes("a"), signature: bytes("s") } });
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => reply(200, { challenge: "YWJj", rpId: "localhost" }))
      .mockImplementationOnce(() => reply(403, { pending: true, accountId: "acc-2" }));
    const user = userEvent.setup();

    render(<SignIn title="MMO CPG" />);
    await user.click(screen.getByRole("button", { name: "Sign in with a passkey" }));

    expect(await screen.findByRole("status")).toHaveTextContent("approve account acc-2");
  });

  it("shows why a recovery code was refused", async () => {
    globalThis.fetch = vi.fn().mockImplementationOnce(() => reply(400, "that recovery code is not valid\n"));
    const user = userEvent.setup();

    render(<SignIn title="MMO CPG" />);
    await user.click(screen.getByRole("button", { name: "Use a recovery code" }));
    await user.type(screen.getByLabelText("Recovery code"), "nope");
    await user.click(screen.getByRole("button", { name: "Sign in" }));

    expect(await screen.findByRole("alert")).toHaveTextContent("that recovery code is not valid");
  });
});
