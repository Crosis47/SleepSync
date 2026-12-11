package crosis47.minecraft.sleepsync;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

record NightState(Map<UUID, NightState.Streak> players, long natural, long resolved, NightState.Rewind rewind) {
    static final NightState EMPTY = new NightState(Map.of(), -1, -1);

    record Rewind(long previousResolved, long source, long destination, Instant saveBefore) {
        boolean matchesSave(long time, Instant save) {
            // An older Paper save can predate the rewind and even the last credited night.
            // Require a different save in the window opened by the rewind.
            return saveBefore != null && save != null && save.isAfter(saveBefore) && time >= destination && time < source;
        }
    }

    NightState(Map<UUID, Streak> players, long natural, long resolved) {
        this(players, natural, resolved, null);
    }

    record Streak(int skips, int nightsSinceSkip) {
        static final Streak EMPTY = new Streak(0, 0);

        boolean waiting(Settings.Protection rules) {
            return rules.enabled() && skips >= rules.limit() && nightsRemaining(rules) > 0;
        }

        int nightsRemaining(Settings.Protection rules) {
            return Math.max(0, rules.cooldownNights() - nightsSinceSkip);
        }
    }

    Streak streak(UUID player) {
        return players.getOrDefault(player, Streak.EMPTY);
    }

    boolean tracked() {
        return !players.isEmpty();
    }

    NightState observeNight(long night) {
        return tracked() && night > resolved ? new NightState(players, night, resolved, rewind) : this;
    }

    NightState interruptNatural() {
        return natural == -1 ? this : new NightState(players, -1, resolved, rewind);
    }

    NightState timeChanged(long before, long after, Instant saveBefore) {
        if (after == before) return this;
        long day = WarpPlan.day(after);
        if (after >= before || day >= resolved) return interruptNatural();
        long previousResolved = rewind == null ? resolved : rewind.previousResolved();
        return new NightState(players, -1, day - 1, new Rewind(previousResolved, before, after, saveBefore));
    }

    NightState resume(long time, Instant save) {
        if (rewind == null) return interruptNatural();
        long boundary = rewind.matchesSave(time, save) ? resolved : rewind.previousResolved();
        return new NightState(players, -1, boundary);
    }

    NightState finishNaturally(long night, Settings.Protection rules) {
        return night == natural && night > resolved ? complete(night, null, false, rules) : this;
    }

    NightState skip(long night, Set<UUID> sleepers, boolean solo, Settings.Protection rules) {
        if (sleepers.isEmpty() || night <= resolved) return interruptNatural();
        UUID soleSleeper = sleepers.size() == 1 ? sleepers.iterator().next() : null;
        if (soleSleeper != null && streak(soleSleeper).waiting(rules)) return interruptNatural();
        return complete(night, soleSleeper, !solo, rules);
    }

    private NightState complete(long night, UUID soleSleeper, boolean charge, Settings.Protection rules) {
        Map<UUID, Streak> updated = new HashMap<>();
        players.forEach((player, streak) -> {
            if (!player.equals(soleSleeper) && streak.nightsSinceSkip() < rules.cooldownNights() - 1) {
                updated.put(player, new Streak(streak.skips(), streak.nightsSinceSkip() + 1));
            }
        });
        if (soleSleeper != null) {
            int skips = streak(soleSleeper).skips() + (charge ? 1 : 0);
            if (skips > 0) updated.put(soleSleeper, new Streak(skips, 0));
        }
        Rewind pending = rewind != null && night < rewind.previousResolved() ? rewind : null;
        return new NightState(Map.copyOf(updated), -1, night, pending);
    }

    NightState activate(UUID player, Settings.Protection rules) {
        Map<UUID, Streak> updated = new HashMap<>(players);
        updated.put(player, new Streak(rules.limit(), 0));
        return new NightState(Map.copyOf(updated), natural, resolved, rewind);
    }

    NightState reset(UUID player) {
        if (player == null) return new NightState(Map.of(), -1, resolved, rewind);
        Map<UUID, Streak> updated = new HashMap<>(players);
        updated.remove(player);
        return new NightState(Map.copyOf(updated), updated.isEmpty() ? -1 : natural, resolved, rewind);
    }
}
