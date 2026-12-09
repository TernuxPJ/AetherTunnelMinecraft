package com.aethertunnel.paper;

import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.util.concurrent.GlobalEventExecutor;
import org.bukkit.Bukkit;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;

public class AetherTunnelPlugin extends JavaPlugin {

    private ConfigManager configManager;
    private NettyInjector nettyInjector;
    private StandaloneWsServer standaloneWsServer;
    private CloudflaredManager cloudflaredManager;
    private BoreTunnelManager boreTunnelManager;
    private ChannelGroup activeChannels;

    private volatile String activeMode = "none";
    private volatile int activePort = -1;

    @Override
    public void onEnable() {
        this.activeChannels = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
        this.configManager = new ConfigManager(this);
        this.configManager.load();
        this.cloudflaredManager = new CloudflaredManager(this);
        this.boreTunnelManager = new BoreTunnelManager(this);

        PluginCommand configCmd = getCommand("config");
        if (configCmd != null) {
            ConfigCommand executor = new ConfigCommand(this);
            configCmd.setExecutor(executor);
            configCmd.setTabCompleter(executor);
        } else {
            getLogger().warning("Command /config could not be registered. Check plugin.yml.");
        }

        PluginCommand webCmd = getCommand("web");
        if (webCmd != null) {
            WebCommand webExecutor = new WebCommand(this);
            webCmd.setExecutor(webExecutor);
            webCmd.setTabCompleter(webExecutor);
        } else {
            getLogger().warning("Command /web could not be registered. Check plugin.yml.");
        }

        startNetworking();
    }

    @Override
    public void onDisable() {
        stopNetworking();
        getLogger().info("AetherTunnel disabled cleanly.");
    }

    public synchronized void reloadNetworking() {
        stopNetworking();
        this.activeChannels = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
        this.configManager.load();
        startNetworking();
    }

    public synchronized void restartTunnel() {
        if (cloudflaredManager != null) {
            cloudflaredManager.stop();
            if (configManager.isTryCloudflareEnabled() && activePort > 0) {
                cloudflaredManager.startAsync(activePort);
            }
        }
    }

    public synchronized void restartBoreTunnel() {
        if (boreTunnelManager != null) {
            boreTunnelManager.stop();
            if (configManager.isBoreEnabled() && activePort > 0) {
                boreTunnelManager.startAsync(activePort);
            }
        }
    }

    private synchronized void startNetworking() {
        String configuredMode = configManager.getMode();
        int configuredPort = configManager.getPort();
        int mcPort = Bukkit.getPort();
        String wsPath = configManager.getPath();

        if ("separate-port".equals(configuredMode)) {
            if (startSeparatePort(configuredPort)) {
                this.activeMode = "separate-port";
                this.activePort = configuredPort;
                getLogger().info("Started in separate-port mode on port " + activePort + " (path: " + wsPath + ").");
            } else {
                this.activeMode = "failed";
                this.activePort = -1;
                getLogger().severe("Failed to start separate-port mode on port " + configuredPort + ".");
            }
        } else if ("auto".equals(configuredMode)) {
            boolean triedSeparate = false;
            if (configuredPort > 0 && configuredPort <= 65535 && configuredPort != mcPort) {
                triedSeparate = true;
                if (startSeparatePort(configuredPort)) {
                    this.activeMode = "separate-port";
                    this.activePort = configuredPort;
                    getLogger().info("Auto mode bound separate-port listener on port " + activePort + " (path: " + wsPath + ").");
                    startTunnelsIfEnabled();
                    return;
                }
                getLogger().warning("Auto mode could not bind port " + configuredPort + ". Falling back to same-port mode.");
            }

            if (startSamePort()) {
                this.activeMode = "same-port";
                this.activePort = mcPort;
                if (!triedSeparate) {
                    getLogger().info("Auto mode selected same-port on Minecraft port " + activePort + " (path: " + wsPath + ").");
                } else {
                    getLogger().info("Fallback active: same-port mode on Minecraft port " + activePort + " (path: " + wsPath + ").");
                }
            } else {
                this.activeMode = "failed";
                this.activePort = -1;
                getLogger().severe("Auto mode failed to initialize both separate-port and same-port listeners.");
            }
        } else {
            if (startSamePort()) {
                this.activeMode = "same-port";
                this.activePort = mcPort;
                getLogger().info("Started in same-port mode on Minecraft port " + activePort + " (path: " + wsPath + ").");
            } else {
                this.activeMode = "failed";
                this.activePort = -1;
                getLogger().severe("Failed to inject into Paper/Spigot ServerConnection for same-port mode.");
            }
        }

        startTunnelsIfEnabled();
    }

    private void startTunnelsIfEnabled() {
        if (activePort <= 0) {
            return;
        }
        if (configManager.isTryCloudflareEnabled() && cloudflaredManager != null) {
            cloudflaredManager.startAsync(activePort);
        }
        if (configManager.isBoreEnabled() && boreTunnelManager != null) {
            boreTunnelManager.startAsync(activePort);
        }
    }

    private boolean startSeparatePort(int port) {
        StandaloneWsServer server = new StandaloneWsServer(this, port, activeChannels);
        if (server.start()) {
            this.standaloneWsServer = server;
            return true;
        }
        return false;
    }

    private boolean startSamePort() {
        NettyInjector injector = new NettyInjector(this, activeChannels);
        if (injector.inject()) {
            this.nettyInjector = injector;
            return true;
        }
        return false;
    }

    private synchronized void stopNetworking() {
        if (cloudflaredManager != null) {
            cloudflaredManager.stop();
        }
        if (boreTunnelManager != null) {
            boreTunnelManager.stop();
        }
        if (nettyInjector != null) {
            nettyInjector.detach();
            nettyInjector = null;
        }
        if (standaloneWsServer != null) {
            standaloneWsServer.stop();
            standaloneWsServer = null;
        }
        if (activeChannels != null) {
            try {
                activeChannels.close().awaitUninterruptibly(2000L);
            } catch (Exception e) {
                getLogger().warning("Error closing active WebSocket channels: " + e.getMessage());
            }
        }
        this.activeMode = "stopped";
        this.activePort = -1;
    }

    public ConfigManager getConfigManager() {
        return configManager;
    }

    public CloudflaredManager getCloudflaredManager() {
        return cloudflaredManager;
    }

    public BoreTunnelManager getBoreTunnelManager() {
        return boreTunnelManager;
    }

    public String getActiveMode() {
        return activeMode;
    }

    public int getActivePort() {
        return activePort;
    }

    public int getActiveConnectionCount() {
        return activeChannels == null ? 0 : activeChannels.size();
    }
}
