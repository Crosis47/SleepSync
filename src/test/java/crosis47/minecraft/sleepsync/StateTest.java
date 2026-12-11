package crosis47.minecraft.sleepsync;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StateTest {
    private static final UUID ALEX = UUID.randomUUID();
    private static final UUID STEVE = UUID.randomUUID();
    private static final Settings.Protection ONE_NIGHT = new Settings.Protection(true, 3, 1, true, true);
    private static final Settings.Protection TWO_NIGHTS = new Settings.Protection(true, 3, 2, true, true);

    @Test
    void onlyThePlayerWhoSpentTheirSkipsHasToWait() {
        NightState night = NightState.EMPTY;
        for (int day = 2; day <= 4; day++) night = night.skip(day, Set.of(ALEX), false, ONE_NIGHT);
        assertEquals(3, night.streak(ALEX).skips());
        assertTrue(night.streak(ALEX).waiting(ONE_NIGHT));
        assertFalse(night.streak(STEVE).waiting(ONE_NIGHT));
        assertEquals(night, night.skip(4, Set.of(STEVE), false, ONE_NIGHT));
        assertEquals(night, night.skip(5, Set.of(ALEX), false, ONE_NIGHT));
        night = night.skip(5, Set.of(STEVE), false, ONE_NIGHT);
        assertEquals(0, night.streak(ALEX).skips());
        assertEquals(1, night.streak(STEVE).skips());
        assertEquals(1, night.skip(6, Set.of(ALEX), false, ONE_NIGHT).streak(ALEX).skips());
    }

    @Test
    void naturalAndOtherPlayerNightsAddUpEvenWhenTheWaitingPlayerIsAbsent() {
        var night = NightState.EMPTY.activate(ALEX, TWO_NIGHTS);
        night = night.skip(8, Set.of(STEVE), true, TWO_NIGHTS);
        assertEquals(0, night.streak(STEVE).skips(), "solo exemption should still make Steve's skip free");
        assertTrue(night.streak(ALEX).waiting(TWO_NIGHTS));
        assertEquals(1, night.streak(ALEX).nightsRemaining(TWO_NIGHTS));
        assertEquals(night, night.skip(9, Set.of(ALEX), true, TWO_NIGHTS), "solo cooldown cannot be bypassed");
        night = night.observeNight(9).finishNaturally(9, TWO_NIGHTS);
        assertEquals(0, night.streak(ALEX).skips());
    }

    @Test
    void partiallyUsedStreakAlsoResetsAfterEnoughNights() {
        var night = NightState.EMPTY.skip(1, Set.of(ALEX), false, TWO_NIGHTS);
        night = night.observeNight(2).finishNaturally(2, TWO_NIGHTS);
        assertEquals(1, night.streak(ALEX).skips());
        night = night.skip(3, Set.of(STEVE), false, TWO_NIGHTS);
        assertEquals(0, night.streak(ALEX).skips());
        assertEquals(1, night.streak(STEVE).skips());
    }

    @Test
    void jointSleepCreditsBothPlayersWithoutChargingASkip() {
        var night = NightState.EMPTY.skip(1, Set.of(ALEX), false, ONE_NIGHT);
        night = night.skip(2, Set.of(ALEX, STEVE), false, ONE_NIGHT);
        assertEquals(0, night.streak(ALEX).skips());
        assertEquals(0, night.streak(STEVE).skips());
    }

    @Test
    void interruptedNaturalNightAndOwnSoloSkipCannotResetAStreak() {
        var night = NightState.EMPTY.skip(1, Set.of(ALEX), false, TWO_NIGHTS);
        assertEquals(night, night.finishNaturally(2, TWO_NIGHTS));
        assertEquals(night, night.observeNight(2).interruptNatural().finishNaturally(2, TWO_NIGHTS));
        night = night.observeNight(2).finishNaturally(2, TWO_NIGHTS);
        night = night.skip(3, Set.of(ALEX), true, TWO_NIGHTS);
        assertEquals(1, night.streak(ALEX).skips());
        assertEquals(2, night.streak(ALEX).nightsRemaining(TWO_NIGHTS));
    }

    @Test
    void atomicStateRoundTripAndPreferenceRemoval(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("state.properties");
        var state = new StateStore(file);
        assertEquals(Settings.Preference.DEFAULT, state.preference(STEVE));
        var night = NightState.EMPTY.activate(ALEX, TWO_NIGHTS).observeNight(4).finishNaturally(4, TWO_NIGHTS);
        state.night("shared/minecraft:overworld", night);
        state.preference(STEVE, Settings.Preference.DISABLED);
        var recovery = new StateStore.Recovery(1.5f, 1000, 2000, Set.of(150f, 75f));
        state.journal("shared/minecraft:overworld", recovery);
        state = new StateStore(file);
        assertEquals(night, state.night("shared/minecraft:overworld"));
        assertEquals(recovery, state.recovery("shared/minecraft:overworld"));
        assertEquals(Settings.Preference.DISABLED, state.preference(STEVE));
        state.preference(STEVE, Settings.Preference.DEFAULT);
        assertFalse(Files.readString(file).contains(STEVE.toString()));
        assertFalse(Files.exists(dir.resolve("state.properties.tmp")));
    }

    @Test
    void migratesLegacyStateWithoutAssigningTheOldGlobalStreak(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("state.properties");
        Files.writeString(file, """
            version=1
            night.sample=3,1,12,12,11
            insomnia.%s=DISABLED
            clock.sample=1.5,13000,24000,100.0
            """.formatted(ALEX));
        var state = new StateStore(file);
        assertFalse(state.night("sample").tracked());
        assertEquals(11, state.night("sample").resolved());
        assertEquals(Settings.Preference.DISABLED, state.preference(ALEX));
        assertTrue(state.recovery("sample").owns(15000, 100));
        state.flush();
        assertTrue(Files.readString(file).contains("version=2"));
        assertEquals(state.night("sample"), new StateStore(file).night("sample"));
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
