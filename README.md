# VlessWS (PaperSpigot 1.8.8 / 1.8.9-Compatible)

Lightweight, zero-dependency PaperSpigot 1.8.8 plugin (Java 8) that embeds a VLESS (v0) over WebSocket server, default **CMLiussss ProxyIPs**, a built-in **Web Control Panel**, and automatic **TryCloudflare (`cloudflared`)** HTTPS tunneling.

## Features
- **Zero External Dependencies:** Relies strictly on PaperSpigot 1.8.8's built-in Netty `4.0.23.Final` stack.
- **Universal Networking (`same-port`, `separate-port`, `auto`):** Works on single-port hosts (Aternos, Magmanode, Falix, Pterodactyl) and VPS environments alike.
- **Default CMLiussss ProxyIPs:** Pre-configured with `ProxyIP.CMLiussss.net:443` plus regional presets (`US`, `SG`, `JP`, `HK`, `DE`, `GB`, `KR`, `Oracle`), switchable from the Web Panel, `/config proxyip`, or per-connection via `/ws?proxyip=host:port`.
- **Built-in Web Panel (`/web`):** Hosted directly on the plugin's Netty HTTP server with UUID authentication, live status, one-click VLESS URI copy, Base64 subscription link (`/sub`), and live ProxyIP switching.
- **Automatic TryCloudflare Tunnel:** Automatically downloads and runs `cloudflared tunnel --url http://127.0.0.1:<port>` in the background to provide a free HTTPS `*.trycloudflare.com` URL for both the Web Panel and TLS VLESS-over-WS traffic.

## Commands & Permissions
- `/web` — Show clickable TryCloudflare Web Panel URL & direct URL (also printed to console and `plugins/VlessWS/latest-web.txt`)
- `/web restart` — Restart the TryCloudflare quick tunnel
- `/config` — Output VLESS URI (chat, console, and `plugins/VlessWS/latest-config.txt`)
- `/config status` — Show mode, port, host, TryCloudflare URL, ProxyIP, and active WS connections
- `/config proxyip <ip[:port]|off>` — Set or clear ProxyIP live
- `/config reload` — Reload `config.yml` and restart listeners & tunnel
- Permission: `wsconfig.admin` (default: `op`)
