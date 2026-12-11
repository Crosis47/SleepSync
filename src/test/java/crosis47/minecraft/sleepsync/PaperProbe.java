package crosis47.minecraft.sleepsync;

import io.papermc.paper.world.WorldClock;
import java.util.logging.Level;
import org.bukkit.Bukkit;
import org.bukkit.Difficulty;
import org.bukkit.GameMode;
import org.bukkit.GameRules;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Statistic;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.WorldType;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.type.Bed;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerBedEnterEvent;
import org.bukkit.event.world.ClockTimeSkipEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;

public final class PaperProbe extends JavaPlugin implements Listener {
    private World world;
    private WorldClock clock;
    private Player first;
    private Player second;
    private Location firstBed;
    private Location secondBed;
    private boolean denyBed;
    private boolean denyNight;
    private boolean probeFailed;
    private int initial;
    private PlayerBedEnterEvent.BedEnterResult lastBedResult;

    @Override
    public void onEnable() {
        Bukkit.getPluginManager().registerEvents(this, this);
        world = Bukkit.getWorlds().getFirst();
        clock = world.getDefaultClock();
        String mode = System.getProperty("sleepsync.probe", "independent");
        if (mode.equals("recovery")) {
            check(rate() == 1.5f, "the interrupted warp rate was not recovered");
            getLogger().info("SLEEPSYNC_RECOVERY_PASS");
            later(1, Bukkit::shutdown);
            return;
        }
        await("two Java players", 600, () -> Bukkit.getPlayerExact("RestOne") != null
            && Bukkit.getPlayerExact("RestTwo") != null, () -> setup(mode));
    }

    private void setup(String mode) {
        first = Bukkit.getPlayerExact("RestOne");
        second = Bukkit.getPlayerExact("RestTwo");
        world.setDifficulty(Difficulty.PEACEFUL);
        world.setGameRule(GameRules.PLAYERS_SLEEPING_PERCENTAGE, 1);
        world.setGameRule(GameRules.SPAWN_MONSTERS, false);
        first.setGameMode(GameMode.SURVIVAL);
        second.setGameMode(GameMode.SURVIVAL);
        firstBed = bed(8);
        secondBed = bed(12);
        first.teleport(firstBed.clone().add(0.5, 0.55, 0.5));
        second.teleport(secondBed.clone().add(0.5, 0.55, 0.5));
        if (mode.equals("shared")) later(30, this::sharedClock);
        else later(30, this::vetoedBed);
    }

    private Location bed(int x) {
        int y = world.getHighestBlockYAt(x, 8) + 1;
        var foot = world.getBlockAt(x, y, 8);
        if (foot.getType() == Material.WHITE_BED) foot = foot.getRelative(BlockFace.DOWN);
        var head = foot.getRelative(BlockFace.EAST);
        foot.getRelative(BlockFace.DOWN).setType(Material.STONE);
        head.getRelative(BlockFace.DOWN).setType(Material.STONE);
        putBed(foot, Bed.Part.FOOT);
        putBed(head, Bed.Part.HEAD);
        return head.getLocation();
    }

    private void putBed(Block block, Bed.Part part) {
        Bed data = (Bed) Material.WHITE_BED.createBlockData();
        data.setFacing(BlockFace.EAST);
        data.setPart(part);
        block.setBlockData(data, false);
    }

    private void vetoedBed() {
        atNight(() -> {
            denyBed = true;
            check(!first.sleep(firstBed, false), "bed-entry cancellation was ignored");
            denyBed = false;
            denyNight = true;
            sleep(first, firstBed);
            later(35, () -> {
                check(rate() == 1.5f && world.getTime() < 15000, "other plugin's sleep veto was ignored");
                first.wakeup(false);
                denyNight = false;
                later(5, this::pausedClock);
            });
        });
    }

    private void pausedClock() {
        atNight(() -> {
            world.setClockPaused(clock, true);
            long pausedAt = world.getFullTime(clock);
            sleep(first, firstBed);
            later(30, () -> {
                check(world.getFullTime(clock) == pausedAt && world.isClockPaused(clock), "paused world clock was changed");
                first.wakeup(false);
                world.setClockPaused(clock, false);
                later(5, this::cancelWarmup);
            });
        });
    }

    private void cancelWarmup() {
        atNight(() -> {
            second.setStatistic(Statistic.TIME_SINCE_REST, 500);
            sleep(first, firstBed);
            later(4, () -> first.wakeup(false));
            later(35, () -> {
                check(rate() == 1.5f && world.getTime() < 15000 && insomnia(second) > 500,
                    "warmup cancellation changed the clock or applied shared rest");
                later(5, this::cancelWarp);
            });
        });
    }

    private void cancelWarp() {
        atNight(() -> {
            sleep(first, firstBed);
            await("warp starts", 80, () -> rate() > 1.5f, () -> {
                long before = world.getFullTime(clock);
                first.wakeup(false);
                later(4, () -> {
                    check(rate() == 1.5f && world.getFullTime(clock) >= before, "cancelled warp did not restore the clock");
                    check(insomnia(second) > 500, "cancelled warp applied shared rest");
                    later(5, this::externalRate);
                });
            });
        });
    }

    private void externalRate() {
        atNight(() -> {
            sleep(first, firstBed);
            await("warp reacquires clock", 80, () -> rate() > 1.5f, () -> {
                world.setClockRate(clock, 2.25f);
                later(12, () -> {
                    check(rate() == 2.25f && world.getTime() < 19000, "SleepSync overwrote an external rate");
                    first.wakeup(false);
                    later(5, this::successWithPreferenceChange);
                });
            });
        });
    }

    private void successWithPreferenceChange() {
        atNight(() -> {
            check(!second.hasPermission("sleepsync.reload") && second.hasPermission("sleepsync.insomnia.preference"),
                "ordinary player command permissions");
            check(second.performCommand("sleepsync insomnia on"), "insomnia command unavailable");
            second.setStatistic(Statistic.TIME_SINCE_REST, 700);
            sleep(first, firstBed);
            long morning = (world.getFullTime(clock) / 24000 + 1) * 24000;
            await("warp running for preference change", 80, () -> rate() > 1.5f, () -> {
                check(second.performCommand("sleepsync insomnia off"), "insomnia opt-out unavailable");
                await("first sunrise", 120, () -> !first.isSleeping() && world.getFullTime(clock) >= morning && rate() == 1.5f, () -> {
                    check(rate() == 1.5f && world.getFullTime(clock) <= morning + 3, "warp overshot or retained accelerated rate");
                    check(insomnia(second) > 700, "mid-warp opt-out did not preserve insomnia");
                    check(first.getRespawnLocation() != null, "vanilla bed did not establish a respawn point");
                    later(5, this::personalAndSharedRest);
                });
            });
        });
    }

    private void personalAndSharedRest() {
        atNight(() -> {
            first.setStatistic(Statistic.TIME_SINCE_REST, 900);
            second.setStatistic(Statistic.TIME_SINCE_REST, 900);
            check(second.performCommand("sleepsync insomnia off"), "second player opt-out unavailable");
            sleep(second, secondBed);
            await("second sunrise", 180, () -> !second.isSleeping() && world.getTime() < 8 && rate() == 1.5f, () -> {
                check(insomnia(second) < 160, "personal sleep should reset vanilla insomnia despite opting out");
                check(insomnia(first) < 40, "awake player did not receive shared rest");
                initial = 0;
                later(5, this::protection);
            });
        });
    }

    private void protection() {
        atNight(() -> {
            if (initial++ < 3) {
                sleep(first, firstBed);
                await("unrestricted single-sleeper sunrise", 180, () -> !first.isSleeping() && world.getTime() < 8
                    && rate() == 1.5f, () -> later(5, this::protection));
                return;
            }
            check(skips(first) == 3 && skips(second) == 0, "single-sleeper skips were not tracked separately");
            sleep(first, firstBed);
            later(140, () -> {
                check(first.isSleeping() && rate() == 1.5f && world.getTime() < 15000,
                    "exhausted sleeper bypassed their cooldown");
                sleep(second, secondBed);
                await("other player's sunrise", 200, () -> !first.isSleeping() && !second.isSleeping()
                    && world.getTime() < 8 && rate() == 1.5f, () -> {
                        check(skips(first) == 0 && skips(second) == 1, "other player's skip did not clear the wait");
                        later(5, this::weather);
                    });
            });
        });
    }

    private void weather() {
        world.setFullTime(clock, world.getFullTime(clock) / 24000 * 24000 + 4500);
        world.setStorm(true);
        world.setThundering(true);
        world.setWeatherDuration(6000);
        world.setThunderDuration(6000);
        await("daytime thunder to darken the sky", 250, () -> !world.isDayTime(), () -> {
            long before = world.getFullTime(clock);
            sleep(first, firstBed);
            await("daytime thunder clears", 120, () -> !world.isThundering(), () -> {
                check(!world.hasStorm() && world.getFullTime(clock) - before < 180,
                    "daytime sleep advanced the clock or left rain");
                check(rate() == 1.5f, "weather session changed the clock rate");
                later(5, this::naturalProtection);
            });
        });
    }

    private void naturalProtection() {
        check(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "sleepsync protection activate " + world.getName()
            + " " + second.getName()), "protection activation command unavailable");
        var absentPlayer = second.getUniqueId();
        check(skips(absentPlayer) == 3, "targeted protection did not activate");
        second.kick(net.kyori.adventure.text.Component.text("Testing Night Protection while offline"));
        first.setStatistic(Statistic.TIME_SINCE_REST, 500);
        long nextDay = (world.getFullTime(clock) / 24000 + 1) * 24000;
        world.setFullTime(clock, nextDay + 1000);
        later(25, () -> {
            check(Bukkit.getPlayer(absentPlayer) == null, "cooldown player is still online");
            check(skips(absentPlayer) == 3, "external time change consumed protection");
            world.setClockRate(clock, 200);
            world.setFullTime(clock, nextDay + 6500);
            await("natural night replenishes an offline player", 160, () -> skips(absentPlayer) == 0, () -> {
                check(insomnia(first) > 500, "natural night reset a player's insomnia");
                world.setClockRate(clock, 1.5f);
                later(5, this::instant);
            });
        });
    }

    private int skips(Player player) {
        return skips(player.getUniqueId());
    }

    private int skips(java.util.UUID player) {
        var file = getDataFolder().toPath().getParent().resolve("SleepSync/state.properties");
        var state = new java.util.Properties();
        try (var input = java.nio.file.Files.newInputStream(file)) {
            state.load(input);
            String night = state.getProperty("night." + world.getUID() + "/" + clock.getKey().asString());
            if (night == null) return 0;
            String[] fields = night.split(",");
            for (int i = 2; i < fields.length; i += 3) {
                if (fields[i].equals(player.toString())) return Integer.parseInt(fields[i + 1]);
            }
            return 0;
        } catch (java.io.IOException error) {
            throw new java.io.UncheckedIOException(error);
        }
    }

    private void instant() {
        var file = getDataFolder().toPath().getParent().resolve("SleepSync/config.yml");
        try {
            String previous = java.nio.file.Files.readString(file);
            java.nio.file.Files.writeString(file, previous.replace("duration-seconds: 2.0", "mode: INSTANT"));
            check(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "sleepsync reload"), "instant reload unavailable");
            atNight(() -> {
                long morning = (world.getFullTime(clock) / 24000 + 1) * 24000;
                sleep(first, firstBed);
                await("instant sunrise", 25, () -> !first.isSleeping() && world.getTime() < 8 && rate() == 1.5f, () -> {
                    check(world.getFullTime(clock) >= morning && world.getFullTime(clock) <= morning + 3
                        && rate() == 1.5, "instant transition missed morning or changed the rate");
                    try {
                        java.nio.file.Files.writeString(file, previous);
                        check(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "sleepsync reload"), "warp reload unavailable");
                    } catch (java.io.IOException error) {
                        throw new java.io.UncheckedIOException(error);
                    }
                    later(5, this::invalidReload);
                });
            });
        } catch (java.io.IOException error) {
            throw new java.io.UncheckedIOException(error);
        }
    }

    private void invalidReload() {
        var file = getDataFolder().toPath().getParent().resolve("SleepSync/config.yml");
        try {
            String previous = java.nio.file.Files.readString(file);
            java.nio.file.Files.writeString(file, "config-version: 99");
            check(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "sleepsync reload"), "reload command failed");
            java.nio.file.Files.writeString(file, previous);
        } catch (java.io.IOException error) {
            throw new java.io.UncheckedIOException(error);
        }
        atNight(() -> {
            sleep(first, firstBed);
            await("warp after rejected reload", 100, () -> rate() > 1.5, () -> {
                // Persist the active native rate, then let the runner terminate the server without cleanup.
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "save-all flush");
                getLogger().info("SLEEPSYNC_INDEPENDENT_PASS");
            });
        });
    }

    private void sharedClock() {
        var secondary = new WorldCreator("second").type(WorldType.FLAT).createWorld();
        check(secondary != null, "could not create the second Overworld");
        atNight(() -> {
            check(secondary.getFullTime(clock) == world.getFullTime(clock), "Paper did not share these clocks");
            sleep(first, firstBed);
            later(140, () -> {
                check(first.isSleeping() && rate() == 1.5f && world.getTime() < 15000,
                    "the disabled world was accelerated through its shared clock");
                check(Bukkit.unloadWorld(secondary, true), "test world did not unload");
                await("shared clock can run once disabled member unloads", 100, () -> rate() > 1.5f, () -> {
                    check(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "sleepsync cancel " + world.getName()),
                        "administrator cancel command unavailable");
                    later(40, () -> {
                        check(rate() == 1.5f && world.getTime() < 23000, "shared clock did not restore or restarted");
                        getLogger().info("SLEEPSYNC_SHARED_PASS");
                        Bukkit.shutdown();
                    });
                });
            });
        });
    }

    @EventHandler(priority = EventPriority.LOW)
    public void bedEnter(PlayerBedEnterEvent event) {
        lastBedResult = event.getBedEnterResult();
        if (denyBed) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW)
    public void skip(ClockTimeSkipEvent event) {
        if (denyNight && event.getSkipReason() == ClockTimeSkipEvent.SkipReason.NIGHT_SKIP) event.setCancelled(true);
    }

    private void atNight(Runnable action) {
        night();
        later(3, action);
    }

    private void night() {
        world.setStorm(false);
        world.setThundering(false);
        world.setClockRate(clock, 1.5f);
        world.setFullTime(clock, world.getFullTime(clock) / 24000 * 24000 + 13000);
    }

    private void sleep(Player player, Location bed) {
        player.teleport(bed.clone().add(0.5, 0.55, 0.5));
        lastBedResult = null;
        boolean entered = player.sleep(bed, false);
        check(entered, player.getName() + " could not enter a bed at " + world.getTime() + " ("
            + lastBedResult + ", daytime=" + world.isDayTime() + ", bed=" + bed.getBlock().getBlockData() + ")");
    }

    private float rate() {
        return world.getClockRate(clock);
    }

    private static int insomnia(Player player) {
        return player.getStatistic(Statistic.TIME_SINCE_REST);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private void later(int ticks, Runnable action) {
        Bukkit.getScheduler().runTaskLater(this, () -> safely(action), ticks);
    }

    private void await(String name, int ticks, java.util.function.BooleanSupplier condition, Runnable action) {
        new BukkitRunnable() {
            private int elapsed;

            @Override
            public void run() {
                safely(() -> {
                    if (probeFailed) cancel();
                    else if (condition.getAsBoolean()) {
                        cancel();
                        action.run();
                    } else if (++elapsed >= ticks) {
                        cancel();
                        check(false, "Timed out waiting for " + name + ". Time was " + world.getFullTime(clock)
                            + " at rate " + rate());
                    }
                });
            }
        }.runTaskTimer(this, 1, 1);
    }

    private void safely(Runnable action) {
        if (probeFailed) return;
        try {
            action.run();
        } catch (RuntimeException | AssertionError error) {
            probeFailed = true;
            getLogger().log(Level.SEVERE, "SLEEPSYNC_TEST_FAILED", error);
            Bukkit.shutdown();
        }
    }
}




