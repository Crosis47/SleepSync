package crosis47.minecraft.sleepsync;

import static org.junit.jupiter.api.Assertions.*;
import java.io.File;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PaperIntegration {
    @Test
    void progressBarTransitionsAndParticipationPermissions(@TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) Path run) throws Exception {
        for (boolean blank : List.of(true, false)) {
            Path server = Files.createDirectory(run.resolve(blank ? "blank" : "nonempty"));
            int port = prepare(server, false);
            Path config = server.resolve("plugins/SleepSync/config.yml");
            Files.writeString(config, """
                config-version: 1
                defaults:
                  sleep:
                    warmup-seconds: 1.1
                    participation-seconds: 0.15
                  time-warp:
                    duration-seconds: 5
                  notifications:
                    chat: true
                    titles: true
                    boss-bar: true
                messages:
                  participation: 'Participation <world> <sleepers>/<required>'
                  warmup: 'Warmup <remaining>'
                  warp: '%s'
                """.formatted(blank ? "   " : "Warp <progress>%"));
            play(server, port, "notices", "SLEEPSYNC_NOTICES_PASS", false);
            String first = read(server.resolve("RestOne.log"));
            String second = read(server.resolve("RestTwo.log"));
            assertEquals(1, first.lines().filter("CHAT Participation world 1/1"::equals).count(), first);
            assertFalse(first.contains("TITLE Participation"), first);
            assertEquals(1, second.lines().filter("TITLE Participation world 1/1"::equals).count(), second);
            assertFalse(second.contains("CHAT Participation"), second);
            String warmup = barId(first, "Warmup ");
            String other = barId(first, "Other plugin");
            int removed = first.indexOf("BOSS REMOVE " + warmup);
            int transition = first.indexOf("CHAT Tick after warp started");
            int beforeCancel = first.indexOf("CHAT Before cancel");
            int cancelled = first.indexOf("CHAT After cancel");
            assertTrue(transition >= 0 && beforeCancel > transition && cancelled > beforeCancel && removed >= 0, first);
            if (blank) {
                assertTrue(removed < transition, first);
                assertFalse(first.substring(removed, cancelled).contains("BOSS ADD "), first);
            } else {
                assertTrue(first.substring(0, transition).lines().anyMatch(line ->
                    line.startsWith("BOSS UPDATE_TITLE " + warmup + " ") && line.endsWith(" Warp 0%")), first);
                assertTrue(removed > beforeCancel && removed < cancelled, first);
                assertTrue(first.substring(transition, beforeCancel).lines().anyMatch(line ->
                    line.startsWith("BOSS UPDATE_HEALTH " + warmup + " ") && Float.parseFloat(line.split(" ")[3]) > 0), first);
            }
            assertFalse(first.substring(0, cancelled).contains("BOSS REMOVE " + other), first);
        }
    }

    private static String barId(String log, String title) {
        return log.lines().filter(line -> line.startsWith("BOSS ADD ") && line.split(" ", 5)[4].startsWith(title))
            .findFirst().orElseThrow(() -> new AssertionError(log)).split(" ")[2];
    }

    @Test
    void independenceCancellationProtectionPreferencesAndCrashRecovery(@TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) Path run) throws Exception {
        int port = prepare(run, false);
        play(run, port, "independent", "SLEEPSYNC_INDEPENDENT_PASS", true);
        restart(run, "recovery", true);
    }

    @Test
    void daytimeWeatherCompletionAndVetoes(@TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) Path run) throws Exception {
        int port = prepare(run, false);
        play(run, port, "weather", "SLEEPSYNC_WEATHER_PASS", false);
        read(run.resolve("weather.log")).lines().filter(line -> line.contains("] Weather probe "))
            .forEach(System.out::println);
    }

    @Test
    void recoversSavedWarpAfterUnsavedTakeover(@TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) Path run) throws Exception {
        int port = prepare(run, false);
        play(run, port, "unsaved-takeover", "SLEEPSYNC_TAKEOVER_PASS", true);
        restart(run, "recovery", true);
    }

    @Test
    void preservesSavedExternalRateOnSharedClock(@TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) Path run) throws Exception {
        int port = prepare(run, true);
        play(run, port, "saved-takeover", "SLEEPSYNC_TAKEOVER_PASS", false);
        restart(run, "external-restart", false);
    }

    @Test
    void recoversOlderSnapshotAfterAnotherWarp(@TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) Path run) throws Exception {
        int port = prepare(run, false);
        play(run, port, "later-warp", "SLEEPSYNC_TAKEOVER_PASS", true);
        restart(run, "recovery", true);
    }

    @Test
    void leavesAnAmbiguousSavedWarpRateAlone(@TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) Path run)
        throws Exception {
        int port = prepare(run, false);
        play(run, port, "unsaved-takeover", "SLEEPSYNC_TAKEOVER_PASS", true);
        Path file = run.resolve("plugins/SleepSync/state.properties");
        var properties = new java.util.Properties();
        try (var input = Files.newInputStream(file)) {
            properties.load(input);
        }
        String key = properties.stringPropertyNames().stream().filter(name -> name.startsWith("clock."))
            .findFirst().orElseThrow().substring("clock.".length());
        var state = new StateStore(file);
        var recovery = state.recovery(key);
        assertEquals(1, recovery.writes().size());
        var saved = recovery.writes().iterator().next();
        assertEquals(saved.from(), saved.through());
        state.journal(key, recovery.writing(new StateStore.RateWrite(0.75f, saved.from(), saved.through(), saved.rate())));
        restart(run, "ambiguous-restart", false);
        String log = read(run.resolve("recovery.log"));
        assertTrue(log.contains("Conflicting original clock rates"));
        assertTrue(log.lines().anyMatch(line -> line.endsWith("SLEEPSYNC_RECOVERY_PASS rate=" + saved.rate())));
    }

    @Test
    void keepsTheClockRateWhenTheJournalWriteFails(@TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) Path run)
        throws Exception {
        int port = prepare(run, false);
        Path blocked = Files.createDirectory(run.resolve("plugins/SleepSync/state.properties.tmp"));
        Files.writeString(blocked.resolve("blocked"), "");
        play(run, port, "blocked-journal", "SLEEPSYNC_BLOCKED_JOURNAL_PASS", false);
        assertTrue(read(run.resolve("blocked-journal.log")).contains("SleepEngine.applyRate("));
    }

    private void restart(Path run, String mode, boolean expectRecovery) throws Exception {
        Path log = run.resolve("recovery.log");
        var server = server(run, log, mode);
        try {
            await(log, "SLEEPSYNC_RECOVERY_PASS", server, Duration.ofSeconds(120));
            assertTrue(server.waitFor(30, TimeUnit.SECONDS), () -> read(log));
            assertEquals(expectRecovery, read(log).contains("Recovered the interrupted clock rate"), () -> read(log));
        } finally {
            stop(server);
        }
    }

    @Test
    void sharedClockProtectsDisabledWorldAndRestoresOnCancellation(@TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) Path run) throws Exception {
        int port = prepare(run, true);
        play(run, port, "shared", "SLEEPSYNC_SHARED_PASS", false);
    }

    @Test
    void sharedMembershipRetainsSavedStateAndReloadAdoptsSleepingPlayers(
        @TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) Path run) throws Exception {
        for (String mode : List.of("membership-first", "membership-second", "membership-late")) {
            Path server = Files.createDirectory(run.resolve(mode));
            int port = prepare(server, true, true);
            var data = server.resolve("plugins/SleepSync");
            Files.writeString(data.resolve("config.yml"), PaperProbe.membershipSettings(mode.equals("membership-first"),
                !mode.equals("membership-first"), true));
            var id = java.util.UUID.nameUUIDFromBytes("OfflinePlayer:RestOne".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            Files.writeString(data.resolve("state.properties"), "version=3\nnight.shared/minecraft\\:overworld=-1,-1," + id + ",1,1\n");
            play(server, port, mode, "SLEEPSYNC_MEMBERSHIP_PASS", false);
        }
    }

    @Test
    void savedRewindAllowsOneCreditAndAdministrativeChangesRequireSuccessfulWrites(
        @TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) Path run) throws Exception {
        rewind(run, "night-rewind");
    }

    @Test
    void savedFirstRewindSurvivesAnUnsavedSecondRewind(
        @TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) Path run) throws Exception {
        rewind(run, "night-consecutive");
    }

    @Test
    void stalePaperClockDoesNotReopenPreviouslyResolvedNights(
        @TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) Path run) throws Exception {
        rewind(run, "night-stale");
    }

    private void rewind(Path run, String mode) throws Exception {
        int port = prepare(run, false);
        Path config = run.resolve("plugins/SleepSync/config.yml");
        Files.writeString(config, Files.readString(config).replace("  time-warp:",
            "  night-protection:\n    cooldown-nights: 3\n    persist-state: true\n  time-warp:"));
        play(run, port, mode, "SLEEPSYNC_REWIND_READY", true);
        play(run, port, mode + "-restart", "SLEEPSYNC_REWIND_PASS", false);
    }

    private int prepare(Path run, boolean shared) throws Exception {
        return prepare(run, shared, false);
    }

    private int prepare(Path run, boolean shared, boolean earlyProbe) throws Exception {
        assertTrue(Boolean.getBoolean("sleepsync.test.acceptEula"), "Accept the Minecraft EULA to run Paper tests");
        Path plugins = Files.createDirectory(run.resolve("plugins"));
        Files.copy(required("pluginJar"), plugins.resolve("SleepSync.jar"));
        var data = Files.createDirectory(plugins.resolve("SleepSync"));
        Files.writeString(data.resolve("config.yml"), """
            config-version: 1
            debug: true
            defaults:
              sleep:
                warmup-seconds: 0.5
                participation-seconds: 0.15
              time-warp:
                duration-seconds: 2.0
            worlds:
              second:
                enabled: false
            """);
        var config = Files.createDirectory(run.resolve("config"));
        Files.writeString(config.resolve("paper-global.yml"), "time: {affects-all-worlds: " + shared + "}\n");
        Files.writeString(run.resolve("eula.txt"), "eula=true\n");
        int port;
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = socket.getLocalPort();
        }
        Files.writeString(run.resolve("server.properties"), """
            server-ip=127.0.0.1
            server-port=%d
            online-mode=false
            white-list=false
            enforce-whitelist=false
            level-type=minecraft:flat
            difficulty=peaceful
            view-distance=3
            simulation-distance=3
            pause-when-empty-seconds=0
            spawn-protection=0
            """.formatted(port));
        try (var jar = new JarOutputStream(Files.newOutputStream(plugins.resolve("PaperProbe.jar")))) {
            jar.putNextEntry(new JarEntry("plugin.yml"));
            jar.write(("""
                name: SleepSyncPaperProbe
                main: crosis47.minecraft.sleepsync.PaperProbe
                api-version: '26.3'
                version: '1'
                """ + (earlyProbe ? "load: STARTUP\nloadbefore: [SleepSync]\n" : "depend: [SleepSync]\n"))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            jar.closeEntry();
            writeClass(jar, PaperProbe.class.getName());
            writeClass(jar, PaperProbe.class.getName() + "$1");
            writeClass(jar, PaperProbe.class.getName() + "$WeatherCase");
        }
        System.out.println("Paper test directory " + run);
        return port;
    }

    private void play(Path run, int port, String mode, String marker, boolean crash) throws Exception {
        Path log = run.resolve(mode + ".log");
        Process server = server(run, log, mode);
        List<Process> clients = new ArrayList<>();
        try {
            await(log, "For help, type ", server, Duration.ofSeconds(150));
            for (String name : List.of("RestOne", "RestTwo")) clients.add(client(run, port, name));
            await(log, marker, server, Duration.ofSeconds(100));
            if (!crash) assertTrue(server.waitFor(30, TimeUnit.SECONDS), () -> read(log));
            if (crash) stop(server);
        } catch (AssertionError failure) {
            for (String name : List.of("RestOne", "RestTwo")) {
                failure.addSuppressed(new AssertionError(read(run.resolve(name + ".log"))));
            }
            throw failure;
        } finally {
            for (Process client : clients) stop(client);
            stop(server);
        }
    }

    private Process server(Path run, Path log, String mode) throws Exception {
        return start(run, log, List.of(java(), "-Xmx1024m", "-XX:ActiveProcessorCount=4",
            "-Dterminal.jline=false", "-Dterminal.ansi=false", "-Dstdout.encoding=UTF-8",
            "-Dstderr.encoding=UTF-8", "-Dsleepsync.probe=" + mode,
            "-jar", required("paperJar").toString(), "nogui"));
    }

    private Process client(Path run, int port, String name) throws Exception {
        var libraries = new ArrayList<String>();
        libraries.add(required("clientJar").toString());
        try (var paths = Files.walk(run.resolve("libraries"))) {
            paths.filter(path -> path.toString().endsWith(".jar")).map(Path::toString).sorted().forEach(libraries::add);
        }
        Path source = Path.of("src/test/paper/SleepTestClient.java").toAbsolutePath();
        Path args = run.resolve(name + ".args");
        Files.writeString(args, "-XX:ActiveProcessorCount=2\n--class-path\n"
            + quote(String.join(File.pathSeparator, libraries)) + "\n" + quote(source.toString()) + "\n"
            + port + "\n" + name + "\n");
        return start(run, run.resolve(name + ".log"), List.of(java(), "@" + args));
    }

    private static String quote(String text) {
        return "\"" + text.replace('\\', '/') + "\"";
    }

    private static void writeClass(JarOutputStream jar, String name) throws Exception {
        String resource = name.replace('.', '/') + ".class";
        jar.putNextEntry(new JarEntry(resource));
        try (var input = PaperProbe.class.getClassLoader().getResourceAsStream(resource)) {
            assertNotNull(input, resource);
            input.transferTo(jar);
        }
        jar.closeEntry();
    }

    private static String java() {
        return Path.of(System.getProperty("java.home"), "bin", "java").toString();
    }

    private static Path required(String property) {
        Path path = Path.of(System.getProperty("sleepsync.test." + property, ".")).toAbsolutePath();
        assertTrue(Files.isRegularFile(path), "Set -Psleepsync.test." + property + " to a readable JAR");
        return path;
    }

    private static Process start(Path run, Path log, List<String> command) throws Exception {
        return new ProcessBuilder(command).directory(run.toFile()).redirectErrorStream(true)
            .redirectOutput(log.toFile()).start();
    }

    private static void stop(Process process) throws Exception {
        if (process.isAlive()) {
            process.destroyForcibly();
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), "Test process could not be stopped");
        }
    }

    private static void await(Path log, String marker, Process process, Duration timeout) throws Exception {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            String contents = read(log);
            if (contents.contains("SLEEPSYNC_TEST_FAILED")) fail(contents);
            if (contents.contains(marker)) return;
            if (!process.isAlive()) break;
            Thread.sleep(100);
        }
        fail("Expected " + marker + " in " + log + "\n" + read(log));
    }

    private static String read(Path path) {
        try {
            return new String(Files.readAllBytes(path), java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException ignored) {
            return "";
        }
    }
}



