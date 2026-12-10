package crosis47.minecraft.sleepsync;

record WarpPlan(int ticks, float startRate, float endRate, float peak, Settings.Easing easing) {
    private record Weights(double from, double peak, double to) {
        double rate(float start, float top, float end) {
            return from * start + peak * top + to * end;
        }
    }

    static WarpPlan fit(long distance, int requested, float start, float original, float limit, Settings.Easing easing) {
        // Keep the easing profile when the rate cap makes the requested duration impossible.
        int ticks = requested;
        if (budget(ticks, start, limit, original, easing) < distance) {
            int high = ticks;
            do {
                high *= 2;
            } while (budget(high, start, limit, original, easing) < distance);
            int low = ticks + 1;
            while (low < high) {
                int mid = (low + high) / 2;
                if (budget(mid, start, limit, original, easing) >= distance) high = mid;
                else low = mid + 1;
            }
            ticks = high;
        }

        double floor = budget(ticks, start, 0, original, easing);
        double peakWeight = budget(ticks, 0, 1, 0, easing);
        float peak = peakWeight == 0 ? Math.max(start, original)
            : (float) Math.clamp((distance - floor) / peakWeight, Math.max(start, original), limit);
        return new WarpPlan(ticks, start, original, peak, easing);
    }

    private static double budget(int ticks, float start, float peak, float end, Settings.Easing easing) {
        double distance = 0;
        for (int step = 0; step < ticks; step += easing.interval()) {
            int span = Math.min(easing.interval(), ticks - step);
            distance += weights(step, span, ticks, easing).rate(start, peak, end) * span;
        }
        return distance;
    }

    private static Weights weights(int step, int span, int ticks, Settings.Easing easing) {
        if (step == 0 && easing.acceleration() > 0) return new Weights(1, 0, 0);
        if (step + span == ticks && easing.deceleration() > 0) return new Weights(0, 0, 1);
        double at = (step + span / 2.0) / ticks;
        if (at < easing.acceleration()) {
            double blend = easing.curve().apply(at / easing.acceleration());
            return new Weights(1 - blend, blend, 0);
        }
        if (at > 1 - easing.deceleration()) {
            double blend = easing.curve().apply((1 - at) / easing.deceleration());
            return new Weights(0, blend, 1 - blend);
        }
        return new Weights(0, 1, 0);
    }

    int span(int step) {
        return Math.min(easing.interval(), Math.max(1, ticks - step));
    }

    float rate(int step) {
        if (step >= ticks) return endRate;
        return (float) weights(step, span(step), ticks, easing).rate(startRate, peak, endRate);
    }

    static boolean consistentAdvance(long delta, float lastRate) {
        return delta >= Math.floor(lastRate)
            && delta <= Math.ceil(lastRate + Math.ulp(lastRate + 1));
    }

    static float safeRate(float proposed, long remaining, int span) {
        double limit = (double) remaining / span;
        // Paper adds each rate to an existing float remainder. Bound the accumulated upward
        // rounding as well as the nominal rate when a block of ticks could reach the target.
        float boundary = (float) limit;
        return Math.min(proposed, boundary - Math.ulp(boundary + 1.0f));
    }

    static long day(long fullTime) {
        return Math.floorDiv(fullTime, 24000);
    }

    static boolean night(long fullTime) {
        return Math.floorMod(fullTime, 24000) >= 12000;
    }

    static long nextMorning(long fullTime, int morning) {
        return (day(fullTime) + 1) * 24000 + morning;
    }
}


