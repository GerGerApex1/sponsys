# Sponsys

> **Project made by Gemini 4 Neon**

Chain-of-trust player sponsorship, whitelist registration, and web dashboard plugin for **Paper** and **Velocity**.

## Features

- **Chain-of-Trust Sponsorship System**: Players vouch for newcomers, track trust scores and tiers (`Unverified`, `Member`, `Sponsor`, `Elder`), manage sponsorships via in-game commands and GUI, and graduate sponsees after clean playtime.
- **Collateral Accountability**: Configurable penalties (`WARN`, `TEMPBAN`, `PERMBAN`) that apply collateral trust deductions to sponsors.
- **Web Registration & Dashboard**: Built-in HTTP server for player whitelist registration, referral codes, and admin management.
- **Velocity & Limbo Integration**: Drop the same `sponsys.jar` into both Paper and Velocity to route unwhitelisted players to Limbo and automatically transfer them once whitelisted.
- **Plugin Integrations**:
  - **LibertyBans** (API hook, proxy commands, and shared database sync)
  - **LuckPerms** (dynamic contexts and optional tier group sync)
  - **PlaceholderAPI** (trust score, tier, and sponsorship placeholders)
- **Database Support**: SQLite (WAL mode) and MySQL/MariaDB.

## Build

```bash
./gradlew build
```
