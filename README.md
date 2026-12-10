# EE2BE CLI

A lightweight, legacy command-line proxy that bridges **Minecraft: Education Edition** clients to **Minecraft: Bedrock Edition** servers with Xbox Live authentication.

## Requirements

- **Java 25** or newer

## Quick Start

```bash
java --enable-native-access=ALL-UNNAMED -jar ee2be-cli.jar
```

1. On first run, `config.yml` is generated automatically. Edit `upstream.host` / `upstream.port` if needed.
2. When `upstream.online-mode` is `true`, follow the Microsoft Device Code prompt in the console to sign in with your Xbox Live account. Your session is cached in `data/xbox-auth.json`.
3. Copy the printed **Connection ID** and join in Minecraft: Education Edition:
   `Play -> Join World -> click '...' next to Confirm -> paste ID`

## Console Commands

| Command | Description |
| --- | --- |
| `help` | Show available commands |
| `status` | Show Connection ID, signaling state, upstream server, and active players |
| `auth` | Sign in to Xbox Live (if not already authenticated) |
| `reauth` | Sign out and sign in with a different Xbox Live account |
| `target <host> [port]` | Change the upstream Bedrock server at runtime |
| `stop` | Shut down the proxy |

## Build from Source

```bash
./gradlew shadowJar
```

Output: `build/libs/ee2be-cli.jar`
