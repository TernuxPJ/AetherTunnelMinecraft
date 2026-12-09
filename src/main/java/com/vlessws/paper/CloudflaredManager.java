package com.vlessws.paper;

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

    private static final Pattern TUNNEL_URL_PATTERN = Pattern.compile("https://[a-zA-Z0-9-]+\.trycloudflare\.com");
    private static final String DOWNLOAD_BASE = "https://github.com/cloudflare/cloudflared/releases/latest/download/";

    private final VlessWsPlugin plugin;

    private volatile Process process;
    private volatile String tunnelUrl = "";
    private volatile String tunnelHost = "";
    private volatile String statusMessage = "Idle";
    private volatile boolean stopping = false;

    public CloudflaredManager(VlessWsPlugin plugin) {
        this.plugin = plugin;
    }

    public void startAsync(final int localPort) {
        stop();
        stopping = false;
        statusMessage = "Starting cloudflared...";

        Thread launcher = new Thread(new Runnable() {
            @Override
            public void run() {
                runTunnel(localPort);
            }
        }, "VlessWS-Cloudflared");
        launcher.setDaemon(true);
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
        this.tunnelUrl = "";
        this.tunnelHost = "";
        this.statusMessage = "Stopped";
    }

    private void runTunnel(int localPort) {
        try {
            String binaryPath = resolveOrDownloadBinary();
            if (stopping) {
                return;
            }
            if (binaryPath == null) {
                statusMessage = "Failed to locate or download cloudflared binary";
                plugin.getLogger().warning("[TryCloudflare] " + statusMessage);
                return;
            }

            statusMessage = "Connecting to TryCloudflare...";
            ProcessBuilder pb = new ProcessBuilder(
                    binaryPath,
                    "tunnel",
                    "--no-autoupdate",
                    "--url",
                    "http://127.0.0.1:" + localPort
            );
            pb.redirectErrorStream(true);

            Process started = pb.start();
            synchronized (this) {
                if (stopping) {
                    started.destroyForcibly();
                    return;
                }
                this.process = started;
            }

            BufferedReader reader = new BufferedReader(new InputStreamReader(started.getInputStream(), StandardCharsets.UTF_8));
            String line;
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
                }
            }
            reader.close();
            if (!stopping) {
                statusMessage = "Tunnel exited";
            }
        } catch (Exception e) {
            if (!stopping) {
                statusMessage = "Error: " + e.getMessage();
                plugin.getLogger().warning("[TryCloudflare] Tunnel error: " + e.getMessage());
            }
        }
    }

    private String resolveOrDownloadBinary() {
        // 1. Check if cloudflared is already available on system PATH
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
            conn.setRequestProperty("User-Agent", "VlessWS-Paper/1.0");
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
