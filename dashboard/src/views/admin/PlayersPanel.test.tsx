import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { describe, it, expect, vi, beforeEach } from "vitest";
import PlayersPanel from "./PlayersPanel";

function jsonResponse(body: unknown, status = 200) {
  return Promise.resolve({
    ok: status >= 200 && status < 300,
    status,
    headers: new Headers({ "Content-Type": "application/json" }),
    json: async () => body,
    text: async () => JSON.stringify(body),
  });
}

function textResponse(text: string, status: number) {
  return Promise.resolve({ ok: status >= 200 && status < 300, status, headers: new Headers(), text: async () => text });
}

const admin = {
  accountId: "acc-boss",
  discordId: "100",
  username: "boss",
  avatarUrl: "https://cdn.discordapp.com/avatars/100/a.png",
  admin: true,
  addedAt: "2026-12-28T12:00:00Z",
  links: [],
};
const miner = {
  accountId: "acc-miner",
  discordId: "200",
  username: "miner",
  avatarUrl: null,
  admin: false,
  addedAt: "2026-12-28T12:00:00Z",
  links: [
    {
      kind: "server",
      gameId: "minecraft",
      serverName: "Survival",
      subjectId: "uuid-1",
      subjectName: "<b>Steve</b>",
      createdAt: "2026-12-28T12:00:00Z",
      lastUsedAt: "2026-12-28T12:00:00Z",
    },
    {
      kind: "mod",
      gameId: "stardew",
      serverName: null,
      subjectId: null,
      subjectName: null,
      createdAt: "2026-12-28T12:00:00Z",
      lastUsedAt: null,
    },
  ],
};
const request = {
  accountId: null,
  discordId: "300",
  username: "newcomer",
  avatarUrl: "",
  requestedAt: "2026-12-28T12:00:00Z",
  lastAttemptAt: "2026-12-28T12:00:00Z",
};
const list = { players: [admin, miner], requests: [request] };

describe("PlayersPanel", () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it("lists waiting requests above allowed players", async () => {
    globalThis.fetch = vi.fn().mockImplementationOnce(() => jsonResponse(list));

    const { container } = render(<PlayersPanel />);

    const waiting = await screen.findByText("newcomer");
    expect(waiting.compareDocumentPosition(screen.getByText("miner"))).toBe(Node.DOCUMENT_POSITION_FOLLOWING);
    expect(screen.getByText("300")).toBeInTheDocument();
    expect(screen.getByText("200")).toBeInTheDocument();
    const avatars = container.querySelectorAll("img");
    expect(avatars).toHaveLength(1);
    expect(avatars[0]).toHaveAttribute("src", admin.avatarUrl);
  });

  it("shows linked games, with what the game reported as plain text", async () => {
    globalThis.fetch = vi.fn().mockImplementationOnce(() => jsonResponse(list));

    render(<PlayersPanel />);

    const [server, mod] = await screen.findAllByRole("listitem");
    expect(server).toHaveTextContent("Minecraft, server Survival");
    expect(server).toHaveTextContent("Name reported by the game: <b>Steve</b>");
    expect(server).toHaveTextContent("ID reported by the game: uuid-1");
    expect(mod).toHaveTextContent("Stardew Valley, mod on the player's computer");
    expect(mod).toHaveTextContent("Name reported by the game: not reported");
    expect(mod).toHaveTextContent("ID reported by the game: not reported");
    expect(mod).toHaveTextContent("last used never");
  });

  it("offers no Remove for an admin", async () => {
    globalThis.fetch = vi.fn().mockImplementationOnce(() => jsonResponse(list));

    render(<PlayersPanel />);

    const row = (await screen.findByText("boss")).closest("tr")!;
    expect(within(row).queryByRole("button", { name: /remove/i })).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Remove miner" })).toBeInTheDocument();
  });

  it("shows the ID of a player who has not signed in yet", async () => {
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse({ players: [{ ...miner, username: null, links: [] }], requests: [] }));

    render(<PlayersPanel />);

    expect(await screen.findByText("Not signed in yet")).toBeInTheDocument();
    expect(screen.getByText("200")).toBeInTheDocument();
    expect(screen.getByText("No waiting requests.")).toBeInTheDocument();
  });

  it.each([
    { button: "Approve newcomer", url: "/admin/players", method: "POST", done: "Approved newcomer." },
    { button: "Dismiss newcomer", url: "/admin/access-requests/300", method: "DELETE", done: "Dismissed newcomer." },
  ])("$button sends the change and reloads the list", async ({ button, url, method, done }) => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse(list))
      .mockImplementationOnce(() => textResponse("", 200))
      .mockImplementationOnce(() => jsonResponse({ ...list, requests: [] }));
    globalThis.fetch = fetchMock;

    render(<PlayersPanel />);
    await user.click(await screen.findByRole("button", { name: button }));

    expect(await screen.findByText(done)).toBeInTheDocument();
    expect(screen.getByText("No waiting requests.")).toBeInTheDocument();
    const [calledUrl, init] = fetchMock.mock.calls[1];
    expect(calledUrl).toBe(url);
    expect(init.method).toBe(method);
    if (method === "POST") expect(JSON.parse(init.body)).toEqual({ discordId: "300" });
  });

  it("approves a passkey account by its account ID", async () => {
    const user = userEvent.setup();
    const passkeyRequest = { ...request, accountId: "acc-new", discordId: null };
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse({ players: [], requests: [passkeyRequest] }))
      .mockImplementationOnce(() => textResponse("", 200))
      .mockImplementationOnce(() => jsonResponse({ players: [], requests: [] }));
    globalThis.fetch = fetchMock;

    render(<PlayersPanel />);
    expect(await screen.findByText("acc-new")).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Approve newcomer" }));

    expect(await screen.findByText("Approved newcomer.")).toBeInTheDocument();
    expect(JSON.parse(fetchMock.mock.calls[1][1].body)).toEqual({ accountId: "acc-new" });
  });

  it("adds a player by Discord ID", async () => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse({ players: [], requests: [] }))
      .mockImplementationOnce(() => textResponse("", 200))
      .mockImplementationOnce(() => jsonResponse({ players: [miner], requests: [] }));
    globalThis.fetch = fetchMock;

    render(<PlayersPanel />);
    await user.type(await screen.findByLabelText("Discord ID"), " 200 ");
    await user.click(screen.getByRole("button", { name: "Add player" }));

    expect(await screen.findByText("Added 200.")).toBeInTheDocument();
    expect(screen.getByText("miner")).toBeInTheDocument();
    expect(screen.getByLabelText("Discord ID")).toHaveValue("");
    expect(JSON.parse(fetchMock.mock.calls[1][1].body)).toEqual({ discordId: "200" });
  });

  it("sends nothing for a Discord name", async () => {
    const user = userEvent.setup();
    const fetchMock = vi.fn().mockImplementationOnce(() => jsonResponse(list));
    globalThis.fetch = fetchMock;

    render(<PlayersPanel />);
    await user.type(await screen.findByLabelText("Discord ID"), "miner");
    await user.click(screen.getByRole("button", { name: "Add player" }));

    expect(await screen.findByText(/digits only/)).toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it("removes a player after a confirmation", async () => {
    const user = userEvent.setup();
    const fetchMock = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse(list))
      .mockImplementationOnce(() => textResponse("", 200))
      .mockImplementationOnce(() => jsonResponse({ players: [admin], requests: [] }));
    globalThis.fetch = fetchMock;
    const confirmSpy = vi.spyOn(window, "confirm").mockReturnValue(true);

    render(<PlayersPanel />);
    await user.click(await screen.findByRole("button", { name: "Remove miner" }));

    expect(confirmSpy).toHaveBeenCalledWith(expect.stringMatching(/items and coins are kept/));
    expect(await screen.findByText("Removed miner.")).toBeInTheDocument();
    expect(screen.queryByText("miner")).not.toBeInTheDocument();
    expect(fetchMock.mock.calls[1][0]).toBe("/admin/players/acc-miner");
    expect(fetchMock.mock.calls[1][1].method).toBe("DELETE");
  });

  it("removes nothing when the confirmation is declined", async () => {
    const user = userEvent.setup();
    const fetchMock = vi.fn().mockImplementationOnce(() => jsonResponse(list));
    globalThis.fetch = fetchMock;
    vi.spyOn(window, "confirm").mockReturnValue(false);

    render(<PlayersPanel />);
    await user.click(await screen.findByRole("button", { name: "Remove miner" }));

    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it("shows the vault's message and keeps the row when a change is refused", async () => {
    const user = userEvent.setup();
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse(list))
      .mockImplementationOnce(() => textResponse("no such request", 404));

    render(<PlayersPanel />);
    await user.click(await screen.findByRole("button", { name: "Dismiss newcomer" }));

    expect(await screen.findByText("no such request")).toBeInTheDocument();
    expect(screen.getByText("newcomer")).toBeInTheDocument();
  });

  it("still says a change was made when reloading the list fails", async () => {
    const user = userEvent.setup();
    globalThis.fetch = vi
      .fn()
      .mockImplementationOnce(() => jsonResponse(list))
      .mockImplementationOnce(() => textResponse("", 200))
      .mockImplementationOnce(() => textResponse("internal error", 500));

    render(<PlayersPanel />);
    await user.click(await screen.findByRole("button", { name: "Approve newcomer" }));

    expect(await screen.findByText(/Approved newcomer\. The list couldn't be reloaded/)).toBeInTheDocument();
  });

  it("says so when the vault has no player list", async () => {
    globalThis.fetch = vi.fn().mockImplementationOnce(() => textResponse("404 page not found", 404));

    render(<PlayersPanel />);

    expect(await screen.findByText(/This vault has no player list/)).toBeInTheDocument();
  });

  it("shows the vault's message when loading fails", async () => {
    globalThis.fetch = vi.fn().mockImplementationOnce(() => textResponse("failed to load players", 500));

    render(<PlayersPanel />);

    expect(await screen.findByText("failed to load players")).toBeInTheDocument();
  });
});
