package com.aethertunnel.paper;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import org.bukkit.Bukkit;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

public class WebPanelHandler extends SimpleChannelInboundHandler<FullHttpRequest> {

    private static final byte[] PANEL_HTML_BYTES = loadResourceBytes(
            "/web/panel.html",
            "<!DOCTYPE html><html><body><h2>AetherTunnel Panel resource missing.</h2></body></html>".getBytes(StandardCharsets.UTF_8)
    );
    private static final byte[] ICON_PNG_BYTES = loadResourceBytes("/branding/aethertunnel-96.png", new byte[0]);

    private final AetherTunnelPlugin plugin;

    public WebPanelHandler(AetherTunnelPlugin plugin) {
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
        String upgrade = req.headers().get("Upgrade");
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

        if (HttpMethod.GET.equals(req.getMethod()) && ("/icon.png".equals(basePath) || "/favicon.ico".equals(basePath))) {
            if (ICON_PNG_BYTES.length == 0) {
                sendText(ctx, HttpResponseStatus.NOT_FOUND, "text/plain; charset=UTF-8", "Not Found");
                return;
            }
            sendBytes(ctx, HttpResponseStatus.OK, "image/png", ICON_PNG_BYTES, "public, max-age=86400");
            return;
        }

        if (HttpMethod.HEAD.equals(req.getMethod()) || HttpMethod.OPTIONS.equals(req.getMethod())) {
            sendBytes(ctx, HttpResponseStatus.OK, "text/plain; charset=UTF-8", new byte[0], "no-store");
            return;
        }

        if (HttpMethod.GET.equals(req.getMethod()) && ("/".equals(basePath) || "/panel".equals(basePath))) {
            sendBytes(ctx, HttpResponseStatus.OK, "text/html; charset=UTF-8", PANEL_HTML_BYTES, "no-store");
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

        if (HttpMethod.POST.equals(req.getMethod()) && "/api/telegram".equals(basePath)) {
            if (!isAuthorized(req, query, cfg)) {
                sendText(ctx, HttpResponseStatus.UNAUTHORIZED, "application/json; charset=UTF-8", "{\"error\":\"Invalid UUID key\"}");
                return;
            }
            String body = req.content().toString(StandardCharsets.UTF_8);
            String enabledRaw = extractParam(body, "enabled");
            String newUser = extractParam(body, "user");
            String newPass = extractParam(body, "pass");
            final boolean finalEnabled = enabledRaw != null ? "true".equalsIgnoreCase(enabledRaw) : cfg.isTelegramProxyEnabled();
            final String finalUser = (newUser != null && !newUser.trim().isEmpty()) ? newUser.trim() : cfg.getTelegramUser();
            final String finalPass = (newPass != null && !newPass.trim().isEmpty()) ? newPass.trim() : cfg.getTelegramPass();
            if (finalUser.length() > 64 || finalPass.length() > 64) {
                sendText(ctx, HttpResponseStatus.BAD_REQUEST, "application/json; charset=UTF-8", "{\"error\":\"Credentials too long\"}");
                return;
            }
            cfg.saveTelegramProxy(finalEnabled, finalUser, finalPass);
            Bukkit.getScheduler().runTask(plugin, new Runnable() {
                @Override
                public void run() {
                    cfg.saveTelegramProxy(finalEnabled, finalUser, finalPass);
                }
            });
            sendText(ctx, HttpResponseStatus.OK, "application/json; charset=UTF-8", buildStatusJson(cfg));
            return;
        }

        if (HttpMethod.POST.equals(req.getMethod()) && "/api/tunnel/restart".equals(basePath)) {
            if (!isAuthorized(req, query, cfg)) {
                sendText(ctx, HttpResponseStatus.UNAUTHORIZED, "application/json; charset=UTF-8", "{\"error\":\"Invalid UUID key\"}");
                return;
            }
            plugin.restartTunnel();
            sendText(ctx, HttpResponseStatus.OK, "application/json; charset=UTF-8", "{\"status\":\"restarting\"}");
            return;
        }

        if (HttpMethod.POST.equals(req.getMethod()) && "/api/bore/restart".equals(basePath)) {
            if (!isAuthorized(req, query, cfg)) {
                sendText(ctx, HttpResponseStatus.UNAUTHORIZED, "application/json; charset=UTF-8", "{\"error\":\"Invalid UUID key\"}");
                return;
            }
            plugin.restartBoreTunnel();
            sendText(ctx, HttpResponseStatus.OK, "application/json; charset=UTF-8", "{\"status\":\"restarting\"}");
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
        BoreTunnelManager bore = plugin.getBoreTunnelManager();
        if (bore != null && bore.isConnected()) {
            lines.append(cfg.buildBoreDomainVlessUri(bore.getBoreHost(), bore.getBorePort())).append("\n");
            if (bore.getBoreIpv4() != null && !bore.getBoreIpv4().isEmpty()) {
                lines.append(cfg.buildBoreIpv4VlessUri(bore.getBoreIpv4(), bore.getBorePort())).append("\n");
            }
        }
        lines.append(cfg.buildVlessUri(plugin.getActivePort())).append("\n");
        return Base64.getEncoder().encodeToString(lines.toString().getBytes(StandardCharsets.UTF_8));
    }

    private String buildStatusJson(ConfigManager cfg) {
        CloudflaredManager cf = plugin.getCloudflaredManager();
        String tunnelUrl = (cf != null && cf.isConnected()) ? cf.getTunnelUrl() : "";
        String tunnelHost = (cf != null && cf.isConnected()) ? cf.getTunnelHost() : "";
        String tunnelStatus = (cf != null) ? cf.getStatusMessage() : "Disabled";

        BoreTunnelManager bore = plugin.getBoreTunnelManager();
        boolean boreConnected = (bore != null && bore.isConnected());
        String boreStatus = (bore != null) ? bore.getStatusMessage() : "Disabled";
        String boreHost = boreConnected ? bore.getBoreHost() : "";
        String boreIpv4 = boreConnected ? bore.getBoreIpv4() : "";
        int borePort = boreConnected ? bore.getBorePort() : -1;
        String boreDomainUrl = boreConnected ? bore.getDomainUrl() : "";
        String boreIpv4Url = boreConnected ? bore.getIpv4Url() : "";
        String boreDomainUri = boreConnected ? cfg.buildBoreDomainVlessUri(boreHost, borePort) : "";
        String boreIpv4Uri = (boreConnected && !boreIpv4.isEmpty()) ? cfg.buildBoreIpv4VlessUri(boreIpv4, borePort) : "";
        String boreTgDomainLink = boreConnected ? cfg.buildCustomTelegramSocksLink(boreHost, borePort) : "";
        String boreTgDomainHttps = boreConnected ? cfg.buildCustomTelegramHttpsLink(boreHost, borePort) : "";
        String boreTgIpv4Link = (boreConnected && !boreIpv4.isEmpty()) ? cfg.buildCustomTelegramSocksLink(boreIpv4, borePort) : "";
        String boreTgIpv4Https = (boreConnected && !boreIpv4.isEmpty()) ? cfg.buildCustomTelegramHttpsLink(boreIpv4, borePort) : "";

        int activePort = plugin.getActivePort();
        String directUri = cfg.buildVlessUri(activePort);
        String tunnelUri = !tunnelHost.isEmpty() ? cfg.buildTunnelVlessUri(tunnelHost) : "";
        String subUrl = !tunnelUrl.isEmpty()
                ? (tunnelUrl + "/sub?key=" + cfg.getUuid().toString())
                : (!boreDomainUrl.isEmpty()
                    ? (boreDomainUrl + "/sub?key=" + cfg.getUuid().toString())
                    : ("http://" + cfg.getEffectiveHost() + ":" + activePort + "/sub?key=" + cfg.getUuid().toString()));

        String tgLink = cfg.buildTelegramSocksLink(activePort);
        String tgHttpsLink = cfg.buildTelegramHttpsLink(activePort);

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
                + "\"mcVersion\":\"" + escapeJson(Bukkit.getBukkitVersion()) + "\","
                + "\"javaVersion\":\"" + escapeJson(System.getProperty("java.version", "unknown")) + "\","
                + "\"port\":" + activePort + ","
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
                + "\"boreEnabled\":" + cfg.isBoreEnabled() + ","
                + "\"boreStatus\":\"" + escapeJson(boreStatus) + "\","
                + "\"boreHost\":\"" + escapeJson(boreHost) + "\","
                + "\"boreIpv4\":\"" + escapeJson(boreIpv4) + "\","
                + "\"borePort\":" + borePort + ","
                + "\"boreDomainUrl\":\"" + escapeJson(boreDomainUrl) + "\","
                + "\"boreIpv4Url\":\"" + escapeJson(boreIpv4Url) + "\","
                + "\"boreDomainUri\":\"" + escapeJson(boreDomainUri) + "\","
                + "\"boreIpv4Uri\":\"" + escapeJson(boreIpv4Uri) + "\","
                + "\"boreTgDomainLink\":\"" + escapeJson(boreTgDomainLink) + "\","
                + "\"boreTgDomainHttps\":\"" + escapeJson(boreTgDomainHttps) + "\","
                + "\"boreTgIpv4Link\":\"" + escapeJson(boreTgIpv4Link) + "\","
                + "\"boreTgIpv4Https\":\"" + escapeJson(boreTgIpv4Https) + "\","
                + "\"tgEnabled\":" + cfg.isTelegramProxyEnabled() + ","
                + "\"tgUser\":\"" + escapeJson(cfg.getTelegramUser()) + "\","
                + "\"tgPass\":\"" + escapeJson(cfg.getTelegramPass()) + "\","
                + "\"tgLink\":\"" + escapeJson(tgLink) + "\","
                + "\"tgHttpsLink\":\"" + escapeJson(tgHttpsLink) + "\","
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

    private static byte[] loadResourceBytes(String path, byte[] fallback) {
        InputStream in = WebPanelHandler.class.getResourceAsStream(path);
        if (in == null) {
            return fallback;
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int read;
            while ((read = in.read(buf)) != -1) {
                out.write(buf, 0, read);
            }
            return out.toByteArray();
        } catch (IOException e) {
            return fallback;
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void sendText(ChannelHandlerContext ctx, HttpResponseStatus status, String contentType, String body) {
        sendBytes(ctx, status, contentType, body.getBytes(StandardCharsets.UTF_8), "no-store");
    }

    private void sendBytes(ChannelHandlerContext ctx, HttpResponseStatus status, String contentType, byte[] bytes, String cacheControl) {
        FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, status, Unpooled.wrappedBuffer(bytes)
        );
        response.headers().set("Content-Type", contentType);
        response.headers().set("Content-Length", bytes.length);
        response.headers().set("Cache-Control", cacheControl);
        response.headers().set("Connection", "close");
        ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        plugin.getLogger().warning("[WebPanel] HTTP error: " + cause.getClass().getSimpleName() + ": " + cause.getMessage());
        ctx.close();
    }
}
