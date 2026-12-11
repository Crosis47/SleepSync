package crosis47.minecraft.sleepsync;

import java.io.IOException;
import java.io.Reader;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

record Settings(WorldSettings defaults, Map<String, WorldSettings> worlds, Map<String, String> messages,
                Afk afk, int inactivitySeconds, boolean debug) {
    private static final String LEGACY_STOCK_WEATHER = "<aqua>The storm in <world> has cleared.</aqua>";

    enum Requirement { COUNT, PERCENTAGE, ALL }
    enum Mode { INSTANT, TIME_WARP }
    enum Curve {
        SMOOTHSTEP, LINEAR;
        double apply(double x) {
            return this == SMOOTHSTEP ? x * x * (3 - 2 * x) : x;
        }
    }
    enum ResetAudience {
        ALL_WORLD_PLAYERS, ELIGIBLE_WORLD_PLAYERS, SLEEPING_PLAYERS, NONE;
        boolean includes(boolean eligible, boolean sleeping) {
            return switch (this) {
                case ALL_WORLD_PLAYERS -> true;
                case ELIGIBLE_WORLD_PLAYERS -> eligible;
                case SLEEPING_PLAYERS -> sleeping;
                case NONE -> false;
            };
        }
    }
    enum Preference { DEFAULT, ENABLED, DISABLED }
    enum DaytimeStorm { CLEAR_WEATHER, VANILLA }
    enum Afk { AUTO, PAPER, OFF }

    record Threshold(Requirement mode, int players, double percentage) {
        int required(int eligible) {
            return Math.max(1, switch (mode) {
                case COUNT -> players;
                case PERCENTAGE -> (int) Math.ceil(eligible * percentage / 100);
                case ALL -> eligible;
            });
        }
    }
    record Sleep(Threshold threshold, int warmup, int participation, int morning, boolean cancel) {}
    record Exclusions(boolean afk, boolean creative, boolean spectator, boolean permission) {
        boolean eligible(boolean idle, boolean isCreative, boolean isSpectator, boolean exempt) {
            return !(afk && idle || creative && isCreative || spectator && isSpectator || permission && exempt);
        }
    }
    record Easing(Curve curve, double acceleration, double deceleration, int interval) {}
    record Dynamic(boolean enabled, int minimum, int maximum, boolean adjust) {}
    record Warp(Mode mode, int duration, float maximumRate, int correction, Easing easing, Dynamic dynamic,
                boolean respectPaused, boolean respectDaylight) {
        int duration(int sleepers, int eligible) {
            if (!dynamic.enabled()) return duration;
            double participation = eligible == 0 ? 0 : Math.min(1, (double) sleepers / eligible);
            return (int) Math.round(dynamic.maximum() - participation * (dynamic.maximum() - dynamic.minimum()));
        }
    }
    record Insomnia(boolean reset, ResetAudience audience, boolean preferences, Preference defaultPreference,
                    boolean optOut, boolean optIn) {
        boolean permits(Preference preference) {
            return preference == Preference.DEFAULT
                || preferences && (preference == Preference.ENABLED ? optIn : optOut);
        }

        boolean enabled(Preference preference) {
            if (!reset || audience == ResetAudience.NONE) return false;
            if (!permits(preference)) preference = Preference.DEFAULT;
            return preference == Preference.DEFAULT ? !preferences || defaultPreference == Preference.ENABLED
                : preference == Preference.ENABLED;
        }

        boolean resets(Preference preference, boolean eligible, boolean sleeping) {
            return audience.includes(eligible, sleeping) && enabled(preference);
        }
    }
    record Protection(boolean enabled, int limit, int cooldownNights, boolean soloExempt, boolean persist) {}
    record Weather(boolean rain, boolean thunder, DaytimeStorm daytime) {}
    record Notices(boolean chat, boolean actionBar, boolean bossBar, boolean titles) {}
    record WorldSettings(boolean enabled, Sleep sleep, Exclusions exclusions, Warp warp, Insomnia insomnia,
                         Protection protection, Weather weather, Notices notices) {}

    WorldSettings forWorld(World world) {
        return worlds.getOrDefault(world.getName(), worlds.getOrDefault(world.getKey().asString(), defaults));
    }

    static YamlConfiguration yaml(Reader reader) throws IOException, InvalidConfigurationException {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.options().pathSeparator('\u001f');
        yaml.load(reader);
        return yaml;
    }

    static Settings load(YamlConfiguration source, YamlConfiguration bundled) {
        Values root = new Values(source, bundled, "");
        // An unversioned file has the v1 layout. Missing keys inherit from the bundled file.
        root.integer("config-version", 0, 1);
        WorldSettings defaults = world(root.child("defaults"));
        var worlds = new HashMap<String, WorldSettings>();
        var overrides = root.section("worlds");
        if (overrides != null) {
            for (String key : overrides.getKeys(false)) {
                if (!(overrides.get(key) instanceof ConfigurationSection)) throw invalid("worlds." + key, "map");
                worlds.put(key, world(new Values((ConfigurationSection) overrides.get(key),
                    root.child("defaults").overrides, "worlds." + key, root.child("defaults").defaults)));
            }
        }
        var messages = new HashMap<String, String>();
        Values templates = root.child("messages");
        for (String key : templates.defaults.getKeys(false)) {
            Object value = templates.value(key);
            if (!(value instanceof String template)) throw invalid("messages." + key, "text");
            MiniMessage.miniMessage().deserialize(template);
            messages.put(key, template);
        }
        String weather = messages.get("weather");
        String wording = weather.strip();
        boolean legacyCustomized = !wording.equals(LEGACY_STOCK_WEATHER)
            && !wording.equals(templates.defaults.getString("weather").strip());
        for (String key : new String[] {"weather-rain", "weather-thunder"}) {
            boolean explicit = templates.overrides != null && templates.overrides.contains(key, true);
            if (wording.isEmpty() || (legacyCustomized && !explicit)) {
                messages.put(key, weather);
            }
        }
        return new Settings(defaults, Map.copyOf(worlds), Map.copyOf(messages),
            root.choice("afk.provider", Afk.class), root.integer("afk.inactivity-seconds", 1, 86400),
            root.flag("debug"));
    }

    private static WorldSettings world(Values v) {
        Values s = v.child("sleep");
        Values req = s.child("requirement");
        Sleep sleep = new Sleep(new Threshold(req.choice("mode", Requirement.class),
            req.integer("players", 1, 100000), req.number("percentage", 0.01, 100)),
            s.ticks("warmup-seconds", 0, 3600), s.ticks("participation-seconds", 0.05, 60),
            s.integer("morning-time", 0, 11999), s.flag("cancel-when-requirements-not-met"));
        Values x = v.child("exclusions");
        Exclusions exclusions = new Exclusions(x.flag("afk"), x.flag("creative"), x.flag("spectator"),
            x.flag("permission"));
        Values t = v.child("time-warp");
        Values e = t.child("easing");
        double acceleration = e.number("acceleration-percent", 0, 100);
        double deceleration = e.number("deceleration-percent", 0, 100);
        if (acceleration + deceleration > 100) throw invalid(e.prefix, "easing percentages totaling at most 100");
        boolean eased = e.flag("enabled");
        Easing easing = new Easing(e.choice("curve", Curve.class), eased ? acceleration / 100 : 0,
            eased ? deceleration / 100 : 0, e.integer("update-interval-ticks", 1, 20));
        Values d = t.child("dynamic");
        int min = d.ticks("minimum-duration-seconds", 0.05, 600);
        int max = d.ticks("maximum-duration-seconds", 0.05, 600);
        if (d.number("minimum-duration-seconds", 0.05, 600) > d.number("maximum-duration-seconds", 0.05, 600)) {
            throw invalid(d.prefix, "minimum duration no larger than maximum duration");
        }
        Warp warp = new Warp(t.choice("mode", Mode.class), t.ticks("duration-seconds", 0.05, 600),
            (float) t.number("maximum-clock-rate", 1, 24000), t.integer("final-correction-ticks", 0, 5),
            easing, new Dynamic(d.flag("enabled"), min, max, d.flag("adjust-during-warp")),
            t.flag("respect-paused-clocks"), t.flag("respect-disabled-daylight-cycle"));
        Values p = v.child("phantoms");
        Values preferences = p.child("player-preferences");
        Preference preference = preferences.choice("default", Preference.class);
        if (preference == Preference.DEFAULT) throw invalid(preferences.prefix + ".default", "ENABLED or DISABLED");
        Insomnia insomnia = new Insomnia(p.flag("reset-insomnia"), p.choice("reset-audience", ResetAudience.class),
            preferences.flag("enabled"), preference, preferences.flag("allow-opt-out"), preferences.flag("allow-opt-in"));
        Values n = v.child("night-protection");
        String cooldownKey = n.keyWithAlias("cooldown-nights", "protected-nights");
        Protection protection = new Protection(n.flag("enabled"),
            n.integer("max-consecutive-single-sleeper-skips", 1, 100000), n.integer(cooldownKey, 1, 100000),
            n.flag("exempt-solo-players"), n.flag("persist-state"));
        Values w = v.child("weather");
        Weather weather = new Weather(w.flag("clear-rain"), w.flag("clear-thunder"),
            w.choice("daytime-thunderstorm-mode", DaytimeStorm.class));
        Values b = v.child("notifications");
        return new WorldSettings(v.flag("enabled"), sleep, exclusions, warp, insomnia, protection, weather,
            new Notices(b.flag("chat"), b.flag("action-bar"), b.flag("boss-bar"), b.flag("titles")));
    }

    private static IllegalArgumentException invalid(String path, String expected) {
        return new IllegalArgumentException(path + " must be " + expected);
    }

    private record Values(ConfigurationSection overrides, ConfigurationSection defaults, String prefix,
                          ConfigurationSection fallback) {
        Values(ConfigurationSection overrides, ConfigurationSection defaults, String prefix) {
            this(overrides, defaults, prefix, null);
        }

        Values child(String key) {
            String name = qualified(key);
            return new Values(section(overrides, key, name), section(defaults, key, name), name,
                section(fallback, key, name));
        }

        private String qualified(String key) {
            return prefix.isEmpty() ? key : prefix + "." + key;
        }

        ConfigurationSection section(String key) {
            Values child = child(key);
            return child.overrides == null ? child.defaults : child.overrides;
        }

        private static ConfigurationSection section(ConfigurationSection root, String key, String name) {
            if (root == null || !root.contains(key)) return null;
            ConfigurationSection section = root.getConfigurationSection(key);
            if (section == null) throw invalid(name, "a map");
            return section;
        }

        String keyWithAlias(String key, String alias) {
            // Resolve within each layer before inheriting from the next one.
            for (ConfigurationSection layer : new ConfigurationSection[] {overrides, defaults, fallback}) {
                if (layer == null) continue;
                if (layer.contains(key)) return key;
                if (layer.contains(alias)) return alias;
            }
            return key;
        }

        Object value(String key) {
            String path = key.replace('.', '\u001f');
            if (overrides != null && overrides.contains(path)) return overrides.get(path);
            if (defaults != null && defaults.contains(path)) return defaults.get(path);
            return fallback == null ? null : fallback.get(path);
        }

        boolean flag(String key) {
            if (value(key) instanceof Boolean flag) return flag;
            throw invalid(qualified(key), "true or false");
        }

        double number(String key, double min, double max) {
            if (value(key) instanceof Number number) {
                double x = number.doubleValue();
                if (Double.isFinite(x) && x >= min && x <= max) return x;
            }
            throw invalid(qualified(key), "between " + min + " and " + max);
        }

        int integer(String key, int min, int max) {
            double x = number(key, min, max);
            if (x != Math.rint(x)) throw invalid(qualified(key), "an integer");
            return (int) x;
        }

        int ticks(String key, double min, double max) {
            return (int) Math.ceil(number(key, min, max) * 20);
        }

        <T extends Enum<T>> T choice(String key, Class<T> type) {
            if (value(key) instanceof String name) {
                for (T constant : type.getEnumConstants()) {
                    if (constant.name().equals(name.toUpperCase(Locale.ROOT))) return constant;
                }
            }
            throw invalid(qualified(key), java.util.Arrays.toString(type.getEnumConstants()));
        }
    }
}

