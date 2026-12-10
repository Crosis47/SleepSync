package crosis47.minecraft.sleepsync;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class WarpPlanTest {
    private static final Settings.Easing EASED = new Settings.Easing(Settings.Curve.SMOOTHSTEP, 0.2, 0.2, 4);

    @Test
    void easingAndCruiseReachTheCalculatedPeak() {
        var plan = WarpPlan.fit(11000, 100, 1.5f, 1.5f, 250, EASED);
        assertEquals(100, plan.ticks());
        assertTrue(plan.rate(0) < plan.rate(4));
        assertTrue(plan.rate(4) < plan.rate(8));
        assertEquals(plan.peak(), plan.rate(20));
        assertEquals(plan.peak(), plan.rate(76));
        assertTrue(plan.rate(84) > plan.rate(96));
        assertEquals(1.5, plan.rate(100));
        assertEquals(100, simulate(11000, plan, 0.75f), 1);
    }

    @Test
    void rateCapExtendsAndTerminalRateUsesTheObservedClock() {
        var plan = WarpPlan.fit(11371, 50, 1.25f, 1.25f, 47, EASED);
        assertTrue(plan.ticks() > 50);
        assertTrue(plan.peak() <= 47);
        assertEquals(plan.ticks(), simulate(11371, plan, Math.nextDown(1f)), 3);
        var high = WarpPlan.fit(23781, 12, 200, 200, 5000, EASED);
        assertEquals(high.ticks(), simulate(23781, high, Math.nextDown(1f)), 3);
    }

    @Test
    void fittingAcrossClockRatesAndNearTheMorningBoundaryNeverOvershoots() {
        for (float rate : new float[] {0.0000001f, 0.1f, 0.9f, 1, 17.3f, 100, 250}) {
            for (long distance : new long[] {1, 2, 25, 1000, 14400, 23456}) {
                var plan = WarpPlan.fit(distance, 100, rate, rate, 250, EASED);
                assertTrue(simulate(distance, plan, 0.99999f) <= plan.ticks() + 15);
            }
        }
    }

    @Test
    void absoluteMorningAndReducedTps() {
        assertEquals(24000, WarpPlan.nextMorning(23000, 0));
        assertEquals(73120, WarpPlan.nextMorning(62000, 1120));
        assertTrue(WarpPlan.night(37000));
        assertFalse(WarpPlan.night(48100));
        assertTrue(WarpPlan.consistentAdvance(2, 1.4f));
        assertTrue(WarpPlan.consistentAdvance(1, 1.4f));
        assertFalse(WarpPlan.consistentAdvance(200, 40));
        assertFalse(WarpPlan.consistentAdvance(-5, 1));
        // A slow server takes longer in wall time. The native clock still advances per server tick.
        var plan = WarpPlan.fit(9000, 100, 1, 1, 250, EASED);
        int serverTicks = simulate(9000, plan, 0.1f);
        assertEquals(10, serverTicks / 10.0, 0.1);
    }

    @Test
    void dynamicDurationRespondsToParticipationOnlyWhenEnabled() {
        var dynamic = new Settings.Dynamic(true, 40, 160, true);
        var warp = new Settings.Warp(Settings.Mode.TIME_WARP, 100, 250, 0, EASED, dynamic, true, true);
        assertEquals(130, warp.duration(1, 4));
        assertEquals(70, warp.duration(3, 4));
        assertEquals(40, warp.duration(4, 4));
        assertEquals(160, warp.duration(0, 0));
        var fixed = new Settings.Warp(Settings.Mode.TIME_WARP, 100, 250, 0, EASED,
            new Settings.Dynamic(false, 40, 160, true), true, true);
        assertEquals(100, fixed.duration(1, 4));
    }

    private static int simulate(long distance, WarpPlan plan, float fraction) {
        int span = 0;
        float rate = 0;
        for (int tick = 0; tick < plan.ticks() + 100; tick++) {
            if (span == 0) {
                span = Math.min(plan.span(tick), (int) distance);
                float planned = tick >= plan.ticks() ? Math.max(1, plan.endRate()) : plan.rate(tick);
                rate = WarpPlan.safeRate(planned, distance, span);
                if (tick >= plan.ticks() && distance == 1) rate = Math.nextDown(1f);
            }
            fraction += rate;
            long change = (long) Math.floor(fraction);
            fraction -= change;
            assertTrue(WarpPlan.consistentAdvance(change, rate));
            distance -= change;
            assertTrue(distance >= 0, "clock overshot sunrise at rate " + rate);
            if (distance == 0) return tick + 1;
            span--;
        }
        fail("clock did not reach the target");
        return -1;
    }
}

