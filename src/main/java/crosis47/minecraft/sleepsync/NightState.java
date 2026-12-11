package crosis47.minecraft.sleepsync;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

record NightState(Map<UUID, NightState.Streak> players, long natural, long resolved) {
    static final NightState EMPTY = new NightState(Map.of(), -1, -1);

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
        return tracked() && night > resolved ? new NightState(players, night, resolved) : this;
    }

    NightState interruptNatural() {
        return natural == -1 ? this : new NightState(players, -1, resolved);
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
        return new NightState(Map.copyOf(updated), -1, night);
    }

    NightState activate(UUID player, Settings.Protection rules) {
        Map<UUID, Streak> updated = new HashMap<>(players);
        updated.put(player, new Streak(rules.limit(), 0));
        return new NightState(Map.copyOf(updated), natural, resolved);
    }

    NightState reset(UUID player) {
        if (player == null) return new NightState(Map.of(), -1, resolved);
        Map<UUID, Streak> updated = new HashMap<>(players);
        updated.remove(player);
        return new NightState(Map.copyOf(updated), updated.isEmpty() ? -1 : natural, resolved);
    }
}
