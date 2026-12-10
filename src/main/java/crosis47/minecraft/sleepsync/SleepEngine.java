package crosis47.minecraft.sleepsync;

import io.papermc.paper.event.world.WorldGameRuleChangeEvent;
import io.papermc.paper.world.WorldClock;
import java.io.IOException;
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
        private NightState night;
        private Settings.Protection protection;
        private List<Settings.Protection> policies = List.of();
        private int enabledWorlds;
        private Session session;
        private boolean queued;
        private boolean hadBeds;
        private boolean suppressed;
        private boolean sampled;
        private long lastTime;
        private float lastRate;
        private boolean lastAdvancing;
        private int lastTick;
        private long announcedNight = -1;

        Domain(String key, WorldClock clock, NightState night) {
            this.key = key;
            this.clock = clock;
            this.night = night;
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

    private record Population(int eligible, int sleeping, Set<UUID> rested) {}
    private record Conditions(Population local, Population clock, int ordinary, int required,
                              boolean solo, boolean protection, boolean met, boolean rested) {}

    private static final class Session {
        private final RestWorld source;
        private final long night;
        private final boolean weather;
        private final int began;
        private final Set<UUID> participants = new HashSet<>();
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
        private long timeWriteCap;
        private boolean hasWritten;
        private boolean externalTime;
        private boolean rainChanged;
        private boolean thunderChanged;
        private boolean armed;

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
        for (World world : Bukkit.getWorlds()) addWorld(world);
        tracker = Bukkit.getScheduler().runTaskTimer(plugin, this::track, 1, 20);
    }

    void stop() {
        stopping = true;
        if (tracker != null) tracker.cancel();
        for (Domain domain : domains.values()) {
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
            for (RestWorld world : domain.worlds.values()) world.rules = settings.forWorld(world.world);
            updateDomainRules(domain);
            updateNight(domain, domain.night);
            domain.announcedNight = -1;
            domain.suppressed = false;
            queue(domain);
        }
    }

    private void addWorld(World world) {
        WorldClock clock = world.getDefaultClock();
        if (clock == null || worlds.containsKey(world.getUID())) return;
        String key = key(world, clock);
        Domain domain = domains.computeIfAbsent(key, ignored -> new Domain(key, clock, state.night(key)));
        RestWorld local = new RestWorld(world, domain, settings.forWorld(world));
        domain.worlds.put(world.getUID(), local);
        worlds.put(world.getUID(), local);
        if (domain.session != null) finish(domain.session, "clock membership changed");
        if (domain.worlds.size() == 1) recover(domain);
        if (local.enabled()) {
            for (Player player : world.getPlayers()) {
                if (player.isSleeping()) local.beds.put(player.getUniqueId(), Bukkit.getCurrentTick());
            }
        }
        updateDomainRules(domain);
        if (domain.worlds.size() == 1 && !domain.protection.persist()) updateNight(domain, NightState.EMPTY);
        queue(domain);
    }

    private String key(World world, WorldClock clock) {
        return (shared ? "shared/" : world.getUID() + "/") + clock.getKey().asString();
    }

    private void recover(Domain domain) {
        StateStore.Recovery recovery = state.recovery(domain.key);
        if (recovery == null) return;
        World world = domain.representative().world;
        try {
            if (recovery.owns(world.getFullTime(domain.clock), world.getClockRate(domain.clock))) {
                world.setClockRate(domain.clock, recovery.original());
                // Keep the journal until a subsequent startup observes the original rate on disk.
                plugin.getLogger().info("Recovered the interrupted clock rate for " + world.getName());
            } else {
                state.journal(domain.key, null);
            }
        } catch (IOException | RuntimeException error) {
            plugin.getLogger().log(Level.SEVERE, "Clock recovery failed for " + domain.key, error);
        }
    }

    private void updateDomainRules(Domain domain) {
        var managed = domain.worlds.values().stream().filter(RestWorld::enabled).toList();
        domain.enabledWorlds = managed.size();
        domain.policies = managed.stream().map(world -> world.rules.protection())
            .filter(Settings.Protection::enabled).distinct().toList();
        Settings.Protection base = domain.representative().rules.protection();
        if (!shared) {
            domain.protection = base;
            return;
        }

        // Every applicable policy is enforced on the shared clock, regardless of the source world.
        int limit = Integer.MAX_VALUE;
        int nights = 1;
        boolean solo = true;
        boolean naturalReset = true;
        boolean multiReset = true;
        boolean persist = false;
        for (Settings.Protection rules : domain.policies) {
            limit = Math.min(limit, rules.limit());
            nights = Math.max(nights, rules.nights());
            solo &= rules.soloExempt();
            naturalReset &= rules.resetNatural();
            multiReset &= rules.resetMulti();
            persist |= rules.persist();
        }
        Settings.Protection first = domain.policies.isEmpty() ? base : domain.policies.getFirst();
        domain.protection = new Settings.Protection(!domain.policies.isEmpty(),
            limit == Integer.MAX_VALUE ? base.limit() : limit, nights, first.policy(), first.percent(), first.players(),
            solo, naturalReset, multiReset, domain.policies.isEmpty() ? base.persist() : persist);
    }

    private String protectionPolicies(Domain domain) {
        if (domain.policies.isEmpty()) return domain.protection.policy().name();
        return domain.policies.stream().map(rules -> rules.policy().name()).distinct()
            .collect(java.util.stream.Collectors.joining(" + "));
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

    private Population population(RestWorld world) {
        int eligible = 0;
        int sleeping = 0;
        Set<UUID> rested = new HashSet<>();
        int now = Bukkit.getCurrentTick();
        for (Player player : world.world.getPlayers()) {
            if (!eligible(player, world)) continue;
            eligible++;
            UUID id = player.getUniqueId();
            Session session = world.domain.session;
            Integer entered = player.isSleeping() ? world.beds.get(id)
                : session == null ? null : session.dawnBeds.get(id);
            if (entered == null) continue;
            sleeping++;
            if (now - entered >= world.rules.sleep().participation()) rested.add(id);
        }
        return new Population(eligible, sleeping, rested);
    }

    private Map<RestWorld, Population> populations(Domain domain) {
        Map<RestWorld, Population> result = new LinkedHashMap<>();
        for (RestWorld world : domain.worlds.values()) if (world.enabled()) result.put(world, population(world));
        return result;
    }

    private static Population total(Map<RestWorld, Population> populations) {
        if (populations.size() == 1) return populations.values().iterator().next();
        int eligible = 0;
        int sleepers = 0;
        Set<UUID> rested = new HashSet<>();
        for (Population population : populations.values()) {
            eligible += population.eligible();
            sleepers += population.sleeping();
            rested.addAll(population.rested());
        }
        return new Population(eligible, sleepers, rested);
    }

    private Conditions conditions(RestWorld world, Population local, Population total, long night, boolean weather) {
        Settings.Protection protection = world.domain.protection;
        boolean solo = protection.soloExempt() && total.eligible() <= 1;
        boolean active = !weather && protection.enabled() && !solo && world.domain.night.active(night);
        int ordinary = world.rules.sleep().threshold().required(local.eligible());
        int required = ordinary;
        if (active) {
            for (Settings.Protection rules : world.domain.policies) {
                required = rules.required(required, total.eligible());
            }
        }
        boolean met = local.sleeping() >= ordinary && (!active || total.sleeping() >= required);
        boolean rested = local.rested().size() >= ordinary && (!active || total.rested().size() >= required);
        return new Conditions(local, total, ordinary, required, solo, active, met, rested);
    }

    private void refresh(Domain domain) {
        boolean beds = false;
        for (RestWorld world : domain.worlds.values()) {
            world.beds.keySet().removeIf(id -> {
                Player player = Bukkit.getPlayer(id);
                return player == null || player.getWorld() != world.world || player.isDead() || !player.isSleeping();
            });
            beds |= !world.beds.isEmpty();
            if (world.beds.isEmpty()) world.lastSleepers = -1;
        }
        domain.hadBeds = beds;
        if (!beds) domain.suppressed = false;
        Session session = domain.session;
        if (session == null && (!beds || domain.suppressed)) return;
        var populations = populations(domain);
        Population total = total(populations);
        if (session != null) {
            Population local = populations.get(session.source);
            if (local == null) {
                finish(session, "world disabled");
                return;
            }
            session.conditions = conditions(session.source, local, total, session.night, session.weather);
            if (session.conditions.protection() && session.conditions.required() == Integer.MAX_VALUE
                || !session.conditions.met() && (session.source.rules.sleep().cancel() || session.conditions.protection())) {
                finish(session, "sleep requirement changed");
                return;
            }
            session.participants.addAll(total.rested());
            adjustWarp(session);
            return;
        }

        long time = domain.representative().world.getFullTime(domain.clock);
        for (var entry : populations.entrySet()) {
            RestWorld world = entry.getKey();
            Population local = entry.getValue();
            if (local.sleeping() == 0) continue;
            boolean isNight = WarpPlan.night(time);
            boolean weather = !isNight && world.world.isThundering() && !world.daytimeVanilla();
            if (!isNight && !weather) continue;
            Conditions conditions = conditions(world, local, total, WarpPlan.day(time), weather);
            reportParticipation(world, conditions);
            if (!conditions.met() || !canStart(world, weather)) continue;
            Session next = new Session(world, time, weather, conditions);
            domain.session = next;
            next.participants.addAll(total.rested());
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
            return Boolean.TRUE.equals(local.world.getGameRuleValue(GameRules.ADVANCE_WEATHER))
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

    private void tickSafely(Session session) {
        if (session.source.domain.session != session) return;
        try {
            tick(session);
        } catch (IOException | RuntimeException error) {
            plugin.getLogger().log(Level.SEVERE, "Sleep transition failed in " + session.source.world.getName(), error);
            finish(session, "clock or state error");
        }
    }

    private void tick(Session s) throws IOException {
        RestWorld local = s.source;
        World world = local.world;
        Domain domain = local.domain;
        int tick = Bukkit.getCurrentTick();
        long time = world.getFullTime(domain.clock);
        if (s.externalTime || !s.weather && Float.compare(world.getClockRate(domain.clock), s.writtenRate) != 0) {
            finish(s, "clock changed externally");
            return;
        }
        if (!canStart(local, s.weather)) {
            finish(s, "clock or weather unavailable");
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
            && (s.participants.isEmpty() || local.rules.sleep().cancel() || s.conditions.protection())) {
            if (tick - s.lastNotice >= 20) {
                s.lastNotice = tick;
                int warmup = local.rules.sleep().warmup();
                show(s, "warmup", Math.max(remaining, 0), warmup == 0 ? 0 : 1 - (double) remaining / warmup, true, null);
            }
            if (remaining <= 0 && tick - s.began > local.rules.sleep().warmup() + 20
                && !domain.hadBeds && s.participants.isEmpty()) finish(s, "no qualifying sleepers");
            return;
        }
        // Recheck the committed player state just before granting any benefit or acquiring the clock.
        refresh(domain);
        if (domain.session != s || !s.conditions.rested()
            && (s.participants.isEmpty() || local.rules.sleep().cancel() || s.conditions.protection())) return;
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
            && (s.participants.isEmpty() || local.rules.sleep().cancel() || s.conditions.protection())) return;
        state.flush();
        if (local.rules.warp().mode() == Settings.Mode.INSTANT) {
            boolean success = advanceOnce(s);
            finish(s, success ? null : "clock adjustment was declined");
            return;
        }
        updateNight(domain, domain.night.interruptNatural());
        s.previousTime = time;
        s.warpBegan = tick;
        s.shortestDuration = duration(s);
        s.plan = WarpPlan.fit(s.target - time, s.shortestDuration, s.originalRate, s.originalRate,
            local.rules.warp().maximumRate(), local.rules.warp().easing());
        applyRate(s, time);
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
                finish(s, s.conditions.protection() && !s.conditions.rested() ? "protected requirement not met" : null);
            }
            return;
        }
        s.step++;
        s.remainingSpan--;
        if (s.step >= s.plan.ticks() && s.target - time <= s.source.rules.warp().correction()) {
            refresh(s.source.domain);
            if (s.source.domain.session == s) {
                if (s.conditions.protection() && !s.conditions.rested()) finish(s, "protected requirement not met");
                else finish(s, advanceOnce(s) ? null : "clock adjustment was declined");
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
        long through = s.target + 2;
        if (!s.armed) {
            if (recovery == null || recovery.original() != s.originalRate || recovery.through() < s.startTime) {
                recovery = new StateStore.Recovery(s.originalRate, s.startTime, through, Set.of());
            } else {
                recovery = new StateStore.Recovery(s.originalRate, Math.min(s.startTime, recovery.from()),
                    Math.max(recovery.through(), through), recovery.rates());
            }
        }
        state.journal(domain.key, recovery.writing(proposed));
        s.armed = true;
        try {
            s.source.world.setClockRate(domain.clock, proposed);
        } finally {
            // Paper mutates the clock before it syncs players. Retain ownership even if sync throws.
            if (s.source.world.getClockRate(domain.clock) == proposed) {
                s.writtenRate = proposed;
                s.hasWritten = true;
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
        if (!s.hasWritten) return true;
        World world = s.source.world;
        Domain domain = s.source.domain;
        try {
            if (Float.compare(world.getClockRate(domain.clock), s.writtenRate) == 0) {
                world.setClockRate(domain.clock, s.originalRate);
            } else {
                // A rate we did not write is owned by its writer, including during shutdown.
                state.journal(domain.key, null);
            }
            return true;
        } catch (IOException | RuntimeException error) {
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
        if (reason == null && s.weather && !clearWeather(s)) reason = "weather clearing was declined";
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
            if (rules.enabled()) updateNight(domain, before.skip(s.night, s.participants.size(),
                s.conditions.solo(), s.conditions.protection(), rules));
            announceUpdate(s.source, before, domain.night);
            clearWeather(s);
        }
        grantBenefits(s);
        show(s, s.weather ? "weather" : "complete", 0, 1, false, null);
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

    private boolean clearWeather(Session s) {
        World world = s.source.world;
        Settings.Weather rules = s.source.rules.weather();
        if (!Boolean.TRUE.equals(world.getGameRuleValue(GameRules.ADVANCE_WEATHER))) return false;
        boolean rain = world.hasStorm();
        boolean thunder = world.isThundering();
        if (!s.thunderChanged && thunder && rules.thunder()) world.setThundering(false);
        if (!s.rainChanged && rain && rules.rain()) world.setStorm(false);
        return rain && !world.hasStorm() || thunder && !world.isThundering();
    }

    private void track() {
        for (Domain domain : domains.values()) {
            if (!domain.managed()) continue;
            try {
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

    private void trackNight(Domain domain) {
        RestWorld reference = domain.representative();
        long time = reference.world.getFullTime(domain.clock);
        float rate = reference.world.getClockRate(domain.clock);
        int tick = Bukkit.getCurrentTick();
        boolean advancing = advancing(reference);
        long night = WarpPlan.day(time);
        Settings.Protection rules = domain.protection;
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
            } else if (domain.night.natural() != night || !WarpPlan.night(time)) {
                updateNight(domain, domain.night.interruptNatural());
            }
        }
        domain.sampled = true;
        domain.lastTime = time;
        domain.lastRate = rate;
        domain.lastTick = tick;
        domain.lastAdvancing = advancing;
        if (rules.enabled() && WarpPlan.night(time) && domain.night.active(night) && domain.announcedNight != night) {
            domain.announcedNight = night;
            for (RestWorld local : domain.worlds.values()) if (local.enabled()) notice(local, "protected", null, null);
        }
    }

    private void finishNatural(Domain domain, long completed, Settings.Protection rules) {
        NightState before = domain.night;
        boolean solo = rules.soloExempt() && total(populations(domain)).eligible() <= 1;
        updateNight(domain, before.finishNaturally(completed, solo, rules));
        if (before.remaining() > 0 && domain.night.remaining() == 0) {
            for (RestWorld local : domain.worlds.values()) if (local.enabled()) notice(local, "protection-complete", null, null);
        }
    }

    private void updateNight(Domain domain, NightState updated) {
        domain.night = updated;
        try {
            state.night(domain.key, domain.protection.persist() ? updated : NightState.EMPTY);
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

    private void announceUpdate(RestWorld local, NightState before, NightState after) {
        if (after.streak() > before.streak()) notice(local, "consecutive", null, null);
        if (before.remaining() == 0 && after.remaining() > 0) notice(local, "upcoming", null, null);
        if (before.remaining() > 0 && after.remaining() == 0) notice(local, "protection-complete", null, null);
    }

    private void reportParticipation(RestWorld local, Conditions c) {
        int sleepers = c.protection() ? c.clock().sleeping() : c.local().sleeping();
        if (sleepers == local.lastSleepers && c.required() == local.lastRequired) return;
        local.lastSleepers = sleepers;
        local.lastRequired = c.required();
        if (c.required() == Integer.MAX_VALUE) notice(local, "natural-required", c, null);
        else notice(local, c.protection() ? "protected-requirement" : "participation", c, null);
    }

    private void notice(RestWorld local, String key, Conditions c, String player) {
        new Messages.Delivery().show(settings, local.world, key, values(local, c, 0, 0, player), false, 0);
    }

    private void show(Session s, String key, int remaining, double fraction, boolean progress, String reason) {
        Map<String, Object> values = values(s.source, s.conditions, remaining, fraction, null);
        values.put("reason", reason == null ? "" : reason);
        s.delivery.show(settings, s.source.world, key, values, progress, fraction);
    }

    private Map<String, Object> values(RestWorld local, Conditions c, int remaining, double fraction, String player) {
        Domain domain = local.domain;
        Settings.Protection protection = domain.protection;
        Map<String, Object> values = new HashMap<>();
        values.put("world", local.world.getName());
        values.put("player", player == null ? local.lastPlayer : player);
        values.put("sleepers", c == null ? 0 : c.protection() ? c.clock().sleeping() : c.local().sleeping());
        values.put("required", c == null ? 0 : requiredText(c.required()));
        values.put("eligible", c == null ? 0 : c.protection() ? c.clock().eligible() : c.local().eligible());
        values.put("remaining", Messages.decimal(remaining / 20.0));
        values.put("progress", Math.round(Math.clamp(fraction, 0, 1) * 100));
        values.put("rate", Messages.decimal(local.world.getClockRate(domain.clock)));
        values.put("consecutive", domain.night.streak());
        values.put("limit", protection.limit());
        values.put("policy", protectionPolicies(domain));
        values.put("protected_nights", domain.night.remaining());
        return values;
    }

    private static String requiredText(int required) {
        return required == Integer.MAX_VALUE ? "natural night" : Integer.toString(required);
    }

    List<String> status(World world, boolean protectionOnly) {
        RestWorld local = worlds.get(world.getUID());
        if (local == null) return List.of(world.getName() + " has no supported sleep clock.");
        Domain domain = local.domain;
        Settings.Protection rules = domain.protection;
        long time = world.getFullTime(domain.clock);
        long night = WarpPlan.day(time);
        var populations = populations(domain);
        var c = conditions(local, populations.getOrDefault(local, new Population(0, 0, Set.of())),
            total(populations), night, !WarpPlan.night(time));
        Session s = domain.session;
        String protection = "Night Protection " + (!rules.enabled() ? "disabled" : c.protection() ? "active"
            : domain.night.remaining() > 0 ? c.solo() ? "held by solo exemption" : "pending" : "inactive")
            + " · " + protectionPolicies(domain) + " · " + domain.night.streak() + "/" + rules.limit() + " single-sleeper skips"
            + " · " + domain.night.remaining() + " nights remaining";
        if (protectionOnly) return List.of(world.getName(), protection,
            c.protection() ? "Protected requirement " + requiredText(c.required())
                : "Ordinary requirement " + c.ordinary() + " while protection is inactive");
        String session = s == null ? "idle" : s.source.world.getName() + " "
            + (s.plan == null ? "warming up" : "warping " + Math.round((time - s.startTime) * 100.0 / (s.target - s.startTime)) + "%");
        var insomnia = local.rules.insomnia();
        return List.of(world.getName() + " · " + (!local.enabled() ? "disabled" : domain.blocked()
            ? "blocked by a disabled world on this clock" : session),
            "Sleep " + c.local().sleeping() + "/" + c.ordinary() + " · " + c.local().eligible() + " eligible · " + local.rules.warp().mode()
                + (c.protection() ? " · protected requirement " + requiredText(c.required()) : ""),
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

    boolean protectionAction(World world, String action) {
        RestWorld local = worlds.get(world.getUID());
        if (local == null || !local.enabled()) return false;
        Domain domain = local.domain;
        Settings.Protection rules = domain.protection;
        if (action.equals("activate") && !rules.enabled()) return false;
        long time = world.getFullTime(domain.clock);
        NightState previous = domain.night;
        NightState after = switch (action) {
            case "reset" -> NightState.EMPTY;
            case "activate" -> previous.activate(WarpPlan.day(time), rules.nights());
            case "deactivate" -> previous.deactivate();
            default -> throw new IllegalArgumentException(action);
        };
        if (domain.session != null) finish(domain.session, "Night Protection changed");
        updateNight(domain, after);
        domain.announcedNight = -1;
        if (after.remaining() == 0) announceUpdate(local, previous, after);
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
        if (event.getSkipAmount() == 0) return;
        if (domain.session != null) domain.session.externalTime = true;
        updateNight(domain, domain.night.interruptNatural());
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
        if (local != null && local.domain.session != null && local.domain.session.source == local) {
            local.domain.session.rainChanged = true;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void thunderChanged(ThunderChangeEvent event) {
        RestWorld local = worlds.get(event.getWorld().getUID());
        if (local != null && local.domain.session != null && local.domain.session.source == local) {
            local.domain.session.thunderChanged = true;
        }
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
            if (worlds.get(local.world.getUID()) != local || player.getWorld() != local.world
                || !player.isOnline() || !player.isSleeping()) return;
            local.beds.put(player.getUniqueId(), entered);
            local.domain.suppressed = false;
            local.lastPlayer = player.getName();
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
            if (entered != null && eligible(player, local)
                && Bukkit.getCurrentTick() - entered >= local.rules.sleep().participation()) s.participants.add(id);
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
        addWorld(event.getWorld());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void unload(WorldUnloadEvent event) {
        RestWorld local = worlds.get(event.getWorld().getUID());
        if (local == null) return;
        Domain domain = local.domain;
        if (domain.session != null) finish(domain.session, "clock membership changed");
        worlds.remove(local.world.getUID());
        domain.worlds.remove(local.world.getUID());
        if (domain.worlds.isEmpty()) domains.remove(domain.key);
        else {
            updateDomainRules(domain);
            queue(domain);
        }
    }
}








