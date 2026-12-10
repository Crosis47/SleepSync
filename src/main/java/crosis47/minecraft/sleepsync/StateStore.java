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
            if (!"1".equals(properties.getProperty("version"))) throw new IOException("Unsupported SleepSync state version");
            for (String key : properties.stringPropertyNames()) {
                String value = properties.getProperty(key);
                if (key.startsWith("insomnia.")) {
                    Settings.Preference preference = Settings.Preference.valueOf(value);
                    if (preference != Settings.Preference.DEFAULT) preferences.put(UUID.fromString(key.substring(9)), preference);
                } else if (key.startsWith("night.")) {
                    String[] fields = value.split(",", -1);
                    int streak = Integer.parseInt(fields[0]);
                    int remaining = Integer.parseInt(fields[1]);
                    if (fields.length != 5 || streak < 0 || remaining < 0) throw new IllegalArgumentException(key);
                    nights.put(key.substring(6), new NightState(streak, remaining, Long.parseLong(fields[2]),
                        Long.parseLong(fields[3]), Long.parseLong(fields[4])));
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
        data.setProperty("version", "1");
        preferences.forEach((player, preference) -> data.setProperty("insomnia." + player, preference.name()));
        nights.forEach((key, n) -> data.setProperty("night." + key,
            n.streak() + "," + n.remaining() + "," + n.starts() + "," + n.natural() + "," + n.resolved()));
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
