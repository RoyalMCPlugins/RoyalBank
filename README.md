# RoyalBank

RoyalBank is a Vault-backed bank plugin for Paper 26.2 or newer with upgradeable account tiers, configurable GUI menus, SQLite storage, daily interest, transaction history, optional EcoItems-style upgrade costs, optional PlaceholderAPI placeholders, and bStats.

Part of a suite with [RoyalAuctions](https://github.com/RoyalMCPlugins/RoyalAuctions),
[RoyalBazaar](https://github.com/RoyalMCPlugins/RoyalBazaar) and
[EconGuard](https://github.com/RoyalMCPlugins/EconGuard). Each works standalone.

## Requirements

- Paper 26.2 or newer, which needs Java 25
- Vault
- A Vault-compatible economy plugin
- Optional: EcoItems or another PDC-tagged custom item plugin
- Optional: PlaceholderAPI
- Optional: EconGuard — if present, every bank movement is reported to the shared audit ledger
  automatically. No configuration needed on either side.

## Install

1. Download `RoyalBank.jar`.
2. Put it in your server's `plugins/` folder, together with Vault and an economy plugin.
3. Restart the server.
4. Edit the generated files under `plugins/RoyalBank/`.
5. Run `/bank reload` after config/message/GUI edits.

## Commands

Player commands:

```text
/bank
/bank balance
/bank deposit <amount|all|half|25%>
/bank withdraw <amount|all|half|25%>
/bank transfer <player> <amount>
/bank transfer toggle
/bank top [page]          (when leaderboard.enabled is true)
/bank upgrade
/bank interest
/bank info
```

Admin commands:

```text
/bank reload
/bank admin balance <player>
/bank admin setbalance <player> <amount>
/bank admin addbalance <player> <amount>
/bank admin removebalance <player> <amount>
/bank admin setlevel <player> <level>
/bank admin reset <player> [confirm]
/bank admin transactions <player> [page] [type]
/bank admin view <player>
/bank admin backup
/bank admin flags [clear]
/bank admin payments [id] [bank|close]
```

`/royalbankadmin` is the same as `/bank admin`, for servers where another plugin has taken `/bank`. Next to RoyalSkyblock
it has [commands of its own](#royalskyblock).

## Permissions

```text
royalbank.use       default: true
royalbank.deposit   default: true
royalbank.withdraw  default: true
royalbank.upgrade   default: true
royalbank.transfer  default: true
royalbank.top       default: true
royalbank.interest.<name>   higher interest, see interest.permission-multipliers
royalbank.deathloss.bypass  default: false, never loses money on death
royalbank.admin     default: op
royalbank.alerts    default: op
```

GUI actions enforce the same deposit/withdraw/upgrade permissions as commands.

## Configuration files

Generated files:

```text
plugins/RoyalBank/config.yml
plugins/RoyalBank/messages.yml
plugins/RoyalBank/gui/main.yml
plugins/RoyalBank/gui/deposit.yml
plugins/RoyalBank/gui/withdraw.yml
plugins/RoyalBank/gui/transactions.yml
plugins/RoyalBank/gui/confirm-upgrade.yml
```

GUI files support configurable title, rows, filler item, item slots, materials, names, lore, actions, and sounds.

A `config.yml` that is not valid YAML stops RoyalBank at startup, and `/bank reload` keeps the values from before
and names the file and line. New settings from an update are added to `config.yml` with their comments at startup,
after a backup (`config.yml.bak-<time>`); nothing is ever added under `levels`. A broken `messages.yml` or menu
file runs on the default texts until it is fixed.

Several servers can share one MySQL database. Each needs its own `plugins/RoyalBank/server-id.txt`, which RoyalBank
creates; when you copy a server folder, delete that file from the copy. Update all of these servers together.

`storage.type` is `SQLITE`, `MYSQL` or `MARIADB`; anything else is an error.

## Losing money on death

`death-loss.enabled: true` makes dying cost a share of the purse, while money in the bank stays safe. It is off by
default. `percent`, `safe-amount` and `max-loss` set how much; `disabled-worlds`, `protection-items` and the permission
`royalbank.deathloss.bypass` set who is spared. Run `/bank reload` after a change. If another plugin already takes money
on death, use only one of them.

## Upgrade item requirements

Preferred shorthand format:

```yaml
upgrade-cost:
  money: 25000000.0
  items:
    - "minecraft:GOLD_BLOCK:64"
    - "ecoitems:enchanted_gold_block:20"
    - "ecoitems:bank_upgrade_core:1"
```

Vanilla requirements reject known custom/PDC-tagged EcoItems so a custom gold-block item does not satisfy `minecraft:GOLD_BLOCK`.

## PlaceholderAPI

If PlaceholderAPI is installed, RoyalBank registers these placeholders:

```text
%royalbank_balance%
%royalbank_balance_raw%
%royalbank_level%
%royalbank_level_name%
%royalbank_max_balance%
%royalbank_max_balance_raw%
%royalbank_bank_space%
%royalbank_bank_space_raw%
%royalbank_next_interest%
%royalbank_next_interest_raw%
%royalbank_interest_time%
%royalbank_max_interest%
%royalbank_combined_balance%
%royalbank_balance_short%
%royalbank_rank%
%royalbank_top_<n>_name%
%royalbank_top_<n>_balance%
%royalbank_top_<n>_balance_short%
```

The rank and top placeholders need `leaderboard.enabled: true`; they show `-` for a place nobody holds.

## For other plugins

`RoyalBankAPI` is registered with Bukkit's `ServicesManager`. Prefer the `Async` methods. These events are fired on
the main thread, in `com.mystipixel.royalbank.api.event`:

- `BankTransactionEvent`: money in an account changed (deposit, withdraw, transfer, interest, admin, shared accounts).
- `BankInterestEvent`: a claim is about to run; cancel it or change its multiplier.
- `BankUpgradeEvent`: an account was upgraded.

A listener that wants to move more money for the same player must do it a tick later; until the action that fired the
event ends, the bank answers `general.busy`. Use `swapAccountAsync` to switch a player between profiles.

## RoyalSkyblock

RoyalSkyblock has its own bank, with an account for every profile and one for every coop. Use one or the other. On a
server with RoyalSkyblock, RoyalBank closes by itself: no accounts, interest, transfers, upgrades, menus, leaderboard,
placeholders, API or loss on death. Players use RoyalSkyblock's `/bank`. Without RoyalSkyblock nothing of this applies.

**Old balances move to the Skyblock bank.** Each player's balance goes to their oldest own profile that is not Ironman,
the next time they are on it. They get a message.
- A player who only has Ironman profiles, or is only on somebody else's coop, keeps the money in RoyalBank until they have
  another profile.
- If the Skyblock bank is full, the rest waits and follows when there is room.
- Bank levels, interest, history and shared accounts of other plugins are not moved.
- Every balance arrives once, also when a server crashes halfway.
- RoyalBank copies its data before the first move: `bank.db.before-profiles`, or tables ending in `_before_profiles` on MySQL.
  Don't put that copy back once balances have moved: they would exist twice.
- If you go back to an older RoyalBank, money that was on its way is not shown until you update again.
- The RoyalSkyblock version must be able to take balances. The console says so if you have to update it.

**Servers that share one MySQL database.** Update and restart all of them. If one of them has no RoyalSkyblock and its bank
is open, balances are not moved by themselves, because they may belong to that server. Update such a server and start it first; one with
RoyalBank 2026.52.0 or older is not noticed. Better: give it a database of its own.

Staff commands (`royalbank.admin`):

```text
/royalbankadmin status
/royalbankadmin balances [page]
/royalbankadmin move <player|all>
/royalbankadmin waiting [id] [again|close]
/royalbankadmin payments [id] [pay|close]
/royalbankadmin confirm-removal
/royalbankadmin reload
```

**Removing RoyalSkyblock.** If RoyalSkyblock is missing at a start, RoyalBank stays closed, so that a failed start does not
mix up the profiles' money. If you removed it for good, run `/royalbankadmin confirm-removal` and restart. RoyalBank then
opens again for all players. Money that is in the Skyblock bank stays there. Balances that were still on their way are listed
by `/royalbankadmin waiting` and can be put back.

## Interest & bonuses

- Interest is **claim-driven**. With `interest.auto-pay: true` it is also claimed for online players when their
  cooldown ends. Players receive it on join (if
  `settings.interest-on-join` is true) and via `/bank interest` or the GUI button, subject to
  `settings.interest-cooldown-hours`. The cooldown is only consumed when interest is actually paid,
  so an empty or full bank does not "waste" a claim.
- Interest is paid on the **lowest balance the account held since its last claim**, not the balance
  at the moment of the claim. Withdrawals and transfers out lower that amount straight away; deposits
  and transfers in only count once the next claim has passed. A player who leaves the same balance
  in the bank earns exactly as before. Money moved in just before a claim earns nothing, so passing
  one bankroll between accounts, or depositing just before a claim and withdrawing after, no longer
  earns extra interest. When the lowest balance earned nothing but the bank now holds money, the
  claim starts a new period for that money and uses up the cooldown. A profile switch through the API
  sets the lowest balance to the switched-in balance.
- `settings.max-daily-interest.amount` caps each claim; the cooldown governs how often a claim can
  happen. Set the amount negative for no global cap. A per-level `max-interest` of `0` disables
  interest for that tier; a negative value means no per-level cap.
- The **first-deposit bonus is paid once per account**, tracked persistently. Emptying and
  re-depositing no longer re-grants it. (An admin `/bank admin reset` makes a fresh account eligible
  again.)

## Backups

Use:

```text
/bank admin backup
```

Backups are written to:

```text
plugins/RoyalBank/backups/
```

The backup command uses SQLite `VACUUM INTO` instead of copying the live database file directly, and
runs on the bank's database thread so large databases do not stall the server. Bank actions made
while it runs wait for it to finish.

## Anti-abuse / RMT detection

RoyalBank watches money moving in and out of the bank to surface laundering and real-money-trading
(RMT) — e.g. a brand-new account suddenly parking a fortune. It is a **detection layer**: it cannot
see purse-to-purse `/pay` transfers (limit those in your economy plugin), but large deposits and rapid
balance growth are strong signals. Configure under `anti-abuse` in `config.yml`.

- **Large-transaction alerts** — a warning fires when a single deposit/withdraw exceeds
  `transaction-threshold`, or when a balance first crosses `balance-threshold`.
- **Balance-velocity flagging** — accounts that gain more than `growth-threshold` within
  `window-minutes` are flagged for review.
- **Where alerts go** — the server console, online players with `royalbank.alerts`, and an optional
  `discord-webhook`. Staff with `royalbank.alerts` are also told how many flags are pending when they
  join.
- **Review flags** — `/bank admin flags` lists flagged accounts; `/bank admin flags clear` resets them.
  Combine with `/bank admin transactions <player>` to inspect a suspect's history before acting.

This limits the bank as a safe "vault" for laundered money and gives you an audit trail for TOS
enforcement (ban + rollback). To cap the damage of RMT outright, also set a maximum on your currency
and add friction (limits/cooldown/tax) to player-to-player transfers in your economy plugin.

## EconGuard integration

If [EconGuard](https://github.com/RoyalMCPlugins/EconGuard) is installed, RoyalBank reports deposits,
withdrawals, transfers, coop bank deposits and withdrawals, interest and the first-deposit bonus to the
shared ledger (`bank` source), and `/eg history <player>` shows them alongside that player's auction and
shop activity. There is nothing to enable, and RoyalBank behaves identically without it.

How each movement counts in EconGuard's detection:

- Moving your own money between purse and bank (deposit, withdrawal) is not incoming, so it never adds
  to velocity or the young-account checks.
- A transfer is incoming for the receiver, with the sender as counterparty.
- A coop bank withdrawal is split by who paid the money in. Your own deposits coming back are not
  incoming. Money another member deposited is incoming, with that member as counterparty. Who paid in
  what is stored in the `coop_contributions` table, so this survives restarts. Money with no known
  depositor (paid in before RoyalBank started recording depositors) is incoming with no counterparty.
- Interest and the first-deposit bonus are incoming with no counterparty.

A failed report never fails the bank action.

This matters because the bank's own anti-abuse layer (above) can only see money crossing the *bank*.
EconGuard correlates across every source, which is what catches an RMT chain that launders through an
auction sale before it ever reaches the bank.

## Reliability

- Deposits, withdrawals, upgrades, and interest move money through Vault and persist the balance in a
  single SQLite transaction. If the database write fails, the Vault side is rolled back so money is
  neither created nor destroyed.
- RoyalBank **waits** for a Vault economy provider rather than disabling if one isn't registered the
  moment it enables. Vault being a hard dependency says nothing about the *economy plugin*, which is a
  separate plugin and may register its provider later — disabling would mean killing the plugin purely
  because of plugin load order.
- Online players' accounts are cached in memory (loaded while the player logs in, evicted on quit);
  GUI menus and PlaceholderAPI read from the cache instead of querying the database.
- Several servers can share one MySQL database. Every balance change locks the account row, so no
  server overwrites another's change, and balances shown to online players update within
  `storage.refresh-seconds` (default 5). `/bank`, `/bank balance` and `/bank info` re-read the player's
  account first.
- Database work runs on its own thread, one job at a time in order, never on the server's main thread.
  The purse (Vault), menus and chat stay on the main thread, so a bank action completes a tick or two
  after the click. A player can run one bank action at a time; a second click while the first is being
  saved shows `general.busy`. Money always leaves its old place before it reaches the new one, and the
  first step is reversed if the second fails (a withdrawal the purse refuses goes back into the bank).
  On shutdown, actions already started are finished before the database closes.
- The database uses WAL mode with a busy timeout. Transaction pruning and backups run on the same
  database thread, so on SQLite they queue with bank actions instead of holding up the server.
- `RoyalBankAPI` methods that return a value wait for the database thread. The shared-account actions
  and reads also have `Async` variants (`accountDepositAsync`, `getAccountViewAsync` and so on), which do not.
- Existing databases are migrated automatically on startup (a `bonus_claimed` column is added).

## Production notes

- Keep `transactions.max-per-player` at a reasonable number to prevent unlimited transaction table growth.
- Use `/bank admin backup` before major config edits or plugin updates.
- Test EcoItems upgrade requirements on a staging server before using them on live economy tiers.
- Admin commands (`setbalance`, `setlevel`, etc.) only act on players who have joined the server
  before; a typo'd name is rejected rather than creating a ghost account.
- All player-facing strings are configurable in `messages.yml`.
- If a GUI item does nothing, check its `action:` value and server console config warnings.
