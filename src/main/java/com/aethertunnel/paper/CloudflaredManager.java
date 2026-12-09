package com.aethertunnel.paper;

import org.bukkit.Bukkit;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class CloudflaredManager {

    private static final Pattern TUNNEL_URL_PATTERN = Pattern.compile("https://[a-zA-Z0-9-]+\\.trycloudflare\\.com");
    private static final String DOWNLOAD_BASE = "https://github.com/cloudflare/cloudflared/releases/latest/download/";

    private final AetherTunnelPlugin plugin;

    private volatile Process process;
    private volatile Thread runnerThread;
    private volatile String tunnelUrl = "";
    private volatile String tunnelHost = "";
    private volatile String statusMessage = "Idle";
    private volatile boolean stopping = false;

    public CloudflaredManager(AetherTunnelPlugin plugin) {
        this.plugin = plugin;
    }

    public synchronized void startAsync(final int localPort) {
        stop();
        stopping = false;
        statusMessage = "Starting cloudflared...";

        Thread launcher = new Thread(new Runnable() {
            @Override
            public void run() {
                runTunnelLoop(localPort);
            }
        }, "AetherTunnel-Cloudflared");
        launcher.setDaemon(true);
        this.runnerThread = launcher;
        launcher.start();
    }

    public synchronized void stop() {
        stopping = true;
        Process proc = this.process;
        this.process = null;
        if (proc != null) {
            try {
                proc.destroy();
                if (proc.isAlive()) {
                    proc.destroyForcibly();
                }
            } catch (Exception ignored) {
            }
        }
        Thread t = this.runnerThread;
        this.runnerThread = null;
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
        }
        this.tunnelUrl = "";
        this.tunnelHost = "";
        this.statusMessage = "Stopped";
    }

    private void runTunnelLoop(int localPort) {
        String binaryPath = resolveOrDownloadBinary();
        if (stopping) {
            return;
        }
        if (binaryPath == null) {
            statusMessage = "Failed to locate or download cloudflared binary";
            plugin.getLogger().warning("[TryCloudflare] " + statusMessage);
            return;
        }

        long backoffMs = 5000L;

        while (!stopping) {
            long startTime = System.currentTimeMillis();
            this.tunnelUrl = "";
            this.tunnelHost = "";
            this.statusMessage = "Connecting to TryCloudflare (HTTP/2)...";

            Process started = null;
            try {
                // Force --protocol http2 (TCP/443) to avoid UDP/QUIC drops on Pterodactyl/shared hosts
                ProcessBuilder pb = new ProcessBuilder(
                        binaryPath,
                        "tunnel",
                        "--no-autoupdate",
                        "--protocol", "http2",
                        "--url", "http://" + resolveLocalBindHost() + ":" + localPort
                );
                pb.redirectErrorStream(true);
                started = pb.start();

                synchronized (this) {
                    if (stopping) {
                        started.destroyForcibly();
                        return;
                    }
                    this.process = started;
                }

                BufferedReader reader = new BufferedReader(new InputStreamReader(started.getInputStream(), StandardCharsets.UTF_8));
                String line;
                String lastError = "";
                while (!stopping && (line = reader.readLine()) != null) {
                    Matcher matcher = TUNNEL_URL_PATTERN.matcher(line);
                    if (matcher.find() && tunnelUrl.isEmpty()) {
                        String foundUrl = matcher.group();
                        this.tunnelUrl = foundUrl;
                        this.tunnelHost = foundUrl.replace("https://", "");
                        this.statusMessage = "Connected";
                        String key = plugin.getConfigManager().getUuid().toString();
                        String panelLink = foundUrl + "/?key=" + key;
                        plugin.getLogger().info("[TryCloudflare] Web Panel Ready: " + panelLink);
                        try {
                            plugin.getConfigManager().writeLatestFile("latest-web.txt", panelLink);
                        } catch (IOException ignored) {
                        }
                    } else if (line.contains("ERR ") || line.contains("failed") || line.contains("error")) {
                        lastError = line;
                    }
                }
                reader.close();
                started.waitFor();

                if (stopping) {
                    return;
                }

                long uptime = System.currentTimeMillis() - startTime;
                if (uptime > 30000L) {
                    backoffMs = 5000L;
                }

                this.tunnelUrl = "";
                this.tunnelHost = "";
                this.statusMessage = "Reconnecting in " + (backoffMs / 1000L) + "s...";
                if (!lastError.isEmpty()) {
                    plugin.getLogger().warning("[TryCloudflare] Tunnel disconnected (" + lastError + "). Reconnecting in " + (backoffMs / 1000L) + "s...");
                } else {
                    plugin.getLogger().warning("[TryCloudflare] Tunnel exited. Reconnecting in " + (backoffMs / 1000L) + "s...");
                }
            } catch (InterruptedException ie) {
                if (stopping) {
                    return;
                }
            } catch (Exception e) {
                if (stopping) {
                    return;
                }
                this.statusMessage = "Error: " + e.getMessage() + " (retrying...)";
                plugin.getLogger().warning("[TryCloudflare] Tunnel error: " + e.getMessage());
            } finally {
                if (started != null) {
                    try {
                        started.destroyForcibly();
                    } catch (Exception ignored) {
                    }
                }
            }

            try {
                Thread.sleep(backoffMs);
            } catch (InterruptedException ie) {
                if (stopping) {
                    return;
                }
            }
            backoffMs = Math.min(backoffMs * 2L, 30000L);
        }
    }

    private String resolveOrDownloadBinary() {
        if (isCommandAvailable("cloudflared")) {
            return "cloudflared";
        }

        String assetName = detectAssetName();
        if (assetName == null) {
            plugin.getLogger().warning("[TryCloudflare] Unsupported OS/Arch: "
                    + System.getProperty("os.name") + " / " + System.getProperty("os.arch"));
            return null;
        }

        boolean isWindows = assetName.endsWith(".exe");
        File dataFolder = plugin.getDataFolder();
        if (!dataFolder.exists() && !dataFolder.mkdirs()) {
            return null;
        }

        File localBin = new File(dataFolder, isWindows ? "cloudflared.exe" : "cloudflared");
        if (localBin.exists() && localBin.length() > 1024 * 1024) {
            localBin.setExecutable(true, false);
            return localBin.getAbsolutePath();
        }

        String downloadUrl = DOWNLOAD_BASE + assetName;
        statusMessage = "Downloading cloudflared (" + assetName + ")...";
        plugin.getLogger().info("[TryCloudflare] Downloading " + downloadUrl);

        File tempFile = new File(dataFolder, localBin.getName() + ".tmp");
        try {
            downloadWithRedirects(downloadUrl, tempFile, 6);
            if (localBin.exists()) {
                localBin.delete();
            }
            if (!tempFile.renameTo(localBin)) {
                return null;
            }
            localBin.setExecutable(true, false);
            plugin.getLogger().info("[TryCloudflare] Downloaded cloudflared successfully.");
            return localBin.getAbsolutePath();
        } catch (IOException e) {
            tempFile.delete();
            plugin.getLogger().warning("[TryCloudflare] Download failed: " + e.getMessage());
            return null;
        }
    }

    private boolean isCommandAvailable(String cmd) {
        try {
            Process p = new ProcessBuilder(cmd, "--version").start();
            int code = p.waitFor();
            return code == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private String detectAssetName() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);

        if (os.contains("win")) {
            return (arch.contains("64")) ? "cloudflared-windows-amd64.exe" : "cloudflared-windows-386.exe";
        }
        if (os.contains("linux")) {
            if (arch.contains("aarch64") || arch.contains("arm64")) {
                return "cloudflared-linux-arm64";
            }
            if (arch.contains("arm")) {
                return "cloudflared-linux-arm";
            }
            if (arch.contains("64")) {
                return "cloudflared-linux-amd64";
            }
            return "cloudflared-linux-386";
        }
        return null;
    }

    private void downloadWithRedirects(String urlStr, File dest, int maxRedirects) throws IOException {
        String current = urlStr;
        for (int i = 0; i < maxRedirects; i++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(60000);
            conn.setRequestProperty("User-Agent", "AetherTunnel/1.0");
            int status = conn.getResponseCode();
            if (status == HttpURLConnection.HTTP_MOVED_TEMP
                    || status == HttpURLConnection.HTTP_MOVED_PERM
                    || status == HttpURLConnection.HTTP_SEE_OTHER
                    || status == 307
                    || status == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.isEmpty()) {
                    throw new IOException("Redirect without Location header");
                }
                current = new URL(new URL(current), location).toString();
                continue;
            }
            if (status != HttpURLConnection.HTTP_OK) {
                conn.disconnect();
                throw new IOException("HTTP " + status + " downloading " + current);
            }
            InputStream in = conn.getInputStream();
            FileOutputStream out = new FileOutputStream(dest);
            try {
                byte[] buffer = new byte[16384];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    if (stopping) {
                        throw new IOException("Download cancelled");
                    }
                    out.write(buffer, 0, read);
                }
            } finally {
                try {
                    out.close();
                } catch (IOException ignored) {
                }
                try {
                    in.close();
                } catch (IOException ignored) {
                }
                conn.disconnect();
            }
            return;
        }
        throw new IOException("Too many redirects downloading cloudflared");
    }

    private String resolveLocalBindHost() {
        String ip = Bukkit.getIp();
        if (ip == null) {
            return "127.0.0.1";
        }
        String trimmed = ip.trim();
        if (trimmed.isEmpty() || "0.0.0.0".equals(trimmed) || "::".equals(trimmed) || "*".equals(trimmed)) {
            return "127.0.0.1";
        }
        return trimmed;
    }

    public String getTunnelUrl() {
        return tunnelUrl;
    }

    public String getTunnelHost() {
        return tunnelHost;
    }

    public String getStatusMessage() {
        return statusMessage;
    }

    public boolean isConnected() {
        return tunnelUrl != null && !tunnelUrl.isEmpty();
    }
}
