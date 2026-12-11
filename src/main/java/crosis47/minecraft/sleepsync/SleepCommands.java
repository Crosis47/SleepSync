package crosis47.minecraft.sleepsync;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.entity.Player;

final class SleepCommands implements TabExecutor {
    private final SleepSync plugin;
    private final SleepEngine engine;
    private final StateStore state;

    SleepCommands(SleepSync plugin, SleepEngine engine, StateStore state) {
        this.plugin = plugin;
        this.engine = engine;
        this.state = state;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String action = args.length == 0 ? "help" : lower(args[0]);
        switch (action) {
            case "help" -> help(sender);
            case "status" -> {
                if (!allowed(sender, "status")) return true;
                World world = world(sender, args, 1);
                if (world != null) engine.status(world, false, playerId(sender)).forEach(sender::sendMessage);
            }
            case "reload" -> {
                if (!allowed(sender, "reload")) return true;
                if (args.length != 1) return usage(sender, "reload");
                try {
                    engine.reload(plugin.readSettings());
                    sender.sendMessage("SleepSync configuration reloaded.");
                } catch (IOException | InvalidConfigurationException | IllegalArgumentException error) {
                    sender.sendMessage("Reload declined. " + error.getMessage());
                }
            }
            case "cancel" -> {
                if (!allowed(sender, "cancel")) return true;
                World world = world(sender, args, 1);
                if (world != null) sender.sendMessage(engine.cancel(world)
                    ? "Sleep session cancelled." : "There is no active session on that clock.");
            }
            case "insomnia" -> insomnia(sender, args);
            case "protection" -> protection(sender, args);
            default -> help(sender);
        }
        return true;
    }

    private void insomnia(CommandSender sender, String[] args) {
        if (!allowed(sender, "insomnia.preference")) return;
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Insomnia preferences are available to players.");
            return;
        }
        Settings settings = engine.settings();
        Settings.Insomnia rules = settings.forWorld(player.getWorld()).insomnia();
        Settings.Preference preference = state.preference(player.getUniqueId());
        boolean changed = args.length == 2;
        if (args.length > 2) {
            usage(sender, "insomnia [on|off|default]");
            return;
        }
        if (changed) {
            preference = switch (lower(args[1])) {
                case "on" -> Settings.Preference.ENABLED;
                case "off" -> Settings.Preference.DISABLED;
                case "default" -> Settings.Preference.DEFAULT;
                default -> null;
            };
            if (preference == null) {
                usage(sender, "insomnia [on|off|default]");
                return;
            }
            if (!rules.permits(preference)) {
                sender.sendMessage(Messages.render(settings, "insomnia-forbidden",
                    Map.of("player", player.getName(), "world", player.getWorld().getName(), "preference", preference)));
                return;
            }
            try {
                state.preference(player.getUniqueId(), preference);
            } catch (IOException error) {
                plugin.getLogger().log(Level.SEVERE, "Could not save insomnia preference for " + player.getUniqueId(), error);
                sender.sendMessage("SleepSync could not save your insomnia preference.");
                return;
            }
        }
        sender.sendMessage(Messages.render(settings, changed ? "insomnia-changed" : "insomnia-status",
            Map.of("player", player.getName(), "world", player.getWorld().getName(), "preference", preference,
                "effective", engine.sharedRestAvailable(player.getWorld()) && rules.enabled(preference)
                    ? "enabled (" + rules.audience() + ")" : "disabled")));
    }

    private void protection(CommandSender sender, String[] args) {
        if (args.length < 2) {
            usage(sender, "protection <status|reset|activate|deactivate> [world] [player]");
            return;
        }
        String action = lower(args[1]);
        if (!protectionActions(sender).contains(action)) {
            if (List.of("status", "reset", "activate", "deactivate").contains(action)) {
                allowed(sender, action.equals("status") ? "protection.status" : "protection.manage");
            } else usage(sender, "protection <status|reset|activate|deactivate> [world] [player]");
            return;
        }
        World world = world(sender, args, 2, 1);
        if (world == null) return;
        boolean explicitTarget = args.length == 4;
        UUID target = action.equals("reset") ? null : playerId(sender);
        if (explicitTarget) {
            if (!allowed(sender, "protection.manage")) return;
            target = protectionTarget(args[3]);
            if (target == null) {
                sender.sendMessage("Specify an online player name or a player UUID.");
                return;
            }
        }
        if (action.equals("status")) {
            if (explicitTarget) sender.sendMessage("Night Protection for " + args[3]);
            engine.status(world, true, target).forEach(sender::sendMessage);
            return;
        }
        if (target == null && !action.equals("reset")) {
            sender.sendMessage("Specify a player for this Night Protection action.");
            return;
        }
        try {
            if (engine.protectionAction(world, action, target)) {
                sender.sendMessage("Night Protection updated for " + (explicitTarget ? args[3] + " in " : "") + world.getName() + ".");
                engine.status(world, true, target).forEach(sender::sendMessage);
            } else sender.sendMessage("Night Protection is unavailable for that world.");
        } catch (IOException error) {
            plugin.getLogger().log(Level.SEVERE, "Could not save the Night Protection change in " + world.getName(), error);
            sender.sendMessage("SleepSync could not save the Night Protection change.");
        }
    }

    private static UUID playerId(CommandSender sender) {
        return sender instanceof Player player ? player.getUniqueId() : null;
    }

    private static UUID protectionTarget(String value) {
        Player online = Bukkit.getPlayerExact(value);
        if (online != null) return online.getUniqueId();
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static World world(CommandSender sender, String[] args, int index) {
        return world(sender, args, index, 0);
    }

    private static World world(CommandSender sender, String[] args, int index, int extra) {
        if (args.length > index + 1 + extra) {
            sender.sendMessage("Specify one loaded world name or namespaced key" + (extra == 1 ? " and at most one player." : "."));
            return null;
        }
        if (args.length <= index) {
            if (sender instanceof Player player) return player.getWorld();
            sender.sendMessage("Specify a loaded world.");
            return null;
        }
        World world = Bukkit.getWorld(args[index]);
        if (world == null) {
            String key = args[index];
            world = Bukkit.getWorlds().stream().filter(candidate -> candidate.getKey().asString().equals(key))
                .findFirst().orElse(null);
        }
        if (world == null) sender.sendMessage("No loaded world named " + args[index] + ".");
        return world;
    }

    private static boolean allowed(CommandSender sender, String permission) {
        if (sender.hasPermission("sleepsync." + permission)) return true;
        sender.sendMessage("You need sleepsync." + permission + ".");
        return false;
    }

    private static boolean usage(CommandSender sender, String arguments) {
        sender.sendMessage("/sleepsync " + arguments);
        return true;
    }

    private static String lower(String value) {
        return value.toLowerCase(Locale.ROOT);
    }

    private static List<String> actions(CommandSender sender) {
        List<String> actions = new ArrayList<>();
        actions.add("help");
        if (sender.hasPermission("sleepsync.status")) actions.add("status");
        if (sender.hasPermission("sleepsync.reload")) actions.add("reload");
        if (sender.hasPermission("sleepsync.cancel")) actions.add("cancel");
        if (sender instanceof Player && sender.hasPermission("sleepsync.insomnia.preference")) actions.add("insomnia");
        if (!protectionActions(sender).isEmpty()) actions.add("protection");
        return actions;
    }

    private static List<String> protectionActions(CommandSender sender) {
        List<String> actions = new ArrayList<>();
        if (sender.hasPermission("sleepsync.protection.status")) actions.add("status");
        if (sender.hasPermission("sleepsync.protection.manage")) actions.addAll(List.of("reset", "activate", "deactivate"));
        return actions;
    }

    private static void help(CommandSender sender) {
        for (String action : actions(sender)) {
            switch (action) {
                case "status", "cancel" -> usage(sender, action + " [world]");
                case "insomnia" -> usage(sender, "insomnia [on|off|default]");
                case "protection" -> usage(sender, "protection <" + String.join("|", protectionActions(sender)) + "> [world] [player]");
                default -> usage(sender, action);
            }
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 0) return List.of();
        List<String> choices = List.of();
        List<String> actions = actions(sender);
        String action = lower(args[0]);
        if (args.length == 1) choices = actions;
        else if (!actions.contains(action)) return List.of();
        else if (args.length == 2) {
            choices = switch (action) {
                case "status", "cancel" -> worldNames();
                case "insomnia" -> preferences((Player) sender);
                case "protection" -> protectionActions(sender);
                default -> List.of();
            };
        } else if (args.length == 3 && action.equals("protection") && protectionActions(sender).contains(lower(args[1]))) {
            choices = worldNames();
        } else if (args.length == 4 && action.equals("protection") && protectionActions(sender).contains(lower(args[1]))
            && sender.hasPermission("sleepsync.protection.manage")) {
            choices = Bukkit.getOnlinePlayers().stream().map(Player::getName).sorted().toList();
        }
        String prefix = lower(args[args.length - 1]);
        return choices.stream().filter(choice -> lower(choice).startsWith(prefix)).toList();
    }

    private static List<String> worldNames() {
        return Bukkit.getWorlds().stream().map(World::getName).sorted().toList();
    }

    private List<String> preferences(Player player) {
        Settings.Insomnia rules = engine.settings().forWorld(player.getWorld()).insomnia();
        var choices = new ArrayList<String>();
        if (rules.permits(Settings.Preference.ENABLED)) choices.add("on");
        if (rules.permits(Settings.Preference.DISABLED)) choices.add("off");
        choices.add("default");
        return choices;
    }
}
