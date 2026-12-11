package crosis47.minecraft.sleepsync;

import static org.junit.jupiter.api.Assertions.*;
import crosis47.minecraft.sleepsync.NightState.SavedClock;
import crosis47.minecraft.sleepsync.StateStore.ClockSnapshot;
import crosis47.minecraft.sleepsync.StateStore.RateWrite;
import crosis47.minecraft.sleepsync.StateStore.Recovery;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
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
    void rewindPreservesEachStreakAndAllowsOneCompletionInTheRevisitedNight() {
        var rules = new Settings.Protection(true, 3, 3, true, true);
        var night = new NightState(Map.of(ALEX, new NightState.Streak(1, 1), STEVE, new NightState.Streak(3, 1)),
            11, 10);
        long before = 11 * 24000L + 16000;
        assertEquals(night, night.timeChanged(before, before, null, null));
        assertEquals(night.interruptNatural(), night.timeChanged(before, before + 24000, null, null));
        assertEquals(night.interruptNatural(), night.timeChanged(before, 10 * 24000L + 12000, null, null));

        long destination = 7 * 24000L + 13000;
        NightState rewound = night.timeChanged(before, destination, Instant.EPOCH, null);
        assertEquals(night.players(), rewound.players());
        assertEquals(-1, rewound.natural());
        assertEquals(6, rewound.resolved());
        assertEquals(rewound, rewound.finishNaturally(7, rules));

        NightState skipped = rewound.skip(7, Set.of(ALEX), false, rules);
        assertEquals(new NightState.Streak(2, 0), skipped.streak(ALEX));
        assertEquals(new NightState.Streak(3, 2), skipped.streak(STEVE));
        assertEquals(skipped, skipped.timeChanged(destination + 100, destination, null, null));
        assertEquals(skipped, skipped.skip(7, Set.of(ALEX), false, rules));
        assertEquals(skipped, skipped.observeNight(7).finishNaturally(7, rules));

        NightState natural = rewound.observeNight(7).finishNaturally(7, rules);
        assertEquals(new NightState.Streak(1, 2), natural.streak(ALEX));
        assertEquals(new NightState.Streak(3, 2), natural.streak(STEVE));
        assertEquals(natural, natural.skip(7, Set.of(ALEX), false, rules));
    }

    @Test
    void restartUsesTheRewindOnlyWithEvidenceOfANewerPaperSave(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("state.properties");
        var state = new StateStore(file);
        long destination = 6 * 24000L + 13000;
        Instant earlier = Instant.EPOCH;
        Instant later = earlier.plusSeconds(1);
        var original = NightState.EMPTY.skip(8, Set.of(ALEX), false, TWO_NIGHTS);
        var rewound = original.timeChanged(9 * 24000L, destination, earlier, null).observeNight(6);
        state.night("sample", rewound);
        NightState loaded = new StateStore(file).night("sample");
        assertEquals(rewound, loaded);

        assertEquals(original, loaded.resume(destination, earlier));
        assertEquals(original, loaded.resume(destination, earlier.minusSeconds(1)));
        assertEquals(original, loaded.resume(destination - 1, later));
        assertEquals(original, loaded.resume(9 * 24000L, later));
        assertEquals(original, loaded.resume(destination, null));
        // An older clock alone cannot make an already credited night eligible again.
        assertEquals(original, original.resume(destination, earlier));
        assertEquals(original, original.skip(6, Set.of(ALEX), false, TWO_NIGHTS));

        NightState resumed = loaded.resume(destination, later);
        assertEquals(5, resumed.resolved());
        assertEquals(original.players(), resumed.players());
        assertEquals(resumed, resumed.finishNaturally(6, TWO_NIGHTS));
        NightState completed = resumed.skip(6, Set.of(ALEX), false, TWO_NIGHTS);
        state.night("sample", completed);
        assertEquals(completed, new StateStore(file).night("sample").resume(destination, later));
        assertEquals(2, completed.streak(ALEX).skips());
        assertEquals(completed, completed.skip(6, Set.of(ALEX), false, TWO_NIGHTS));
    }

    @Test
    void readsOlderVersionThreeRewindsWithOrWithoutATimestamp(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("state.properties");
        Files.writeString(file, """
            version=3
            night.known=-1,15
            rewind.known=20,504000,384000,1970-01-01T00:00:00Z
            night.unknown=-1,15
            rewind.unknown=20,504000,384000,
            """);
        var state = new StateStore(file);
        long day17 = 17 * 24000L;
        Instant later = Instant.EPOCH.plusSeconds(1);
        assertEquals(15, state.night("known").resume(day17, later).resolved());
        assertEquals(20, state.night("unknown").resume(day17, later).resolved());
    }

    @Test
    void savedFirstRewindRemainsUsableUntilPaperSavesTheSecond(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("state.properties");
        var rules = new Settings.Protection(true, 4, 3, true, true);
        Instant firstSave = Instant.EPOCH.plusSeconds(1);
        long day17 = 17 * 24000L;
        long destination = 12 * 24000L + 13000;
        NightState credited = creditedRewind(rules);
        var state = new StateStore(file);
        state.night("sample", credited);
        NightState control = new StateStore(file).night("sample").resume(day17, firstSave);
        assertEquals(16, control.resolved());

        var twice = credited.timeChanged(day17, destination, firstSave, new SavedClock(day17, firstSave));
        assertEquals(credited.players(), twice.players());
        assertEquals(11, twice.resolved());
        assertEquals(-1, twice.natural());
        state.night("sample", twice.observeNight(12));
        NightState loaded = new StateStore(file).night("sample");

        NightState resumed = loaded.resume(day17, firstSave);
        assertEquals(control, resumed);
        assertEquals(new NightState.Streak(2, 0), resumed.streak(ALEX));
        assertEquals(new NightState.Streak(4, 1), resumed.streak(STEVE));
        assertEquals(resumed, resumed.skip(16, Set.of(ALEX), false, rules));
        NightState next = resumed.skip(17, Set.of(ALEX), false, rules);
        assertEquals(new NightState.Streak(3, 0), next.streak(ALEX));
        assertEquals(new NightState.Streak(4, 2), next.streak(STEVE));
        assertEquals(17, next.resolved());
        assertEquals(next, next.skip(17, Set.of(ALEX), false, rules));

        NightState secondSaved = loaded.resume(destination, firstSave.plusSeconds(1));
        assertEquals(11, secondSaved.resolved());
        assertEquals(credited.players(), secondSaved.players());
        assertEquals(secondSaved, secondSaved.finishNaturally(12, rules));
        // The earlier checkpoint requires both the saved time and the save timestamp.
        assertEquals(20, loaded.resume(day17 - 1, firstSave).resolved());
        assertEquals(20, loaded.resume(day17, firstSave.plusSeconds(1)).resolved());
        assertEquals(20, loaded.resume(day17, null).resolved());

        NightState caughtUp = loaded.skip(21, Set.of(ALEX), false, rules);
        state.night("sample", caughtUp);
        NightState reloaded = new StateStore(file).night("sample");
        assertEquals(new NightState(caughtUp.players(), -1, 16), reloaded.resume(day17, firstSave));
        assertEquals(new NightState(caughtUp.players(), -1, 21), reloaded.resume(day17, null));
    }

    @Test
    void twoUnsavedRewindsKeepTheOriginalBoundary(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("state.properties");
        NightState credited = creditedRewind(TWO_NIGHTS);
        long day17 = 17 * 24000L;
        // This snapshot predates both rewinds even though its time is in the first window.
        var stale = new SavedClock(day17, Instant.EPOCH);
        var twice = credited.timeChanged(day17, 12 * 24000L, stale.timestamp(), stale);
        new StateStore(file).night("sample", twice);
        assertEquals(new NightState(credited.players(), -1, 20),
            new StateStore(file).night("sample").resume(stale.time(), stale.timestamp()));
    }

    @Test
    void unavailableSaveObservationCannotEstablishAnEarlierCheckpoint(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("state.properties");
        NightState credited = creditedRewind(TWO_NIGHTS);
        long day17 = 17 * 24000L;
        long destination = 12 * 24000L;
        Instant firstSave = Instant.EPOCH.plusSeconds(1);
        var state = new StateStore(file);
        state.night("sample", credited.timeChanged(day17, destination, firstSave, null));
        NightState loaded = new StateStore(file).night("sample");
        assertEquals(new NightState(credited.players(), -1, 20), loaded.resume(day17, firstSave));
        assertEquals(new NightState(credited.players(), -1, 11), loaded.resume(destination, firstSave.plusSeconds(1)));
        state.night("sample", credited.timeChanged(day17, destination, null, null));
        assertEquals(new NightState(credited.players(), -1, 20),
            new StateStore(file).night("sample").resume(destination, firstSave.plusSeconds(1)));
    }

    private static NightState creditedRewind(Settings.Protection rules) {
        var original = new NightState(Map.of(ALEX, new NightState.Streak(1, 0),
            STEVE, new NightState.Streak(rules.limit(), 0)), -1, 20);
        return original.timeChanged(21 * 24000L, 16 * 24000L, Instant.EPOCH, null)
            .skip(16, Set.of(ALEX), false, rules).observeNight(17);
    }

    @Test
    void failedAdministrativeWriteLeavesEarlierAutomaticUpdatesPending(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("state.properties");
        var state = new StateStore(file);
        var original = NightState.EMPTY.skip(4, Set.of(ALEX), false, TWO_NIGHTS);
        var pending = original.skip(5, Set.of(ALEX), false, TWO_NIGHTS);
        var recovery = new Recovery(Set.of(new RateWrite(1.5f, 13000, 24000, 50f)));
        state.night("sample", original);
        state.preference(STEVE, Settings.Preference.DISABLED);
        state.journal("other clock", recovery);
        Path blocked = Files.createDirectory(dir.resolve("state.properties.tmp"));
        Path child = Files.writeString(blocked.resolve("blocked"), "");

        assertThrows(IOException.class, () -> state.night("sample", pending));
        assertThrows(IOException.class, () -> state.preference(STEVE, Settings.Preference.ENABLED));
        for (NightState change : java.util.List.of(pending.reset(null), pending.reset(ALEX), pending.activate(STEVE, TWO_NIGHTS))) {
            assertThrows(IOException.class, () -> state.saveNight("sample", change));
            assertEquals(pending, state.night("sample"));
            assertEquals(original, new StateStore(file).night("sample"));
        }

        Files.delete(child);
        Files.delete(blocked);
        // Even an unchanged journal must retry the pending night and the rolled-back preference.
        state.journal("other clock", recovery);
        var reloaded = new StateStore(file);
        assertEquals(pending, reloaded.night("sample"));
        assertEquals(Settings.Preference.DISABLED, reloaded.preference(STEVE));
        assertEquals(recovery, reloaded.recovery("other clock"));
        state.saveNight("sample", pending.reset(ALEX));
        assertEquals(pending.reset(ALEX), new StateStore(file).night("sample"));
    }

    @Test
    void clockWritesKeepTheLatestPreferencesAndRewindCheckpoint(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("state.properties");
        var state = new StateStore(file);
        String key = "shared/minecraft:overworld";
        var credited = creditedRewind(TWO_NIGHTS);
        var recovery = Recovery.EMPTY.writing(new RateWrite(1.5f, 13000, 24000, 50f));
        state.night(key, credited);
        state.preference(STEVE, Settings.Preference.ENABLED);
        state.journal(key, recovery);

        Instant firstSave = Instant.EPOCH.plusSeconds(1);
        long day17 = 17 * 24000L;
        var twice = credited.timeChanged(day17, 12 * 24000L, firstSave, new SavedClock(day17, firstSave));
        state.night(key, twice);
        state.preference(STEVE, Settings.Preference.DISABLED);
        recovery = recovery.writing(new RateWrite(1.5f, 14000, 24000, 75f));
        state.journal(key, recovery);
        var reloaded = new StateStore(file);
        assertEquals(recovery, reloaded.recovery(key));
        assertEquals(twice, reloaded.night(key));
        assertEquals(16, reloaded.night(key).resume(day17, firstSave).resolved());
        assertEquals(Settings.Preference.DISABLED, reloaded.preference(STEVE));

        var adjusted = twice.reset(ALEX);
        state.saveNight(key, adjusted);
        state.preference(STEVE, Settings.Preference.DEFAULT);
        state.journal(key, Recovery.EMPTY);
        reloaded = new StateStore(file);
        assertEquals(Recovery.EMPTY, reloaded.recovery(key));
        assertEquals(adjusted, reloaded.night(key));
        assertEquals(Settings.Preference.DEFAULT, reloaded.preference(STEVE));
        state.saveNight(key, NightState.EMPTY);
        state.journal(key, recovery);
        assertEquals(NightState.EMPTY, new StateStore(file).night(key));
    }

    @Test
    void atomicStateRoundTripAndPreferenceRemoval(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("state.properties");
        var state = new StateStore(file);
        assertEquals(Settings.Preference.DEFAULT, state.preference(STEVE));
        var night = NightState.EMPTY.activate(ALEX, TWO_NIGHTS).observeNight(4).finishNaturally(4, TWO_NIGHTS);
        state.night("shared/minecraft:overworld", night);
        state.preference(STEVE, Settings.Preference.DISABLED);
        var recovery = new Recovery(Set.of(new RateWrite(1.5f, 1000, 2000, 150f),
            new RateWrite(2.25f, 3000, 4000, 75f)));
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
        assertEquals(Set.of(1.5f), state.recovery("sample").originals(new ClockSnapshot(15000, 100)));
        state.flush();
        assertTrue(Files.readString(file).contains("version=3"));
        assertEquals(state.night("sample"), new StateStore(file).night("sample"));
    }

    @Test
    void readsVersionTwoWithoutLosingPersonalStateOrClockRecovery(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("state.properties");
        Files.writeString(file, """
            version=2
            night.sample=12,11,%s,2,1
            insomnia.%s=DISABLED
            clock.sample=1.5,13000,24000,50.0,75.0,1.5
            """.formatted(ALEX, STEVE));
        var state = new StateStore(file);
        assertEquals(2, state.night("sample").streak(ALEX).skips());
        assertEquals(Settings.Preference.DISABLED, state.preference(STEVE));
        assertEquals(Set.of(1.5f), state.recovery("sample").originals(new ClockSnapshot(16000, 75)));
        assertTrue(state.recovery("sample").originals(new ClockSnapshot(16000, 1.5f)).isEmpty());
        // An unchanged clock journal is also a valid first write after loading legacy state.
        state.journal("sample", state.recovery("sample"));
        assertTrue(Files.readString(file).contains("version=3"));
        var migrated = new StateStore(file);
        assertEquals(state.night("sample"), migrated.night("sample"));
        assertEquals(state.preference(STEVE), migrated.preference(STEVE));
        assertEquals(state.recovery("sample"), migrated.recovery("sample"));
    }

    @Test
    void oneRateCanHaveDifferentOriginalsInDifferentTimeWindows() {
        var recovery = new Recovery(Set.of(new RateWrite(1.5f, 13000, 24000, 50f)))
            .writing(new RateWrite(2.25f, 37000, 48000, 50f))
            .writing(new RateWrite(2.25f, 39000, 48000, 75f));
        assertEquals(Set.of(1.5f), recovery.originals(new ClockSnapshot(16000, 50)));
        assertEquals(Set.of(2.25f), recovery.originals(new ClockSnapshot(38000, 50)));
        assertTrue(recovery.originals(new ClockSnapshot(38000, 75)).isEmpty());
        assertTrue(recovery.originals(new ClockSnapshot(16000, Math.nextUp(50f))).isEmpty());
        assertTrue(recovery.originals(new ClockSnapshot(25000, 50)).isEmpty());
    }

    @Test
    void completedSaveKeepsOnlyItsPossibleOriginalsAndTheLiveWrite() {
        var live = new RateWrite(2.25f, 37000, 48000, 50f);
        var saved = new ClockSnapshot(16000, 50);
        var recovery = new Recovery(Set.of(new RateWrite(1.5f, 13000, 24000, 50f),
            new RateWrite(3f, 14000, 24000, 50f), new RateWrite(1.5f, 14000, 24000, 75f), live));
        var retained = recovery.retaining(saved, live);
        assertEquals(Set.of(1.5f, 3f), retained.originals(saved));
        assertEquals(Set.of(live, new RateWrite(1.5f, 16000, 16000, 50f),
            new RateWrite(3f, 16000, 16000, 50f)), retained.writes());
        var thirdOriginal = recovery.writing(new RateWrite(4f, 13000, 24000, 50f));
        assertEquals(2, thirdOriginal.retaining(saved, null).originals(saved).size());
        assertEquals(Recovery.EMPTY, retained.retaining(new ClockSnapshot(38000, 2.25f), null));
    }

    @Test
    void failedJournalReplacementKeepsThePreviousDomainEvidence(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("state.properties");
        var state = new StateStore(file);
        var older = new Recovery(Set.of(new RateWrite(1.5f, 13000, 24000, 50f)));
        String key = "shared/minecraft:overworld";
        state.journal(key, older);
        Files.createDirectory(dir.resolve("state.properties.tmp"));
        Files.writeString(dir.resolve("state.properties.tmp/blocked"), "");
        var replacement = older.writing(new RateWrite(2.25f, 37000, 48000, 50f));
        assertThrows(IOException.class, () -> state.journal(key, replacement));
        assertEquals(older, state.recovery(key));
        assertEquals(older, new StateStore(file).recovery(key));
        assertEquals(Recovery.EMPTY, state.recovery("other/minecraft:overworld"));
    }
}
