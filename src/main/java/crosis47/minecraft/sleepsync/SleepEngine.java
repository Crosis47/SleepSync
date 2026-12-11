package crosis47.minecraft.sleepsync;

import io.papermc.paper.event.world.WorldGameRuleChangeEvent;
import io.papermc.paper.world.WorldClock;
import java.io.IOException;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.GameRules;
import org.bukkit.NamespacedKey;
import org.bukkit.Statistic;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerBedEnterEvent;
import org.bukkit.event.player.PlayerBedLeaveEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.weather.ThunderChangeEvent;
import org.bukkit.event.weather.WeatherChangeEvent;
import org.bukkit.event.world.ClockTimeSkipEvent;
import org.bukkit.event.world.TimeSkipEvent;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.scheduler.BukkitTask;

final class SleepEngine implements Listener {
    private static final NamespacedKey OVERWORLD_CLOCK = NamespacedKey.minecraft("overworld");
    private final SleepSync plugin;
    private final StateStore state;
    private final boolean shared;
    private final Map<UUID, RestWorld> worlds = new LinkedHashMap<>();
    private final Map<String, Domain> domains = new LinkedHashMap<>();
    private Settings settings;
    private BukkitTask tracker;
    private ClockTimeSkipEvent proposedSkip;
    private Session settingTime;
    private boolean stopping;
    private int lastSaveWarning;
    private boolean saveWarning;

    SleepEngine(SleepSync plugin, StateStore state, Settings settings, boolean shared) {
        this.plugin = plugin;
        this.state = state;
        this.settings = settings;
        this.shared = shared;
    }

    private static final class RestWorld {
        private final World world;
        private final Domain domain;
        private final Map<UUID, Integer> beds = new HashMap<>();
        private Settings.WorldSettings rules;
        private Session clearingWeather;
        private boolean weatherAttempted;
        private String lastPlayer = "";
        private int lastSleepers = -1;
        private int lastRequired = -1;

        RestWorld(World world, Domain domain, Settings.WorldSettings rules) {
            this.world = world;
            this.domain = domain;
            this.rules = rules;
        }

        boolean enabled() {
            return rules.enabled() && world.getEnvironment() == World.Environment.NORMAL && !world.isFixedTime()
                && domain.clock.getKey().equals(OVERWORLD_CLOCK);
        }

        boolean daytimeVanilla() {
            return rules.weather().daytime() == Settings.DaytimeStorm.VANILLA && !WarpPlan.night(world.getFullTime());
        }
    }

    private static final class Domain {
        private final String key;
        private final WorldClock clock;
        private final Map<UUID, RestWorld> worlds = new LinkedHashMap<>();
        private NightState night = NightState.EMPTY;
        private NightState dormantNight = NightState.EMPTY;
        private TimeChange timeChange;
        private Settings.Protection protection;
        private int enabledWorlds;
        private Session session;
        private PaperClockSave clockSave;
        private boolean clockSaveUnavailable;
        private boolean clockSaveWarning;
        private boolean retirementDue;
        private boolean queued;
        private boolean hadBeds;
        private boolean suppressed;
        private boolean sampled;
        private long lastTime;
        private float lastRate;
        private boolean lastAdvancing;
        private int lastTick;

        Domain(String key, WorldClock clock) {
            this.key = key;
            this.clock = clock;
        }

        RestWorld representative() {
            return worlds.values().iterator().next();
        }

        boolean managed() {
            return enabledWorlds > 0;
        }

        boolean blocked() {
            return enabledWorlds < worlds.size();
        }
    }

    private record Population(int eligible, int present, int sleeping, Set<UUID> rested) {}
    private record TimeChange(ClockTimeSkipEvent event, long before, Instant saveBefore, NightState.SavedClock savedClock) {}
    private record WeatherOutcome(boolean rainRequested, boolean thunderRequested,
                                  boolean rainRemaining, boolean thunderRemaining) {
        String successMessage() {
            if (rainRequested && !thunderRequested) return "weather-rain";
            if (thunderRequested && !rainRequested) return "weather-thunder";
            return "weather";
        }

        String declinedReason() {
            if (rainRemaining && thunderRemaining) return "weather clearing was declined, rain and thunder remain";
            if (rainRemaining) return "weather clearing was declined, rain remains";
            if (thunderRemaining) return "weather clearing was declined, thunder remains";
            return null;
        }
    }
    private record Conditions(Population local, int required, boolean solo) {
        boolean met() {
            return local.sleeping() >= required;
        }

        boolean rested() {
            return local.rested().size() >= required;
        }
    }

    private static final class Session {
        private final RestWorld source;
        private final long night;
        private final boolean weather;
        private final int began;
        private Set<UUID> qualifiedSleepers = Set.of();
        private final Map<UUID, Integer> dawnBeds = new HashMap<>();
        private final Messages.Delivery delivery = new Messages.Delivery();
        private Conditions conditions;
        private BukkitTask task;
        private WarpPlan plan;
        private int step;
        private int remainingSpan;
        private int shortestDuration;
        private int warpBegan;
        private int lastNotice;
        private long startTime;
        private long target;
        private long previousTime;
        private float originalRate;
        private float writtenRate;
        private StateStore.RateWrite rateWrite;
        private long timeWriteCap;
        private boolean externalTime;
        private boolean rainChanged;
        private boolean thunderChanged;

        Session(RestWorld source, long time, boolean weather, Conditions conditions) {
            this.source = source;
            this.night = WarpPlan.day(time);
            this.weather = weather;
            this.conditions = conditions;
            this.began = Bukkit.getCurrentTick();
            this.lastNotice = began - 20;
        }
    }

    Settings settings() {
        return settings;
    }

    void start() {
        for (World world : Bukkit.getWorlds()) registerWorld(world);
        for (Domain domain : domains.values()) reconcileDomain(domain);
        tracker = Bukkit.getScheduler().runTaskTimer(plugin, this::track, 1, 20);
    }

    void stop() {
        stopping = true;
        if (tracker != null) tracker.cancel();
        for (Domain domain : domains.values()) {
            verifyTimeChange(domain);
            if (domain.session != null) finish(domain.session, "server stopping");
        }
        domains.clear();
        worlds.clear();
    }

    void reload(Settings replacement) {
        for (Domain domain : domains.values()) {
            if (domain.session != null) finish(domain.session, "configuration reloaded");
        }
        settings = replacement;
        for (Domain domain : domains.values()) {
            for (RestWorld world : domain.worlds.values()) {
                boolean enabled = world.enabled();
                Settings.Weather previousWeather = world.rules.weather();
                world.rules = settings.forWorld(world.world);
                if (!world.rules.weather().equals(previousWeather)) world.weatherAttempted = false;
                if (!world.enabled()) world.beds.clear();
                else if (!enabled) seedBeds(world);
            }
            domain.suppressed = false;
            reconcileDomain(domain);
        }
    }

    private Domain registerWorld(World world) {
        WorldClock clock = world.getDefaultClock();
        if (clock == null || worlds.containsKey(world.getUID())) return null;
        String key = key(world, clock);
        Domain domain = domains.computeIfAbsent(key, ignored -> new Domain(key, clock));
        RestWorld local = new RestWorld(world, domain, settings.forWorld(world));
        domain.worlds.put(world.getUID(), local);
        worlds.put(world.getUID(), local);
        if (domain.session != null) finish(domain.session, "clock membership changed");
        if (domain.worlds.size() == 1) recover(domain);
        if (local.enabled()) seedBeds(local);
        return domain;
    }

    private void seedBeds(RestWorld local) {
        int entered = Bukkit.getCurrentTick();
        for (Player player : local.world.getPlayers()) {
            if (player.isSleeping()) local.beds.putIfAbsent(player.getUniqueId(), entered);
        }
    }

    private void reconcileDomain(Domain domain) {
        boolean initial = domain.protection == null;
        boolean wasPersistent = !initial && domain.protection.persist();
        updateDomainRules(domain);
        if (initial) {
            // Resolve the saved boundary against the clock at registration, even if adoption comes later.
            NightState savedNight = state.night(domain.key);
            long time = domain.representative().world.getFullTime(domain.clock);
            Instant save = null;
            if (savedNight.rewind() != null) {
                NightState.SavedClock saved = observeSavedClock(domain, clockLastSaved(domain));
                if (saved != null && saved.time() == time) save = saved.timestamp();
            }
            domain.dormantNight = savedNight.resume(time, save);
        }
        if (!wasPersistent && domain.protection.persist()) {
            NightState adopted = domain.dormantNight.equals(NightState.EMPTY) ? domain.night : domain.dormantNight;
            domain.dormantNight = NightState.EMPTY;
            updateNight(domain, adopted);
        }
        queue(domain);
    }

    private String key(World world, WorldClock clock) {
        return (shared ? "shared/" : world.getUID() + "/") + clock.getKey().asString();
    }

    private void recover(Domain domain) {
        StateStore.Recovery recovery = state.recovery(domain.key);
        if (recovery.writes().isEmpty()) return;
        StateStore.ClockSnapshot saved = savedClock(domain);
        if (saved == null) return;
        World world = domain.representative().world;
        try {
            Set<Float> originals = recovery.originals(saved);
            if (saved.equals(liveClock(domain))) {
                if (originals.size() == 1) {
                    world.setClockRate(domain.clock, originals.iterator().next());
                    plugin.getLogger().info("Recovered the interrupted clock rate for " + world.getName());
                } else if (originals.size() > 1) {
                    plugin.getLogger().warning("Conflicting original clock rates for " + domain.key + "; leaving the rate unchanged");
                }
            }
            // The recovered rate is only in memory until Paper writes it.
            state.journal(domain.key, recovery.retaining(saved, null));
        } catch (IOException | RuntimeException error) {
            plugin.getLogger().log(Level.SEVERE, "Clock recovery failed for " + domain.key, error);
        }
    }

    private StateStore.ClockSnapshot liveClock(Domain domain) {
        World world = domain.representative().world;
        return new StateStore.ClockSnapshot(world.getFullTime(domain.clock), world.getClockRate(domain.clock));
    }

    private StateStore.ClockSnapshot savedClock(Domain domain) {
        if (domain.clockSaveUnavailable) return null;
        try {
            return clockSave(domain).read(domain.clock.getKey().asString());
        } catch (IOException | ReflectiveOperationException | RuntimeException | LinkageError error) {
            warnClockSave(domain, error);
            return null;
        }
    }

    private Instant clockLastSaved(Domain domain) {
        if (domain.clockSaveUnavailable) return null;
        try {
            return clockSave(domain).lastSaved();
        } catch (IOException | ReflectiveOperationException | RuntimeException | LinkageError error) {
            warnClockSave(domain, error);
            return null;
        }
    }

    private NightState.SavedClock observeSavedClock(Domain domain, Instant timestamp) {
        if (timestamp == null || timestamp.equals(Instant.MIN)) return null;
        // Pair the clock contents with the same completed save used as the rewind watermark.
        StateStore.ClockSnapshot saved = savedClock(domain);
        if (saved == null || !timestamp.equals(clockLastSaved(domain))) return null;
        return new NightState.SavedClock(saved.time(), timestamp);
    }

    private PaperClockSave clockSave(Domain domain) throws ReflectiveOperationException {
        if (domain.clockSave == null) domain.clockSave = new PaperClockSave(domain.representative().world, shared);
        return domain.clockSave;
    }

    private void warnClockSave(Domain domain, Throwable error) {
        if (domain.clockSave == null) domain.clockSaveUnavailable = true;
        if (!domain.clockSaveWarning) {
            domain.clockSaveWarning = true;
            plugin.getLogger().log(Level.WARNING, "Could not verify the saved clock for " + domain.key
                + ". Retaining recovery evidence.", error);
        }
    }

    private void updateDomainRules(Domain domain) {
        var managed = domain.worlds.values().stream().filter(RestWorld::enabled).toList();
        domain.enabledWorlds = managed.size();
        Settings.Protection base = domain.representative().rules.protection();
        if (!shared) {
            domain.protection = base;
            return;
        }

        // Players on the same clock use the lowest skip limit and longest wait.
        int limit = Integer.MAX_VALUE;
        int cooldownNights = 1;
        boolean solo = true;
        boolean persist = false;
        for (RestWorld world : managed) {
            Settings.Protection rules = world.rules.protection();
            if (!rules.enabled()) continue;
            limit = Math.min(limit, rules.limit());
            cooldownNights = Math.max(cooldownNights, rules.cooldownNights());
            solo &= rules.soloExempt();
            persist |= rules.persist();
        }
        domain.protection = limit == Integer.MAX_VALUE
            ? new Settings.Protection(false, base.limit(), base.cooldownNights(), base.soloExempt(), false)
            : new Settings.Protection(true, limit, cooldownNights, solo, persist);
    }

    private void queue(Domain domain) {
        if (stopping || domain.queued) return;
        domain.queued = true;
        Bukkit.getScheduler().runTask(plugin, () -> {
            domain.queued = false;
            if (domains.get(domain.key) == domain) refresh(domain);
        });
    }

    private void changed(World world) {
        RestWorld local = worlds.get(world.getUID());
        if (local != null && (local.domain.session != null || local.domain.hadBeds || !local.beds.isEmpty())) {
            queue(local.domain);
        }
    }

    private boolean eligible(Player player, RestWorld world) {
        Settings.Exclusions exclusions = world.rules.exclusions();
        boolean afk = exclusions.afk() && settings.afk() != Settings.Afk.OFF && !player.isSleeping()
            && player.getIdleDuration().getSeconds() >= settings.inactivitySeconds();
        GameMode mode = player.getGameMode();
        return player.isOnline() && !player.isDead() && !player.isSleepingIgnored()
            && exclusions.eligible(afk, mode == GameMode.CREATIVE, mode == GameMode.SPECTATOR,
                exclusions.permission() && player.hasPermission("sleepsync.sleep.exempt"));
    }

    private Population population(RestWorld world, boolean nightSkip) {
        int present = 0;
        int eligible = 0;
        int sleeping = 0;
        Set<UUID> rested = new HashSet<>();
        int now = Bukkit.getCurrentTick();
        for (Player player : world.world.getPlayers()) {
            if (!eligible(player, world)) continue;
            present++;
            UUID id = player.getUniqueId();
            if (nightSkip && world.domain.night.streak(id).waiting(world.domain.protection)) continue;
            eligible++;
            Session session = world.domain.session;
            Integer entered = player.isSleeping() ? world.beds.get(id)
                : session == null ? null : session.dawnBeds.get(id);
            if (entered == null) continue;
            sleeping++;
            if (now - entered >= world.rules.sleep().participation()) rested.add(id);
        }
        return new Population(eligible, present, sleeping, rested);
    }

    private Map<RestWorld, Population> populations(Domain domain, boolean nightSkip) {
        Map<RestWorld, Population> result = new LinkedHashMap<>();
        for (RestWorld world : domain.worlds.values()) {
            if (world.enabled()) result.put(world, population(world, nightSkip));
        }
        return result;
    }

    private Conditions conditions(RestWorld world, Population local, int present) {
        boolean solo = world.domain.protection.soloExempt() && present <= 1;
        return new Conditions(local, world.rules.sleep().threshold().required(local.eligible()), solo);
    }

    private void refresh(Domain domain) {
        boolean beds = false;
        for (RestWorld world : domain.worlds.values()) {
            world.beds.keySet().removeIf(id -> {
                Player player = Bukkit.getPlayer(id);
                return player == null || player.getWorld() != world.world || player.isDead() || !player.isSleeping();
            });
            beds |= !world.beds.isEmpty();
            if (world.beds.isEmpty()) {
                world.lastSleepers = -1;
                world.weatherAttempted = false;
            }
        }
        domain.hadBeds = beds;
        if (!beds) domain.suppressed = false;
        Session session = domain.session;
        if (session == null && (!beds || domain.suppressed)) return;
        long time = domain.representative().world.getFullTime(domain.clock);
        boolean isNight = session == null ? WarpPlan.night(time) : !session.weather;
        var populations = populations(domain, isNight);
        int present = populations.values().stream().mapToInt(Population::present).sum();
        if (session != null) {
            Population local = populations.get(session.source);
            if (local == null) {
                finish(session, "world disabled");
                return;
            }
            session.conditions = conditions(session.source, local, present);
            if (!session.conditions.met() && session.source.rules.sleep().cancel()) {
                finish(session, "sleep requirement changed");
                return;
            }
            if (session.conditions.rested()) session.qualifiedSleepers = local.rested();
            adjustWarp(session);
            return;
        }

        for (var entry : populations.entrySet()) {
            RestWorld world = entry.getKey();
            Population local = entry.getValue();
            if (local.sleeping() == 0) continue;
            boolean weather = !isNight && world.world.isThundering() && !world.daytimeVanilla();
            if (!isNight && !weather) continue;
            Conditions conditions = conditions(world, local, present);
            if (!weather || !world.weatherAttempted) reportParticipation(world, conditions);
            if (!conditions.met() || !canStart(world, weather)) continue;
            Session next = new Session(world, time, weather, conditions);
            domain.session = next;
            if (conditions.rested()) next.qualifiedSleepers = local.rested();
            next.originalRate = world.world.getClockRate(domain.clock);
            next.writtenRate = next.originalRate;
            next.task = Bukkit.getScheduler().runTaskTimer(plugin, () -> tickSafely(next), 1, 1);
            break;
        }
    }

    private boolean advancing(RestWorld local) {
        return daylight(local) && !local.world.isClockPaused(local.domain.clock);
    }

    private boolean daylight(RestWorld local) {
        RestWorld reference = shared ? worlds.get(Bukkit.getWorlds().getFirst().getUID()) : local;
        World world = reference == null ? Bukkit.getWorlds().getFirst() : reference.world;
        return Boolean.TRUE.equals(world.getGameRuleValue(GameRules.ADVANCE_TIME));
    }

    private boolean canStart(RestWorld local, boolean weather) {
        if (weather) {
            return !local.weatherAttempted && weatherAdvances(local.world)
                && (local.rules.weather().rain() && local.world.hasStorm()
                    || local.rules.weather().thunder() && local.world.isThundering());
        }
        if (local.domain.blocked()) return false;
        Settings.Warp warp = local.rules.warp();
        if (warp.mode() == Settings.Mode.TIME_WARP) {
            return advancing(local) && local.world.getClockRate(local.domain.clock) <= warp.maximumRate();
        }
        return (!warp.respectPaused() || !local.world.isClockPaused(local.domain.clock))
            && (!warp.respectDaylight() || daylight(local));
    }

    private boolean weatherAdvances(World world) {
        return Boolean.TRUE.equals(world.getGameRuleValue(GameRules.ADVANCE_WEATHER));
    }

    private void tickSafely(Session session) {
        Domain domain = session.source.domain;
        if (domain.session != session) return;
        try {
            tick(session);
            if (domain.retirementDue && domain.session == session) retireRecovery(domain);
        } catch (IOException | RuntimeException error) {
            plugin.getLogger().log(Level.SEVERE, "Sleep transition failed in " + session.source.world.getName(), error);
            finish(session, "clock or state error");
        }
    }

    private void tick(Session s) throws IOException {
        RestWorld local = s.source;
        World world = local.world;
        Domain domain = local.domain;
        verifyTimeChange(domain);
        int tick = Bukkit.getCurrentTick();
        long time = world.getFullTime(domain.clock);
        if (s.externalTime || !s.weather && Float.compare(world.getClockRate(domain.clock), s.writtenRate) != 0) {
            finish(s, "clock changed externally");
            return;
        }
        if (s.weather ? !weatherAdvances(world) : !canStart(local, false)) {
            finish(s, s.weather ? "weather progression disabled" : "clock or weather unavailable");
            return;
        }
        if (s.plan != null) {
            warpTick(s, time, tick);
            return;
        }
        if ((!s.weather && (!WarpPlan.night(time) || WarpPlan.day(time) != s.night))
            || s.weather && (!world.isThundering() || WarpPlan.night(time))) {
            finish(s, "sleep window ended");
            return;
        }

        int remaining = local.rules.sleep().warmup() - (tick - s.began);
        if (remaining > 0 || !s.conditions.rested()
            && (s.qualifiedSleepers.isEmpty() || local.rules.sleep().cancel())) {
            if (tick - s.lastNotice >= 20) {
                s.lastNotice = tick;
                int warmup = local.rules.sleep().warmup();
                show(s, "warmup", Math.max(remaining, 0), warmup == 0 ? 0 : 1 - (double) remaining / warmup, true, null);
            }
            if (remaining <= 0 && tick - s.began > local.rules.sleep().warmup() + 20
                && !domain.hadBeds && s.qualifiedSleepers.isEmpty()) finish(s, "no qualifying sleepers");
            return;
        }
        // Recheck the committed player state just before granting any benefit or acquiring the clock.
        refresh(domain);
        if (domain.session != s || !s.conditions.rested()
            && (s.qualifiedSleepers.isEmpty() || local.rules.sleep().cancel())) return;
        if (s.weather) {
            finish(s, null);
            return;
        }
        s.startTime = time;
        s.target = WarpPlan.nextMorning(time, local.rules.sleep().morning());
        ClockTimeSkipEvent permission = shared
            ? new ClockTimeSkipEvent(domain.clock, ClockTimeSkipEvent.SkipReason.NIGHT_SKIP, s.target - time)
            : new TimeSkipEvent(world, domain.clock, ClockTimeSkipEvent.SkipReason.NIGHT_SKIP, s.target - time);
        proposedSkip = permission;
        try {
            if (!permission.callEvent() || permission.getSkipAmount() != s.target - time) {
                finish(s, "another plugin changed the sleep transition");
                return;
            }
        } finally {
            proposedSkip = null;
        }
        if (domain.session != s) return;
        if (s.externalTime || world.getFullTime(domain.clock) != time
            || world.getClockRate(domain.clock) != s.originalRate || !canStart(local, false)) {
            finish(s, "clock changed during the sleep event");
            return;
        }
        refresh(domain);
        if (domain.session != s || !s.conditions.rested()
            && (s.qualifiedSleepers.isEmpty() || local.rules.sleep().cancel())) return;
        updateNight(domain, domain.night.interruptNatural());
        state.flush();
        if (local.rules.warp().mode() == Settings.Mode.INSTANT) {
            boolean success = advanceOnce(s);
            finish(s, success ? null : "clock adjustment was declined");
            return;
        }
        s.previousTime = time;
        s.warpBegan = tick;
        s.shortestDuration = duration(s);
        s.plan = WarpPlan.fit(s.target - time, s.shortestDuration, s.originalRate, s.originalRate,
            local.rules.warp().maximumRate(), local.rules.warp().easing());
        applyRate(s, time);
        s.lastNotice = tick;
        show(s, "warp", s.plan.ticks(), 0, true, null);
    }

    private int duration(Session session) {
        return session.source.rules.warp().duration(session.conditions.local().sleeping(),
            session.conditions.local().eligible());
    }

    private void adjustWarp(Session s) {
        Settings.Warp warp = s.source.rules.warp();
        if (s.plan == null || !warp.dynamic().enabled() || !warp.dynamic().adjust()) return;
        int duration = duration(s);
        if (duration >= s.shortestDuration) return;
        long current = s.source.world.getFullTime(s.source.domain.clock);
        if (current >= s.target) return;
        int elapsed = Bukkit.getCurrentTick() - s.warpBegan;
        int interval = warp.easing().interval();
        int revised = Math.max(3 * interval, duration - Math.max(0, elapsed));
        double acceleration = Math.max(warp.easing().acceleration(), 2.0 * interval / revised);
        Settings.Easing easing = new Settings.Easing(warp.easing().curve(), acceleration,
            Math.min(warp.easing().deceleration(), 1 - acceleration), interval);
        WarpPlan candidate = WarpPlan.fit(s.target - current, revised, s.writtenRate, s.originalRate,
            warp.maximumRate(), easing);
        if (candidate.ticks() + interval >= s.plan.ticks() - s.step) return;
        s.shortestDuration = duration;
        s.plan = candidate;
        s.step = -s.remainingSpan;
        // Hold the current rate until its scheduled update before applying the new profile.
    }

    private void warpTick(Session s, long time, int tick) throws IOException {
        if (!WarpPlan.consistentAdvance(time - s.previousTime, s.writtenRate) || time > s.target) {
            finish(s, "unexpected clock advancement");
            return;
        }
        s.previousTime = time;
        if (time == s.target) {
            refresh(s.source.domain);
            if (s.source.domain.session == s) {
                finish(s, null);
            }
            return;
        }
        s.step++;
        s.remainingSpan--;
        if (s.step >= s.plan.ticks() && s.target - time <= s.source.rules.warp().correction()) {
            refresh(s.source.domain);
            if (s.source.domain.session == s) {
                finish(s, advanceOnce(s) ? null : "clock adjustment was declined");
            }
            return;
        }
        if (s.remainingSpan <= 0) applyRate(s, time);
        if (tick - s.lastNotice >= 10) {
            s.lastNotice = tick;
            show(s, "warp", Math.max(1, s.plan.ticks() - s.step),
                (double) (time - s.startTime) / (s.target - s.startTime), true, null);
        }
    }

    private void applyRate(Session s, long time) throws IOException {
        int span = Math.min(s.plan.span(s.step), Math.toIntExact(s.target - time));
        float planned = s.step >= s.plan.ticks() ? Math.max(1, s.originalRate) : s.plan.rate(s.step);
        float proposed = WarpPlan.safeRate(planned, s.target - time, span);
        if (s.step >= s.plan.ticks() && s.target - time == 1) proposed = Math.nextDown(1.0f);
        s.remainingSpan = span;
        if (Float.compare(proposed, s.writtenRate) == 0) return;
        Domain domain = s.source.domain;
        StateStore.Recovery recovery = state.recovery(domain.key);
        StateStore.RateWrite write = proposed == s.originalRate ? null
            : new StateStore.RateWrite(s.originalRate, time, s.target + 2, proposed);
        // A later warp cannot replace evidence for a snapshot Paper may still load.
        if (domain.retirementDue) recovery = retainedRecovery(domain, recovery);
        state.journal(domain.key, write == null ? recovery : recovery.writing(write));
        domain.retirementDue = false;
        try {
            s.source.world.setClockRate(domain.clock, proposed);
        } finally {
            // Paper mutates the clock before it syncs players. Retain ownership even if sync throws.
            if (s.source.world.getClockRate(domain.clock) == proposed) {
                s.writtenRate = proposed;
                s.rateWrite = write;
            }
        }
    }

    private boolean advanceOnce(Session s) {
        World world = s.source.world;
        WorldClock clock = s.source.domain.clock;
        settingTime = s;
        s.timeWriteCap = s.target - world.getFullTime(clock);
        try {
            world.setFullTime(clock, s.target);
            return world.getFullTime(clock) == s.target;
        } finally {
            settingTime = null;
        }
    }

    private boolean restore(Session s) {
        if (s.rateWrite == null) return true;
        World world = s.source.world;
        Domain domain = s.source.domain;
        try {
            if (Float.compare(world.getClockRate(domain.clock), s.writtenRate) == 0) {
                world.setClockRate(domain.clock, s.originalRate);
            }
            // Relinquishing the live rate says nothing about the rate in Paper's last save.
            return true;
        } catch (RuntimeException error) {
            plugin.getLogger().log(Level.SEVERE, "Could not clean up SleepSync clock ownership in " + world.getName(), error);
            return false;
        }
    }

    private void finish(Session s, String reason) {
        Domain domain = s.source.domain;
        if (domain.session != s) return;
        domain.session = null;
        if (s.task != null) s.task.cancel();
        boolean restored = restore(s);
        s.delivery.close();
        if (!restored) reason = "clock cleanup failed";
        String message = "complete";
        if (reason == null && s.weather) {
            // Paper can reset weather timers even when another plugin vetoes the change.
            s.source.weatherAttempted = true;
            WeatherOutcome outcome = clearWeather(s);
            reason = outcome.declinedReason();
            message = outcome.successMessage();
        }
        if (settings.debug()) {
            plugin.getLogger().info(s.source.world.getName() + " sleep " + (reason == null ? "completed" : reason)
                + " at clock " + s.source.world.getFullTime(domain.clock) + (s.target == 0 ? "" : ", target " + s.target));
        }
        if (reason != null) {
            if (s.externalTime || reason.contains("clock") || reason.startsWith("another plugin")) {
                domain.suppressed = true;
            }
            show(s, "cancelled", 0, 0, false, reason);
            return;
        }
        if (!s.weather) {
            NightState before = domain.night;
            Settings.Protection rules = domain.protection;
            if (rules.enabled()) {
                updateNight(domain, before.skip(s.night, s.qualifiedSleepers, s.conditions.solo(), rules));
                announceProtection(domain, before);
            }
            clearWeather(s);
        }
        grantBenefits(s);
        show(s, message, 0, 1, false, null);
    }

    private void grantBenefits(Session s) {
        RestWorld local = s.source;
        World world = local.world;
        Settings.Insomnia insomnia = local.rules.insomnia();
        List<Player> players = world.getPlayers();
        for (Player player : players) {
            boolean sleeping = player.isSleeping() || s.dawnBeds.containsKey(player.getUniqueId());
            if (insomnia.resets(state.preference(player.getUniqueId()), eligible(player, local), sleeping)) {
                player.setStatistic(Statistic.TIME_SINCE_REST, 0);
            }
            if (player.isSleeping()) player.wakeup(false);
        }
    }

    private WeatherOutcome clearWeather(Session s) {
        RestWorld local = s.source;
        World world = local.world;
        Settings.Weather rules = local.rules.weather();
        boolean rainRequested = rules.rain() && world.hasStorm();
        boolean thunderRequested = rules.thunder() && world.isThundering();
        local.clearingWeather = s;
        try {
            if (rules.thunder() && !s.thunderChanged && world.isThundering() && weatherAdvances(world)) {
                world.setThundering(false);
            }
            if (rules.rain() && !s.rainChanged && world.hasStorm() && weatherAdvances(world)) {
                world.setStorm(false);
            }
            return new WeatherOutcome(rainRequested, thunderRequested,
                rules.rain() && world.hasStorm(), rules.thunder() && world.isThundering());
        } finally {
            local.clearingWeather = null;
        }
    }

    private void track() {
        for (Domain domain : domains.values()) {
            try {
                // Let the session combine this check with a rate write. Its tick also handles
                // retirement when the rate stays the same, and the tracker handles ended sessions.
                if (domain.session != null && domain.session.plan != null) domain.retirementDue = true;
                else retireRecovery(domain);
                if (!domain.managed()) continue;
                trackNight(domain);
                if (domain.hadBeds || domain.session != null) refresh(domain);
            } catch (RuntimeException error) {
                plugin.getLogger().log(Level.SEVERE, "Sleep tracking failed for " + domain.key, error);
                if (domain.session != null) finish(domain.session, "tracking error");
            }
        }
        try {
            state.flush();
        } catch (IOException error) {
            warnSave(error);
        }
    }

    private void retireRecovery(Domain domain) {
        domain.retirementDue = false;
        StateStore.Recovery recovery = state.recovery(domain.key);
        StateStore.Recovery retained = retainedRecovery(domain, recovery);
        if (retained.equals(recovery)) return;
        try {
            state.journal(domain.key, retained);
        } catch (IOException error) {
            warnSave(error);
        }
    }

    private StateStore.Recovery retainedRecovery(Domain domain, StateStore.Recovery recovery) {
        if (recovery.writes().isEmpty()) return recovery;
        StateStore.ClockSnapshot saved = savedClock(domain);
        if (saved == null) return recovery;
        StateStore.RateWrite live = domain.session == null ? null : domain.session.rateWrite;
        if (live != null && live.rate() != liveClock(domain).rate()) live = null;
        return recovery.retaining(saved, live);
    }

    private void trackNight(Domain domain) {
        verifyTimeChange(domain);
        RestWorld reference = domain.representative();
        long time = reference.world.getFullTime(domain.clock);
        float rate = reference.world.getClockRate(domain.clock);
        int tick = Bukkit.getCurrentTick();
        boolean advancing = advancing(reference);
        long night = WarpPlan.day(time);
        Settings.Protection rules = domain.protection;
        if (domain.sampled && time < domain.lastTime) {
            appliedTimeChange(domain, domain.lastTime, time, null, null);
        }
        if (rules.enabled() && domain.night.tracked() && (domain.session == null || domain.session.plan == null)) {
            if (domain.sampled) {
                int elapsed = tick - domain.lastTick;
                double expected = elapsed * (double) rate;
                long delta = time - domain.lastTime;
                boolean continuous = elapsed > 0 && delta >= 0 && delta < 24000 && advancing
                    && domain.lastAdvancing && rate == domain.lastRate && Math.abs(delta - expected) <= 2;
                if (!continuous) {
                    updateNight(domain, domain.night.interruptNatural());
                } else if (WarpPlan.day(domain.lastTime) + 1 == night && domain.night.natural() == night - 1) {
                    finishNatural(domain, night - 1, rules);
                } else if (WarpPlan.day(domain.lastTime) == night && !WarpPlan.night(domain.lastTime)
                    && WarpPlan.night(time)) {
                    updateNight(domain, domain.night.observeNight(night));
                }
            } else {
                updateNight(domain, domain.night.interruptNatural());
            }
        }
        domain.sampled = true;
        domain.lastTime = time;
        domain.lastRate = rate;
        domain.lastTick = tick;
        domain.lastAdvancing = advancing;
    }

    private void finishNatural(Domain domain, long completed, Settings.Protection rules) {
        NightState before = domain.night;
        updateNight(domain, before.finishNaturally(completed, rules));
        announceProtection(domain, before);
    }

    private void updateNight(Domain domain, NightState updated) {
        domain.night = updated;
        if (!domain.protection.persist()) return;
        try {
            state.night(domain.key, updated);
        } catch (IOException error) {
            warnSave(error);
        }
    }

    private void warnSave(IOException error) {
        int tick = Bukkit.getCurrentTick();
        if (saveWarning && tick - lastSaveWarning < 1200) return;
        saveWarning = true;
        lastSaveWarning = tick;
        plugin.getLogger().log(Level.SEVERE, "SleepSync state could not be saved. The server will retry.", error);
    }

    private void announceProtection(Domain domain, NightState before) {
        if (before.equals(domain.night)) return;
        Settings.Protection rules = domain.protection;
        for (UUID id : before.players().keySet()) {
            if (before.streak(id).waiting(rules) && !domain.night.streak(id).waiting(rules)) {
                protectionNotice(domain, id, "protection-complete");
            }
        }
        domain.night.players().forEach((id, streak) -> {
            if (streak.skips() > before.streak(id).skips()) protectionNotice(domain, id, "consecutive");
            if (streak.waiting(rules) && !before.streak(id).waiting(rules)) protectionNotice(domain, id, "upcoming");
        });
    }

    private void protectionNotice(Domain domain, UUID id, String key) {
        Player player = Bukkit.getPlayer(id);
        if (player == null) return;
        RestWorld local = domain.worlds.get(player.getWorld().getUID());
        if (local == null || !local.enabled()) return;
        NightState.Streak streak = domain.night.streak(id);
        Map<String, Object> values = values(local, null, 0, 0, player.getName());
        values.put("consecutive", streak.skips());
        int remaining = streak.waiting(domain.protection) ? streak.nightsRemaining(domain.protection) : 0;
        values.put("cooldown_nights", remaining);
        values.put("protected_nights", remaining);
        Messages.announce(settings, player, key, values);
    }

    private void reportParticipation(RestWorld local, Conditions c) {
        int sleepers = c.local().sleeping();
        if (sleepers == local.lastSleepers && c.required() == local.lastRequired) return;
        local.lastSleepers = sleepers;
        local.lastRequired = c.required();
        Messages.announce(settings, local.world, "participation", values(local, c, 0, 0, null));
    }

    private void show(Session s, String key, int remaining, double fraction, boolean progress, String reason) {
        Map<String, Object> values = values(s.source, s.conditions, remaining, fraction, null);
        values.put("reason", reason == null ? "" : reason);
        if (progress) s.delivery.show(settings, s.source.world, key, values, fraction);
        else Messages.announce(settings, s.source.world, key, values);
    }

    private Map<String, Object> values(RestWorld local, Conditions c, int remaining, double fraction, String player) {
        Domain domain = local.domain;
        Settings.Protection protection = domain.protection;
        Map<String, Object> values = new HashMap<>();
        values.put("world", local.world.getName());
        values.put("player", player == null ? local.lastPlayer : player);
        values.put("sleepers", c == null ? 0 : c.local().sleeping());
        values.put("required", c == null ? 0 : c.required());
        values.put("eligible", c == null ? 0 : c.local().eligible());
        values.put("remaining", Messages.decimal(remaining / 20.0));
        values.put("progress", Math.round(Math.clamp(fraction, 0, 1) * 100));
        values.put("rate", Messages.decimal(local.world.getClockRate(domain.clock)));
        values.put("consecutive", 0);
        values.put("limit", protection.limit());
        values.put("policy", "per-player cooldown");
        values.put("cooldown_nights", 0);
        values.put("protected_nights", 0);
        return values;
    }

    List<String> status(World world, boolean protectionOnly, UUID player) {
        RestWorld local = worlds.get(world.getUID());
        if (local == null) return List.of(world.getName() + " has no supported sleep clock.");
        Domain domain = local.domain;
        Settings.Protection rules = domain.protection;
        long time = world.getFullTime(domain.clock);
        Population population = local.enabled() ? population(local, WarpPlan.night(time))
            : new Population(0, 0, 0, Set.of());
        int required = local.rules.sleep().threshold().required(population.eligible());
        Session s = domain.session;
        String protection = "Night Protection disabled";
        if (rules.enabled()) {
            if (player == null) {
                long waiting = domain.night.players().values().stream().filter(streak -> streak.waiting(rules)).count();
                protection = "Night Protection · " + waiting + " player(s) waiting · "
                    + rules.limit() + " skips, " + rules.cooldownNights() + " night(s) to reset";
            } else {
                NightState.Streak streak = domain.night.streak(player);
                protection = "Night Protection · " + streak.skips() + "/" + rules.limit() + " single-sleeper skips"
                    + (streak.skips() > 0 ? " · " + streak.nightsRemaining(rules) + " night(s) until reset" : "")
                    + (streak.waiting(rules) ? " · waiting" : "");
            }
        }
        if (protectionOnly) return List.of(world.getName(), protection, "Sleep requirement " + required);
        String session = s == null ? "idle" : s.source.world.getName() + " "
            + (s.plan == null ? "warming up" : "warping " + Math.round((time - s.startTime) * 100.0 / (s.target - s.startTime)) + "%");
        var insomnia = local.rules.insomnia();
        return List.of(world.getName() + " · " + (!local.enabled() ? "disabled" : domain.blocked()
            ? "blocked by a disabled world on this clock" : session),
            "Sleep " + population.sleeping() + "/" + required + " · " + population.eligible() + " eligible · "
                + local.rules.warp().mode(),
            (shared ? "Shared" : "World") + " clock " + domain.clock.getKey() + " · "
                + Messages.decimal(world.getClockRate(domain.clock)) + "x"
                + (advancing(local) ? "" : " · paused or daylight disabled"),
            "Insomnia " + (insomnia.reset() ? insomnia.audience() : "disabled") + " · preferences "
                + (insomnia.preferences() ? "enabled" : "disabled"),
            protection,
            "Server tick sprint " + (Bukkit.getServerTickManager().isSprinting() ? "active" : "inactive"));
    }

    boolean sharedRestAvailable(World world) {
        RestWorld local = worlds.get(world.getUID());
        return local != null && local.enabled() && (!local.domain.blocked() || !local.daytimeVanilla()
            && world.isThundering() && !WarpPlan.night(world.getFullTime()));
    }

    boolean cancel(World world) {
        RestWorld local = worlds.get(world.getUID());
        if (local == null || local.domain.session == null) return false;
        local.domain.suppressed = true;
        finish(local.domain.session, "cancelled by an administrator");
        return true;
    }

    boolean protectionAction(World world, String action, UUID player) throws IOException {
        RestWorld local = worlds.get(world.getUID());
        if (local == null || !local.enabled()) return false;
        Domain domain = local.domain;
        Settings.Protection rules = domain.protection;
        if (action.equals("activate") && !rules.enabled()) return false;
        verifyTimeChange(domain);
        NightState previous = domain.night;
        NightState after = action.equals("activate") ? previous.activate(player, rules) : previous.reset(player);
        if (rules.persist()) state.saveNight(domain.key, after);
        domain.night = after;
        if (domain.session != null) finish(domain.session, "Night Protection changed");
        announceProtection(domain, previous);
        queue(domain);
        return true;
    }

    private Domain eventDomain(ClockTimeSkipEvent event) {
        if (event instanceof TimeSkipEvent local) return domains.get(key(local.getWorld(), event.getClock()));
        return domains.get("shared/" + event.getClock().getKey().asString());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void vetoVanillaSkip(ClockTimeSkipEvent event) {
        if (event == proposedSkip) return;
        Domain domain = eventDomain(event);
        if (domain == null || !domain.managed()) return;
        if (settingTime != null && domain == settingTime.source.domain
            && event.getSkipReason() == ClockTimeSkipEvent.SkipReason.CUSTOM) {
            event.setSkipAmount(Math.clamp(event.getSkipAmount(), 0, settingTime.timeWriteCap));
        }
        if (event.getSkipReason() != ClockTimeSkipEvent.SkipReason.NIGHT_SKIP) return;
        if (event instanceof TimeSkipEvent local) {
            RestWorld world = worlds.get(local.getWorld().getUID());
            if (world != null && world.daytimeVanilla()) return;
        } else if (domain.worlds.values().stream().filter(RestWorld::enabled).allMatch(RestWorld::daytimeVanilla)
            && !domain.blocked()) {
            return;
        }
        event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void timeChanged(ClockTimeSkipEvent event) {
        if (event == proposedSkip) return;
        Domain domain = eventDomain(event);
        if (domain == null || settingTime != null && domain == settingTime.source.domain
            && event.getSkipReason() == ClockTimeSkipEvent.SkipReason.CUSTOM) return;
        // Paper applies the change after the event. Read the result of any preceding event first.
        verifyTimeChange(domain);
        long before = domain.representative().world.getFullTime(domain.clock);
        Instant saveBefore = null;
        NightState.SavedClock savedClock = null;
        long resolved = Math.max(domain.night.resolved(), domain.dormantNight.resolved());
        if (event.getSkipAmount() < 0 && WarpPlan.day(Math.max(0, before + event.getSkipAmount())) < resolved) {
            saveBefore = clockLastSaved(domain);
            if (domain.night.rewind() != null || domain.dormantNight.rewind() != null) {
                savedClock = observeSavedClock(domain, saveBefore);
            }
        }
        domain.timeChange = new TimeChange(event, before, saveBefore, savedClock);
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (domains.get(domain.key) == domain && domain.timeChange != null && domain.timeChange.event() == event) {
                verifyTimeChange(domain);
            }
        });
    }

    private void verifyTimeChange(Domain domain) {
        TimeChange change = domain.timeChange;
        if (change == null) return;
        domain.timeChange = null;
        long amount = change.event().getSkipAmount();
        if (change.event().isCancelled() || amount == 0) return;
        long after = domain.representative().world.getFullTime(domain.clock);
        if (after < change.before() || amount > 0 && after - change.before() >= amount) {
            appliedTimeChange(domain, change.before(), after, change.saveBefore(), change.savedClock());
        }
    }

    private void appliedTimeChange(Domain domain, long before, long after, Instant saveBefore,
                                   NightState.SavedClock savedClock) {
        if (domain.session != null) domain.session.externalTime = true;
        domain.dormantNight = domain.dormantNight.timeChanged(before, after, saveBefore, savedClock);
        updateNight(domain, domain.night.timeChanged(before, after, saveBefore, savedClock));
        domain.sampled = false;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void vetoVanillaRain(WeatherChangeEvent event) {
        RestWorld local = worlds.get(event.getWorld().getUID());
        if (local != null && local.enabled() && !local.daytimeVanilla() && event.getCause() == WeatherChangeEvent.Cause.SLEEP) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void vetoVanillaThunder(ThunderChangeEvent event) {
        RestWorld local = worlds.get(event.getWorld().getUID());
        if (local != null && local.enabled() && !local.daytimeVanilla() && event.getCause() == ThunderChangeEvent.Cause.SLEEP) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void rainChanged(WeatherChangeEvent event) {
        RestWorld local = worlds.get(event.getWorld().getUID());
        if (local == null || event.toWeatherState() == local.world.hasStorm()) return;
        Session session = weatherSession(local);
        if (session != null) session.rainChanged = true;
        if (event.toWeatherState()) weatherStarted(local, event);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void thunderChanged(ThunderChangeEvent event) {
        RestWorld local = worlds.get(event.getWorld().getUID());
        if (local == null || event.toThunderState() == local.world.isThundering()) return;
        Session session = weatherSession(local);
        if (session != null) session.thunderChanged = true;
        if (event.toThunderState()) weatherStarted(local, event);
    }

    private Session weatherSession(RestWorld local) {
        if (local.clearingWeather != null) return local.clearingWeather;
        Session active = local.domain.session;
        return active != null && active.source == local ? active : null;
    }

    private void weatherStarted(RestWorld local, Cancellable event) {
        if (!local.weatherAttempted) return;
        // Wait for the event's final cancellation state before allowing another attempt.
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!event.isCancelled() && worlds.get(local.world.getUID()) == local) {
                local.weatherAttempted = false;
                changed(local.world);
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void ruleChanged(WorldGameRuleChangeEvent event) {
        if (event.getGameRule() == GameRules.ADVANCE_TIME || event.getGameRule() == GameRules.ADVANCE_WEATHER) {
            changed(event.getWorld());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void enter(PlayerBedEnterEvent event) {
        Player player = event.getPlayer();
        RestWorld local = worlds.get(player.getWorld().getUID());
        if (local == null || !local.enabled()) return;
        int entered = Bukkit.getCurrentTick();
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (worlds.get(local.world.getUID()) != local || !local.enabled() || player.getWorld() != local.world
                || !player.isOnline() || !player.isSleeping()) return;
            local.beds.put(player.getUniqueId(), entered);
            local.weatherAttempted = false;
            local.domain.suppressed = false;
            local.lastPlayer = player.getName();
            if (WarpPlan.night(local.world.getFullTime()) && local.domain.night.streak(player.getUniqueId())
                .waiting(local.domain.protection)) protectionNotice(local.domain, player.getUniqueId(), "protected");
            refresh(local.domain);
        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void leave(PlayerBedLeaveEvent event) {
        departed(event.getPlayer(), event.getPlayer().getWorld(), true);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void quit(PlayerQuitEvent event) {
        departed(event.getPlayer(), event.getPlayer().getWorld(), false);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void death(PlayerDeathEvent event) {
        departed(event.getEntity(), event.getEntity().getWorld(), false);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void move(PlayerChangedWorldEvent event) {
        departed(event.getPlayer(), event.getFrom(), false);
        changed(event.getPlayer().getWorld());
    }

    private void departed(Player player, World world, boolean leavingBed) {
        RestWorld local = worlds.get(world.getUID());
        if (local == null) return;
        UUID id = player.getUniqueId();
        Integer entered = local.beds.remove(id);
        Session s = local.domain.session;
        if (s != null) {
            if (!leavingBed) {
                s.dawnBeds.remove(id);
                s.delivery.remove(player, id);
            } else if (entered != null && reachedDawn(s, local)) {
                // Vanilla wakes players when the sky brightens, before the wake-up clock marker.
                // Carry that bed's participation through the remaining clock transition.
                s.dawnBeds.put(id, entered);
            }
        }
        if (entered != null || !leavingBed) changed(world);
    }

    private boolean reachedDawn(Session session, RestWorld world) {
        if (session.plan == null || session.externalTime || !world.world.isDayTime()) return false;
        long time = world.world.getFullTime(world.domain.clock);
        return time >= WarpPlan.nextMorning(session.startTime, 0) - 2000 && time <= session.target
            && world.world.getClockRate(world.domain.clock) == session.writtenRate;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void join(PlayerJoinEvent event) {
        changed(event.getPlayer().getWorld());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void respawn(PlayerRespawnEvent event) {
        changed(event.getPlayer().getWorld());
        changed(event.getRespawnLocation().getWorld());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void gameMode(PlayerGameModeChangeEvent event) {
        changed(event.getPlayer().getWorld());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void load(WorldLoadEvent event) {
        Domain domain = registerWorld(event.getWorld());
        if (domain != null) reconcileDomain(domain);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void unload(WorldUnloadEvent event) {
        RestWorld local = worlds.get(event.getWorld().getUID());
        if (local == null) return;
        Domain domain = local.domain;
        verifyTimeChange(domain);
        if (domain.session != null) finish(domain.session, "clock membership changed");
        worlds.remove(local.world.getUID());
        domain.worlds.remove(local.world.getUID());
        if (domain.worlds.isEmpty()) domains.remove(domain.key);
        else reconcileDomain(domain);
    }
}








