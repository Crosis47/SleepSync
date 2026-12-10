package crosis47.minecraft.sleepsync;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StateTest {
    private static final Settings.Protection PROTECTION = rules(Settings.Policy.ALL_PLAYERS, 1, true, true);

    private static Settings.Protection rules(Settings.Policy policy, int nights, boolean natural, boolean multiple) {
        return new Settings.Protection(true, 3, nights, policy, 75, 3, true, natural, multiple, true);
    }

    @Test
    void threeQualifyingSkipsProtectTheFollowingNight() {
        NightState n = NightState.EMPTY;
        for (int day = 2; day <= 4; day++) n = n.skip(day, 1, false, false, PROTECTION);
        assertEquals(3, n.streak());
        assertFalse(n.active(4));
        assertTrue(n.active(5));
        assertEquals(n, n.skip(4, 1, false, false, PROTECTION));
        assertEquals(n, n.skip(5, 1, false, false, PROTECTION));
        assertEquals(0, n.skip(5, 3, false, true, PROTECTION).remaining());
    }

    @Test
    void soloExemptionPreservesPendingProtectionUntilMultiplayer() {
        var n = NightState.EMPTY.activate(8, 2);
        n = n.skip(8, 1, true, false, PROTECTION);
        assertEquals(2, n.remaining());
        n = n.observeNight(9).finishNaturally(9, true, PROTECTION);
        assertEquals(2, n.remaining());
        n = n.observeNight(10).finishNaturally(10, false, PROTECTION);
        assertEquals(1, n.remaining());
        assertEquals(0, n.skip(11, 3, false, true, PROTECTION).remaining());
    }

    @Test
    void onlyObservedNaturalNightCompletesAndResetSettingsApply() {
        var n = NightState.EMPTY.skip(1, 1, false, false, PROTECTION);
        assertEquals(1, n.finishNaturally(2, false, PROTECTION).streak());
        assertEquals(1, n.observeNight(2).interruptNatural().finishNaturally(2, false, PROTECTION).streak());
        assertEquals(0, n.observeNight(2).finishNaturally(2, false, PROTECTION).streak());
        assertEquals(0, n.skip(2, 2, false, false, PROTECTION).streak());
        var withoutResets = rules(Settings.Policy.COUNT, 1, false, false);
        assertEquals(1, n.observeNight(2).finishNaturally(2, false, withoutResets).streak());
        assertEquals(1, n.skip(2, 2, false, false, withoutResets).streak());
        assertEquals(1, n.skip(2, 0, false, false, PROTECTION).streak());
    }

    @Test
    void noProtectionPolicyCanReduceTheNormalRequirement() {
        assertEquals(Integer.MAX_VALUE, rules(Settings.Policy.NATURAL_NIGHT, 1, true, true).required(2, 4));
        assertEquals(4, PROTECTION.required(2, 4));
        assertEquals(4, rules(Settings.Policy.PERCENTAGE, 1, true, true).required(2, 5));
        assertEquals(3, rules(Settings.Policy.COUNT, 1, true, true).required(2, 4));
        for (var policy : new Settings.Policy[] {Settings.Policy.ALL_PLAYERS, Settings.Policy.COUNT, Settings.Policy.PERCENTAGE}) {
            assertEquals(10, rules(policy, 1, true, true).required(10, 4));
        }
    }

    @Test
    void atomicStateRoundTripAndPreferenceRemoval(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("state.properties");
        UUID player = UUID.randomUUID();
        var state = new StateStore(file);
        assertEquals(Settings.Preference.DEFAULT, state.preference(player));
        var night = NightState.EMPTY.activate(4, 2);
        state.night("shared/minecraft:overworld", night);
        state.preference(player, Settings.Preference.DISABLED);
        var recovery = new StateStore.Recovery(1.5f, 1000, 2000, Set.of(150f, 75f));
        state.journal("shared/minecraft:overworld", recovery);
        state = new StateStore(file);
        assertEquals(night, state.night("shared/minecraft:overworld"));
        assertEquals(recovery, state.recovery("shared/minecraft:overworld"));
        assertEquals(Settings.Preference.DISABLED, state.preference(player));
        state.preference(player, Settings.Preference.DEFAULT);
        assertFalse(Files.readString(file).contains(player.toString()));
        assertFalse(Files.exists(dir.resolve("state.properties.tmp")));
    }

    @Test
    void recoveryRequiresAnOwnedRateAndTime() {
        var recovery = new StateStore.Recovery(1.5f, 13000, 24000, Set.of(50f, 75f)).writing(123f);
        assertTrue(recovery.owns(16000, 50));
        assertTrue(recovery.owns(16000, 123));
        assertFalse(recovery.owns(16000, 10));
        assertFalse(recovery.owns(16000, 1.5f));
        assertFalse(recovery.owns(25000, 75));
    }
}

