package com.aethertunnel.paper;

import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

public class ConfigManager {

    private static final String PRIMARY_IP_SERVICE = "https://api.ipify.org";
    private static final String FALLBACK_IP_SERVICE = "https://ifconfig.me/ip";
    private static final String PASS_ALPHABET = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    private static final List<String> DEFAULT_CMLIUSSSS_PROXIES = Arrays.asList(
            "ProxyIP.CMLiussss.net:443"
    );

    private final AetherTunnelPlugin plugin;

    private volatile String mode = "same-port";
    private volatile int port = 8080;
    private volatile String path = "/ws";
    private volatile UUID uuid;
    private volatile byte[] uuidBytes;
    private volatile String configuredHost = "auto";
    private volatile String detectedHost = "127.0.0.1";
    private volatile String address = "";
    private volatile boolean webPanelEnabled = true;
    private volatile boolean tryCloudflareEnabled = true;
    private volatile boolean boreEnabled = true;
    private volatile String boreServer = "bore.pub";
    private volatile int boreRequestedPort = 0;
    private volatile String proxyIp = "ProxyIP.CMLiussss.net:443";
    private volatile String proxyIpMode = "fallback";
    private volatile List<String> proxyIpPresets = new ArrayList<String>(DEFAULT_CMLIUSSSS_PROXIES);
    private volatile boolean tls = false;
    private volatile String remark = "AetherTunnel";

    // Embedded Telegram SOCKS5 Proxy settings
    private volatile boolean telegramProxyEnabled = true;
    private volatile String telegramUser = "aether";
    private volatile String telegramPass = "";

    public ConfigManager(AetherTunnelPlugin plugin) {
        this.plugin = plugin;
    }

    public void load() {
        plugin.saveDefaultConfig();
        plugin.reloadConfig();

        FileConfiguration cfg = plugin.getConfig();
        boolean dirty = false;

        String rawMode = cfg.getString("mode", "same-port");
        if (rawMode == null) {
            rawMode = "same-port";
        }
        rawMode = rawMode.trim().toLowerCase(Locale.ROOT);
        if (!"same-port".equals(rawMode) && !"separate-port".equals(rawMode) && !"auto".equals(rawMode)) {
            plugin.getLogger().warning("Invalid mode '" + rawMode + "' in config.yml. Defaulting to 'same-port'.");
            rawMode = "same-port";
        }
        this.mode = rawMode;

        int rawPort = cfg.getInt("port", 8080);
        if (rawPort < 1 || rawPort > 65535) {
            plugin.getLogger().warning("Invalid port " + rawPort + " in config.yml. Defaulting to 8080.");
            rawPort = 8080;
        }
        this.port = rawPort;

        String rawPath = cfg.getString("path", "/ws");
        if (rawPath == null || rawPath.trim().isEmpty()) {
            rawPath = "/ws";
        }
        rawPath = rawPath.trim();
        if (!rawPath.startsWith("/")) {
            rawPath = "/" + rawPath;
        }
        this.path = rawPath;

        String rawUuid = cfg.getString("uuid", "");
        UUID parsedUuid = null;
        if (rawUuid != null && !rawUuid.trim().isEmpty()) {
            try {
                parsedUuid = UUID.fromString(rawUuid.trim());
            } catch (IllegalArgumentException e) {
                plugin.getLogger().warning("Invalid UUID in config.yml. Generating a new UUID v4.");
            }
        }
        if (parsedUuid == null) {
            parsedUuid = UUID.randomUUID();
            cfg.set("uuid", parsedUuid.toString());
            dirty = true;
            plugin.getLogger().info("Generated new VLESS UUID: " + parsedUuid.toString());
        }
        this.uuid = parsedUuid;
        this.uuidBytes = toBytes(parsedUuid);

        String rawHost = cfg.getString("host", "auto");
        if (rawHost == null || rawHost.trim().isEmpty()) {
            rawHost = "auto";
        }
        this.configuredHost = rawHost.trim();

        String rawAddress = cfg.getString("address", "");
        this.address = rawAddress == null ? "" : rawAddress.trim();

        this.webPanelEnabled = cfg.getBoolean("web-panel", true);
        this.tryCloudflareEnabled = cfg.getBoolean("trycloudflare", true);

        // Bore.pub raw TCP tunnel settings
        this.boreEnabled = cfg.getBoolean("bore.enabled", true);
        String rawBoreServer = cfg.getString("bore.server", "bore.pub");
        this.boreServer = (rawBoreServer == null || rawBoreServer.trim().isEmpty()) ? "bore.pub" : rawBoreServer.trim();
        int rawBorePort = cfg.getInt("bore.port", 0);
        this.boreRequestedPort = (rawBorePort >= 0 && rawBorePort <= 65535) ? rawBorePort : 0;

        String rawProxyIp = cfg.getString("proxyip", "ProxyIP.CMLiussss.net:443");
        this.proxyIp = rawProxyIp == null ? "" : rawProxyIp.trim();

        String rawProxyMode = cfg.getString("proxyip-mode", "fallback");
        if (rawProxyMode == null) {
            rawProxyMode = "fallback";
        }
        rawProxyMode = rawProxyMode.trim().toLowerCase(Locale.ROOT);
        if (!"fallback".equals(rawProxyMode) && !"always".equals(rawProxyMode)) {
            plugin.getLogger().warning("Invalid proxyip-mode '" + rawProxyMode + "' in config.yml. Defaulting to 'fallback'.");
            rawProxyMode = "fallback";
        }
        this.proxyIpMode = rawProxyMode;

        List<String> loadedPresets = cfg.getStringList("proxyip-presets");
        if (loadedPresets == null || loadedPresets.isEmpty()) {
            this.proxyIpPresets = new ArrayList<String>(DEFAULT_CMLIUSSSS_PROXIES);
        } else {
            List<String> cleaned = new ArrayList<String>();
            for (String item : loadedPresets) {
                if (item != null && !item.trim().isEmpty()) {
                    cleaned.add(item.trim());
                }
            }
            this.proxyIpPresets = cleaned.isEmpty() ? new ArrayList<String>(DEFAULT_CMLIUSSSS_PROXIES) : cleaned;
        }

        this.tls = cfg.getBoolean("tls", false);

        String rawRemark = cfg.getString("remark", "AetherTunnel");
        this.remark = (rawRemark == null || rawRemark.trim().isEmpty()) ? "AetherTunnel" : rawRemark.trim();

        // Telegram SOCKS5 Proxy settings
        this.telegramProxyEnabled = cfg.getBoolean("telegram-proxy.enabled", true);
        String rawTgUser = cfg.getString("telegram-proxy.username", "aether");
        this.telegramUser = (rawTgUser == null || rawTgUser.trim().isEmpty()) ? "aether" : rawTgUser.trim();
        String rawTgPass = cfg.getString("telegram-proxy.password", "");
        if (rawTgPass == null || rawTgPass.trim().isEmpty()) {
            rawTgPass = generateRandomPassword(14);
            cfg.set("telegram-proxy.enabled", this.telegramProxyEnabled);
            cfg.set("telegram-proxy.username", this.telegramUser);
            cfg.set("telegram-proxy.password", rawTgPass);
            dirty = true;
            plugin.getLogger().info("Generated Telegram Proxy credentials: user=" + this.telegramUser);
        }
        this.telegramPass = rawTgPass.trim();

        if (dirty) {
            plugin.saveConfig();
        }

        if ("auto".equalsIgnoreCase(this.configuredHost)) {
            detectPublicIpAsync();
        } else {
            this.detectedHost = this.configuredHost;
        }
    }

    public synchronized void saveProxyIp(String newProxyIp, String newMode) {
        String normalized = newProxyIp == null ? "" : newProxyIp.trim();
        this.proxyIp = normalized;
        plugin.getConfig().set("proxyip", normalized);
        if (newMode != null) {
            String m = newMode.trim().toLowerCase(Locale.ROOT);
            if ("fallback".equals(m) || "always".equals(m)) {
                this.proxyIpMode = m;
                plugin.getConfig().set("proxyip-mode", m);
            }
        }
        plugin.saveConfig();
    }

    public void saveProxyIp(String newProxyIp) {
        saveProxyIp(newProxyIp, null);
    }

    public synchronized void saveTelegramProxy(boolean enabled, String user, String pass) {
        this.telegramProxyEnabled = enabled;
        if (user != null && !user.trim().isEmpty()) {
            this.telegramUser = user.trim();
        }
        if (pass != null && !pass.trim().isEmpty()) {
            this.telegramPass = pass.trim();
        }
        plugin.getConfig().set("telegram-proxy.enabled", this.telegramProxyEnabled);
        plugin.getConfig().set("telegram-proxy.username", this.telegramUser);
        plugin.getConfig().set("telegram-proxy.password", this.telegramPass);
        plugin.saveConfig();
    }

    private static String generateRandomPassword(int length) {
        SecureRandom rng = new SecureRandom();
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(PASS_ALPHABET.charAt(rng.nextInt(PASS_ALPHABET.length())));
        }
        return sb.toString();
    }

    private void detectPublicIpAsync() {
        Bukkit.getScheduler().runTaskAsynchronously(plugin, new Runnable() {
            @Override
            public void run() {
                String ip = fetchIp(PRIMARY_IP_SERVICE);
                if (ip == null) {
                    ip = fetchIp(FALLBACK_IP_SERVICE);
                }
                if (ip != null && !ip.isEmpty()) {
                    detectedHost = ip;
                    plugin.getLogger().info("Detected public IPv4 address: " + ip);
                } else {
                    String bukkitIp = Bukkit.getIp();
                    if (bukkitIp != null && !bukkitIp.trim().isEmpty() && !"0.0.0.0".equals(bukkitIp.trim())) {
                        detectedHost = bukkitIp.trim();
                    } else {
                        detectedHost = "127.0.0.1";
                    }
                    plugin.getLogger().warning("Could not detect public IP automatically. Using fallback host: " + detectedHost);
                }
            }
        });
    }

    private String fetchIp(String endpoint) {
        HttpURLConnection conn = null;
        BufferedReader reader = null;
        try {
            URL url = new URL(endpoint);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.setRequestProperty("User-Agent", "AetherTunnel/1.0");
            int status = conn.getResponseCode();
            if (status == HttpURLConnection.HTTP_OK) {
                reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                String line = reader.readLine();
                if (line != null) {
                    String trimmed = line.trim();
                    if (isValidIpOrHost(trimmed)) {
                        return trimmed;
                    }
                }
            }
        } catch (IOException ignored) {
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (IOException ignored) {
                }
            }
            if (conn != null) {
                conn.disconnect();
            }
        }
        return null;
    }

    private boolean isValidIpOrHost(String value) {
        if (value == null || value.isEmpty() || value.length() > 64) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == '.' || c == ':' || c == '-')) {
                return false;
            }
        }
        return true;
    }

    public String buildVlessUri(int activePort) {
        String host = getEffectiveHost();
        String serverAddr = (address != null && !address.isEmpty()) ? address : host;
        int publicPort = tls ? 443 : (activePort > 0 ? activePort : Bukkit.getPort());
        return buildCustomVlessUri(serverAddr, host, publicPort, tls, proxyIp, remark);
    }

    public String buildTunnelVlessUri(String tunnelHost) {
        if (tunnelHost == null || tunnelHost.trim().isEmpty()) {
            return "";
        }
        String cleanHost = tunnelHost.trim();
        String serverAddr = (address != null && !address.isEmpty()) ? address : cleanHost;
        return buildCustomVlessUri(serverAddr, cleanHost, 443, true, proxyIp, remark + "-CF");
    }

    public String buildBoreDomainVlessUri(String boreHost, int borePort) {
        if (boreHost == null || boreHost.trim().isEmpty() || borePort <= 0) {
            return "";
        }
        String cleanHost = boreHost.trim();
        return buildCustomVlessUri(cleanHost, cleanHost, borePort, false, proxyIp, remark + "-Bore-Domain");
    }

    public String buildBoreIpv4VlessUri(String boreIpv4, int borePort) {
        if (boreIpv4 == null || boreIpv4.trim().isEmpty() || borePort <= 0) {
            return "";
        }
        String cleanIp = boreIpv4.trim();
        return buildCustomVlessUri(cleanIp, cleanIp, borePort, false, proxyIp, remark + "-Bore-IPv4");
    }

    public String buildCustomVlessUri(String serverAddr, String hostHeader, int publicPort, boolean useTls, String proxyParam, String nodeRemark) {
        String authorityAddr = (serverAddr.contains(":") && !serverAddr.startsWith("[")) ? ("[" + serverAddr + "]") : serverAddr;
        String security = useTls ? "tls" : "none";
        String effectivePath = (proxyParam != null && !proxyParam.isEmpty())
                ? (path + "?proxyip=" + proxyParam)
                : path;
        String encodedPath = urlEncode(effectivePath);
        String encodedRemark = urlEncode(nodeRemark);

        StringBuilder sb = new StringBuilder();
        sb.append("vless://").append(uuid.toString())
                .append("@").append(authorityAddr).append(":").append(publicPort)
                .append("?encryption=none")
                .append("&security=").append(security)
                .append("&type=ws")
                .append("&host=").append(hostHeader);
        if (useTls) {
            sb.append("&sni=").append(hostHeader);
        }
        sb.append("&path=").append(encodedPath)
                .append("#").append(encodedRemark);
        return sb.toString();
    }

    public String buildTelegramSocksLink(int activePort) {
        return buildCustomTelegramSocksLink(getEffectiveHost(), activePort > 0 ? activePort : Bukkit.getPort());
    }

    public String buildTelegramHttpsLink(int activePort) {
        return buildCustomTelegramHttpsLink(getEffectiveHost(), activePort > 0 ? activePort : Bukkit.getPort());
    }

    public String buildCustomTelegramSocksLink(String host, int port) {
        if (host == null || host.trim().isEmpty() || port <= 0) {
            return "";
        }
        return "tg://socks?server=" + urlEncode(host.trim())
                + "&port=" + port
                + "&user=" + urlEncode(telegramUser)
                + "&pass=" + urlEncode(telegramPass);
    }

    public String buildCustomTelegramHttpsLink(String host, int port) {
        if (host == null || host.trim().isEmpty() || port <= 0) {
            return "";
        }
        return "https://t.me/socks?server=" + urlEncode(host.trim())
                + "&port=" + port
                + "&user=" + urlEncode(telegramUser)
                + "&pass=" + urlEncode(telegramPass);
    }

    public File writeLatestFile(String fileName, String content) throws IOException {
        File dataFolder = plugin.getDataFolder();
        if (!dataFolder.exists() && !dataFolder.mkdirs()) {
            throw new IOException("Could not create plugin data directory: " + dataFolder.getAbsolutePath());
        }
        File outFile = new File(dataFolder, fileName);
        Files.write(outFile.toPath(), (content + System.lineSeparator()).getBytes(StandardCharsets.UTF_8));
        return outFile;
    }

    public File writeLatestConfigFile(String uri) throws IOException {
        return writeLatestFile("latest-config.txt", uri);
    }

    private static String urlEncode(String input) {
        try {
            return URLEncoder.encode(input, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            return input;
        }
    }

    private static byte[] toBytes(UUID uuid) {
        ByteBuffer bb = ByteBuffer.allocate(16);
        bb.putLong(uuid.getMostSignificantBits());
        bb.putLong(uuid.getLeastSignificantBits());
        return bb.array();
    }

    public String getMode() {
        return mode;
    }

    public int getPort() {
        return port;
    }

    public String getPath() {
        return path;
    }

    public UUID getUuid() {
        return uuid;
    }

    public byte[] getUuidBytes() {
        return uuidBytes.clone();
    }

    public String getEffectiveHost() {
        return "auto".equalsIgnoreCase(configuredHost) ? detectedHost : configuredHost;
    }

    public String getAddress() {
        return address;
    }

    public boolean isWebPanelEnabled() {
        return webPanelEnabled;
    }

    public boolean isTryCloudflareEnabled() {
        return tryCloudflareEnabled;
    }

    public boolean isBoreEnabled() {
        return boreEnabled;
    }

    public String getBoreServer() {
        return boreServer;
    }

    public int getBoreRequestedPort() {
        return boreRequestedPort;
    }

    public String getProxyIp() {
        return proxyIp;
    }

    public String getProxyIpMode() {
        return proxyIpMode;
    }

    public boolean isProxyIpAlways() {
        return "always".equalsIgnoreCase(proxyIpMode);
    }

    public List<String> getProxyIpPresets() {
        return Collections.unmodifiableList(proxyIpPresets);
    }

    public boolean isTls() {
        return tls;
    }

    public String getRemark() {
        return remark;
    }

    public boolean isTelegramProxyEnabled() {
        return telegramProxyEnabled;
    }

    public String getTelegramUser() {
        return telegramUser;
    }

    public String getTelegramPass() {
        return telegramPass;
    }
}
