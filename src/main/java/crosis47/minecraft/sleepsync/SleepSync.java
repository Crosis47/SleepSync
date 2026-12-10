package crosis47.minecraft.sleepsync;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.util.logging.Level;
import org.bukkit.Bukkit;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.plugin.java.JavaPlugin;

public final class SleepSync extends JavaPlugin {
    private SleepEngine engine;
    private StateStore state;

    @Override
    public void onEnable() {
        try {
            saveDefaultConfig();
            Settings settings = readSettings();
            state = new StateStore(getDataFolder().toPath().resolve("state.properties"));
            engine = new SleepEngine(this, state, settings, sharedClocks());
            engine.start();
            getServer().getPluginManager().registerEvents(engine, this);
            SleepCommands commands = new SleepCommands(this, engine, state);
            var command = java.util.Objects.requireNonNull(getCommand("sleepsync"));
            command.setExecutor(commands);
            command.setTabCompleter(commands);
        } catch (IOException | InvalidConfigurationException | RuntimeException error) {
            getLogger().log(Level.SEVERE, "Could not enable SleepSync", error);
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    @Override
    public void onDisable() {
        if (engine != null) engine.stop();
        if (state == null) return;
        try {
            state.flush();
        } catch (IOException error) {
            getLogger().log(Level.SEVERE, "Could not save SleepSync state", error);
        }
    }

    Settings readSettings() throws IOException, InvalidConfigurationException {
        try (Reader user = Files.newBufferedReader(getDataFolder().toPath().resolve("config.yml"));
             Reader bundled = java.util.Objects.requireNonNull(getTextResource("config.yml"))) {
            return Settings.load(Settings.yaml(user), Settings.yaml(bundled));
        }
    }

    @SuppressWarnings("removal") // Paper exposes the underlying time setting through this configuration snapshot.
    private boolean sharedClocks() {
        return Bukkit.spigot().getPaperConfig().getBoolean("time.affects-all-worlds", false);
    }
}

