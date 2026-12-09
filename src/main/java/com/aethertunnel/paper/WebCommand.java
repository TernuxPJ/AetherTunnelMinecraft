package com.aethertunnel.paper;

import net.md_5.bungee.api.ChatColor;
import net.md_5.bungee.api.chat.ClickEvent;
import net.md_5.bungee.api.chat.ComponentBuilder;
import net.md_5.bungee.api.chat.HoverEvent;
import net.md_5.bungee.api.chat.TextComponent;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public class WebCommand implements CommandExecutor, TabCompleter {

    private static final String PERMISSION = "wsconfig.admin";

    private final AetherTunnelPlugin plugin;

    public WebCommand(AetherTunnelPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission(PERMISSION)) {
            sender.sendMessage(org.bukkit.ChatColor.RED + "You do not have permission to use this command.");
            return true;
        }

        if (args.length > 0 && "restart".equalsIgnoreCase(args[0])) {
            plugin.restartTunnel();
            sender.sendMessage(org.bukkit.ChatColor.GREEN + "[AetherTunnel] Restarting TryCloudflare tunnel... Run /web in a few seconds.");
            return true;
        }

        ConfigManager cfg = plugin.getConfigManager();
        if (!cfg.isWebPanelEnabled()) {
            sender.sendMessage(org.bukkit.ChatColor.RED + "[AetherTunnel] Web Panel is disabled in config.yml.");
            return true;
        }

        CloudflaredManager cf = plugin.getCloudflaredManager();
        String key = cfg.getUuid().toString();
        String directUrl = "http://" + cfg.getEffectiveHost() + ":" + plugin.getActivePort() + "/?key=" + key;
        String cfUrl = (cf != null && cf.isConnected()) ? (cf.getTunnelUrl() + "/?key=" + key) : "";
        String primaryUrl = !cfUrl.isEmpty() ? cfUrl : directUrl;

        plugin.getLogger().info("[Web Panel] Primary URL: " + primaryUrl);
        if (!cfUrl.isEmpty()) {
            plugin.getLogger().info("[Web Panel] Direct URL:  " + directUrl);
        }
        try {
            cfg.writeLatestFile("latest-web.txt", primaryUrl);
        } catch (IOException ignored) {
        }

        if (sender instanceof Player) {
            Player player = (Player) sender;

            TextComponent title = new TextComponent("[AetherTunnel] Web Panel");
            title.setColor(ChatColor.GOLD);
            title.setBold(true);
            player.spigot().sendMessage(title);

            if (!cfUrl.isEmpty()) {
                sendClickableLink(player, "TryCloudflare (HTTPS): ", cfUrl, ChatColor.GREEN);
            } else {
                String status = (cf != null) ? cf.getStatusMessage() : "Disabled";
                TextComponent cfInfo = new TextComponent("TryCloudflare: " + status);
                cfInfo.setColor(ChatColor.YELLOW);
                player.spigot().sendMessage(cfInfo);
            }

            sendClickableLink(player, "Direct Panel: ", directUrl, ChatColor.AQUA);

            TextComponent note = new TextComponent("Click a link above to open in your browser (also saved to plugins/" + plugin.getName() + "/latest-web.txt).");
            note.setColor(ChatColor.GRAY);
            player.spigot().sendMessage(note);
        } else {
            sender.sendMessage("[AetherTunnel] === Web Panel ===");
            if (!cfUrl.isEmpty()) {
                sender.sendMessage("TryCloudflare (HTTPS): " + cfUrl);
            } else {
                sender.sendMessage("TryCloudflare: " + (cf != null ? cf.getStatusMessage() : "Disabled"));
            }
            sender.sendMessage("Direct Panel: " + directUrl);
        }

        return true;
    }

    private void sendClickableLink(Player player, String label, String url, ChatColor urlColor) {
        TextComponent prefix = new TextComponent(label);
        prefix.setColor(ChatColor.GRAY);

        TextComponent link = new TextComponent("[Click to Open Panel]");
        link.setColor(urlColor);
        link.setBold(true);
        link.setUnderlined(true);
        link.setClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, url));
        link.setHoverEvent(new HoverEvent(
                HoverEvent.Action.SHOW_TEXT,
                new ComponentBuilder("Click to open Web Panel:\n")
                        .color(ChatColor.YELLOW)
                        .append(url)
                        .color(ChatColor.WHITE)
                        .create()
        ));

        prefix.addExtra(link);
        player.spigot().sendMessage(prefix);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission(PERMISSION)) {
            return Collections.emptyList();
        }
        if (args.length == 1 && "restart".startsWith(args[0].toLowerCase(Locale.ROOT))) {
            return Collections.singletonList("restart");
        }
        return Collections.emptyList();
    }
}
