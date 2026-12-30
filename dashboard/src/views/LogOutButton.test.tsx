import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import LogOutButton from "./LogOutButton";

describe("LogOutButton", () => {
  const reload = vi.fn();

  beforeEach(() => {
    vi.restoreAllMocks();
    reload.mockClear();
    sessionStorage.clear();
    vi.stubGlobal("location", { ...window.location, reload });
  });
  afterEach(() => vi.unstubAllGlobals());

  it("ends the session on the vault, then starts the page again", async () => {
    const fetchMock = vi.fn().mockResolvedValue({ ok: true, status: 204 });
    globalThis.fetch = fetchMock;
    sessionStorage.setItem("mmo-cpg:recovered", "7");
    const user = userEvent.setup();

    render(<LogOutButton />);
    await user.click(screen.getByRole("button", { name: "Log out" }));

    await waitFor(() => expect(reload).toHaveBeenCalled());
    expect(fetchMock).toHaveBeenCalledWith("/auth/logout", { method: "POST", credentials: "include" });
    expect(sessionStorage.getItem("mmo-cpg:recovered")).toBeNull();
  });

  it("says so, and stays on the page, when the vault could not log out", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue({ ok: false, status: 500 });
    const user = userEvent.setup();

    render(<LogOutButton />);
    await user.click(screen.getByRole("button", { name: "Log out" }));

    expect(await screen.findByRole("alert")).toHaveTextContent("Couldn't log out");
    expect(reload).not.toHaveBeenCalled();
    expect(screen.getByRole("button", { name: "Log out" })).toBeEnabled();
  });
});
