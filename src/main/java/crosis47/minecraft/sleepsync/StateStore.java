package crosis47.minecraft.sleepsync;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

final class StateStore {
    record Recovery(float original, long from, long through, Set<Float> rates) {
        boolean owns(long time, float rate) {
            return time >= from && time <= through && rate != original && rates.contains(rate);
        }

        Recovery writing(float rate) {
            Set<Float> updated = new HashSet<>(rates);
            updated.add(rate);
            return new Recovery(original, from, through, Set.copyOf(updated));
        }
    }

    private final Path file;
    private final Map<String, NightState> nights = new HashMap<>();
    private final Map<String, Recovery> recovery = new HashMap<>();
    private final Map<UUID, Settings.Preference> preferences = new HashMap<>();
    private boolean dirty;

    StateStore(Path file) throws IOException {
        this.file = file;
        if (Files.notExists(file)) return;
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(file)) {
            properties.load(input);
            String version = properties.getProperty("version");
            boolean legacy = "1".equals(version);
            if (!legacy && !"2".equals(version)) throw new IOException("Unsupported SleepSync state version");
            dirty = legacy;
            for (String key : properties.stringPropertyNames()) {
                String value = properties.getProperty(key);
                if (key.startsWith("insomnia.")) {
                    Settings.Preference preference = Settings.Preference.valueOf(value);
                    if (preference != Settings.Preference.DEFAULT) preferences.put(UUID.fromString(key.substring(9)), preference);
                } else if (key.startsWith("night.")) {
                    NightState night = readNight(value, legacy);
                    if (!night.equals(NightState.EMPTY)) nights.put(key.substring(6), night);
                } else if (key.startsWith("clock.")) {
                    String[] fields = value.split(",", 4);
                    float original = parseRate(fields[0]);
                    long from = Long.parseLong(fields[1]);
                    long through = Long.parseLong(fields[2]);
                    if (from < 0 || through < from) throw new IllegalArgumentException(key);
                    Set<Float> rates = Arrays.stream(fields[3].split(",")).map(StateStore::parseRate)
                        .collect(Collectors.toUnmodifiableSet());
                    recovery.put(key.substring(6), new Recovery(original, from, through, rates));
                }
            }
        } catch (IllegalArgumentException | IndexOutOfBoundsException error) {
            throw new IOException("Invalid SleepSync state at " + file, error);
        }
    }

    private static NightState readNight(String value, boolean legacy) {
        String[] fields = value.split(",", -1);
        if (legacy) {
            if (fields.length != 5) throw new IllegalArgumentException(value);
            // The old world-wide streak has no player attribution. Retain the last completed night.
            return new NightState(Map.of(), -1, Long.parseLong(fields[4]));
        }
        Map<UUID, NightState.Streak> players = new HashMap<>();
        for (int i = 2; i < fields.length; i += 3) {
            int skips = Integer.parseInt(fields[i + 1]);
            int waited = Integer.parseInt(fields[i + 2]);
            if (skips < 1 || waited < 0) throw new IllegalArgumentException(value);
            players.put(UUID.fromString(fields[i]), new NightState.Streak(skips, waited));
        }
        return new NightState(Map.copyOf(players), Long.parseLong(fields[0]), Long.parseLong(fields[1]));
    }

    private static float parseRate(String value) {
        float rate = Float.parseFloat(value);
        if (!(rate > 0) || !Float.isFinite(rate)) throw new IllegalArgumentException(value);
        return rate;
    }

    NightState night(String key) {
        return nights.getOrDefault(key, NightState.EMPTY);
    }

    void night(String key, NightState state) throws IOException {
        NightState previous = state.equals(NightState.EMPTY) ? nights.remove(key) : nights.put(key, state);
        dirty |= !state.equals(previous == null ? NightState.EMPTY : previous);
        flush();
    }

    Settings.Preference preference(UUID player) {
        return preferences.getOrDefault(player, Settings.Preference.DEFAULT);
    }

    void preference(UUID player, Settings.Preference preference) throws IOException {
        Settings.Preference previous = preference(player);
        if (previous == preference) return;
        changePreference(player, preference);
        try {
            flush();
        } catch (IOException error) {
            changePreference(player, previous);
            throw error;
        }
    }

    private void changePreference(UUID player, Settings.Preference preference) {
        if (preference == Settings.Preference.DEFAULT) preferences.remove(player);
        else preferences.put(player, preference);
        dirty = true;
    }

    Recovery recovery(String key) {
        return recovery.get(key);
    }

    void journal(String key, Recovery record) throws IOException {
        Recovery previous = recovery.get(key);
        if (java.util.Objects.equals(previous, record)) {
            flush();
            return;
        }
        if (record == null) recovery.remove(key);
        else recovery.put(key, record);
        dirty = true;
        try {
            flush();
        } catch (IOException error) {
            if (previous == null) recovery.remove(key);
            else recovery.put(key, previous);
            throw error;
        }
    }

    void flush() throws IOException {
        if (!dirty) return;
        Properties data = new Properties();
        data.setProperty("version", "2");
        preferences.forEach((player, preference) -> data.setProperty("insomnia." + player, preference.name()));
        nights.forEach((key, n) -> {
            StringBuilder value = new StringBuilder().append(n.natural()).append(',').append(n.resolved());
            n.players().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
                value.append(',').append(entry.getKey()).append(',').append(entry.getValue().skips())
                    .append(',').append(entry.getValue().nightsSinceSkip());
            });
            data.setProperty("night." + key, value.toString());
        });
        recovery.forEach((key, r) -> data.setProperty("clock." + key, r.original() + "," + r.from() + ","
            + r.through() + "," + r.rates().stream().sorted().map(rate -> rate.toString()).collect(Collectors.joining(","))));

        Files.createDirectories(file.toAbsolutePath().getParent());
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                data.store(Channels.newOutputStream(channel), "SleepSync state");
                channel.force(true);
            }
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            dirty = false;
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
