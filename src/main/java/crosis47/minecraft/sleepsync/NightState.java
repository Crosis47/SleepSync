package crosis47.minecraft.sleepsync;

record NightState(int streak, int remaining, long starts, long natural, long resolved) {
    static final NightState EMPTY = new NightState(0, 0, -1, -1, -1);

    boolean active(long night) {
        return remaining > 0 && night >= starts;
    }

    boolean tracked() {
        return streak > 0 || remaining > 0;
    }

    NightState observeNight(long night) {
        return tracked() && night > resolved ? new NightState(streak, remaining, starts, night, resolved) : this;
    }

    NightState interruptNatural() {
        return natural == -1 ? this : new NightState(streak, remaining, starts, -1, resolved);
    }

    NightState finishNaturally(long night, boolean solo, Settings.Protection rules) {
        if (night != natural) return this;
        if (solo || night <= resolved) return interruptNatural();
        if (active(night)) return consume(night);
        return new NightState(rules.resetNatural() ? 0 : streak, remaining, starts, -1, night);
    }

    NightState skip(long night, int sleepers, boolean solo, boolean protectedSkip, Settings.Protection rules) {
        if (night <= resolved) return interruptNatural();
        if (solo) return new NightState(streak, remaining, starts, -1, night);
        if (active(night)) return protectedSkip ? consume(night) : interruptNatural();
        int updated = streak;
        if (sleepers == 1) updated++;
        if (sleepers > 1 && rules.resetMulti()) updated = 0;
        if (updated >= rules.limit() && remaining == 0) {
            return new NightState(updated, rules.nights(), night + 1, -1, night);
        }
        return new NightState(updated, remaining, starts, -1, night);
    }

    private NightState consume(long night) {
        return new NightState(remaining > 1 ? streak : 0, remaining - 1, remaining > 1 ? night + 1 : -1, -1, night);
    }

    NightState activate(long night, int nights) {
        return new NightState(streak, nights, night, natural == night ? natural : -1, resolved);
    }

    NightState deactivate() {
        return new NightState(0, 0, -1, -1, resolved);
    }
}

