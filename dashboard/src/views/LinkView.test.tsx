import { render, screen } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import LinkView from "./LinkView";

type Reply = { status?: number; json?: unknown; text?: string };

const PREVIEW = "POST /api/players/me/link-device/preview";
const CONFIRM = "POST /api/players/me/link-device";
const LINKS = "GET /api/players/me/links";
const UNLINK_ALL = "POST /api/players/me/adapter-tokens/revoke";

const clientCode = { kind: "client", gameId: "minecraft" };
const serverCode = {
  kind: "server",
  gameId: "minecraft",
  serverId: "server-1",
  serverName: "Survival",
  subjectId: "uuid-1",
  subjectName: "Steve",
};
const survival = {
  serverId: "server-1",
  serverName: "Survival",
  gameId: "minecraft",
  subjectId: "uuid-1",
  subjectName: "Steve",
  createdAt: "2026-12-28T12:00:00Z",
};

// mockVault answers by method and path. A list of replies is used up in order,
// and its last one repeats.
function mockVault(replies: Record<string, Reply | Reply[]>) {
  const queues = new Map<string, Reply[]>(
    Object.entries({ [LINKS]: { json: [] }, ...replies }).map(([key, value]) => [key, [value].flat()]),
  );
  const fetchMock = vi.fn(async (path: string, init?: RequestInit) => {
    const key = `${init?.method ?? "GET"} ${path}`;
    const queue = queues.get(key);
    if (!queue) throw new Error(`unexpected request: ${key}`);
    const { status = 200, json, text = "" } = queue.length > 1 ? queue.shift()! : queue[0];
    return { ok: status < 300, status, json: async () => json, text: async () => text };
  });
  globalThis.fetch = fetchMock as unknown as typeof fetch;
  return {
    bodies: (key: string) =>
      fetchMock.mock.calls
        .filter(([path, init]) => `${init?.method ?? "GET"} ${path}` === key)
        .map(([, init]) => (init?.body ? JSON.parse(init.body as string) : null)),
  };
}

async function enterCode(code: string) {
  await userEvent.type(screen.getByLabelText(/code/i), code);
  await userEvent.click(screen.getByRole("button", { name: /^link$/i }));
}

describe("LinkView", () => {
  beforeEach(() => vi.restoreAllMocks());

  it("links a game after showing which one, and shows a success message", async () => {
    const vault = mockVault({ [PREVIEW]: { json: clientCode }, [CONFIRM]: {} });
    render(<LinkView />);

    await enterCode("ABCD1234");
    expect(await screen.findByText(/link a minecraft game to your vault/i)).toBeInTheDocument();
    expect(vault.bodies(PREVIEW)).toEqual([{ code: "ABCD1234" }]);
    expect(vault.bodies(CONFIRM)).toEqual([]);

    await userEvent.click(screen.getByRole("button", { name: "Confirm link" }));
    expect(await screen.findByText(/device linked/i)).toBeInTheDocument();
    expect(vault.bodies(CONFIRM)).toEqual([{ code: "ABCD1234" }]);
  });

  it("shows the server and the player before linking a server", async () => {
    const vault = mockVault({
      [LINKS]: [{ json: [] }, { json: [survival] }],
      [PREVIEW]: { json: serverCode },
      [CONFIRM]: {},
    });
    render(<LinkView />);

    await enterCode("ABCD1234");
    expect(await screen.findByText("Survival")).toBeInTheDocument();
    expect(screen.getByText("Steve")).toBeInTheDocument();
    expect(
      screen.getByText("This server will be able to use your vault, even while you are offline."),
    ).toBeInTheDocument();
    expect(vault.bodies(CONFIRM)).toEqual([]);

    await userEvent.click(screen.getByRole("button", { name: "Confirm link" }));
    expect(await screen.findByText(/linked to survival/i)).toBeInTheDocument();
    expect(vault.bodies(CONFIRM)).toEqual([{ code: "ABCD1234", serverId: "server-1", subjectId: "uuid-1" }]);
    expect(await screen.findByRole("button", { name: "Remove" })).toBeInTheDocument();
  });

  it("links nothing when the player cancels", async () => {
    const vault = mockVault({ [PREVIEW]: { json: serverCode } });
    render(<LinkView />);

    await enterCode("ABCD1234");
    await userEvent.click(await screen.findByRole("button", { name: "Cancel" }));

    expect(screen.getByLabelText(/code/i)).toBeInTheDocument();
    expect(vault.bodies(CONFIRM)).toEqual([]);
  });

  it("shows an error message on an invalid code", async () => {
    const vault = mockVault({ [PREVIEW]: { status: 400, text: "invalid or expired code" } });
    render(<LinkView />);

    await enterCode("WRONG");

    expect(await screen.findByText(/invalid or expired code/i)).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Confirm link" })).not.toBeInTheDocument();
    expect(vault.bodies(CONFIRM)).toEqual([]);
  });

  it("shows an error message when the code expires before the player confirms", async () => {
    mockVault({ [PREVIEW]: { json: serverCode }, [CONFIRM]: { status: 400, text: "invalid or expired code" } });
    render(<LinkView />);

    await enterCode("ABCD1234");
    await userEvent.click(await screen.findByRole("button", { name: "Confirm link" }));

    expect(await screen.findByText(/invalid or expired code/i)).toBeInTheDocument();
  });

  it("lists linked servers and removes one after the player confirms", async () => {
    const vault = mockVault({ [LINKS]: { json: [survival] }, "DELETE /api/players/me/links/server-1": {} });
    vi.spyOn(window, "confirm").mockReturnValue(true);
    render(<LinkView />);

    expect(await screen.findByText("Survival")).toBeInTheDocument();
    expect(screen.getByText("Steve")).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Remove" }));

    expect(await screen.findByText("Removed Survival.")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Remove" })).not.toBeInTheDocument();
    expect(vault.bodies("DELETE /api/players/me/links/server-1")).toHaveLength(1);
  });

  it("says so when the linked servers cannot be loaded", async () => {
    mockVault({ [LINKS]: { status: 500 } });
    render(<LinkView />);

    expect(await screen.findByText(/GET links failed: 500/)).toBeInTheDocument();
    expect(screen.queryByText(/no game servers/i)).not.toBeInTheDocument();
  });

  it("unlinks every game after the player confirms", async () => {
    const vault = mockVault({
      [LINKS]: [{ json: [survival] }, { json: [] }],
      [UNLINK_ALL]: { json: { revoked: 2 } },
    });
    vi.spyOn(window, "confirm").mockReturnValue(true);
    render(<LinkView />);

    await userEvent.click(screen.getByRole("button", { name: /unlink all games/i }));

    expect(await screen.findByText(/unlinked 2/i)).toBeInTheDocument();
    expect(vault.bodies(UNLINK_ALL)).toHaveLength(1);
    expect(await screen.findByText(/no game servers/i)).toBeInTheDocument();
  });

  it("does nothing when the player cancels the unlink", async () => {
    const vault = mockVault({ [LINKS]: { json: [survival] } });
    vi.spyOn(window, "confirm").mockReturnValue(false);
    render(<LinkView />);

    await userEvent.click(await screen.findByRole("button", { name: "Remove" }));
    await userEvent.click(screen.getByRole("button", { name: /unlink all games/i }));

    expect(vault.bodies(UNLINK_ALL)).toEqual([]);
    expect(screen.getByText("Survival")).toBeInTheDocument();
  });
});
