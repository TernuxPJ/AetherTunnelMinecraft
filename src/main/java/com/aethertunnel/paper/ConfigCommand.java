package com.aethertunnel.paper;

import net.md_5.bungee.api.ChatColor;
import net.md_5.bungee.api.chat.ComponentBuilder;
import net.md_5.bungee.api.chat.HoverEvent;
import net.md_5.bungee.api.chat.TextComponent;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public class ConfigCommand implements CommandExecutor, TabCompleter {

    private static final String PERMISSION = "wsconfig.admin";
    private static final List<String> SUBCOMMANDS = Arrays.asList("reload", "status", "proxyip");

    private final AetherTunnelPlugin plugin;

    public ConfigCommand(AetherTunnelPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission(PERMISSION)) {
            sender.sendMessage(org.bukkit.ChatColor.RED + "You do not have permission to use this command.");
            return true;
        }

        if (args.length > 0) {
            String sub = args[0].toLowerCase(Locale.ROOT);
            if ("reload".equals(sub)) {
                handleReload(sender);
                return true;
            }
            if ("status".equals(sub)) {
                handleStatus(sender);
                return true;
            }
            if ("proxyip".equals(sub)) {
                handleProxyIp(sender, args);
                return true;
            }
        }

        handleOutputConfig(sender);
        return true;
    }

    private void handleProxyIp(CommandSender sender, String[] args) {
        ConfigManager cfg = plugin.getConfigManager();
        if (args.length < 2) {
            String current = cfg.getProxyIp().isEmpty() ? "(none)" : cfg.getProxyIp();
            sender.sendMessage(org.bukkit.ChatColor.GOLD + "[AetherTunnel] Current ProxyIP: "
                    + org.bukkit.ChatColor.AQUA + current
                    + org.bukkit.ChatColor.GRAY + " (mode: " + cfg.getProxyIpMode() + ")");
            sender.sendMessage(org.bukkit.ChatColor.GRAY + "Usage: /config proxyip <ip[:port]|off>");
            return;
        }

        String value = args[1].trim();
        if ("off".equalsIgnoreCase(value) || "clear".equalsIgnoreCase(value) || "none".equalsIgnoreCase(value)) {
            cfg.saveProxyIp("");
            sender.sendMessage(org.bukkit.ChatColor.GREEN + "[AetherTunnel] ProxyIP cleared.");
            return;
        }

        if (VlessWebSocketHandler.ProxyEndpoint.parse(value, 443) == null) {
            sender.sendMessage(org.bukkit.ChatColor.RED + "[AetherTunnel] Invalid ProxyIP format. Use <ip> or <ip:port>.");
            return;
        }

        cfg.saveProxyIp(value);
        sender.sendMessage(org.bukkit.ChatColor.GREEN + "[AetherTunnel] ProxyIP set to "
                + org.bukkit.ChatColor.YELLOW + value
                + org.bukkit.ChatColor.GREEN + " (mode: " + cfg.getProxyIpMode() + ").");
    }

    private void handleReload(CommandSender sender) {
        plugin.reloadNetworking();
        sender.sendMessage(org.bukkit.ChatColor.GREEN + "[AetherTunnel] Configuration reloaded. Active mode: "
                + org.bukkit.ChatColor.YELLOW + plugin.getActiveMode()
                + org.bukkit.ChatColor.GREEN + " on port "
                + org.bukkit.ChatColor.YELLOW + plugin.getActivePort()
                + org.bukkit.ChatColor.GREEN + ".");
    }

    private void handleStatus(CommandSender sender) {
        ConfigManager cfg = plugin.getConfigManager();
        CloudflaredManager cf = plugin.getCloudflaredManager();
        BoreTunnelManager bore = plugin.getBoreTunnelManager();
        String proxyDisplay = cfg.getProxyIp().isEmpty() ? "disabled" : (cfg.getProxyIp() + " (" + cfg.getProxyIpMode() + ")");
        String cfDisplay = (cf != null && cf.isConnected()) ? cf.getTunnelUrl() : (cf != null ? cf.getStatusMessage() : "disabled");
        String boreDisplay;
        if (bore != null && bore.isConnected()) {
            String ipPart = !bore.getIpv4Address().isEmpty() ? (" | IPv4: " + bore.getIpv4Address()) : "";
            boreDisplay = bore.getDomainAddress() + ipPart;
        } else {
            boreDisplay = (bore != null) ? bore.getStatusMessage() : "disabled";
        }

        sender.sendMessage(org.bukkit.ChatColor.GOLD + "=== AetherTunnel Status ===");
        sender.sendMessage(org.bukkit.ChatColor.GRAY + "Mode: " + org.bukkit.ChatColor.AQUA + plugin.getActiveMode());
        sender.sendMessage(org.bukkit.ChatColor.GRAY + "Active Port: " + org.bukkit.ChatColor.AQUA + plugin.getActivePort());
        sender.sendMessage(org.bukkit.ChatColor.GRAY + "Host: " + org.bukkit.ChatColor.AQUA + cfg.getEffectiveHost());
        sender.sendMessage(org.bukkit.ChatColor.GRAY + "Path: " + org.bukkit.ChatColor.AQUA + cfg.getPath());
        sender.sendMessage(org.bukkit.ChatColor.GRAY + "ProxyIP: " + org.bukkit.ChatColor.AQUA + proxyDisplay);
        sender.sendMessage(org.bukkit.ChatColor.GRAY + "TryCloudflare: " + org.bukkit.ChatColor.AQUA + cfDisplay);
        sender.sendMessage(org.bukkit.ChatColor.GRAY + "Bore.pub: " + org.bukkit.ChatColor.LIGHT_PURPLE + boreDisplay);
        sender.sendMessage(org.bukkit.ChatColor.GRAY + "Active Connections: " + org.bukkit.ChatColor.GREEN + plugin.getActiveConnectionCount());
    }

    private void handleOutputConfig(CommandSender sender) {
        ConfigManager cfg = plugin.getConfigManager();
        CloudflaredManager cf = plugin.getCloudflaredManager();
        String uri = (cf != null && cf.isConnected())
                ? cfg.buildTunnelVlessUri(cf.getTunnelHost())
                : cfg.buildVlessUri(plugin.getActivePort());
        String relativePath = "plugins/" + plugin.getName() + "/latest-config.txt";

        plugin.getLogger().info("VLESS URI: " + uri);

        boolean savedFile = false;
        try {
            File file = cfg.writeLatestConfigFile(uri);
            savedFile = file.exists();
        } catch (IOException e) {
            plugin.getLogger().warning("Failed to write " + relativePath + ": " + e.getMessage());
        }

        if (sender instanceof Player) {
            Player player = (Player) sender;

            TextComponent header = new TextComponent("[AetherTunnel] ");
            header.setColor(ChatColor.GOLD);
            header.setBold(true);

            TextComponent meta = new TextComponent("Mode: " + plugin.getActiveMode() + " | Port: " + plugin.getActivePort());
            meta.setColor(ChatColor.AQUA);
            meta.setBold(false);
            header.addExtra(meta);
            player.spigot().sendMessage(header);

            TextComponent uriLine = new TextComponent(uri);
            uriLine.setColor(ChatColor.GREEN);
            uriLine.setHoverEvent(new HoverEvent(
                    HoverEvent.Action.SHOW_TEXT,
                    new ComponentBuilder("MC 1.8.9 truncates long chat lines.\n")
                            .color(ChatColor.YELLOW)
                            .append("Copy the full URI from console, " + relativePath + ",\n")
                            .color(ChatColor.WHITE)
                            .append("or run /web to open the Web Panel!")
                            .color(ChatColor.AQUA)
                            .create()
            ));
            player.spigot().sendMessage(uriLine);

            TextComponent footer = new TextComponent(
                    savedFile
                            ? "Saved to " + relativePath + " | Use /web for one-click copy panel."
                            : "Printed to console | Use /web for one-click copy panel."
            );
            footer.setColor(ChatColor.GRAY);
            player.spigot().sendMessage(footer);
        } else {
            sender.sendMessage("[AetherTunnel] Mode: " + plugin.getActiveMode() + " | Port: " + plugin.getActivePort());
            sender.sendMessage(uri);
            if (savedFile) {
                sender.sendMessage("[AetherTunnel] Saved to " + relativePath);
            }
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission(PERMISSION)) {
            return Collections.emptyList();
        }
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            List<String> matches = new ArrayList<String>();
            for (String sub : SUBCOMMANDS) {
                if (sub.startsWith(prefix)) {
                    matches.add(sub);
                }
            }
            return matches;
        }
        if (args.length == 2 && "proxyip".equalsIgnoreCase(args[0])) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            List<String> matches = new ArrayList<String>();
            if ("off".startsWith(prefix)) {
                matches.add("off");
            }
            for (String preset : plugin.getConfigManager().getProxyIpPresets()) {
                if (preset.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                    matches.add(preset);
                }
            }
            return matches;
        }
        return Collections.emptyList();
    }
}
