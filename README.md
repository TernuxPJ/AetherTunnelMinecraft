<p align="center">
  <img src="branding/vlessws-256.png" width="108" height="108" alt="VlessWS" />
</p>

<h1 align="center">VlessWS</h1>

<p align="center">
  <strong>Universal Embedded VLESS-over-WebSocket Server Plugin for PaperSpigot 1.8.8 (1.8.9-Compatible)</strong><br/>
  Java 8 · Native Netty 4.0.23 Pipeline Multiplexing · CMLiussss ProxyIP · TryCloudflare HTTP/2 · Obsidian Web Panel
</p>

<p align="center">
  <img src="https://img.shields.io/badge/PaperSpigot-1.8.8%20%7C%201.8.9-2F6BFF?style=for-the-badge" alt="PaperSpigot 1.8.8 / 1.8.9" />
  <img src="https://img.shields.io/badge/Java-8%20%7C%20Netty%204.0.23-0A101D?style=for-the-badge" alt="Java 8 & Netty 4.0.23" />
  <img src="https://img.shields.io/badge/Dependencies-Zero%20External-16A34A?style=for-the-badge" alt="Zero External Dependencies" />
  <img src="https://img.shields.io/badge/Web%20Panel-Obsidian%20%2B%20TryCloudflare-0EA5E9?style=for-the-badge" alt="Obsidian Web Panel" />
  <img src="https://img.shields.io/badge/License-MIT-1F2937?style=for-the-badge" alt="MIT License" />
</p>

<p align="center">
  <a href="#overview">Overview</a> ·
  <a href="#networking-modes--protocols">Networking</a> ·
  <a href="#system-architecture">Architecture</a> ·
  <a href="#core-engineering-highlights">Engineering</a> ·
  <a href="#web-panel--cmliussss-proxyip">Web Panel</a> ·
  <a href="#commands--configuration">Commands</a> ·
  <a href="#repository-structure">Structure</a> ·
  <a href="#build--deployment">Build</a> ·
  <a href="#automated-ci--verification">CI/CD</a>
</p>

---

## Overview

**VlessWS** is a lightweight, zero-external-dependency **PaperSpigot 1.8.8 (1.8.9-compatible)** plugin that embeds a production-ready **VLESS v0 over WebSocket** server, a **CMLiussss ProxyIP** relay manager, a **TryCloudflare HTTP/2 Quick Tunnel** watchdog, and a **flat-matte Obsidian Web Control Panel** directly inside your Minecraft server.

Built strictly on **Java 8** and Paper's bundled **Netty `4.0.23.Final`** stack, VlessWS compiles into a tiny JAR with zero dependency conflicts and works universally across **single-port shared hosts** (Aternos, Magmanode, Falix, Pterodactyl panels) as well as dedicated **VPS** servers.

### Key Capabilities at a Glance
- **Universal Single-Port Multiplexing (`same-port`):** Hooks directly into Paper 1.8.8's Netty `ServerConnection` pipeline to sniff the first 4 bytes of every TCP connection—routing HTTP/WebSocket traffic to VlessWS while letting Minecraft packets flow untouched with zero TPS impact.
- **Zero External Dependencies:** Uses Paper's native `io.netty:netty-all:4.0.23.Final` HTTP & WebSocket codecs (`HttpServerCodec`, `HttpObjectAggregator`, `WebSocketServerProtocolHandler`)—no shaded libraries, minimal RAM footprint.
- **Obsidian Web Control Panel (`/web`):** Served directly by the plugin on `/` and `/panel` with Google Fonts (`Plus Jakarta Sans` & `JetBrains Mono`), live active client counter, one-click VLESS URI & Base64 subscription copy, scannable QR codes, and instant ProxyIP switching.
- **TryCloudflare HTTP/2 Auto-Reconnect:** Automatically downloads and runs `cloudflared` over `--protocol http2` (TCP/443 instead of blocked UDP/QUIC) with an exponential-backoff watchdog and one-click panel/in-game restart.
- **CMLiussss ProxyIP Routing:** Ships with 9 built-in CMLiussss regional ProxyIP presets, `fallback` (recommended) and `always` failover modes, plus per-connection `?proxyip=host:port` query overrides.

---

## Networking Modes & Protocols

| Mode / Feature | Transport | Port Binding | Technical Architecture & Best Use Case |
| --- | --- | --- | --- |
| **`same-port`** *(Default)* | TCP → MC / HTTP / WS | Minecraft `server-port` | Injects a 4-byte `ByteToMessageDecoder` sniffer at the head of Paper's Netty pipeline. Works out of the box on single-port hosts (Pterodactyl, Magmanode, Aternos, Falix) with zero extra ports. |
| **`separate-port`** | Standalone Netty TCP | Custom `port` (e.g. `8080`) | Runs an isolated Netty `ServerBootstrap` (`1` boss / `2` worker threads) for VPS or multi-port hosts without touching Minecraft's server pipeline. |
| **`auto`** | Adaptive | Custom → Fallback MC | Attempts `separate-port` when `port != Bukkit.getPort()`; automatically falls back to `same-port` if the host blocks binding extra ports. |
| **TryCloudflare Tunnel** | Cloudflare Quick Tunnel (`http2`) | HTTPS `443` Edge TLS | Exposes both the WebSocket endpoint (`/ws`) and Obsidian Web Panel (`/panel`) over a free `*.trycloudflare.com` TLS domain via TCP/443 HTTP/2 with auto-reconnect. |
| **CMLiussss ProxyIP** | Outbound Relay (`fallback` / `always`) | Port `443` / Custom | Routes Cloudflare-hosted destinations cleanly via built-in `ProxyIP.*.CMLiussss.net:443` relays while allowing non-CF destinations (like `gstatic.com` latency checks) to connect directly. |

---

## System Architecture

```mermaid
flowchart LR
    MC["Minecraft 1.8.8 / 1.8.9 Client"]
    VLESS["VLESS Client
(v2rayNG · v2rayN · Nekobox · Hiddify)"]
    WEB["Admin Browser
(Obsidian Web Panel)"]
    CF["TryCloudflare Edge
(*.trycloudflare.com · TLS 443 · HTTP/2)"]

    SNIFF["NettyInjector / StandaloneWsServer
4-Byte TCP Protocol Sniffer"]
    GAME["PaperSpigot 1.8.8
Native Game Pipeline"]
    PANEL["WebPanelHandler
/ · /panel · /sub · /api/* · /icon.png"]
    WS["VlessWebSocketHandler
VLESS v0 Framing · Backpressure · 5m Idle Reap"]
    OUT["Outbound TCP Target
Direct / CMLiussss ProxyIP Failover"]

    MC --> SNIFF
    VLESS --> CF
    WEB --> CF
    VLESS -. Direct .-> SNIFF
    CF --> SNIFF

    SNIFF -- Minecraft Bytes --> GAME
    SNIFF -- HTTP GET/POST/HEAD --> PANEL
    PANEL -- WS Upgrade /ws --> WS
    WS --> OUT
```

---

## Core Engineering Highlights

### 1. Zero-Latency Netty 4.0.23 Pipeline Injection (`NettyInjector`)
- Uses safe reflection on `MinecraftServer.getServer().getServerConnection()` across `v1_8_R3` to attach a lightweight channel initializer to every active Netty `ChannelFuture`.
- Peeks at the first 4 bytes without consuming them: if the stream starts with `GET `, `POST`, or `HEAD`, Minecraft's handlers are cleanly removed on that single channel and replaced with `IdleStateHandler(0, 0, 300)`, `HttpServerCodec`, `HttpObjectAggregator(65536)`, `WebPanelHandler`, `WebSocketServerProtocolHandler`, and `VlessWebSocketHandler`.
- Non-HTTP connections immediately remove the sniffer from the pipeline so normal Minecraft players experience **zero added latency**.

### 2. Pure Java 8 VLESS v0 Engine with Backpressure (`VlessWebSocketHandler`)
- Implements the complete VLESS v0 binary header parser (version, 16-byte UUID verification, addon length, TCP command `0x01`, port, and IPv4 / Domain / IPv6 address types) and sends the `[0x00, 0x00]` response header before streaming raw TCP payloads over binary WebSocket frames.
- Enforces Netty `channelWritabilityChanged` backpressure (`AUTO_READ` toggling) and a 5-minute `IdleStateHandler` timeout so idle or slow clients never leak memory on low-RAM game hosts.

### 3. Resilient TryCloudflare HTTP/2 Watchdog (`CloudflaredManager`)
- Automatically detects Linux/Windows/macOS architecture (`amd64` / `arm64`), caches the `cloudflared` binary in `plugins/VlessWS/bin/`, and launches it with `--protocol http2 --no-autoupdate` to bypass UDP/QUIC firewalls common on Pterodactyl and shared hosts.
- Continuously monitors the tunnel process and automatically reconnects with exponential backoff (`5s → 10s → 20s → 30s`, resetting after 30s of healthy uptime) while exposing live status and one-click restarts in `/web` and the Web Panel.

### 4. Smart CMLiussss ProxyIP Failover
- Ships with 9 built-in CMLiussss presets (`Global`, `US`, `SG`, `JP`, `HK`, `DE`, `GB`, `KR`, `Oracle`) and supports per-connection `?proxyip=host:port` overrides directly in the WebSocket path.
- In **`fallback`** mode *(recommended)*, outbound connections dial directly first and retry through the configured ProxyIP on failure; in **`always`** mode, connections dial the ProxyIP first and safely fall back to direct if the relay rejects non-Cloudflare destinations (preventing `-1` ping failures on `gstatic.com/generate_204`).

### 5. Obsidian Web Control Panel (`WebPanelHandler` + `panel.html`)
- Flat-matte Obsidian UI (`#08080A` canvas, 1px borders, Google Fonts `Plus Jakarta Sans` + `JetBrains Mono`) authenticated via your plugin UUID (`?key=<uuid>` or `X-Auth-Key` header).
- Includes live telemetry KPIs, TryCloudflare TLS & Direct VLESS URIs, Base64 subscription endpoint (`/sub`), instant QR code modal, regional ProxyIP cards, and one-click tunnel restart.

---

## Web Panel & CMLiussss ProxyIP

### Built-In HTTP & WebSocket Endpoints

| Endpoint | Method | Auth | Description |
| --- | --- | --- | --- |
| `/` · `/panel` | `GET` | UI Unlock | Serves the Obsidian Web Control Panel (supports `?key=<uuid>` auto-login) |
| `/ws` | `GET` (WS) | VLESS UUID | VLESS-over-WebSocket tunnel endpoint (supports `?proxyip=host:port` override) |
| `/sub` | `GET` | `?key=<uuid>` | Base64-encoded VLESS subscription containing TryCloudflare TLS + Direct URIs |
| `/api/status` | `GET` | Key / Header | Live JSON telemetry: mode, port, active clients, tunnel URL, ProxyIP & presets |
| `/api/proxyip` | `POST` | Key / Header | Live-updates `proxyip` and `proxyip-mode` (`fallback` / `always`) and persists to `config.yml` |
| `/api/tunnel/restart` | `POST` | Key / Header | Triggers an immediate TryCloudflare HTTP/2 tunnel restart |
| `/icon.png` | `GET` | Public | Serves the bundled VlessWS Obsidian icon (`image/png`, cached 24h) |

### Built-In CMLiussss ProxyIP Presets
`ProxyIP.CMLiussss.net:443` · `ProxyIP.US.CMLiussss.net:443` · `ProxyIP.SG.CMLiussss.net:443` · `ProxyIP.JP.CMLiussss.net:443` · `ProxyIP.HK.CMLiussss.net:443` · `ProxyIP.DE.CMLiussss.net:443` · `ProxyIP.GB.CMLiussss.net:443` · `ProxyIP.KR.CMLiussss.net:443` · `ProxyIP.Oracle.CMLiussss.net:443`

---

## Commands & Configuration

| Command | Permission | Default | Description |
| --- | --- | --- | --- |
| `/config` | `wsconfig.admin` | `op` | Prints clickable Direct & TryCloudflare VLESS URIs in chat/console |
| `/config status` | `wsconfig.admin` | `op` | Shows active mode, port, client count, ProxyIP, and TryCloudflare status |
| `/config proxyip <ip[:port]\|off>` | `wsconfig.admin` | `op` | Sets or disables the active ProxyIP live without restarting |
| `/config reload` | `wsconfig.admin` | `op` | Reloads `config.yml` and reinitializes networking |
| `/web` | `wsconfig.admin` | `op` | Prints the authenticated TryCloudflare & direct Obsidian Web Panel URLs |
| `/web restart` | `wsconfig.admin` | `op` | Restarts the TryCloudflare HTTP/2 Quick Tunnel immediately |

---

## Repository Structure

```text
vless-ws-paper/
├── .github/
│   └── workflows/
│       └── build.yml                       # GitHub Actions Java 8 Maven CI & Release pipeline
├── branding/
│   └── vlessws-256.png                     # Official VlessWS Obsidian brand icon (256x256)
├── src/
│   └── main/
│       ├── java/com/vlessws/paper/
│       │   ├── VlessWsPlugin.java          # Plugin lifecycle, mode selection & tunnel orchestration
│       │   ├── ConfigManager.java          # YAML config, UUID auto-gen, URI builder & public IP detection
│       │   ├── NettyInjector.java          # Paper 1.8.8 ServerConnection reflection & 4-byte HTTP sniffer
│       │   ├── StandaloneWsServer.java     # Isolated Netty ServerBootstrap for separate-port / auto modes
│       │   ├── VlessWebSocketHandler.java  # Pure Java 8 VLESS v0 TCP proxy, ProxyIP failover & backpressure
│       │   ├── WebPanelHandler.java        # HTTP router, /sub Base64 subscription & JSON control API
│       │   ├── CloudflaredManager.java     # Auto-download & HTTP/2 auto-reconnect TryCloudflare manager
│       │   ├── ConfigCommand.java          # /config [status|proxyip|reload] command handler
│       │   └── WebCommand.java             # /web [restart] command handler
│       └── resources/
│           ├── plugin.yml                  # Spigot plugin descriptor & permissions
│           ├── config.yml                  # Default configuration & CMLiussss presets
│           ├── web/panel.html              # Obsidian Web Control Panel (Google Fonts + QR + ProxyIP UI)
│           └── branding/vlessws-96.png     # Embedded Web Panel favicon & navbar logo
├── pom.xml                                 # Java 8 Maven build (provided spigot-api, bungeecord-chat, netty)
├── .gitignore
└── README.md
```

---

## Build & Deployment

### Local Maven Build (JDK 8)
```bash
mvn -B clean package
```
The compiled plugin JAR is emitted at `target/VlessWS-1.0.0.jar`.

### Server Installation
1. Drop `target/VlessWS-1.0.0.jar` into your PaperSpigot 1.8.8 server's `plugins/` folder.
2. Start or restart the server — VlessWS automatically generates a UUID v4, hooks the server port (`same-port`), and launches the TryCloudflare HTTP/2 tunnel.
3. Run `/web` in-game or in console to open the **Obsidian Web Control Panel**, or run `/config` to copy your VLESS URI directly.

---

## Automated CI & Verification

Every push to `main` / `master`, pull request, or `v*` tag is built and verified automatically by `.github/workflows/build.yml`:

| Step | Action / Command | Coverage |
| --- | --- | --- |
| **1. JDK 8 Environment** | `actions/setup-java@v5` (`temurin` 8 + Maven cache) | Clean Java 8 bytecode targeting PaperSpigot 1.8.8 |
| **2. Maven Build** | `mvn -B clean package` | Compiles all 9 Java classes and packages resources (`panel.html`, `vlessws-96.png`, `config.yml`, `plugin.yml`) |
| **3. JAR Verification** | `ls -lh target/VlessWS-*.jar` | Confirms lightweight zero-dependency plugin JAR output |
| **4. Artifact Upload** | `actions/upload-artifact@v4` | Publishes `VlessWS-Paper188-JAR` on every workflow run |
| **5. Automated Release** | `softprops/action-gh-release@v2` | Attaches `VlessWS-*.jar` with auto-generated release notes on `v*` tag pushes |

---

## License

Licensed under the **MIT License**.
