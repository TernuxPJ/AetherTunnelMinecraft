<p align="center">
  <img src="branding/aethertunnel-256.png" width="108" height="108" alt="AetherTunnel" />
</p>

<h1 align="center">AetherTunnel</h1>

<p align="center">
  <strong>Universal Embedded VLESS-WS, Telegram SOCKS5 Proxy &amp; Obsidian Control Panel for Minecraft Servers</strong><br/>
  Minecraft 1.8.8 – 1.21.4+ · JDK 8 / 11 / 12 / 17 / 21 / 25 · Zero External Dependencies · TryCloudflare HTTP/2 + Bore.pub TCP
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Minecraft-1.8.8%20--%201.21.4%2B-2F6BFF?style=for-the-badge" alt="Minecraft 1.8.8 - 1.21.4+" />
  <img src="https://img.shields.io/badge/JDK-8%20%7C%2011%20%7C%2012%20%7C%2017%20%7C%2021%20%7C%2025-0A101D?style=for-the-badge" alt="JDK 8 to 25" />
  <img src="https://img.shields.io/badge/Dependencies-Zero%20External-16A34A?style=for-the-badge" alt="Zero External Dependencies" />
  <img src="https://img.shields.io/badge/Telegram%20Proxy-Same--Port%20SOCKS5-2AABEE?style=for-the-badge" alt="Telegram Proxy" />
  <img src="https://img.shields.io/badge/License-MIT-1F2937?style=for-the-badge" alt="MIT License" />
</p>

<p align="center">
  <a href="#overview">Overview</a> ·
  <a href="#universal-compatibility-matrix">Compatibility</a> ·
  <a href="#networking-modes--protocols">Protocols</a> ·
  <a href="#system-architecture">Architecture</a> ·
  <a href="#core-engineering-highlights">Engineering</a> ·
  <a href="#web-panel--endpoints">Web Panel</a> ·
  <a href="#commands--configuration">Commands</a> ·
  <a href="#repository-structure">Structure</a> ·
  <a href="#automated-ci--auto-release">CI/CD</a>
</p>

---

## Overview

**AetherTunnel** is a universal, zero-external-dependency Minecraft server plugin (**Paper, Spigot, Purpur, Pufferfish — 1.8.8 through 1.21.4+**) compiled to **Java 8 bytecode** so a single lightweight JAR runs seamlessly on **JDK 8, 11, 12, 17, 21, and 25**.

It embeds a complete **VLESS v0 over WebSocket** server, an authenticated **Same-Port Telegram SOCKS5 Proxy (`tg://socks`)**, a structured **Outbound Proxy Engine (`ProxyIP`, `SOCKS5`, `SOCKS4/4a`, `HTTP CONNECT`)**, a **TryCloudflare HTTP/2 Quick Tunnel** watchdog, and a flat-matte **Obsidian Web Control Panel** directly inside your Minecraft server — working on single-port shared hosts (Pterodactyl, Magmanode, Aternos, Falix) and dedicated VPS servers alike.

### Key Capabilities at a Glance
- **Universal Multi-Version & Multi-JDK JAR:** Single JAR runs on **MC 1.8.8, 1.8.9, 1.9.4, 1.10.2, 1.11.2, 1.12.2, 1.13.2, 1.14.4, 1.15.2, 1.16.5, 1.17.1, 1.18.2, 1.19.4, 1.20.x, and 1.21.x+** across **JDK 8, 11, 12, 17, 21, and 25** with zero external dependencies.
- **Triple-Protocol Same-Port Multiplexing (`same-port`):** Sniffs the first 1–4 bytes of incoming TCP connections on your Minecraft port to route **Minecraft**, **HTTP/WebSocket (VLESS + Web Panel)**, and **Telegram SOCKS5 (`0x05`)** cleanly with zero TPS impact.
- **Obsidian Control Panel (`/web`):** Fixed-header/fixed-footer Obsidian UI with Google Fonts (`Inter`, `Plus Jakarta Sans`, `JetBrains Mono`), live MC & JDK version badge, active connection counter, one-click VLESS/Subscription/Telegram links, and QR codes.
- **Full Outbound Proxy Support (`ProxyIP`, `SOCKS5`, `SOCKS4/4a`, `HTTP`):** Single clean default ProxyIP (`ProxyIP.CMLiussss.net:443`) with zero Fastly/non-CF TLS SAN errors, plus full authenticated `SOCKS5`, `SOCKS4/4a`, and `HTTP CONNECT` outbound routing to exit from any country.
- **TryCloudflare HTTP/2 Auto-Reconnect:** Runs `cloudflared` over `--protocol http2` (TCP/443 instead of blocked UDP/QUIC) with exponential-backoff auto-reconnect and one-click panel restart.
- **Bore.pub Raw TCP Tunnel (Domain + IPv4):** Auto-downloads and extracts `bore` (`v0.6.0`) in pure Java 8, exposing **VLESS-WS**, **Obsidian Web Panel**, and **Telegram SOCKS5 Proxy (`tg://socks`)** over both `bore.pub:<port>` and its resolved IPv4 address.

---

## Universal Compatibility Matrix

| Server Versions | Recommended JDK | Netty Stack | NMS Pipeline Hook | Status |
| --- | --- | --- | --- | --- |
| **1.8.8 · 1.8.9** | JDK 8 / 11 / 12 | Netty `4.0.23` | `ServerConnection` (`v1_8_R3`) | Verified |
| **1.9.4 · 1.10.2 · 1.11.2 · 1.12.2** | JDK 8 / 11 / 12 / 17 | Netty `4.0.x` – `4.1.x` | `ServerConnection` reflection | Supported |
| **1.13.2 · 1.14.4 · 1.15.2 · 1.16.5** | JDK 11 / 12 / 16 / 17 | Netty `4.1.x` | `ServerConnection` reflection | Supported |
| **1.17.1 · 1.18.2 · 1.19.4 · 1.20.4** | JDK 17 / 21 | Netty `4.1.x` | `ServerConnectionListener` (`getConnection`) | Supported |
| **1.20.6 · 1.21 · 1.21.1 · 1.21.3 · 1.21.4+** | JDK 21 / 25 | Netty `4.1.11x+` | `ServerConnectionListener` + deep `ChannelFuture` scan | Supported |

---

## Networking Modes & Protocols

| Feature / Mode | Protocol | Port | Technical Architecture & Best Use Case |
| --- | --- | --- | --- |
| **`same-port`** *(Default)* | MC + HTTP/WS + SOCKS5 | Minecraft `server-port` | Multiplexes Minecraft, VLESS-WS, Obsidian Web Panel, and Telegram SOCKS5 on one port. Works on Pterodactyl, Magmanode, Aternos, Falix, and VPS. |
| **`separate-port`** | HTTP/WS + SOCKS5 | Custom `port` (e.g. `8080`) | Dedicated Netty `ServerBootstrap` (`1` boss / `2` worker threads) without touching Minecraft's server pipeline. |
| **`auto`** | Adaptive | Custom → Fallback MC | Tries `separate-port` first when `port != Bukkit.getPort()`; falls back automatically to `same-port` if extra ports are blocked. |
| **Telegram Proxy** | RFC 1928 / 1929 SOCKS5 | Same Port | Authenticated (`user`/`pass`) SOCKS5 server with one-click `tg://socks`, `https://t.me/socks`, and QR codes for Telegram Android, iOS & Desktop. |
| **Outbound Relay** | `ProxyIP` · `SOCKS5` · `SOCKS4/4a` · `HTTP` | Configurable | Raw CF ProxyIP dials direct first (zero Fastly SAN errors); real `SOCKS5`/`SOCKS4`/`HTTP` proxies route 100% of traffic in `always` mode. |
| **TryCloudflare Tunnel** | Cloudflare Quick Tunnel (`http2`) | HTTPS `443` Edge TLS | Exposes `/ws` and `/panel` over `*.trycloudflare.com` via TCP/443 HTTP/2 with automatic reconnect. |
| **Bore.pub TCP Tunnel** | Raw TCP (`ekzhang/bore`) | Dynamic or fixed `bore.port` | Exposes VLESS-WS, Obsidian Web Panel, and **Telegram SOCKS5** over both `bore.pub:<port>` (Domain) and resolved IPv4 with auto-reconnect. |

---

## System Architecture

```mermaid
flowchart LR
    MC["Minecraft Client
(1.8.8 – 1.21.4+)"]
    VLESS["VLESS Client
(v2rayNG · v2rayN · Nekobox · Hiddify)"]
    TG["Telegram App
(tg://socks · t.me/socks)"]
    WEB["Admin Browser
(Obsidian Control Panel)"]
    CF["TryCloudflare Edge
(*.trycloudflare.com · TLS 443 · HTTP/2)"]

    SNIFF["NettyInjector / StandaloneWsServer
1-4 Byte Protocol Sniffer"]
    GAME["Minecraft Server Pipeline"]
    TG_H["TelegramSocks5Handler
RFC 1928/1929 Auth SOCKS5"]
    PANEL["WebPanelHandler
/ · /panel · /sub · /api/* · /icon.png"]
    WS["VlessWebSocketHandler
VLESS v0 · Backpressure · 5m Idle Reap"]
    OUT["Outbound Engine
Direct · ProxyIP · SOCKS5 · SOCKS4/4a · HTTP"]

    MC --> SNIFF
    TG --> SNIFF
    VLESS --> CF
    WEB --> CF
    VLESS -. Direct .-> SNIFF
    CF --> SNIFF

    SNIFF -- Minecraft --> GAME
    SNIFF -- SOCKS5 0x05 --> TG_H
    SNIFF -- HTTP GET/POST/HEAD --> PANEL
    PANEL -- WS Upgrade /ws --> WS
    WS --> OUT
```

---

## Core Engineering Highlights

### 1. Cross-Version NMS Reflection (`NettyInjector`)
- Resolves both legacy Spigot/Paper `ServerConnection` (`1.8.8–1.16.5`) and Mojang-mapped `ServerConnectionListener` (`1.17–1.21.4+`), plus a deep fallback scan for any `List<ChannelFuture>` field—ensuring compatibility with future Paper/Purpur releases across JDK 8 through JDK 25.

### 2. Netty 4.0 & 4.1 Binary Compatibility (`WebPanelHandler`)
- Uses standard string HTTP headers and APIs common to both Netty `4.0.23.Final` and Netty `4.1.115+`, zero `javax.*` or `sun.*` calls, and Java 8 bytecode (`major version 52`).

### 3. Zero-SAN-Error Outbound Proxy Engine (`VlessWebSocketHandler`)
- Implements pure Java 8 / Netty handshakes for **SOCKS5 (RFC 1928/1929)**, **SOCKS4 / SOCKS4a** (IPv4 + domain names), and **HTTP CONNECT** (with optional Basic auth).
- Raw Cloudflare `ProxyIP` entries always dial direct first and fall back on failure—completely preventing Fastly / non-Cloudflare TLS SAN certificate mismatch errors—while real `SOCKS5`/`SOCKS4`/`HTTP` proxies route 100% of traffic through your chosen exit server in `always` mode.

### 4. Authenticated Same-Port Telegram Proxy (`TelegramSocks5Handler`)
- Sniffs unambiguous SOCKS5 greetings (`0x05 <nmethods 1..4> <0x00..0x02>`) without ever colliding with Minecraft handshakes or HTTP requests.
- Enforces constant-time RFC 1929 username/password verification (`MessageDigest.isEqual`) so your server can never be abused as an open proxy.

### 5. Obsidian Control Panel (`panel.html`)
- Fixed 64px top header, fixed 42px bottom footer, `Inter` + `Plus Jakarta Sans` + `JetBrains Mono` Google Fonts, live MC/JDK telemetry badge, VLESS & Base64 subscription copy, Telegram Proxy manager, and structured Outbound Proxy builder.

---

## Web Panel & Endpoints

| Endpoint | Method | Auth | Description |
| --- | --- | --- | --- |
| `/` · `/panel` | `GET` | UI Unlock | Serves the Obsidian Web Control Panel (`?key=<uuid>` auto-login) |
| `/ws` | `GET` (WS) | VLESS UUID | VLESS-over-WebSocket endpoint (supports `?proxyip=...` override) |
| `/sub` | `GET` | `?key=<uuid>` | Base64 VLESS subscription (TryCloudflare TLS + Direct URIs) |
| `/api/status` | `GET` | Key / Header | Live JSON telemetry: MC/JDK version, mode, port, clients, tunnel, outbound & Telegram |
| `/api/proxyip` | `POST` | Key / Header | Updates outbound `ProxyIP`, `SOCKS5`, `SOCKS4`, `HTTP`, or Direct mode live |
| `/api/telegram` | `POST` | Key / Header | Enables/disables Telegram Proxy and updates credentials live |
| `/api/tunnel/restart` | `POST` | Key / Header | Restarts the TryCloudflare HTTP/2 Quick Tunnel immediately |
| `/icon.png` | `GET` | Public | Serves the bundled AetherTunnel Obsidian icon (`image/png`) |

---

## Commands & Configuration

| Command | Permission | Default | Description |
| --- | --- | --- | --- |
| `/config` | `wsconfig.admin` | `op` | Prints clickable Direct & TryCloudflare VLESS URIs |
| `/config status` | `wsconfig.admin` | `op` | Shows active mode, port, active clients, outbound proxy & TryCloudflare status |
| `/config proxyip <proxy\|off>` | `wsconfig.admin` | `op` | Sets a ProxyIP, `socks5://`, `socks4://`, `http://` proxy, or disables outbound proxy |
| `/config reload` | `wsconfig.admin` | `op` | Reloads `config.yml` and reinitializes networking |
| `/web` | `wsconfig.admin` | `op` | Prints the authenticated TryCloudflare & direct Obsidian Web Panel URLs |
| `/web restart` | `wsconfig.admin` | `op` | Restarts the TryCloudflare HTTP/2 Quick Tunnel immediately |

---

## Repository Structure

```text
aether-tunnel/
├── .github/workflows/build.yml                 # Build + Multi-JDK (8/11/17/21/25) Verify + Auto-Tag & Release
├── branding/aethertunnel-256.png               # Official AetherTunnel Obsidian brand icon (256x256)
├── src/main/
│   ├── java/com/aethertunnel/paper/
│   │   ├── AetherTunnelPlugin.java             # Plugin lifecycle, mode selection & tunnel orchestration
│   │   ├── ConfigManager.java                  # YAML config, UUID/Telegram auto-gen & URI/deep-link builders
│   │   ├── NettyInjector.java                  # Universal MC 1.8.8-1.21.4+ NMS reflection & protocol sniffer
│   │   ├── StandaloneWsServer.java             # Isolated Netty ServerBootstrap for separate-port / auto modes
│   │   ├── VlessWebSocketHandler.java          # VLESS v0 + SOCKS5 + SOCKS4/4a + HTTP CONNECT + ProxyIP engine
│   │   ├── TelegramSocks5Handler.java          # Authenticated RFC 1928/1929 Same-Port Telegram SOCKS5 proxy
│   │   ├── WebPanelHandler.java                # Netty 4.0/4.1-safe HTTP router, /sub & JSON control API
│   │   ├── CloudflaredManager.java             # Auto-download & HTTP/2 auto-reconnect TryCloudflare manager
│   │   ├── ConfigCommand.java                  # /config [status|proxyip|reload]
│   │   └── WebCommand.java                     # /web [restart]
│   └── resources/
│       ├── plugin.yml                          # Universal Spigot/Paper descriptor (api-version 1.13)
│       ├── config.yml                          # Default config (single default ProxyIP + Telegram Proxy)
│       ├── web/panel.html                      # Obsidian Web Control Panel (fixed header/footer + Google Fonts)
│       └── branding/aethertunnel-96.png        # Embedded Web Panel favicon & logo
├── pom.xml                                     # Java 8 Maven build (zero external dependencies)
├── .gitignore
└── README.md
```

---

## Automated CI & Auto-Release

Every push to `main` / `master` (or manual workflow dispatch) runs a **3-stage GitHub Actions pipeline** (`.github/workflows/build.yml`):

| Stage | Job | Coverage |
| --- | --- | --- |
| **1** | **Build Universal JAR** | Compiles Java 8 bytecode (`major version 52`) via `mvn -B clean package` and uploads `AetherTunnel-Universal-JAR` |
| **2** | **Verify Multi-JDK Matrix** | Validates the built JAR, resources, and bytecode across **JDK 8, JDK 11, JDK 17, JDK 21, and JDK 25** in parallel |
| **3** | **Auto-Tag & GitHub Release** | Automatically creates & pushes Git tag `v1.0.<run_number>` and publishes a GitHub Release with `AetherTunnel-1.0.0.jar` attached |

---

## License

Licensed under the **MIT License**.
