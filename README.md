# CustomDuels

A full-featured PvP dueling plugin for Purpur/Paper 1.21.x servers. 1v1 and Party vs Party duels, custom kits, Elo-style rating, spectator betting, parties, and a fully automated bracket tournament mode with Discord integration.

[![License: Source-Available](https://img.shields.io/badge/License-Source--Available-red.svg)](LICENSE)
[![Minecraft](https://img.shields.io/badge/Minecraft-1.21.x-brightgreen.svg)](#requirements)
[![Java](https://img.shields.io/badge/Java-21+-orange.svg)](#requirements)

> **This source code is published for transparency and review only.** Using, copying, modifying, or redistributing this software requires a license purchased through BuiltByBit — see [LICENSE](LICENSE) for full terms.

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

This is provided so the code can be compiled and reviewed/audited — building it does not itself grant a usage license (see [LICENSE](LICENSE)).

```bash
git clone https://github.com/YOUR_USERNAME/CustomDuels.git
cd CustomDuels
mvn clean package
```

The built JAR will be at `target/CustomDuels-X.X.X.jar`.

## Documentation

Full setup guides, configuration reference, and command list: [Wiki](https://beifong-studio.gitbook.io/beifong-studio-docs)

- [Installation](https://beifong-studio.gitbook.io/beifong-studio-docs/getting-started/first-installation)
- [Configuration](https://beifong-studio.gitbook.io/beifong-studio-docs/getting-started/configuration)
- [Commands](https://app.gitbook.com/o/pwF4WJflPlfkIhNNV08V/s/TQHDNHXVdtWw0xNX5jqz/commands)
- [FAQ & Troubleshooting](https://app.gitbook.com/o/pwF4WJflPlfkIhNNV08V/s/TQHDNHXVdtWw0xNX5jqz/faq-troubleshooting)

## Contributing

Bug reports and pull requests are welcome for review. By submitting a contribution, you agree to assign rights to it as described in [LICENSE](LICENSE) — please open an issue first for any significant change so it can be discussed before you put work into it.

## License

This project is **source-available, not open source** — all rights are reserved. See [LICENSE](LICENSE) for what is and isn't permitted. A commercial usage license is sold separately through BuiltByBit.
