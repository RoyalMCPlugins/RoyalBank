## 2026.52.2 - 2026-12-26

RoyalSkyblock has its own bank. On a server with RoyalSkyblock, RoyalBank now closes and moves the old balances there. Without RoyalSkyblock, your bank works as before.

### Before you update
- **Back up first.** Copy `plugins/RoyalBank/` and your database. The update only adds new tables, so you can go back to 2026.52.1. Money that is on its way to the Skyblock bank is not shown there until you update again.
- **Once balances have moved, do not put an old copy of the RoyalBank data back.**
- Servers that share one MySQL database have to be stopped and updated together. There are no new settings. On MySQL, the database user needs the rights `CREATE` and `DROP`.

**With RoyalSkyblock:**

- **Update RoyalSkyblock to 2026.52.4 at the same time.** Older versions cannot take the balances. RoyalBank is then closed and the money stays in it until you update RoyalSkyblock.
- Players use RoyalSkyblock's `/bank`. RoyalBank's accounts, interest, transfers, upgrades, menus, leaderboard, placeholders, API and loss on death are off.
- Each balance goes once to the player's oldest own profile that is not Ironman, when they are on it. They get a message. On MySQL this starts about five minutes after the update.
- Players with only Ironman profiles or somebody else's coop keep the money in RoyalBank until they have another profile. If the Skyblock bank is full, the rest follows when there is room.
- **Bank levels, interest, history and shared accounts of other plugins are not moved.**
- Check that RoyalSkyblock starts without errors. If it did not at the first start, fix it, restart, and run `/royalbankadmin move all confirm`.
- If a server without RoyalSkyblock shares the RoyalBank database, start that server first. Its bank stays open, and balances are then not moved by themselves. Staff can move one player with `/royalbankadmin move <player>`. Do not use `move all` there, because it moves the balances of both servers. A database of its own for each is better.

**If you remove RoyalSkyblock for good:** RoyalBank stays closed until staff run `/royalbankadmin confirm-removal` and restart the server. This counts for all Royal plugins on that server. **Only confirm when no server on that database runs RoyalSkyblock any more.** Money in the Skyblock bank stays there. Money that was still on its way is listed by `/royalbankadmin waiting`, and `/royalbankadmin waiting <id> bank` puts it back.

### Features
- Old balances move to the Skyblock bank by themselves. RoyalBank copies its data before the first one moves.
- `/royalbankadmin` is a new staff command. Without RoyalSkyblock it does the same as `/bank admin`, also when another plugin has taken `/bank`. It needs `royalbank.admin`.
- With RoyalSkyblock, `/royalbankadmin status` and `balances` show what is still in RoyalBank, `move` moves it, and `waiting` shows what is on its way.
- `/royalbankadmin payments` lists payments from before that were never finished. Staff send the money to the Skyblock bank with `pay`, or finish with `close`.

### Not tested
- MariaDB. We tested with MySQL 8.4.
- Economy plugins that only use whole numbers.

## 2026.52.1 - 2026-12-25

### Before you update
- Back up `plugins/RoyalBank/` and your database. The update only adds new tables, so you can go back to 2026.52.0 if you need to.
- Servers that share one MySQL database have to be stopped and updated together.
- Each server now has its own `plugins/RoyalBank/server-id.txt`, made by the plugin. If you copy a server folder to make a new server, delete this file in the copy.
- New settings are added to your `config.yml` with their comments, after a backup.

### Features
- **Players can lose coins from their purse when they die** (`death-loss.enabled`). Off by default. Coins in the bank are safe.
- Set the loss with `percent` (default `50.0`), `safe-amount` and `max-loss`. You can also choose `disabled-worlds` and `protection-items` that prevent the loss. The item is used up, unless you set `consume-protection-item: false`.
- Players with `royalbank.deathloss.bypass` lose nothing. Nobody has it by default, not even operators.
- If another plugin already takes money on death, use only one of the two.
- Payments between the purse and the bank are recorded until both sides are done. If the plugin cannot tell how a payment ended, it waits for staff. Staff see a message when they join, and the console shows it too.
- `/bank admin payments` lists the waiting payments. Finish one with `/bank admin payments <id> <bank|close>`.
- `/bank admin view <player>` opens a player's bank to look at, also when the player is offline. Nothing can be changed there.
- Messages and menus support hex colours, written as `&#RRGGBB`.

### Fixes
- Coins stay correct after a crash or a server stop.
- Without EconGuard, warnings from the built-in check are kept until staff clear them.
- Old history and old transfer notices are cleaned once a day, not only at startup.
- Login to MySQL 8 works without a `properties` line.

### Not tested
- MariaDB. We tested with MySQL 8.4.
- An EcoItems item as a protection item for `death-loss`.
- Economy plugins that only use whole numbers.

## 2026.52.0 - 2026-12-24

### Before you update
- Back up `plugins/RoyalBank/` first. The previous version can still open the data if you go back.
- Players are now told at their next join about transfers they got while offline. `settings.transfer.notify-offline: false` turns it off.
- `shared-accounts.max-balance` is now applied.
- `/bank admin reset` asks a player who runs it for `confirm`.
- **If `storage.type` says MARIADB, read this.** The previous version treated that as SQLite. This version really connects to your MariaDB server. Set it to SQLITE to keep your current accounts. Any other unknown type stops the plugin.
- A `config.yml` with a YAML error now stops the plugin at startup. The console names the line.
- A bank upgrade whose cost has a mistake in `config.yml` can't be bought until you fix it. The log names the line.

### Features
- `/bank top` and rank placeholders. Off until `leaderboard.enabled: true`.
- Amounts such as `all`, `half` and `25%`.
- Interest options: automatic payout for online players, and a higher rate by permission. Off by default.
- `/bank transfer toggle` for players and `/bank admin transactions` for staff.
- A minimum playtime for the first-deposit bonus. Off by default.
- New settings are added to your `config.yml` with their comments, after a backup.
- Events and an async API for other plugins.

### Fixes
- Whole-number economies never gain or lose fractions.
- Items can't be dragged into bank menus.
- An account that can't be read says so instead of showing an empty one.

## 2026.50.1 - 2026-12-11

### Features
- mayor perks can scale bank interest (`e095a54`)

## 2026.50.0 - 2026-12-10

### Features
- add non-blocking variants of the shared-account API reads (`a96dba6`)

### Fixes
- log which Vault economy is in use (`6db8506`)
- follow Vault's current economy provider (#25) (`19dfc2a`)
- prune the bank ledger per account in batches, and only at startup (`85b6e75`)
- reload changed bank accounts with one query per 500 ids (`814fefc`)
- look up uncached /bank transfer and admin names off the main thread (`244014f`)
- build head:<name> menu items from a name-only profile (`30b0396`)
- look up /bank pay and admin target names without a blocking Mojang request (`143a45a`)

## 2026.42.0 - 2026-10-13

### Features
- refresh cached bank balances changed by another server (`9c15582`)

### Fixes
- update royal-common so a failed balance refresh is retried (`2e38cee`)
- run bank database work off the main thread (`94fe70a`)

## 2026.41.4 - 2026-10-11

### Fixes
- make every bank change one locked transaction (`9ba8375`)

### Documentation
- say each server needs its own database for now (`af0e633`)

## 2026.41.3 - 2026-10-11

### Fixes
- cancel a queued dialog answer when the prompt is dismissed (`439082c`)

## 2026.41.2 - 2026-10-11

### Fixes
- keep coop depositors across restarts (`8ef735a`)
- pay interest on the lowest balance held since the last claim (`5a69ec3`)

## 2026.41.1 - 2026-10-11

### Fixes
- say shorthand amounts work in the custom amount error (`d59c434`)
- report bank movements to EconGuard with the right direction and counterparty (`cd4f818`)

## 2026.41.0 - 2026-10-10

### Refactors
- read all player-facing text from config (`8cbe675`)
- replace the sign input with a native text dialog (`ec2db58`)

### Documentation
- add AGENTS.md with the suite's development standards (`95a09d6`)

## 2026.40.1 — 2026-10-03

### 🐛 Fixes
- keep synchronous=FULL for the money-handling store (`a57a360`)

## 2026.40.0 — 2026-10-03

### 🐛 Fixes
- apply every SQLite pragma, not just the first (`879674e`)
- use the ISO week-year for release versions (`290a631`)

## 2026.39.1 — 2026-09-24

### 🐛 Fixes
- end prompts whose answer can never arrive (`7304516`)
- keep the sign prompt off block entities and blocks already in use (`b441321`)

### 📝 Documentation
- add MIT license (`286c108`)

## 2026.39.0 — 2026-09-23

### 🔧 Other
- paper-api 26.2.build.121-stable -> 26.2.build.123-stable (`0194af1`)

## 2026.37.0 — 2026-09-13

### 🐛 Fixes
- release at 10:00 Central or later, not exactly 10:00 (`fae0a48`)

## 2026.36.0 — 2026-09-06

### ✨ Features
- optional playtime floor on bank transfers (`0674e91`)

### 🐛 Fixes
- announce interest auto-claimed at join (`ab7dbbb`)

### ♻️ Refactors
- custom amounts on a sign instead of public chat (`96c89e2`)

### 📝 Documentation
- state the Paper 26.2-or-newer requirement (`eced269`)

## 2026.32.0 — 2026-08-07

### ✨ Features
- report anonymous usage stats via bStats (`9f1cb43`)

### 🐛 Fixes
- stop menus rendering in italic (`d77fdb7`)

### 📝 Documentation
- document /bank transfer (`4601997`)

## 2026.29.1 — 2026-07-17

### 🐛 Fixes
- pass the Modrinth payload as a file, not inline (`d7a5db4`)

## 2026.29.0 — 2026-07-17

### ✨ Features
- id-keyed full accounts + personal-bank snapshot/restore (`7169127`)
- shared-account API for group/coop balances (`e7972c6`)
- resolve eco item ids in bank icons + auto-generated upgrade-cost icons (`79b954c`)
- player-head icons + eco-style direct row/column (`c60b754`)
- port bank menus to the shared EcoMenus engine (`f9a091b`)

### 🐛 Fixes
- use non-reserved alias 'rn' in prune query for MySQL compatibility (`f6a8f1a`)
- integrate EconGuard by reflection, drop stale dep, remove Gradle (`1bb71b8`)

### ♻️ Refactors
- unify storage on HikariCP with SQLite default + MySQL option (`9dcb207`)
- split bank package into command/ and service/ (`e4809a3`)

### 📝 Documentation
- add full admin and developer README (`5a78d98`)

