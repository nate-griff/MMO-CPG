# Stardew Valley co-op: design

Date: 2026-12-31. Issue: [#210](https://github.com/nate-griff/MMO-CPG/issues/210).

**Status:** built in the [adapter](../../../adapters/stardew) and covered by its tests against a fake game. **Nobody has tried it in a real co-op session.** It extends the [adapter design](2026-12-28-stardew-adapter-design.md), whose rules for selling and delivery still hold.

## Scope

| In | Out |
|---|---|
| Players on their own computers on one farm, each linked to their own vault account | Split screen: the mod stays off |
| Selling, buying and delivery for host and farmhands | A hosted farm with no one playing ([#211](https://github.com/nate-griff/MMO-CPG/issues/211)) |

The host needs the mod, linked or not. A farmhand needs it only to trade.

## The problem

Only the host's game writes the save. A farmhand's game cannot tell what that file holds, and a farmhand can leave and come back during a day, getting the day so far from the host's memory.

## What a farmhand's mod keeps, and where

The sell box and parcels are kept in the farmer's `modData`, on the same farmer as the inventory they came from. The host's game holds both and writes both, so a day is kept or thrown away for both together. The host's own data stays in SMAPI's save data, as in singleplayer.

Other players' games receive a farmer's `modData`, so they can see the vault address and account id kept with a box. The link token and delivery claim ids stay on the farmhand's own computer. As with the rest of the save, a farmhand has to trust the host with what it holds.

## When something counts as saved

A farmhand's mod takes nothing as saved on its own, whatever save events its game raises. The host's mod says so, by name:

1. When a farm loads, the host's mod notes each farmhand's sell box keys and parcel sessions. They came from disk, so they are saved.
2. When the game starts saving, it notes them again. Once `Saved` fires, that note becomes the saved one, and each farmhand is sent theirs.
3. A farmhand who joins asks for theirs, and can do nothing until the host answers. The host's mod answers with the last saved note, not with what it holds now.

So a message that is lost, or never comes because the host has no mod, leaves stacks unsent and parcels sealed. It never sends early.

## Delivery

A farmhand's claimed delivery goes into `modData` at once, so that the host's next save holds it. The farmhand's mod keeps it open with heartbeats until the host says a save held it, and only then reports the goods as gone and unseals the parcel.

| What happens | Result |
|---|---|
| Farmhand leaves before the host confirms | The farmhand's mod sends everything back to the vault. A copy of the parcel saved by the host never opens |
| Farmhand's game dies, and they rejoin before the host saves | The unsaved parcel is dropped and the goods go back |
| Farmhand's game dies, the host saves, they rejoin | The parcel is in the save, so it unseals. If the vault has given up on it meanwhile, it is discarded and the goods go back |
| Host quits before sleep | The parcel is thrown away with the day. The goods stay in the vault |

## Selling

| What happens | Result |
|---|---|
| Farmhand leaves mid-day, host sleeps | The stack is in the save, in the box. It sells when the farmhand rejoins |
| Farmhand rejoins the same day | Nothing is sold, and the stack can still be taken back |
| Host quits before sleep | The farmhand has the stack back |
| A sale is paid, then the host throws the day away | The box comes back with the save and is sent again with the same key, so the vault pays once |

## Mid-day save mods

The host's save is the only one, so the host's mod decides. If the host's game has a listed mod, the host's mod tells farmhands to stay off.

## Not yet tried in the game

The tests run the adapter against a fake game. They assume these, which only a real session can show:

- A farmhand's `modData` reaches the host and is written with their inventory, also when they have disconnected.
- `Game1.getAllFarmhands()` gives the host each farmhand, connected or not, as the save will write them.
- The host's `Saving` fires before the game copies farmhands into the save.
- Mod messages arrive between the host and a farmhand as soon as the farmhand's farm has loaded.
