# Donut AMP 3.0 (Fabric)

A client-side Donut SMP helper with incoming-payment alerts and money-tier presentation sizes.

## Features

- **Incoming-payment alerts** from common chat / server-message formats. The alert displays the sender and amount.
- **Balance-based presentation tiers**, read from the right-hand sidebar scoreboard:
  - Small: $1,000,000 to below $30,000,000
  - Middle: $30,000,000 to below $90,000,000
  - Full-screen: $90,000,000 and above
  - Below $1,000,000: compact payment alert only (no money-tier cutscene)
- **Z** toggles Donut AMP on/off.
- **F8** previews the alert design without sending anything to the server.
- Client-only: it does not send commands, automate payments, or modify server data.

## Compatibility

- Minecraft 26.4.1
- Fabric Loader 0.20.1+
- Fabric API 0.170.1+26.4.1
- Java 25+

## Build with GitHub Actions

1. Upload the contents of this folder to the root of a new GitHub repository (keep `.github`).
2. Commit to the `main` branch.
3. Open **Actions** and select **Build Donut AMP 3.0**.
4. When the run succeeds, download the `donut-amp-3.0-jar` artifact and unzip it to get the mod JAR.
5. Put the JAR in the `mods` folder of a Modrinth profile using Minecraft 26.4.1 + Fabric.

## Important: payment message formats

The mod listens to both player chat and server game/system messages. It currently recognises common forms such as:

- `PlayerName paid you $1.2m`
- `PlayerName sent you $250k`
- `You received $1.2m from PlayerName`
- `Payment received: $1.2m from PlayerName`

Donut SMP's exact payment wording can vary. If a real payment does not trigger an alert, copy the exact payment message from Minecraft chat and provide it so the parser can be matched to that wording. A successful build does not prove the parser matches every server message format.

The tier is selected using the current sidebar balance (with a projected balance fallback while the scoreboard updates). At $33.5m, the middle-tier alert is used. The tier boundaries are inclusive at $30m and $90m for the next larger tier.
