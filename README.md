# RoyalBank

A bank for Paper servers with a Vault economy. Players keep money in an account, earn interest and buy bigger bank levels.

- Deposit, withdraw and send money from menus or commands
- Bank levels with their own limits, interest and item prices
- Interest on the lowest balance, claimed by the player
- Transaction history, leaderboards and alerts for staff
- SQLite, or MySQL for several servers

## Requirements

Paper 26.2 or newer on Java 25, Vault and an economy plugin. Optional: eco, PlaceholderAPI, EconGuard and RoyalMayors.

## Documentation

[Setup, commands and configuration](https://royalmcplugins.github.io/plugins/royalbank/)

For developers: [API and events](https://royalmcplugins.github.io/plugins/royalbank/#for-developers)

### RoyalSkyblock

RoyalSkyblock has its own bank, which takes over. See [RoyalBank with RoyalSkyblock](https://royalmcplugins.github.io/plugins/royalbank/#royalskyblock).

## Download

[GitHub releases](https://github.com/RoyalMCPlugins/RoyalBank/releases)

## Building

Needs JDK 25 and Maven. The jar is `target/RoyalBank.jar`.

```bash
mvn clean package
```

## License

[MIT](LICENSE)
