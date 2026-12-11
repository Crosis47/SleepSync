package crosis47.minecraft.sleepsync;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

final class StateStore {
    record ClockSnapshot(long time, float rate) {}

    record RateWrite(float original, long from, long through, float rate) {
        RateWrite {
            if (through < from || !validRate(original) || !validRate(rate) || rate == original) {
                throw new IllegalArgumentException("Invalid clock recovery entry");
            }
        }

        boolean matches(ClockSnapshot clock) {
            return clock.time() >= from && clock.time() <= through && clock.rate() == rate;
        }
    }

    record Recovery(Set<RateWrite> writes) {
        static final Recovery EMPTY = new Recovery(Set.of());

        Recovery {
            writes = Set.copyOf(writes);
        }

        Recovery writing(RateWrite write) {
            if (writes.contains(write)) return this;
            Set<RateWrite> updated = new HashSet<>(writes);
            updated.add(write);
            return new Recovery(updated);
        }

        Set<Float> originals(ClockSnapshot clock) {
            return writes.stream().filter(write -> write.matches(clock)).map(RateWrite::original)
                .collect(Collectors.toUnmodifiableSet());
        }

        Recovery retaining(ClockSnapshot saved, RateWrite live) {
            Set<RateWrite> retained = new HashSet<>();
            for (float original : originals(saved)) {
                if (live == null || live.original() != original || !live.matches(saved)) {
                    retained.add(new RateWrite(original, saved.time(), saved.time(), saved.rate()));
                    // Two distinct originals already make this exact snapshot ambiguous.
                    if (retained.size() == 2) break;
                }
            }
            if (live != null) retained.add(live);
            return new Recovery(retained);
        }
    }

    private final Path file;
    private final Map<String, NightState> nights = new HashMap<>();
    private final Map<String, Recovery> recovery = new HashMap<>();
    private final Map<UUID, Settings.Preference> preferences = new HashMap<>();
    private byte[] encodedNonClock;
    private boolean dirty;

    StateStore(Path file) throws IOException {
        this.file = file;
        if (Files.notExists(file)) return;
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(file)) {
            properties.load(input);
            String version = properties.getProperty("version");
            boolean legacyNight = "1".equals(version);
            boolean legacyClock = legacyNight || "2".equals(version);
            if (!legacyClock && !"3".equals(version)) throw new IOException("Unsupported SleepSync state version");
            dirty = legacyClock;
            for (String key : properties.stringPropertyNames()) {
                String value = properties.getProperty(key);
                if (key.startsWith("insomnia.")) {
                    Settings.Preference preference = Settings.Preference.valueOf(value);
                    if (preference != Settings.Preference.DEFAULT) preferences.put(UUID.fromString(key.substring(9)), preference);
                } else if (key.startsWith("night.")) {
                    NightState night = readNight(value, legacyNight);
                    String domain = key.substring(6);
                    String rewind = properties.getProperty("rewind." + domain);
                    if (rewind != null) {
                        night = new NightState(night.players(), night.natural(), night.resolved(),
                            readRewind(rewind, properties.getProperty("rewind-checkpoint." + domain)));
                    }
                    if (!night.equals(NightState.EMPTY)) nights.put(domain, night);
                } else if (key.startsWith("clock.")) {
                    Recovery record = readRecovery(value, legacyClock);
                    if (!record.writes().isEmpty()) recovery.put(key.substring(6), record);
                }
            }
        } catch (DateTimeParseException | IllegalArgumentException | IndexOutOfBoundsException error) {
            throw new IOException("Invalid SleepSync state at " + file, error);
        }
    }

    private static Recovery readRecovery(String value, boolean legacy) {
        Set<RateWrite> writes = new HashSet<>();
        for (String entry : value.split(";", -1)) {
            String[] fields = entry.split(",", 4);
            float original = parseRate(fields[0]);
            long from = Long.parseLong(fields[1]);
            long through = Long.parseLong(fields[2]);
            if (!legacy) {
                writes.add(new RateWrite(original, from, through, parseRate(fields[3])));
                continue;
            }
            if (from < 0 || through < from) throw new IllegalArgumentException(value);
            Arrays.stream(fields[3].split(",", -1)).map(StateStore::parseRate).filter(rate -> rate != original)
                .forEach(rate -> writes.add(new RateWrite(original, from, through, rate)));
        }
        return new Recovery(writes);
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

    private static NightState.Rewind readRewind(String value, String checkpointValue) {
        String[] fields = value.split(",", -1);
        if (fields.length != 4) throw new IllegalArgumentException(value);
        Instant saved = fields[3].isEmpty() ? null : Instant.parse(fields[3]);
        NightState.Checkpoint checkpoint = null;
        if (checkpointValue != null) {
            String[] parts = checkpointValue.split(",", -1);
            if (parts.length != 3) throw new IllegalArgumentException(checkpointValue);
            var clock = new NightState.SavedClock(Long.parseLong(parts[1]), Instant.parse(parts[2]));
            checkpoint = new NightState.Checkpoint(clock, Long.parseLong(parts[0]));
        }
        return new NightState.Rewind(Long.parseLong(fields[0]), Long.parseLong(fields[1]), Long.parseLong(fields[2]),
            saved, checkpoint);
    }

    private static float parseRate(String value) {
        float rate = Float.parseFloat(value);
        if (!validRate(rate)) throw new IllegalArgumentException(value);
        return rate;
    }

    private static boolean validRate(float rate) {
        return rate > 0 && Float.isFinite(rate);
    }

    NightState night(String key) {
        return nights.getOrDefault(key, NightState.EMPTY);
    }

    void night(String key, NightState state) throws IOException {
        if (!night(key).equals(state)) {
            if (state.equals(NightState.EMPTY)) nights.remove(key);
            else nights.put(key, state);
            encodedNonClock = null;
            dirty = true;
        }
        flush();
    }

    void saveNight(String key, NightState state) throws IOException {
        NightState previous = nights.get(key);
        byte[] previousEncoding = encodedNonClock;
        boolean wasDirty = dirty;
        try {
            dirty = true;
            night(key, state);
        } catch (IOException error) {
            if (previous == null) nights.remove(key);
            else nights.put(key, previous);
            encodedNonClock = previousEncoding;
            dirty = wasDirty;
            throw error;
        }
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
        encodedNonClock = null;
        dirty = true;
    }

    Recovery recovery(String key) {
        return recovery.getOrDefault(key, Recovery.EMPTY);
    }

    void journal(String key, Recovery record) throws IOException {
        if (record.writes().isEmpty()) record = null;
        Recovery previous = recovery.get(key);
        if (Objects.equals(previous, record)) {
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

    private byte[] encodeNonClock() throws IOException {
        Properties data = new Properties();
        data.setProperty("version", "3");
        preferences.forEach((player, preference) -> data.setProperty("insomnia." + player, preference.name()));
        nights.forEach((key, n) -> {
            StringBuilder value = new StringBuilder().append(n.natural()).append(',').append(n.resolved());
            n.players().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
                value.append(',').append(entry.getKey()).append(',').append(entry.getValue().skips())
                    .append(',').append(entry.getValue().nightsSinceSkip());
            });
            data.setProperty("night." + key, value.toString());
            NightState.Rewind rewind = n.rewind();
            if (rewind != null) {
                data.setProperty("rewind." + key, rewind.previousResolved() + "," + rewind.source() + ","
                    + rewind.destination() + "," + Objects.toString(rewind.saveBefore(), ""));
                NightState.Checkpoint checkpoint = rewind.checkpoint();
                if (checkpoint != null) {
                    data.setProperty("rewind-checkpoint." + key, checkpoint.resolved() + ","
                        + checkpoint.clock().time() + "," + checkpoint.clock().timestamp());
                }
            }
        });
        var output = new ByteArrayOutputStream();
        data.store(output, null);
        byte[] encoded = output.toByteArray();
        // The clock properties supply a fresh header on every write.
        int headerEnd = 0;
        while (encoded[headerEnd] != '\n') {
            headerEnd++;
        }
        return Arrays.copyOfRange(encoded, headerEnd + 1, encoded.length);
    }

    void flush() throws IOException {
        if (!dirty) return;
        if (encodedNonClock == null) encodedNonClock = encodeNonClock();
        Properties clocks = new Properties();
        recovery.forEach((key, r) -> clocks.setProperty("clock." + key, r.writes().stream()
            .map(write -> write.original() + "," + write.from() + "," + write.through() + "," + write.rate())
            .sorted().collect(Collectors.joining(";"))));

        Files.createDirectories(file.toAbsolutePath().getParent());
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                var output = Channels.newOutputStream(channel);
                clocks.store(output, "SleepSync state");
                output.write(encodedNonClock);
                channel.force(true);
            }
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            dirty = false;
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
