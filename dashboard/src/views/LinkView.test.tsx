import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import LinkView from "./LinkView";

describe("LinkView", () => {
  beforeEach(() => vi.restoreAllMocks());

  it("submits the entered code and shows a success message", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue({ ok: true, status: 200, text: async () => "" });
    render(<LinkView />);

    await userEvent.type(screen.getByLabelText(/code/i), "ABCD1234");
    await userEvent.click(screen.getByRole("button", { name: /^link$/i }));

    expect(await screen.findByText(/device linked/i)).toBeInTheDocument();
    expect(globalThis.fetch).toHaveBeenCalledWith(
      "/api/players/me/link-device",
      expect.objectContaining({ method: "POST" }),
    );
  });

  it("shows an error message on an invalid code", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue({ ok: false, status: 400, text: async () => "invalid or expired code" });
    render(<LinkView />);

    await userEvent.type(screen.getByLabelText(/code/i), "WRONG");
    await userEvent.click(screen.getByRole("button", { name: /^link$/i }));

    expect(await screen.findByText(/invalid or expired code/i)).toBeInTheDocument();
  });

  it("unlinks every game after the player confirms", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue({ ok: true, status: 200, json: async () => ({ revoked: 2 }) });
    vi.spyOn(window, "confirm").mockReturnValue(true);
    render(<LinkView />);

    await userEvent.click(screen.getByRole("button", { name: /unlink all games/i }));

    expect(await screen.findByText(/unlinked 2/i)).toBeInTheDocument();
    expect(globalThis.fetch).toHaveBeenCalledWith(
      "/api/players/me/adapter-tokens/revoke",
      expect.objectContaining({ method: "POST" }),
    );
  });

  it("does nothing when the player cancels the unlink", async () => {
    globalThis.fetch = vi.fn();
    vi.spyOn(window, "confirm").mockReturnValue(false);
    render(<LinkView />);

    await userEvent.click(screen.getByRole("button", { name: /unlink all games/i }));

    expect(globalThis.fetch).not.toHaveBeenCalled();
  });
});
