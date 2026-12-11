package crosis47.minecraft.sleepsync;

import io.papermc.paper.world.WorldClock;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.logging.Level;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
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
import org.bukkit.event.weather.ThunderChangeEvent;
import org.bukkit.event.weather.WeatherChangeEvent;
import org.bukkit.event.world.ClockTimeSkipEvent;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;

public final class PaperProbe extends JavaPlugin implements Listener {
    private static final float EXTERNAL_RATE = 2.25f;
    private World world;
    private WorldClock clock;
    private Player first;
    private Player second;
    private Location firstBed;
    private Location secondBed;
    private boolean denyBed;
    private boolean denyNight;
    private boolean denyTimeChange;
    private boolean markNoticeWarp;
    private boolean watchReloadSleep;
    private int reloadSleepAttempts;
    private int reloadSleepTick;
    private WeatherCase weatherCase;
    private int rainAttempts;
    private int thunderAttempts;
    private int weatherTimeSkips;
    private boolean probeFailed;
    private int initial;
    private PlayerBedEnterEvent.BedEnterResult lastBedResult;

    private record WeatherCase(boolean rain, boolean thunder, boolean vetoRain, boolean vetoThunder,
                               String templates, String notice) {}

    @Override
    public void onEnable() {
        Bukkit.getPluginManager().registerEvents(this, this);
        String mode = System.getProperty("sleepsync.probe", "independent");
        if (mode.startsWith("membership-")) {
            later(1, () -> begin(mode));
        } else begin(mode);
    }

    @EventHandler
    public void loadSecondBeforeSleepSync(WorldLoadEvent event) {
        String mode = System.getProperty("sleepsync.probe", "");
        if ((mode.equals("membership-first") || mode.equals("membership-second")) && event.getWorld().getName().equals("world")) {
            safely(() -> check(new WorldCreator("second").type(WorldType.FLAT).createWorld() != null, "could not pre-load second world"));
        }
    }

    private void begin(String mode) {
        world = Bukkit.getWorlds().getFirst();
        clock = world.getDefaultClock();
        if (mode.equals("ambiguous-restart")) {
            safely(() -> {
                check(hasClockEvidence(), "restart discarded ambiguous evidence");
                getLogger().info("SLEEPSYNC_RECOVERY_PASS rate=" + rate());
                later(1, Bukkit::shutdown);
            });
            return;
        }
        if (mode.equals("recovery") || mode.equals("external-restart")) {
            safely(() -> {
                boolean recovered = mode.equals("recovery");
                float expected = recovered ? 1.5f : EXTERNAL_RATE;
                check(rate() == expected, "restart expected clock rate " + expected + " but found " + rate());
                check(hasClockEvidence() == recovered, "unexpected clock evidence before the first save after restart");
                getLogger().info("SLEEPSYNC_RECOVERY_PASS");
                later(1, Bukkit::shutdown);
            });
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
        switch (mode) {
            case "shared" -> later(30, this::sharedClock);
            case "membership-first", "membership-second" -> later(30, this::verifyMembershipStartup);
            case "membership-late" -> later(30, this::sharedMembership);
            case "independent" -> later(30, this::vetoedBed);
            case "weather" -> later(30, this::weather);
            case "notices" -> later(30, this::notices);
            case "night-rewind", "night-stale", "night-consecutive" -> later(30, () -> prepareRewind(mode));
            case "night-rewind-restart", "night-stale-restart" -> later(30,
                () -> completeRewind(mode.equals("night-rewind-restart")));
            case "night-consecutive-restart" -> later(30, this::completeConsecutiveRewind);
            case "blocked-journal" -> later(30, this::blockedJournal);
            default -> later(30, () -> crashAfterTakeover(mode));
        }
    }

    private Location bed(int x) {
        return bed(world, x);
    }

    private void notices() {
        first.addAttachment(this, "sleepsync.notify.title", false);
        second.addAttachment(this, "sleepsync.notify.chat", false);
        first.showBossBar(BossBar.bossBar(Component.text("Other plugin"), 1, BossBar.Color.BLUE, BossBar.Overlay.PROGRESS));
        atNight(() -> {
            markNoticeWarp = true;
            sleep(first, firstBed);
            await("warp clock rate", 100, () -> rate() != 1.5f, () -> later(22, () -> {
                first.sendMessage(Component.text("Before cancel"));
                check(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "sleepsync cancel " + world.getName()),
                    "cancel command unavailable");
                check(rate() == 1.5f, "warp was not cancelled");
                first.sendMessage(Component.text("After cancel"));
                getLogger().info("SLEEPSYNC_NOTICES_PASS");
                later(10, Bukkit::shutdown);
            }));
        });
    }

    private Location bed(World world, int x) {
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
                        later(5, this::naturalProtection);
                    });
            });
        });
    }

    private void weather() {
        String previous = weatherConfig();
        check(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "sleepsync protection activate " + world.getName()
            + " " + first.getName()) && skips(first) == 3, "could not establish a Night Protection baseline");
        world.setClockRate(clock, 1.5f);
        world.setFullTime(clock, world.getFullTime(clock) / 24000 * 24000 + 4500);
        world.setClockPaused(clock, true);
        world.setGameRule(GameRules.PLAYERS_SLEEPING_PERCENTAGE, 100);
        check(second.performCommand("sleepsync insomnia on"), "awake player could not opt in to shared rest");
        second.addAttachment(this, "sleepsync.notify.chat", false);
        String legacy = "{weather: '<aqua>Probe storm cleared in <world>.</aqua>'}";
        List<WeatherCase> cases = List.of(
            new WeatherCase(true, true, false, false, legacy, "Probe storm cleared in world."),
            new WeatherCase(true, true, true, true, legacy, "weather clearing was declined, rain and thunder remain"),
            new WeatherCase(true, false, false, false, legacy, "Probe storm cleared in world."),
            new WeatherCase(false, true, false, false, "{}", "The thunder in world has cleared."),
            new WeatherCase(true, false, false, false,
                "{weather: 'Probe storm cleared', weather-rain: 'Probe rain cleared in <world>.'}",
                "Probe rain cleared in world."),
            new WeatherCase(true, false, false, false, "{weather: '', weather-rain: 'Probe rain cleared'}", ""),
            new WeatherCase(true, true, true, false, legacy, "weather clearing was declined, rain remains"),
            new WeatherCase(true, true, false, true, legacy, "weather clearing was declined, thunder remains"),
            new WeatherCase(false, true, false, true, legacy, "weather clearing was declined, thunder remains"),
            new WeatherCase(true, false, true, false, "{weather: ''}", "weather clearing was declined, rain remains"));
        weatherCases(previous, cases, 0);
    }

    private void weatherCases(String previous, List<WeatherCase> cases, int index) {
        if (index == cases.size()) {
            check(weatherNotices(second).isEmpty(), "weather chat ignored notification permission");
            check(first.isSleeping(), "vetoed daytime sleeper left before the night check");
            long night = world.getFullTime(clock) / 24000 * 24000 + 13000;
            world.setFullTime(clock, night);
            world.setClockPaused(clock, false);
            later(3, () -> {
                sleep(second, secondBed);
                await("independent night completion after daytime veto", 200,
                    () -> !first.isSleeping() && !second.isSleeping()
                        && world.getFullTime(clock) >= night + 11000 && rate() == 1.5f,
                    () -> {
                        check(skips(first) == 0 && skips(second) == 1, "night completion did not credit Night Protection");
                        getLogger().info("SLEEPSYNC_WEATHER_PASS");
                        Bukkit.shutdown();
                    });
            });
            return;
        }
        WeatherCase test = cases.get(index);
        writeWeatherConfig(previous.replace("  time-warp:", """
              weather:
                clear-rain: %b
                clear-thunder: %b
              time-warp:""".indent(2).stripTrailing().formatted(test.rain(), test.thunder()))
            + "\nmessages: " + test.templates() + "\n");
        world.setStorm(true);
        world.setThundering(true);
        world.setWeatherDuration(6000);
        world.setThunderDuration(6000);
        Runnable next = () -> weatherCases(previous, cases, index + 1);
        await("daytime thunder to darken the sky", 250, () -> !world.isDayTime(),
            () -> later(10, () -> weatherAttempt(test, true, () -> {
                if (test.vetoRain() && test.vetoThunder()) {
                    check(first.isSleeping(), "vetoed sleeper left bed before the reentry check");
                    world.setThundering(false);
                    world.setThundering(true);
                    world.setThunderDuration(6000);
                    weatherAttempt(test, false, () -> {
                        check(first.isSleeping(), "the new weather episode required bed reentry");
                        first.wakeup(false);
                        later(5, () -> weatherAttempt(cases.getFirst(), true, next));
                    });
                } else {
                    if (index + 1 < cases.size() && first.isSleeping()) first.wakeup(false);
                    later(5, next);
                }
            })));
    }

    private void weatherAttempt(WeatherCase test, boolean enterBed, Runnable next) {
        int beforeNotices = weatherNotices(first).size();
        long beforeTime = world.getFullTime(clock);
        String beforeProtection = String.join(",", nightFields());
        weatherCase = test;
        rainAttempts = 0;
        thunderAttempts = 0;
        weatherTimeSkips = 0;
        second.setStatistic(Statistic.TIME_SINCE_REST, 500);
        check(world.hasStorm() && world.isThundering() && !world.isDayTime(), "storm unavailable for " + test);
        int started = Bukkit.getCurrentTick();
        if (enterBed) sleep(first, firstBed);
        await("first weather setter event for " + test, 100, () -> rainAttempts != 0 || thunderAttempts != 0, () -> {
            int attemptTicks = Bukkit.getCurrentTick() - started;
            checkWeatherAttempts(test);
            // Once the attempted setters have run, put known timers on the vetoed fields.
            if (test.vetoRain()) world.setWeatherDuration(6000);
            if (test.vetoThunder()) world.setThunderDuration(6000);
            later(65, () -> {
                checkWeatherAttempts(test);
                check(world.hasStorm() == (!test.rain() || test.vetoRain())
                    && world.isThundering() == (!test.thunder() || test.vetoThunder()), "weather flags for " + test);
                check(!test.vetoRain() || world.getWeatherDuration() > 5900 && world.getWeatherDuration() < 6000,
                    "repeated setter disturbed vetoed rain duration");
                check(!test.vetoThunder() || world.getThunderDuration() > 5900 && world.getThunderDuration() < 6000,
                    "repeated setter disturbed vetoed thunder duration");
                check(weatherTimeSkips == 0 && world.getFullTime(clock) == beforeTime
                    && world.isClockPaused(clock) && rate() == 1.5f, "daytime weather sleep changed the clock");
                check(String.join(",", nightFields()).equals(beforeProtection), "daytime weather sleep changed Night Protection");
                boolean success = !test.vetoRain() && !test.vetoThunder();
                check(success ? !first.isSleeping() && insomnia(second) < 100 : insomnia(second) > 500,
                    "unexpected shared rest for " + test);
                List<String> all = weatherNotices(first);
                List<String> notices = all.subList(beforeNotices, all.size());
                int expectedNotices = test.notice().isEmpty() ? 0 : 1;
                check(notices.size() == expectedNotices
                        && (expectedNotices == 0 || notices.getFirst().contains(test.notice())),
                    "expected " + expectedNotices + " weather notices for " + test + ", got " + notices);
                getLogger().info("Weather probe " + test + ": rain/thunder attempts "
                    + rainAttempts + "/" + thunderAttempts + ", notices " + notices.size()
                    + ", first observed after " + attemptTicks + " ticks");
                weatherCase = null;
                next.run();
            });
        });
    }

    private void checkWeatherAttempts(WeatherCase test) {
        check(rainAttempts == (test.rain() ? 1 : 0) && thunderAttempts == (test.thunder() ? 1 : 0),
            "unexpected rain/thunder attempts " + rainAttempts + "/" + thunderAttempts + " for " + test
                + " (sleeping=" + first.isSleeping() + ", rain=" + world.hasStorm()
                + ", thunder=" + world.isThundering() + ", daytime=" + world.isDayTime() + ")");
    }

    private List<String> weatherNotices(Player player) {
        try (var lines = Files.lines(Path.of(player.getName() + ".log"))) {
            return lines.filter(line -> line.startsWith("CHAT ") && (line.contains("has cleared.")
                || line.contains("Probe storm cleared") || line.contains("Probe rain cleared")
                || line.contains("weather clearing was declined"))).toList();
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private String weatherConfig() {
        try {
            return Files.readString(getDataFolder().toPath().getParent().resolve("SleepSync/config.yml"));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private void writeWeatherConfig(String config) {
        try {
            Files.writeString(getDataFolder().toPath().getParent().resolve("SleepSync/config.yml"), config);
            check(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "sleepsync reload"), "weather reload unavailable");
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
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
        return nightProgress(player, 1);
    }

    private int waited(Player player) {
        return nightProgress(player.getUniqueId(), 2);
    }

    private int nightProgress(java.util.UUID player, int offset) {
        String[] fields = nightFields();
        for (int i = 2; i < fields.length; i += 3) {
            if (fields[i].equals(player.toString())) return Integer.parseInt(fields[i + offset]);
        }
        return 0;
    }

    private Path stateFile() {
        return getDataFolder().toPath().getParent().resolve("SleepSync/state.properties");
    }

    private Properties savedState() {
        var state = new Properties();
        try (var input = Files.newInputStream(stateFile())) {
            state.load(input);
            return state;
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private String[] nightFields() {
        return savedState().getProperty("night." + world.getUID() + "/" + clock.getKey().asString(), "-1,-1").split(",");
    }

    private void prepareRewind(String mode) {
        world.setAutoSave(false);
        world.setClockRate(clock, 1.5f);
        commandTime(18, 13000);
        check(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "save-all flush"), "could not save the older clock");
        commandTime(20, 13000);
        later(5, () -> skipWithFirst(() -> {
            check(Long.parseLong(nightFields()[1]) == 20 && skips(first) == 1, "initial skip was not credited");
            check(protectionCommand("activate", second.getName()).stream().anyMatch(line -> line.contains("updated for")),
                "activation success feedback was missing");
            int sourceDay = mode.equals("night-consecutive") ? 21 : 22;
            commandTime(sourceDay, 13000);
            later(25, () -> {
                checkRewindProgress(1, 0, 20);
                sleep(first, firstBed);
                await("warp before interruption", 100, () -> rate() > 1.5f, () -> {
                    first.wakeup(false);
                    await("rate restored after interrupted warp", 50, () -> rate() == 1.5f,
                        () -> applyRewind(mode, sourceDay));
                });
            });
        }));
    }

    private void applyRewind(String mode, int sourceDay) {
        checkRewindProgress(1, 0, 20);
        denyTimeChange = true;
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "minecraft:time set " + (17 * 24000 + 13000));
        denyTimeChange = false;
        later(25, () -> {
            check(Math.floorDiv(world.getFullTime(clock), 24000) == sourceDay, "declined command changed Paper's clock");
            checkRewindProgress(1, 0, 20);
            boolean consecutive = mode.equals("night-consecutive");
            int destinationDay = consecutive ? 16 : 17;
            commandTime(destinationDay, 13000);
            later(25, () -> {
                checkRewindProgress(1, 0, destinationDay - 1);
                if (consecutive) {
                    skipWithFirst(this::saveFirstRewindAndRewindAgain);
                    return;
                }
                if (mode.equals("night-rewind")) {
                    check(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "save-all flush"), "could not save the rewind");
                }
                getLogger().info("SLEEPSYNC_REWIND_READY");
            });
        });
    }

    private void saveFirstRewindAndRewindAgain() {
        checkRewindProgress(2, 1, 16);
        check(Math.floorDiv(world.getFullTime(clock), 24000) == 17, "first rewind did not reach day 17");
        check(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "save-all flush"), "could not save the first rewind");
        commandTime(12, 13000);
        later(5, () -> {
            checkRewindProgress(2, 1, 11);
            getLogger().info("SLEEPSYNC_REWIND_READY");
        });
    }

    private void completeConsecutiveRewind() {
        check(Math.floorDiv(world.getFullTime(clock), 24000) == 17, "Paper did not load the first rewind's save");
        checkRewindProgress(2, 1, 16);
        check(nightFields()[0].equals("-1"), "restart retained interrupted natural-night observation");
        commandTime(16, 13000);
        later(5, () -> skipWithFirst(() -> {
            checkRewindProgress(2, 1, 16);
            commandTime(17, 13000);
            later(5, () -> skipWithFirst(() -> {
                checkRewindProgress(3, 2, 17);
                finishRewindProbe();
            }));
        }));
    }

    private void completeRewind(boolean saved) {
        int day = saved ? 17 : 18;
        check(Math.floorDiv(world.getFullTime(clock), 24000) == day, "Paper loaded the wrong clock snapshot");
        checkRewindProgress(1, 0, saved ? 16 : 20);
        skipWithFirst(() -> {
            if (!saved) {
                checkRewindProgress(1, 0, 20);
                finishRewindProbe();
                return;
            }
            checkRewindProgress(2, 1, 17);
            commandTime(17, 13000);
            later(5, () -> skipWithFirst(() -> {
                checkRewindProgress(2, 1, 17);
                world.setClockRate(clock, 200);
                commandTime(18, 6500);
                await("fully observed natural night after rewind", 160, () -> waited(second) == 2, () -> {
                    world.setClockRate(clock, 1.5f);
                    checkRewindProgress(2, 2, 18);
                    verifyFailedProtectionCommands();
                    finishRewindProbe();
                });
            }));
        });
    }

    private void checkRewindProgress(int firstSkips, int secondWaited, long resolved) {
        check(skips(first) == firstSkips && skips(second) == 3 && waited(second) == secondWaited
            && Long.parseLong(nightFields()[1]) == resolved,
            "unexpected Night Protection progress at clock " + world.getFullTime(clock) + " " + List.of(nightFields()));
    }

    private void skipWithFirst(Runnable after) {
        sleep(first, firstBed);
        await("single-sleeper sunrise", 180, () -> !first.isSleeping() && world.getTime() < 8 && rate() == 1.5f,
            () -> later(3, after));
    }

    private void commandTime(int day, int timeOfDay) {
        long time = day * 24000L + timeOfDay;
        check(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "minecraft:time set " + time), "time command unavailable");
        check(world.getFullTime(clock) == time, "time command did not set the absolute clock to " + time);
    }

    private List<String> protectionCommand(String action, String target) {
        List<String> feedback = new ArrayList<>();
        var sender = Bukkit.createCommandSender(message -> feedback.add(PlainTextComponentSerializer.plainText().serialize(message)));
        check(Bukkit.dispatchCommand(sender, "sleepsync protection " + action + " " + world.getName() + " " + target),
            "Night Protection command unavailable");
        return feedback;
    }

    private void verifyFailedProtectionCommands() {
        List<String> status = protectionCommand("status", first.getName());
        check(status.stream().anyMatch(line -> line.contains("2/3 single-sleeper skips")), "unexpected status " + status);
        check(!first.hasPermission("sleepsync.protection.manage"), "test player has administrative permission");
        Bukkit.dispatchCommand(first, "sleepsync protection reset");
        check(protectionCommand("status", first.getName()).equals(status), "unprivileged reset changed live status");
        Path temp = stateFile().resolveSibling("state.properties.tmp");
        try {
            Path child = Files.writeString(Files.createDirectory(temp).resolve("blocked"), "");
            for (String action : List.of("activate", "reset", "deactivate")) {
                List<String> feedback = protectionCommand(action, first.getName());
                check(feedback.equals(List.of("SleepSync could not save the Night Protection change.")),
                    "unexpected " + action + " feedback " + feedback);
                check(protectionCommand("status", first.getName()).equals(status), "failed " + action + " changed live status");
                checkRewindProgress(2, 2, 18);
            }
            Files.delete(child);
            Files.delete(temp);
            List<String> feedback = protectionCommand("deactivate", first.getUniqueId().toString());
            check(feedback.stream().anyMatch(line -> line.contains("updated for")) && skips(first) == 0,
                "successful deactivation did not publish the persisted reset " + feedback);

            Path config = stateFile().resolveSibling("config.yml");
            Files.writeString(config, Files.readString(config).replace("persist-state: true", "persist-state: false"));
            check(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "sleepsync reload"), "reload command unavailable");
            child = Files.writeString(Files.createDirectory(temp).resolve("blocked"), "");
            feedback = protectionCommand("activate", first.getName());
            check(feedback.stream().anyMatch(line -> line.contains("updated for"))
                && feedback.stream().anyMatch(line -> line.contains("3/3 single-sleeper skips")) && skips(first) == 0,
                "in-memory activation did not work with writing blocked " + feedback);
            Files.delete(child);
            Files.delete(temp);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private void finishRewindProbe() {
        getLogger().info("SLEEPSYNC_REWIND_PASS");
        Bukkit.shutdown();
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

    private void crashAfterTakeover(String mode) {
        // The explicit flush still saves this world. Keep the later changes out of autosaves.
        world.setAutoSave(false);
        atNight(() -> {
            sleep(first, firstBed);
            await("warp before takeover", 100, () -> rate() > 1.5f, () -> {
                check(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "save-all flush"), "warp save unavailable");
                world.setClockRate(clock, EXTERNAL_RATE);
                later(25, () -> {
                    check(rate() == EXTERNAL_RATE, "SleepSync overwrote the external rate during takeover");
                    check(hasClockEvidence(), "SleepSync retired evidence for the saved warp during takeover");
                    first.wakeup(false);
                    switch (mode) {
                        case "saved-takeover" -> saveExternalRate();
                        case "later-warp" -> {
                            long tomorrow = (world.getFullTime(clock) / 24000 + 1) * 24000;
                            world.setFullTime(clock, tomorrow + 13000);
                            later(5, () -> {
                                check(rate() == EXTERNAL_RATE, "the later warp lost its original rate");
                                sleep(first, firstBed);
                                await("later warp", 100, () -> rate() > EXTERNAL_RATE,
                                    () -> getLogger().info("SLEEPSYNC_TAKEOVER_PASS"));
                            });
                        }
                        default -> getLogger().info("SLEEPSYNC_TAKEOVER_PASS");
                    }
                });
            });
        });
    }

    private void blockedJournal() {
        atNight(() -> {
            sleep(first, firstBed);
            later(45, () -> {
                check(rate() == 1.5f && world.getTime() < 13200, "clock advanced at an unjournaled warp rate");
                check(Files.notExists(stateFile()), "the blocked journal was unexpectedly written");
                getLogger().info("SLEEPSYNC_BLOCKED_JOURNAL_PASS");
                Bukkit.shutdown();
            });
        });
    }

    private void saveExternalRate() {
        world.save();
        later(25, () -> {
            check(hasClockEvidence(), "a world-only save retired evidence for the shared clock");
            check(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "save-all"), "external rate save unavailable");
            await("retirement after the shared clock save", 100, () -> !hasClockEvidence(), () -> {
                check(rate() == EXTERNAL_RATE, "SleepSync changed the saved external rate");
                getLogger().info("SLEEPSYNC_TAKEOVER_PASS");
                Bukkit.shutdown();
            });
        });
    }

    private boolean hasClockEvidence() {
        return savedState().stringPropertyNames().stream().anyMatch(key -> key.startsWith("clock."));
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

    private void sharedMembership() {
        String key = "night.shared/" + clock.getKey().asString();
        String original = "-1,-1," + first.getUniqueId() + ",1,1";
        checkSharedStatus("0/3 single-sleeper skips");
        protectionCommand("activate", first.getName());
        checkSharedStatus("3/3 single-sleeper skips");
        reloadMembership();
        check(original.equals(savedState().getProperty(key)), "memory-only changes erased saved progress");

        World secondary = createSecond();
        checkSharedStatus("1/2 single-sleeper skips", "3 night(s) until reset");
        check(Bukkit.unloadWorld(secondary, true), "could not unload the persistent member");
        reloadMembership();
        checkSharedStatus("1/3 single-sleeper skips");
        protectionCommand("deactivate", first.getName());
        checkSharedStatus("0/3 single-sleeper skips");
        check(original.equals(savedState().getProperty(key)), "temporary loss of persistence erased saved progress");
        secondary = createSecond();
        checkSharedStatus("0/2 single-sleeper skips");
        check(!savedState().getProperty(key, "").contains(first.getUniqueId().toString()),
            "returning member replaced live progress with the older saved streak");
        verifyReloadSleep(secondary, key);
    }

    private void verifyMembershipStartup() {
        check(Bukkit.getWorld("second") != null, "the second world was unavailable at startup");
        checkSharedStatus("1/2 single-sleeper skips", "3 night(s) until reset");
        check(("-1,-1," + first.getUniqueId() + ",1,1").equals(savedState().getProperty("night.shared/" + clock.getKey())),
            "startup rewrote the saved streak");
        getLogger().info("SLEEPSYNC_MEMBERSHIP_PASS");
        Bukkit.shutdown();
    }

    private World createSecond() {
        World secondary = new WorldCreator("second").type(WorldType.FLAT).createWorld();
        check(secondary != null && secondary.getFullTime(clock) == world.getFullTime(clock), "second clock is not shared");
        return secondary;
    }

    private void membershipConfig(boolean primaryPersists, boolean secondPersists, boolean secondEnabled) {
        try {
            Files.writeString(stateFile().resolveSibling("config.yml"), membershipSettings(primaryPersists, secondPersists, secondEnabled));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    static String membershipSettings(boolean primaryPersists, boolean secondPersists, boolean secondEnabled) {
        return """
                config-version: 1
                debug: true
                defaults:
                  sleep:
                    warmup-seconds: 0
                    participation-seconds: 2
                  time-warp:
                    duration-seconds: 2
                  night-protection:
                    cooldown-nights: 2
                    persist-state: %s
                worlds:
                  second:
                    enabled: %s
                    night-protection:
                      cooldown-nights: 4
                      max-consecutive-single-sleeper-skips: 2
                      persist-state: %s
                """.formatted(primaryPersists, secondEnabled, secondPersists);
    }

    private void reloadMembership() {
        check(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "sleepsync reload"), "reload command unavailable");
    }

    private void checkSharedStatus(String... expected) {
        String status = String.join(" ", protectionCommand("status", first.getName()));
        for (String text : expected) check(status.contains(text), "unexpected shared protection status " + status);
    }

    private void verifyReloadSleep(World secondary, String key) {
        membershipConfig(true, true, false);
        reloadMembership();
        secondary.setGameRule(GameRules.PLAYERS_SLEEPING_PERCENTAGE, 100);
        Location bed = bed(secondary, 8);
        second.teleport(bed.clone().add(3, 0.55, 0.5));
        atNight(() -> {
            sleep(first, bed);
            later(45, () -> {
                check(first.isSleeping() && rate() == 1.5f, "disabled world did not leave the player sleeping");
                membershipConfig(true, true, true);
                watchReloadSleep = true;
                int adoptedAt = Bukkit.getCurrentTick();
                reloadMembership();
                // Reload once more while the world stays enabled. The first adoption time must survive.
                later(25, () -> {
                    check(reloadSleepAttempts == 0, "adopted sleeper qualified before their participation time");
                    reloadMembership();
                    String expectedStreak = first.getUniqueId() + ",1,0";
                    await("adopted sleeper completes one night", 140,
                        () -> !first.isSleeping() && world.getTime() < 8 && rate() == 1.5f
                            && savedState().getProperty(key, "").contains(expectedStreak), () -> {
                            int elapsed = reloadSleepTick - adoptedAt;
                            check(reloadSleepAttempts == 1 && elapsed >= 40 && elapsed < 65,
                                "adopted sleep participation was not preserved across reloads: " + elapsed);
                            getLogger().info("SLEEPSYNC_MEMBERSHIP_PASS");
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
        if (weatherCase != null) weatherTimeSkips++;
        if (watchReloadSleep && event.getSkipReason() == ClockTimeSkipEvent.SkipReason.NIGHT_SKIP) {
            reloadSleepAttempts++;
            reloadSleepTick = Bukkit.getCurrentTick();
        }
        if (denyNight && event.getSkipReason() == ClockTimeSkipEvent.SkipReason.NIGHT_SKIP) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW)
    public void weatherChange(WeatherChangeEvent event) {
        if (weatherCase == null || event.getWorld() != world || event.toWeatherState()
            || event.getCause() != WeatherChangeEvent.Cause.PLUGIN) return;
        rainAttempts++;
        if (weatherCase.vetoRain()) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOW)
    public void thunderChange(ThunderChangeEvent event) {
        if (weatherCase == null || event.getWorld() != world || event.toThunderState()
            || event.getCause() != ThunderChangeEvent.Cause.PLUGIN) return;
        thunderAttempts++;
        if (weatherCase.vetoThunder()) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void declineTimeChange(ClockTimeSkipEvent event) {
        if (denyTimeChange) event.setCancelled(true);
        if (markNoticeWarp && event.getSkipReason() == ClockTimeSkipEvent.SkipReason.NIGHT_SKIP) {
            markNoticeWarp = false;
            later(1, () -> first.sendMessage(Component.text("Tick after warp started")));
        }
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




