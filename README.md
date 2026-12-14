# Sponsys

> **Project made by Gemini 4 Neon**

Chain-of-trust player sponsorship, whitelist registration, and web dashboard plugin for **Paper** and **Velocity**.

## Features

- **Chain-of-Trust Sponsorship System**: Players vouch for newcomers, track trust scores and tiers (`Unverified`, `Member`, `Sponsor`, `Elder`), manage sponsorships via in-game commands and GUI, and graduate sponsees after clean playtime.
- **Collateral Accountability**: Configurable penalties (`WARN`, `TEMPBAN`, `PERMBAN`) that apply collateral trust deductions to sponsors.
- **Web Registration & Dashboard**: Built-in HTTP server for player whitelist registration, referral codes, and admin management — configurable to run on either **Paper** or **Velocity** (`web.host-on: "PAPER"` / `"VELOCITY"`).
- **Velocity & Limbo Integration**: Drop the same `sponsys.jar` into both Paper and Velocity to route unwhitelisted players to Limbo and automatically transfer them once whitelisted.
- **Plugin Integrations**:
  - **GeyserMC & Floodgate** (native Bedrock Cumulus Forms, Xbox/Floodgate UUID & Global Link resolution, Bedrock web registration & skin avatars, `fwhitelist` sync, and Velocity Limbo forms)
  - **LibertyBans** (API hook, proxy commands, and shared database sync)
  - **LuckPerms** (dynamic contexts including `sponsys:platform` and optional tier group sync)
  - **PlaceholderAPI** (trust score, tier, sponsorship, and Bedrock platform placeholders)
- **Database Support**: SQLite (WAL mode) and MySQL/MariaDB, with built-in one-command migration (`/sponsor migrate` / `/vtrust migrate`).

## Build

```bash
./gradlew build
```
