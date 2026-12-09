package com.vlessws.paper;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import org.bukkit.Bukkit;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

public class WebPanelHandler extends SimpleChannelInboundHandler<FullHttpRequest> {

    private final VlessWsPlugin plugin;

    public WebPanelHandler(VlessWsPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest req) {
        if (!req.getDecoderResult().isSuccess()) {
            sendText(ctx, HttpResponseStatus.BAD_REQUEST, "text/plain; charset=UTF-8", "Bad Request");
            return;
        }

        String uri = req.getUri();
        if (uri == null) {
            sendText(ctx, HttpResponseStatus.NOT_FOUND, "text/plain; charset=UTF-8", "Not Found");
            return;
        }

        String basePath = uri;
        String query = "";
        int qIdx = uri.indexOf('?');
        if (qIdx >= 0) {
            basePath = uri.substring(0, qIdx);
            query = uri.substring(qIdx + 1);
        }

        final ConfigManager cfg = plugin.getConfigManager();
        String wsPath = cfg.getPath();

        // 1. WebSocket Upgrade Requests -> strictly validate basePath and forward to WebSocketServerProtocolHandler
        String upgrade = req.headers().get(HttpHeaders.Names.UPGRADE);
        if ("websocket".equalsIgnoreCase(upgrade)) {
            if (!HttpMethod.GET.equals(req.getMethod())) {
                sendText(ctx, HttpResponseStatus.METHOD_NOT_ALLOWED, "text/plain; charset=UTF-8", "Method Not Allowed");
                return;
            }
            if (!wsPath.equals(basePath)) {
                sendText(ctx, HttpResponseStatus.NOT_FOUND, "text/plain; charset=UTF-8", "Not Found");
                return;
            }
            String proxyParam = extractParam(query, "proxyip");
            if (proxyParam != null && !proxyParam.isEmpty()) {
                ctx.channel().attr(VlessWebSocketHandler.PROXY_IP_ATTR).set(proxyParam);
            }
            ctx.fireChannelRead(req.retain());
            ctx.pipeline().remove(this);
            return;
        }

        // 2. HTTP Web Panel & API routes
        if (!cfg.isWebPanelEnabled()) {
            sendText(ctx, HttpResponseStatus.NOT_FOUND, "text/plain; charset=UTF-8", "Web panel is disabled.");
            return;
        }

        if (HttpMethod.GET.equals(req.getMethod()) && ("/".equals(basePath) || "/panel".equals(basePath))) {
            sendText(ctx, HttpResponseStatus.OK, "text/html; charset=UTF-8", PANEL_HTML);
            return;
        }

        if (HttpMethod.GET.equals(req.getMethod()) && "/api/status".equals(basePath)) {
            if (!isAuthorized(req, query, cfg)) {
                sendText(ctx, HttpResponseStatus.UNAUTHORIZED, "application/json; charset=UTF-8", "{\"error\":\"Invalid UUID key\"}");
                return;
            }
            sendText(ctx, HttpResponseStatus.OK, "application/json; charset=UTF-8", buildStatusJson(cfg));
            return;
        }

        if (HttpMethod.POST.equals(req.getMethod()) && "/api/proxyip".equals(basePath)) {
            if (!isAuthorized(req, query, cfg)) {
                sendText(ctx, HttpResponseStatus.UNAUTHORIZED, "application/json; charset=UTF-8", "{\"error\":\"Invalid UUID key\"}");
                return;
            }
            String body = req.content().toString(StandardCharsets.UTF_8);
            String newProxy = extractParam(body, "proxyip");
            String newMode = extractParam(body, "mode");
            if (newProxy == null) {
                newProxy = "";
            }
            newProxy = newProxy.trim();
            if (!newProxy.isEmpty() && VlessWebSocketHandler.ProxyEndpoint.parse(newProxy, 443) == null) {
                sendText(ctx, HttpResponseStatus.BAD_REQUEST, "application/json; charset=UTF-8", "{\"error\":\"Invalid ProxyIP format\"}");
                return;
            }
            final String finalProxy = newProxy;
            final String finalMode = newMode;
            cfg.saveProxyIp(finalProxy, finalMode);
            Bukkit.getScheduler().runTask(plugin, new Runnable() {
                @Override
                public void run() {
                    cfg.saveProxyIp(finalProxy, finalMode);
                }
            });
            sendText(ctx, HttpResponseStatus.OK, "application/json; charset=UTF-8", buildStatusJson(cfg));
            return;
        }

        if (HttpMethod.GET.equals(req.getMethod()) && "/sub".equals(basePath)) {
            if (!isAuthorized(req, query, cfg)) {
                sendText(ctx, HttpResponseStatus.UNAUTHORIZED, "text/plain; charset=UTF-8", "Unauthorized");
                return;
            }
            String sub = buildSubscriptionBase64(cfg);
            sendText(ctx, HttpResponseStatus.OK, "text/plain; charset=UTF-8", sub);
            return;
        }

        sendText(ctx, HttpResponseStatus.NOT_FOUND, "text/plain; charset=UTF-8", "Not Found");
    }

    private boolean isAuthorized(FullHttpRequest req, String query, ConfigManager cfg) {
        String expected = cfg.getUuid().toString();
        String key = req.headers().get("X-Auth-Key");
        if (key == null || key.isEmpty()) {
            key = extractParam(query, "key");
        }
        return key != null && expected.equalsIgnoreCase(key.trim());
    }

    private String buildSubscriptionBase64(ConfigManager cfg) {
        StringBuilder lines = new StringBuilder();
        CloudflaredManager cf = plugin.getCloudflaredManager();
        if (cf != null && cf.isConnected()) {
            lines.append(cfg.buildTunnelVlessUri(cf.getTunnelHost())).append("\n");
        }
        lines.append(cfg.buildVlessUri(plugin.getActivePort())).append("\n");
        return Base64.getEncoder().encodeToString(lines.toString().getBytes(StandardCharsets.UTF_8));
    }

    private String buildStatusJson(ConfigManager cfg) {
        CloudflaredManager cf = plugin.getCloudflaredManager();
        String tunnelUrl = (cf != null && cf.isConnected()) ? cf.getTunnelUrl() : "";
        String tunnelHost = (cf != null && cf.isConnected()) ? cf.getTunnelHost() : "";
        String tunnelStatus = (cf != null) ? cf.getStatusMessage() : "Disabled";

        String directUri = cfg.buildVlessUri(plugin.getActivePort());
        String tunnelUri = !tunnelHost.isEmpty() ? cfg.buildTunnelVlessUri(tunnelHost) : "";
        String subUrl = !tunnelUrl.isEmpty()
                ? (tunnelUrl + "/sub?key=" + cfg.getUuid().toString())
                : ("http://" + cfg.getEffectiveHost() + ":" + plugin.getActivePort() + "/sub?key=" + cfg.getUuid().toString());

        StringBuilder presetsJson = new StringBuilder("[");
        List<String> presets = cfg.getProxyIpPresets();
        for (int i = 0; i < presets.size(); i++) {
            if (i > 0) {
                presetsJson.append(",");
            }
            presetsJson.append("\"").append(escapeJson(presets.get(i))).append("\"");
        }
        presetsJson.append("]");

        return "{"
                + "\"mode\":\"" + escapeJson(plugin.getActiveMode()) + "\","
                + "\"port\":" + plugin.getActivePort() + ","
                + "\"host\":\"" + escapeJson(cfg.getEffectiveHost()) + "\","
                + "\"path\":\"" + escapeJson(cfg.getPath()) + "\","
                + "\"uuid\":\"" + escapeJson(cfg.getUuid().toString()) + "\","
                + "\"connections\":" + plugin.getActiveConnectionCount() + ","
                + "\"proxyip\":\"" + escapeJson(cfg.getProxyIp()) + "\","
                + "\"proxyipMode\":\"" + escapeJson(cfg.getProxyIpMode()) + "\","
                + "\"tunnelUrl\":\"" + escapeJson(tunnelUrl) + "\","
                + "\"tunnelStatus\":\"" + escapeJson(tunnelStatus) + "\","
                + "\"directUri\":\"" + escapeJson(directUri) + "\","
                + "\"tunnelUri\":\"" + escapeJson(tunnelUri) + "\","
                + "\"subUrl\":\"" + escapeJson(subUrl) + "\","
                + "\"presets\":" + presetsJson.toString()
                + "}";
    }

    private static String extractParam(String query, String key) {
        if (query == null || query.isEmpty()) {
            return null;
        }
        String[] pairs = query.split("&");
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String k = pair.substring(0, eq).trim().toLowerCase(Locale.ROOT);
            if (key.equals(k)) {
                String rawVal = pair.substring(eq + 1).trim();
                try {
                    return URLDecoder.decode(rawVal, "UTF-8").trim();
                } catch (UnsupportedEncodingException e) {
                    return rawVal;
                }
            }
        }
        return null;
    }

    private static String escapeJson(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default: sb.append(c);
            }
        }
        return sb.toString();
    }

    private void sendText(ChannelHandlerContext ctx, HttpResponseStatus status, String contentType, String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, status, Unpooled.wrappedBuffer(bytes)
        );
        response.headers().set(HttpHeaders.Names.CONTENT_TYPE, contentType);
        response.headers().set(HttpHeaders.Names.CONTENT_LENGTH, bytes.length);
        response.headers().set(HttpHeaders.Names.CACHE_CONTROL, "no-store");
        response.headers().set(HttpHeaders.Names.CONNECTION, HttpHeaders.Values.CLOSE);
        ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        ctx.close();
    }

    private static final String PANEL_HTML =
            "<!DOCTYPE html><html lang='en'><head><meta charset='UTF-8'>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
            + "<title>VlessWS Panel</title>"
            + "<style>"
            + ":root{--bg:#0b1020;--card:#131b31;--border:#233054;--text:#e6edf7;--muted:#8fa2c9;--accent:#38bdf8;--ok:#22c55e;--warn:#f59e0b}"
            + "*{box-sizing:border-box;font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif}"
            + "body{margin:0;background:var(--bg);color:var(--text);padding:20px}"
            + ".wrap{max-width:860px;margin:0 auto}"
            + ".card{background:var(--card);border:1px solid var(--border);border-radius:12px;padding:18px;margin-bottom:16px}"
            + "h1{margin:0 0 6px;font-size:22px;color:var(--accent)}h2{margin:0 0 12px;font-size:15px;color:var(--muted);text-transform:uppercase;letter-spacing:.05em}"
            + ".grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(170px,1fr));gap:10px}"
            + ".stat{background:#0e1528;border:1px solid var(--border);border-radius:8px;padding:10px}"
            + ".stat .k{font-size:11px;color:var(--muted)}.stat .v{font-size:14px;font-weight:600;margin-top:4px;word-break:break-all}"
            + "textarea,input,select{width:100%;background:#0a1020;color:var(--text);border:1px solid var(--border);border-radius:8px;padding:10px;font-family:monospace;font-size:12px}"
            + "textarea{min-height:70px;resize:vertical}"
            + ".row{display:flex;gap:8px;flex-wrap:wrap;margin-top:8px}"
            + "button{background:var(--accent);color:#04111d;border:none;border-radius:8px;padding:9px 14px;font-weight:700;cursor:pointer}"
            + "button.sec{background:#1f2c4d;color:var(--text)}button.ok{background:var(--ok);color:#041a0c}"
            + ".pill{display:inline-block;padding:4px 9px;border-radius:999px;font-size:12px;background:#1c2947;color:var(--text);cursor:pointer;border:1px solid var(--border)}"
            + ".pill.active{border-color:var(--ok);color:var(--ok)}"
            + ".msg{font-size:13px;margin-top:8px;color:var(--ok)}.err{color:#f87171}"
            + ".hide{display:none}"
            + "</style></head><body><div class='wrap'>"
            + "<div class='card'><h1>VlessWS Control Panel</h1><div style='color:var(--muted);font-size:13px'>PaperSpigot 1.8.8 Embedded VLESS-WS + CMLiussss ProxyIP + TryCloudflare</div></div>"
            + "<div id='authBox' class='card hide'><h2>Unlock Panel</h2>"
            + "<input id='keyInput' placeholder='Paste your plugin UUID from config.yml or /config'/>"
            + "<div class='row'><button onclick='unlock()'>Unlock</button></div><div id='authErr' class='msg err'></div></div>"
            + "<div id='mainBox' class='hide'>"
            + "<div class='card'><h2>Live Status</h2><div class='grid'>"
            + "<div class='stat'><div class='k'>Mode / Port</div><div class='v' id='sMode'>-</div></div>"
            + "<div class='stat'><div class='k'>Active WS Clients</div><div class='v' id='sConn'>0</div></div>"
            + "<div class='stat'><div class='k'>TryCloudflare</div><div class='v' id='sCf'>-</div></div>"
            + "<div class='stat'><div class='k'>Active ProxyIP</div><div class='v' id='sProxy'>-</div></div>"
            + "</div></div>"
            + "<div class='card'><h2>VLESS Configs (One-Click Copy)</h2>"
            + "<div id='cfUriWrap'><div style='font-size:12px;color:var(--ok);margin-bottom:4px'>TryCloudflare TLS URI (Recommended)</div>"
            + "<textarea id='cfUri' readonly></textarea>"
            + "<div class='row'><button class='ok' onclick=\"copyEl('cfUri')\">Copy TryCloudflare URI</button><button class='sec' onclick=\"copyText(window._subUrl)\">Copy Subscription URL</button></div></div>"
            + "<div style='font-size:12px;color:var(--muted);margin:12px 0 4px'>Direct Server URI</div>"
            + "<textarea id='dirUri' readonly></textarea>"
            + "<div class='row'><button onclick=\"copyEl('dirUri')\">Copy Direct URI</button><button class='sec' onclick='refresh()'>Refresh</button></div>"
            + "<div id='copyMsg' class='msg'></div></div>"
            + "<div class='card'><h2>CMLiussss ProxyIP Manager</h2>"
            + "<div id='presets' class='row' style='margin-bottom:10px'></div>"
            + "<div class='row'>"
            + "<input id='proxyInput' style='flex:2;min-width:200px' placeholder='ProxyIP.CMLiussss.net:443 (empty to disable)'/>"
            + "<select id='modeSelect' style='flex:1;min-width:130px'><option value='fallback'>fallback</option><option value='always'>always</option></select>"
            + "<button onclick='saveProxy()'>Apply ProxyIP</button>"
            + "</div><div id='proxyMsg' class='msg'></div></div>"
            + "</div></div>"
            + "<script>"
            + "let authKey=new URLSearchParams(location.search).get('key')||localStorage.getItem('vless_key')||'';"
            + "function unlock(){authKey=document.getElementById('keyInput').value.trim();localStorage.setItem('vless_key',authKey);refresh();}"
            + "async function refresh(){"
            + "if(!authKey){document.getElementById('authBox').classList.remove('hide');return;}"
            + "const r=await fetch('/api/status?key='+encodeURIComponent(authKey));"
            + "if(!r.ok){document.getElementById('authBox').classList.remove('hide');document.getElementById('mainBox').classList.add('hide');document.getElementById('authErr').textContent='Invalid UUID key';return;}"
            + "const d=await r.json();localStorage.setItem('vless_key',authKey);"
            + "document.getElementById('authBox').classList.add('hide');document.getElementById('mainBox').classList.remove('hide');"
            + "document.getElementById('sMode').textContent=d.mode+' :'+d.port;"
            + "document.getElementById('sConn').textContent=d.connections;"
            + "document.getElementById('sCf').textContent=d.tunnelUrl||d.tunnelStatus;"
            + "document.getElementById('sProxy').textContent=d.proxyip?(d.proxyip+' ('+d.proxyipMode+')'):'disabled';"
            + "document.getElementById('dirUri').value=d.directUri;"
            + "document.getElementById('cfUri').value=d.tunnelUri||'Tunnel still starting... click Refresh in a few seconds.';"
            + "window._subUrl=d.subUrl;"
            + "document.getElementById('proxyInput').value=d.proxyip||'';"
            + "document.getElementById('modeSelect').value=d.proxyipMode||'fallback';"
            + "const p=document.getElementById('presets');p.innerHTML='';"
            + "(d.presets||[]).forEach(x=>{const b=document.createElement('span');b.className='pill'+(x===d.proxyip?' active':'');b.textContent=x;b.onclick=()=>{document.getElementById('proxyInput').value=x;saveProxy();};p.appendChild(b);});"
            + "}"
            + "async function saveProxy(){"
            + "const ip=document.getElementById('proxyInput').value.trim();const m=document.getElementById('modeSelect').value;"
            + "const body='proxyip='+encodeURIComponent(ip)+'&mode='+encodeURIComponent(m);"
            + "const r=await fetch('/api/proxyip?key='+encodeURIComponent(authKey),{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body});"
            + "const el=document.getElementById('proxyMsg');"
            + "if(r.ok){el.className='msg';el.textContent='ProxyIP updated!';refresh();}else{el.className='msg err';el.textContent='Failed to update ProxyIP';}"
            + "}"
            + "function copyEl(id){copyText(document.getElementById(id).value);}"
            + "function copyText(t){if(!t)return;navigator.clipboard.writeText(t).then(()=>{document.getElementById('copyMsg').textContent='Copied to clipboard!';setTimeout(()=>document.getElementById('copyMsg').textContent='',2500);});}"
            + "refresh();setInterval(refresh,15000);"
            + "</script></body></html>";
}
