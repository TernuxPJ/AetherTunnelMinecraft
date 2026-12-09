package com.vlessws.paper;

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
import java.util.Locale;
import java.util.UUID;

public class ConfigManager {

    private static final String PRIMARY_IP_SERVICE = "https://api.ipify.org";
    private static final String FALLBACK_IP_SERVICE = "https://ifconfig.me/ip";

    private final VlessWsPlugin plugin;

    private volatile String mode = "same-port";
    private volatile int port = 8080;
    private volatile String path = "/ws";
    private volatile UUID uuid;
    private volatile byte[] uuidBytes;
    private volatile String configuredHost = "auto";
    private volatile String detectedHost = "127.0.0.1";
    private volatile boolean tls = false;
    private volatile String remark = "Paper189-WS";

    public ConfigManager(VlessWsPlugin plugin) {
        this.plugin = plugin;
    }

    public void load() {
        plugin.saveDefaultConfig();
        plugin.reloadConfig();

        FileConfiguration cfg = plugin.getConfig();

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
            plugin.saveConfig();
            plugin.getLogger().info("Generated new VLESS UUID: " + parsedUuid.toString());
        }
        this.uuid = parsedUuid;
        this.uuidBytes = toBytes(parsedUuid);

        String rawHost = cfg.getString("host", "auto");
        if (rawHost == null || rawHost.trim().isEmpty()) {
            rawHost = "auto";
        }
        this.configuredHost = rawHost.trim();

        this.tls = cfg.getBoolean("tls", false);

        String rawRemark = cfg.getString("remark", "Paper189-WS");
        this.remark = (rawRemark == null || rawRemark.trim().isEmpty()) ? "Paper189-WS" : rawRemark.trim();

        if ("auto".equalsIgnoreCase(this.configuredHost)) {
            detectPublicIpAsync();
        } else {
            this.detectedHost = this.configuredHost;
        }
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
            conn.setRequestProperty("User-Agent", "VlessWS-Paper/1.0");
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
            // Fall through to secondary service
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
        String authorityHost = (host.contains(":") && !host.startsWith("[")) ? ("[" + host + "]") : host;
        int publicPort = tls ? 443 : (activePort > 0 ? activePort : Bukkit.getPort());
        String security = tls ? "tls" : "none";
        String encodedPath = urlEncode(path);
        String encodedRemark = urlEncode(remark);

        return "vless://" + uuid.toString()
                + "@" + authorityHost + ":" + publicPort
                + "?encryption=none"
                + "&security=" + security
                + "&type=ws"
                + "&host=" + host
                + "&path=" + encodedPath
                + "#" + encodedRemark;
    }

    public File writeLatestConfigFile(String uri) throws IOException {
        File dataFolder = plugin.getDataFolder();
        if (!dataFolder.exists() && !dataFolder.mkdirs()) {
            throw new IOException("Could not create plugin data directory: " + dataFolder.getAbsolutePath());
        }
        File outFile = new File(dataFolder, "latest-config.txt");
        Files.write(outFile.toPath(), (uri + System.lineSeparator()).getBytes(StandardCharsets.UTF_8));
        return outFile;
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

    public boolean isTls() {
        return tls;
    }

    public String getRemark() {
        return remark;
    }
}
