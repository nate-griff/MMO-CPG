# Item custody and translation rules

Date: 2026-12-28

**Status:** draft for the maintainer's review.

These are the rules any vault, adapter or schema change follows when it moves, stores or translates an item. A change that needs to break one starts with a design issue (see `AGENTS.md`, workflow rule 1).

Read them with [Cross-game translation: design notes](2026-12-28-cross-game-translation-design.md).

## Rules

### 1. Items move. They are never copied.

- Taking an item into the vault removes it from the game first, and the vault records it only after that. A failure in between may lose the item, but never copies it.
- Sending an item to a game marks its record as out, before the game gives the item. While it is out, it cannot be sent anywhere else or sold.
- An item a game has claimed is not returned to the vault automatically unless the game reports it was not given.
- Stacked goods, which cannot carry a mark of their own, are one-way. Sending a stack to a game uses up its record, and goods brought back are recorded as new.

### 2. One item, one record, one owner.

A player owns one thing: the vault record. The item seen in a game is that record on loan, not a second item the player also owns. Stacked goods are the exception (rule 1).

### 3. Original details stay on the record.

- Enchantments and other game-specific details are kept on the record, unchanged.
- A game that cannot use a detail leaves it alone.
- The details come back when the item returns to its game.
- Losses always carry home: wear, quantity used, and items destroyed or sold from the game. An item used up, destroyed or sold that way closes its record.
- When an item returns from its originating game, its state there replaces the saved details.

### 4. Another game's version is built when needed.

- The vault works it out from the record and that game's table at the time of the move.
- It is not stored as another item, and it is discarded when the item returns.
- The vault keeps no history of what an item turned into. Logging that a record moved (record, game, time) is fine.

### 5. Translation uses fixed tables.

- Each game has one table into the shared item list, not one table per pair of games.
- Tables are written and reviewed ahead of time, and the same input always gives the same result.
- No AI model creates or chooses an item while a player is moving one. Using AI tools to help write code or tables beforehand is fine when a person reviews the result.

### 6. No NFTs and no blockchain.

The vault database is the only record of ownership.

### 7. Coins come first.

- Value moves between games by selling resources for coins and buying with coins elsewhere.
- Selling uses the item up. Buying is a separate purchase from that game's price list, with no link to what was sold.
- Across all games, the lowest buy price of an item type stays above its highest sell price, so no one can trade in a loop for coins.
- Item-to-item transfer comes later, with its own design.

## Where the code does not meet these yet

- On a remote server, a crash before the server's next save can bring a removed stack back while the vault keeps what it credited for it (rule 1).
- If the singleplayer world fails to save after a removal, the vault is still credited, so a crash can bring the stack back (rule 1).
- If the game gives a claimed item too late for the mod to see it, the mod reports it as not given and it returns to the vault (rule 1).
- A claim marks the vault row `Consumed`, and a later import creates a new row or joins a matching stack, so no record follows gear across a trip (rules 2 and 3).
- Prices are checked one game at a time (rule 7). This matters once a second game has prices.
- Custom names, lore, armour trims, other item components and the namespace of modded enchantments are dropped (rule 3).

## To settle

It is open whether upgrades gained in another game should ever carry home. They are not kept for now. Decide before item-to-item transfer is designed.

The translation notes' open questions on coins apply before coins move between servers.
