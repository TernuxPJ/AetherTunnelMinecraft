package com.vlessws.paper;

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
    private static final List<String> SUBCOMMANDS = Arrays.asList("reload", "status");

    private final VlessWsPlugin plugin;

    public ConfigCommand(VlessWsPlugin plugin) {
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
        }

        handleOutputConfig(sender);
        return true;
    }

    private void handleReload(CommandSender sender) {
        plugin.reloadNetworking();
        sender.sendMessage(org.bukkit.ChatColor.GREEN + "[VlessWS] Configuration reloaded. Active mode: "
                + org.bukkit.ChatColor.YELLOW + plugin.getActiveMode()
                + org.bukkit.ChatColor.GREEN + " on port "
                + org.bukkit.ChatColor.YELLOW + plugin.getActivePort()
                + org.bukkit.ChatColor.GREEN + ".");
    }

    private void handleStatus(CommandSender sender) {
        ConfigManager cfg = plugin.getConfigManager();
        sender.sendMessage(org.bukkit.ChatColor.GOLD + "=== VlessWS Status ===");
        sender.sendMessage(org.bukkit.ChatColor.GRAY + "Mode: " + org.bukkit.ChatColor.AQUA + plugin.getActiveMode());
        sender.sendMessage(org.bukkit.ChatColor.GRAY + "Active Port: " + org.bukkit.ChatColor.AQUA + plugin.getActivePort());
        sender.sendMessage(org.bukkit.ChatColor.GRAY + "Host: " + org.bukkit.ChatColor.AQUA + cfg.getEffectiveHost());
        sender.sendMessage(org.bukkit.ChatColor.GRAY + "Path: " + org.bukkit.ChatColor.AQUA + cfg.getPath());
        sender.sendMessage(org.bukkit.ChatColor.GRAY + "TLS: " + org.bukkit.ChatColor.AQUA + cfg.isTls());
        sender.sendMessage(org.bukkit.ChatColor.GRAY + "Active WS Connections: " + org.bukkit.ChatColor.GREEN + plugin.getActiveConnectionCount());
    }

    private void handleOutputConfig(CommandSender sender) {
        ConfigManager cfg = plugin.getConfigManager();
        String uri = cfg.buildVlessUri(plugin.getActivePort());
        String relativePath = "plugins/" + plugin.getName() + "/latest-config.txt";

        // Always print raw unbroken URI to console
        plugin.getLogger().info("VLESS URI: " + uri);

        // Always write latest-config.txt for easy copying from web panels
        boolean savedFile = false;
        try {
            File file = cfg.writeLatestConfigFile(uri);
            savedFile = file.exists();
        } catch (IOException e) {
            plugin.getLogger().warning("Failed to write " + relativePath + ": " + e.getMessage());
        }

        if (sender instanceof Player) {
            Player player = (Player) sender;

            TextComponent header = new TextComponent("[VlessWS] ");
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
                            .append("Copy the full unbroken URI from the server console\n")
                            .color(ChatColor.WHITE)
                            .append("or from " + relativePath)
                            .color(ChatColor.AQUA)
                            .create()
            ));
            player.spigot().sendMessage(uriLine);

            TextComponent footer = new TextComponent(
                    savedFile
                            ? "Full URI printed to console and saved to " + relativePath
                            : "Full URI printed to console (file write failed; check console)."
            );
            footer.setColor(ChatColor.GRAY);
            player.spigot().sendMessage(footer);
        } else {
            sender.sendMessage("[VlessWS] Mode: " + plugin.getActiveMode() + " | Port: " + plugin.getActivePort());
            sender.sendMessage(uri);
            if (savedFile) {
                sender.sendMessage("[VlessWS] Saved to " + relativePath);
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
        return Collections.emptyList();
    }
}
