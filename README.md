# VlessWS (PaperSpigot 1.8.8 / 1.8.9-Compatible)

Lightweight, zero-dependency PaperSpigot 1.8.8 plugin (Java 8) that embeds a VLESS (v0) over WebSocket server using Paper's bundled Netty `4.0.23.Final` stack.

## Features
- **Zero External Dependencies:** Compiled JAR is tiny (< 50 KB) with no shaded libraries.
- **Universal Hosting Support:**
  - `same-port` (default): Multiplexes HTTP/WebSocket traffic on the Minecraft server port via Netty pipeline sniffing (works on single-port hosts like Aternos, Magmanode, Falix, and Pterodactyl).
  - `separate-port`: Runs a standalone Netty WebSocket listener on a dedicated port with lightweight event loops (`1` boss, `2` worker threads).
  - `auto`: Attempts `separate-port` first when configured with a non-Minecraft port, falling back automatically to `same-port` if binding fails.
- **Pure Java 8 VLESS v0 Handler:** Strict UUID check, strict WebSocket path validation, IPv4/Domain/IPv6 TCP relay, 10s connect timeout, and bidirectional backpressure (`autoRead` / `channelWritabilityChanged`).
- **1.8.8 / 1.8.9 Compatible `/config` Command:** Outputs the VLESS URI in chat (BungeeCord Chat API), prints the full unbroken URI to the server console, and saves it to `plugins/VlessWS/latest-config.txt`.

## Build with GitHub Actions
1. Push this repository to GitHub (branch `main` or `master`).
2. Open the **Actions** tab and run or inspect **Build VlessWS Plugin**.
3. Download the compiled `VlessWS-1.0.0.jar` from the **Artifacts** section (or push a tag like `v1.0.0` to publish a GitHub Release automatically).

## Build Locally
```bash
mvn clean package
```
Output JAR: `target/VlessWS-1.0.0.jar`

## Commands & Permissions
- `/config` — Print VLESS URI to chat, console, and `plugins/VlessWS/latest-config.txt`
- `/config reload` — Reload `config.yml` and restart the active listener
- `/config status` — Display active mode, port, detected host, and active WebSocket connection count
- Permission: `wsconfig.admin` (default: `op`)
