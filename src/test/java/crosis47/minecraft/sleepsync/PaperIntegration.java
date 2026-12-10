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
    void independenceCancellationProtectionPreferencesWeatherAndCrashRecovery(@TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) Path run) throws Exception {
        int port = prepare(run, false);
        play(run, port, "independent", "SLEEPSYNC_INDEPENDENT_PASS", true);
        Path log = run.resolve("recovery.log");
        var server = server(run, log, "recovery");
        try {
            await(log, "SLEEPSYNC_RECOVERY_PASS", server, Duration.ofSeconds(120));
            assertTrue(server.waitFor(30, TimeUnit.SECONDS), () -> read(log));
            assertTrue(read(log).contains("Recovered the interrupted clock rate"));
        } finally {
            stop(server);
        }
    }

    @Test
    void sharedClockProtectsDisabledWorldAndRestoresOnCancellation(@TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) Path run) throws Exception {
        int port = prepare(run, true);
        play(run, port, "shared", "SLEEPSYNC_SHARED_PASS", false);
    }

    private int prepare(Path run, boolean shared) throws Exception {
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
            jar.write("""
                name: SleepSyncPaperProbe
                main: crosis47.minecraft.sleepsync.PaperProbe
                api-version: '26.3'
                version: '1'
                depend: [SleepSync]
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            jar.closeEntry();
            writeClass(jar, PaperProbe.class.getName());
            writeClass(jar, PaperProbe.class.getName() + "$1");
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



