package com.aethertunnel.paper;

import org.bukkit.Bukkit;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public class BoreTunnelManager {

    private static final String BORE_VERSION = "v0.6.0";
    private static final String DOWNLOAD_BASE = "https://github.com/ekzhang/bore/releases/download/" + BORE_VERSION + "/";

    private static final Pattern LISTENING_PATTERN = Pattern.compile("listening\\s+at\\s+([a-zA-Z0-9._-]+):(\\d+)");
    private static final Pattern REMOTE_PORT_PATTERN = Pattern.compile("remote_port\\s*=\\s*(\\d+)");

    private final AetherTunnelPlugin plugin;

    private volatile Process process;
    private volatile Thread runnerThread;
    private volatile String boreHost = "";
    private volatile String boreIpv4 = "";
    private volatile int borePort = -1;
    private volatile String statusMessage = "Idle";
    private volatile boolean stopping = false;

    public BoreTunnelManager(AetherTunnelPlugin plugin) {
        this.plugin = plugin;
    }

    public synchronized void startAsync(final int localPort) {
        stop();
        stopping = false;
        statusMessage = "Starting bore...";

        Thread launcher = new Thread(new Runnable() {
            @Override
            public void run() {
                runTunnelLoop(localPort);
            }
        }, "AetherTunnel-Bore");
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
        this.boreHost = "";
        this.boreIpv4 = "";
        this.borePort = -1;
        this.statusMessage = "Stopped";
    }

    private void runTunnelLoop(int localPort) {
        String binaryPath = resolveOrDownloadBinary();
        if (stopping) {
            return;
        }
        if (binaryPath == null) {
            statusMessage = "Failed to locate or download bore binary";
            plugin.getLogger().warning("[Bore.pub] " + statusMessage);
            return;
        }

        long backoffMs = 5000L;

        while (!stopping) {
            long startTime = System.currentTimeMillis();
            this.boreHost = "";
            this.boreIpv4 = "";
            this.borePort = -1;

            ConfigManager cfg = plugin.getConfigManager();
            String targetServer = cfg.getBoreServer();
            int requestedPort = cfg.getBoreRequestedPort();
            String localHost = resolveLocalBindHost();
            this.statusMessage = "Connecting to " + targetServer + "...";

            Process started = null;
            try {
                List<String> cmd = new ArrayList<String>();
                cmd.add(binaryPath);
                cmd.add("local");
                cmd.add(String.valueOf(localPort));
                cmd.add("--local-host");
                cmd.add(localHost);
                cmd.add("--to");
                cmd.add(targetServer);
                if (requestedPort > 0 && requestedPort <= 65535) {
                    cmd.add("--port");
                    cmd.add(String.valueOf(requestedPort));
                }

                ProcessBuilder pb = new ProcessBuilder(cmd);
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
                    if (this.borePort <= 0) {
                        String parsedHost = null;
                        int parsedPort = -1;

                        Matcher mListen = LISTENING_PATTERN.matcher(line);
                        if (mListen.find()) {
                            parsedHost = mListen.group(1);
                            parsedPort = parsePositivePort(mListen.group(2));
                        } else {
                            Matcher mRemote = REMOTE_PORT_PATTERN.matcher(line);
                            if (mRemote.find()) {
                                parsedHost = targetServer;
                                parsedPort = parsePositivePort(mRemote.group(1));
                            }
                        }

                        if (parsedPort > 0) {
                            String effectiveHost = (parsedHost != null && !parsedHost.isEmpty()) ? parsedHost : targetServer;
                            String resolvedIp = resolveIpv4(effectiveHost);
                            this.boreHost = effectiveHost;
                            this.boreIpv4 = resolvedIp;
                            this.borePort = parsedPort;
                            this.statusMessage = "Connected";

                            String key = cfg.getUuid().toString();
                            String domainPanel = "http://" + effectiveHost + ":" + parsedPort + "/?key=" + key;
                            plugin.getLogger().info("[Bore.pub] Tunnel Ready (Domain): " + effectiveHost + ":" + parsedPort);
                            plugin.getLogger().info("[Bore.pub] Web Panel (Domain):    " + domainPanel);
                            if (!resolvedIp.isEmpty()) {
                                String ipv4Panel = "http://" + resolvedIp + ":" + parsedPort + "/?key=" + key;
                                plugin.getLogger().info("[Bore.pub] Tunnel Ready (IPv4):   " + resolvedIp + ":" + parsedPort);
                                plugin.getLogger().info("[Bore.pub] Web Panel (IPv4):      " + ipv4Panel);
                            }
                        }
                    }

                    String lower = line.toLowerCase(Locale.ROOT);
                    if (lower.contains("error") || lower.contains("failed") || lower.contains("refused")) {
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

                this.boreHost = "";
                this.boreIpv4 = "";
                this.borePort = -1;
                this.statusMessage = "Reconnecting in " + (backoffMs / 1000L) + "s...";
                if (!lastError.isEmpty()) {
                    plugin.getLogger().warning("[Bore.pub] Tunnel disconnected (" + lastError + "). Reconnecting in " + (backoffMs / 1000L) + "s...");
                } else {
                    plugin.getLogger().warning("[Bore.pub] Tunnel exited. Reconnecting in " + (backoffMs / 1000L) + "s...");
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
                plugin.getLogger().warning("[Bore.pub] Tunnel error: " + e.getMessage());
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

    private static int parsePositivePort(String raw) {
        try {
            int p = Integer.parseInt(raw.trim());
            return (p > 0 && p <= 65535) ? p : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private String resolveIpv4(String host) {
        if (host == null || host.trim().isEmpty()) {
            return "";
        }
        try {
            InetAddress[] addresses = InetAddress.getAllByName(host.trim());
            for (InetAddress addr : addresses) {
                if (addr instanceof Inet4Address) {
                    return addr.getHostAddress();
                }
            }
            if (addresses.length > 0) {
                return addresses[0].getHostAddress();
            }
        } catch (Exception e) {
            plugin.getLogger().warning("[Bore.pub] Could not resolve IPv4 for " + host + ": " + e.getMessage());
        }
        return "";
    }

    private String resolveOrDownloadBinary() {
        if (isCommandAvailable("bore")) {
            return "bore";
        }

        String assetName = detectAssetName();
        if (assetName == null) {
            plugin.getLogger().warning("[Bore.pub] Unsupported OS/Arch: "
                    + System.getProperty("os.name") + " / " + System.getProperty("os.arch"));
            return null;
        }

        boolean isWindows = assetName.endsWith(".zip");
        File dataFolder = plugin.getDataFolder();
        if (!dataFolder.exists() && !dataFolder.mkdirs()) {
            return null;
        }

        File localBin = new File(dataFolder, isWindows ? "bore.exe" : "bore");
        if (localBin.exists() && localBin.length() > 100 * 1024) {
            localBin.setExecutable(true, false);
            return localBin.getAbsolutePath();
        }

        String downloadUrl = DOWNLOAD_BASE + assetName;
        statusMessage = "Downloading bore (" + assetName + ")...";
        plugin.getLogger().info("[Bore.pub] Downloading " + downloadUrl);

        File archiveFile = new File(dataFolder, assetName + ".tmp");
        File extractedTmp = new File(dataFolder, localBin.getName() + ".extract.tmp");
        try {
            downloadWithRedirects(downloadUrl, archiveFile, 6);
            boolean extracted = isWindows
                    ? extractFromZip(archiveFile, extractedTmp)
                    : extractFromTarGz(archiveFile, extractedTmp);
            if (!extracted || !extractedTmp.exists() || extractedTmp.length() < 50 * 1024) {
                plugin.getLogger().warning("[Bore.pub] Failed to extract bore binary from " + assetName);
                return null;
            }
            if (localBin.exists()) {
                localBin.delete();
            }
            if (!extractedTmp.renameTo(localBin)) {
                return null;
            }
            localBin.setExecutable(true, false);
            plugin.getLogger().info("[Bore.pub] Downloaded and extracted bore " + BORE_VERSION + " successfully.");
            return localBin.getAbsolutePath();
        } catch (IOException e) {
            plugin.getLogger().warning("[Bore.pub] Download/extract failed: " + e.getMessage());
            return null;
        } finally {
            if (archiveFile.exists()) {
                archiveFile.delete();
            }
            if (extractedTmp.exists()) {
                extractedTmp.delete();
            }
        }
    }

    private boolean extractFromZip(File zipFile, File destBin) throws IOException {
        ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zipFile)));
        try {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName().toLowerCase(Locale.ROOT);
                if (name.equals("bore.exe") || name.endsWith("/bore.exe") || name.equals("bore") || name.endsWith("/bore")) {
                    FileOutputStream out = new FileOutputStream(destBin);
                    try {
                        byte[] buf = new byte[16384];
                        int read;
                        while ((read = zis.read(buf)) != -1) {
                            out.write(buf, 0, read);
                        }
                    } finally {
                        out.close();
                    }
                    return true;
                }
            }
        } finally {
            zis.close();
        }
        return false;
    }

    private boolean extractFromTarGz(File tarGzFile, File destBin) throws IOException {
        GZIPInputStream gis = new GZIPInputStream(new BufferedInputStream(new FileInputStream(tarGzFile)));
        try {
            byte[] header = new byte[512];
            while (true) {
                int read = readFully(gis, header, 0, 512);
                if (read < 512 || isAllZero(header)) {
                    break;
                }
                String name = extractNullTerminatedString(header, 0, 100);
                long size = parseOctal(header, 124, 12);
                byte typeFlag = header[156];
                boolean isRegularFile = (typeFlag == 0 || typeFlag == '0');
                String lower = name.toLowerCase(Locale.ROOT);
                boolean isBoreBin = isRegularFile && (lower.equals("bore") || lower.equals("./bore") || lower.endsWith("/bore"));

                if (isBoreBin && size > 0) {
                    FileOutputStream out = new FileOutputStream(destBin);
                    try {
                        byte[] buf = new byte[16384];
                        long remaining = size;
                        while (remaining > 0) {
                            int toRead = (int) Math.min(buf.length, remaining);
                            int n = gis.read(buf, 0, toRead);
                            if (n == -1) {
                                throw new IOException("Unexpected EOF inside tar archive");
                            }
                            out.write(buf, 0, n);
                            remaining -= n;
                        }
                    } finally {
                        out.close();
                    }
                    return true;
                } else {
                    long paddedSize = ((size + 511L) / 512L) * 512L;
                    skipFully(gis, paddedSize);
                }
            }
        } finally {
            gis.close();
        }
        return false;
    }

    private static int readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int n = in.read(buf, off + total, len - total);
            if (n == -1) {
                return total;
            }
            total += n;
        }
        return total;
    }

    private static void skipFully(InputStream in, long bytes) throws IOException {
        byte[] discard = new byte[4096];
        long remaining = bytes;
        while (remaining > 0) {
            int n = in.read(discard, 0, (int) Math.min(discard.length, remaining));
            if (n == -1) {
                break;
            }
            remaining -= n;
        }
    }

    private static boolean isAllZero(byte[] block) {
        for (byte b : block) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    private static String extractNullTerminatedString(byte[] buf, int off, int len) {
        int end = off;
        int limit = off + len;
        while (end < limit && buf[end] != 0) {
            end++;
        }
        return new String(buf, off, end - off, StandardCharsets.UTF_8).trim();
    }

    private static long parseOctal(byte[] buf, int off, int len) {
        long result = 0L;
        int end = off + len;
        for (int i = off; i < end; i++) {
            byte b = buf[i];
            if (b == 0 || b == ' ') {
                if (result > 0) {
                    break;
                }
                continue;
            }
            if (b >= '0' && b <= '7') {
                result = (result << 3) + (b - '0');
            }
        }
        return result;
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
            return arch.contains("64")
                    ? "bore-" + BORE_VERSION + "-x86_64-pc-windows-msvc.zip"
                    : "bore-" + BORE_VERSION + "-i686-pc-windows-msvc.zip";
        }
        if (os.contains("mac") || os.contains("darwin")) {
            if (arch.contains("aarch64") || arch.contains("arm64")) {
                return "bore-" + BORE_VERSION + "-aarch64-apple-darwin.tar.gz";
            }
            return "bore-" + BORE_VERSION + "-x86_64-apple-darwin.tar.gz";
        }
        if (os.contains("linux")) {
            if (arch.contains("aarch64") || arch.contains("arm64")) {
                return "bore-" + BORE_VERSION + "-aarch64-unknown-linux-musl.tar.gz";
            }
            if (arch.contains("armv7")) {
                return "bore-" + BORE_VERSION + "-armv7-unknown-linux-musleabihf.tar.gz";
            }
            if (arch.contains("arm")) {
                return "bore-" + BORE_VERSION + "-arm-unknown-linux-musleabi.tar.gz";
            }
            if (arch.contains("64")) {
                return "bore-" + BORE_VERSION + "-x86_64-unknown-linux-musl.tar.gz";
            }
            return "bore-" + BORE_VERSION + "-i686-unknown-linux-musl.tar.gz";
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
        throw new IOException("Too many redirects downloading bore");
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

    public boolean isConnected() {
        return borePort > 0 && boreHost != null && !boreHost.isEmpty();
    }

    public String getBoreHost() {
        return boreHost;
    }

    public String getBoreIpv4() {
        return boreIpv4;
    }

    public int getBorePort() {
        return borePort;
    }

    public String getDomainAddress() {
        return isConnected() ? (boreHost + ":" + borePort) : "";
    }

    public String getIpv4Address() {
        return (isConnected() && boreIpv4 != null && !boreIpv4.isEmpty()) ? (boreIpv4 + ":" + borePort) : "";
    }

    public String getDomainUrl() {
        return isConnected() ? ("http://" + boreHost + ":" + borePort) : "";
    }

    public String getIpv4Url() {
        return (isConnected() && boreIpv4 != null && !boreIpv4.isEmpty()) ? ("http://" + boreIpv4 + ":" + borePort) : "";
    }

    public String getStatusMessage() {
        return statusMessage;
    }
}
