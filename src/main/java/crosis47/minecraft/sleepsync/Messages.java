package crosis47.minecraft.sleepsync;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Player;

final class Messages {
    static Component render(Settings settings, String key, Map<String, ?> values) {
        var tags = TagResolver.builder();
        values.forEach((name, value) -> tags.resolver(Placeholder.unparsed(name, String.valueOf(value))));
        return MiniMessage.miniMessage().deserialize(settings.messages().getOrDefault(key, ""), tags.build());
    }

    static void announce(Settings settings, Player player, String key, Map<String, ?> values) {
        if (settings.messages().getOrDefault(key, "").isBlank()) return;
        Settings.Notices channels = settings.forWorld(player.getWorld()).notices();
        announce(player, channels, render(settings, key, values));
    }

    static void announce(Settings settings, World world, String key, Map<String, ?> values) {
        if (settings.messages().getOrDefault(key, "").isBlank()) return;
        Settings.Notices channels = settings.forWorld(world).notices();
        Component message = render(settings, key, values);
        for (Player player : world.getPlayers()) announce(player, channels, message);
    }

    private static void announce(Player player, Settings.Notices channels, Component message) {
        if (channels.chat() && permitted(player, "chat")) player.sendMessage(message);
        if (channels.titles() && permitted(player, "title")) player.showTitle(Title.title(message, Component.empty()));
    }

    private static boolean permitted(Player player, String channel) {
        return player.hasPermission("sleepsync.notify") && player.hasPermission("sleepsync.notify." + channel);
    }

    static String decimal(double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }

    static final class Delivery {
        private BossBar bar;
        private final java.util.Set<UUID> viewers = new java.util.HashSet<>();

        void show(Settings settings, World world, String key, Map<String, ?> values, double fraction) {
            if (settings.messages().getOrDefault(key, "").isBlank()) {
                close();
                return;
            }
            Component message = render(settings, key, values);
            Settings.Notices channels = settings.forWorld(world).notices();
            if (channels.bossBar()) {
                if (bar == null) bar = BossBar.bossBar(message, 0, BossBar.Color.YELLOW, BossBar.Overlay.PROGRESS);
                bar.name(message).progress((float) Math.clamp(fraction, 0, 1));
                for (UUID id : java.util.Set.copyOf(viewers)) {
                    Player player = Bukkit.getPlayer(id);
                    if (player == null || player.getWorld() != world || !permitted(player, "bossbar")) remove(player, id);
                }
            }
            for (Player player : world.getPlayers()) {
                if (channels.actionBar() && permitted(player, "actionbar")) player.sendActionBar(message);
                if (bar != null && permitted(player, "bossbar") && viewers.add(player.getUniqueId())) {
                    player.showBossBar(bar);
                }
            }
        }

        void remove(Player player, UUID id) {
            if (viewers.remove(id) && player != null) player.hideBossBar(bar);
        }

        void close() {
            if (bar == null) return;
            for (UUID id : viewers) {
                Player player = Bukkit.getPlayer(id);
                if (player != null) player.hideBossBar(bar);
            }
            viewers.clear();
            bar = null;
        }
    }

    private Messages() {}
}
