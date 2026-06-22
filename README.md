# CustomDuels

A full-featured PvP dueling plugin for Purpur/Paper 1.21.x servers. 1v1 and Party vs Party duels, custom kits, Elo-style rating, spectator betting, parties, and a fully automated bracket tournament mode with Discord integration.

[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
[![Minecraft](https://img.shields.io/badge/Minecraft-1.21.x-brightgreen.svg)](#requirements)
[![Java](https://img.shields.io/badge/Java-21+-orange.svg)](#requirements)

## Features

- **Duels** — 1v1 or Party vs Party, with server kits or the player's own items
- **Arenas** — multiple independent arenas with automatic block/fluid rollback after every match
- **Rating** — Elo-style win/loss rating with built-in twink-abuse protection
- **Betting** — spectators and/or participants can wager on match outcomes
- **Parties** — group up for team duels
- **Tournaments** — scheduled, automated single-elimination brackets with per-round rewards
- **Localization** — complete English and Russian translations, switchable per server, with safe upgrade-friendly merging of new keys
- **Integrations** — Vault, Discord webhooks, PlaceholderAPI, UltraCosmetics

## Requirements

| | |
|---|---|
| Server | Purpur (recommended) or Paper, 1.21.x — confirmed stable on Purpur 1.21.11 |
| Java | 21+ |
| Required | [Vault](https://www.spigotmc.org/resources/vault.34315/) + an economy plugin |
| Optional | [PlaceholderAPI](https://www.spigotmc.org/resources/placeholderapi.6245/), [UltraCosmetics](https://www.spigotmc.org/resources/ultracosmetics.djLk/) |

## Building from source

```bash
git clone https://github.com/YOUR_USERNAME/CustomDuels.git
cd CustomDuels
mvn clean package
```

The built JAR will be at `target/CustomDuels-X.X.X.jar`.

## Documentation

Full setup guides, configuration reference, and command list: **[Wiki]([https://github.com/YOUR_USERNAME/CustomDuels/wiki](https://beifong-studio.gitbook.io/beifong-studio-docs))** *(or link to your GitBook here)*

- [Installation]([docs/01-getting-started/installation.md](https://beifong-studio.gitbook.io/beifong-studio-docs/getting-started/first-installation))
- [Configuration]([docs/01-getting-started/configuration.md](https://beifong-studio.gitbook.io/beifong-studio-docs/getting-started/configuration))
- [Commands]([docs/05-reference/commands.md](https://app.gitbook.com/o/pwF4WJflPlfkIhNNV08V/s/TQHDNHXVdtWw0xNX5jqz/commands))
- [FAQ & Troubleshooting]([docs/05-reference/faq-troubleshooting.md](https://app.gitbook.com/o/pwF4WJflPlfkIhNNV08V/s/TQHDNHXVdtWw0xNX5jqz/faq-troubleshooting))

## Contributing

Issues and pull requests are welcome. Please open an issue first for any significant change so it can be discussed before you put work into it.

## License

Released under the [MIT License](LICENSE).
