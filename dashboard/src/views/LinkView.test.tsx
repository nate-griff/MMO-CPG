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
    await userEvent.click(screen.getByRole("button", { name: /link/i }));

    expect(await screen.findByText(/linked/i)).toBeInTheDocument();
    expect(globalThis.fetch).toHaveBeenCalledWith(
      "/api/players/me/link-device",
      expect.objectContaining({ method: "POST" }),
    );
  });

  it("shows an error message on an invalid code", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue({ ok: false, status: 400, text: async () => "invalid or expired code" });
    render(<LinkView />);

    await userEvent.type(screen.getByLabelText(/code/i), "WRONG");
    await userEvent.click(screen.getByRole("button", { name: /link/i }));

    expect(await screen.findByText(/invalid or expired code/i)).toBeInTheDocument();
  });
});
