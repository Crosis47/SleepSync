package crosis47.minecraft.sleepsync;

import static org.junit.jupiter.api.Assertions.*;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class SettingsTest {
    private Settings settings(String yaml) throws Exception {
        try (var input = new InputStreamReader(getClass().getResourceAsStream("/config.yml"), StandardCharsets.UTF_8)) {
            return Settings.load(Settings.yaml(new StringReader(yaml)), Settings.yaml(input));
        }
    }

    @Test
    void defaultsMatchThePluginBrief() throws Exception {
        Settings.WorldSettings world = settings("{}").defaults();
        assertEquals(1, world.sleep().threshold().required(12));
        assertEquals(60, world.sleep().warmup());
        assertEquals(100, world.warp().duration(1, 12));
        assertEquals(250, world.warp().maximumRate());
        assertEquals(Settings.Mode.TIME_WARP, world.warp().mode());
        assertEquals(Settings.ResetAudience.ALL_WORLD_PLAYERS, world.insomnia().audience());
        assertEquals(3, world.protection().limit());
        assertEquals(1, world.protection().cooldownNights());
    }

    @Test
    void daytimeWeatherTemplatesRespectLegacyAndFieldOverrides() throws Exception {
        var stock = settings("{}").messages();
        String legacyStock = "<aqua>The storm in <world> has cleared.</aqua>";
        assertEquals(stock, settings("messages: {weather: '" + legacyStock + "'}").messages());
        assertEquals("<aqua>The rain in <world> has cleared.</aqua>", stock.get("weather-rain"));
        assertEquals("<aqua>The thunder in <world> has cleared.</aqua>", stock.get("weather-thunder"));

        var legacy = settings("messages: {weather: 'Storm passed in <world>'}").messages();
        assertEquals(legacy.get("weather"), legacy.get("weather-rain"));
        assertEquals(legacy.get("weather"), legacy.get("weather-thunder"));

        var explicit = settings("""
            messages:
              weather: 'Storm passed'
              weather-rain: 'Rain stopped'
              weather-thunder: ''
            """).messages();
        assertEquals("Storm passed", explicit.get("weather"));
        assertEquals("Rain stopped", explicit.get("weather-rain"));
        assertEquals("", explicit.get("weather-thunder"));

        var muted = settings("messages: {weather: '  ', weather-rain: 'Rain stopped'}").messages();
        assertTrue(muted.get("weather").isBlank());
        assertTrue(muted.get("weather-rain").isBlank());
        assertTrue(muted.get("weather-thunder").isBlank());
        assertEquals(stock.get("cancelled"), muted.get("cancelled"));
        assertEquals(stock.get("complete"), muted.get("complete"));
    }

    @Test
    void worldOverridesInheritBothDefaultLayers() throws Exception {
        var settings = settings("""
            defaults:
              sleep:
                warmup-seconds: 2.55
                requirement:
                  mode: PERCENTAGE
                  percentage: 31.5
              phantoms:
                player-preferences:
                  allow-opt-out: false
            worlds:
              world.with.periods:
                sleep:
                  requirement:
                    percentage: 50
              example:second:
                time-warp:
                  mode: INSTANT
            """);
        var world = settings.worlds().get("world.with.periods");
        assertEquals(51, world.sleep().warmup());
        assertEquals(Settings.Requirement.PERCENTAGE, world.sleep().threshold().mode());
        assertEquals(3, world.sleep().threshold().required(5));
        assertFalse(world.insomnia().optOut());
        assertTrue(world.insomnia().optIn());
        assertEquals(Settings.Mode.INSTANT, settings.worlds().get("example:second").warp().mode());
        assertEquals(4, settings.defaults().sleep().threshold().required(12));
    }

    @Test
    void cooldownNightsSupportsLegacyKeysAndWorldInheritance() throws Exception {
        var legacy = settings("defaults: {night-protection: {protected-nights: 4}}");
        assertEquals(4, legacy.defaults().protection().cooldownNights());

        var mixed = settings("""
            defaults:
              night-protection:
                cooldown-nights: 2
                protected-nights: 9
            worlds:
              legacy: {night-protection: {protected-nights: 3}}
              both: {night-protection: {cooldown-nights: 5, protected-nights: 8}}
              inherited: {night-protection: {enabled: false}}
            """);
        assertEquals(2, mixed.defaults().protection().cooldownNights());
        assertEquals(3, mixed.worlds().get("legacy").protection().cooldownNights());
        assertEquals(5, mixed.worlds().get("both").protection().cooldownNights());
        assertEquals(2, mixed.worlds().get("inherited").protection().cooldownNights());
    }

    @Test
    void fractionalValuesAndConfigurationErrorsAreValidated() throws Exception {
        assertEquals(51, settings("defaults: {time-warp: {duration-seconds: 2.52}}").defaults().warp().duration());
        for (String invalid : new String[] {
            "config-version: 9", "defaults: {exclusions: {afk: 'true'}}",
            "defaults: {sleep: {requirement: {percentage: 101}}}",
            "defaults: {sleep: {requirement: {players: 1.5}}}",
            "defaults: {sleep: {requirement: {mode: MOST}}}",
            "defaults: {time-warp: {maximum-clock-rate: .nan}}",
            "defaults: {time-warp: {duration-seconds: 0}}",
            "defaults: {time-warp: {easing: {acceleration-percent: 61, deceleration-percent: 40}}}",
            "defaults: {time-warp: {dynamic: {minimum-duration-seconds: 3.04, maximum-duration-seconds: 3.02}}}",
            "defaults: {phantoms: {player-preferences: {default: DEFAULT}}}", "worlds: {bad: false}",
            "defaults: {night-protection: {cooldown-nights: 0}}",
            "worlds: {legacy: {night-protection: {protected-nights: 1.5}}}"
        }) assertThrows(IllegalArgumentException.class, () -> settings(invalid), invalid);
    }

    @Test
    void thresholdAndExclusionRules() {
        for (var mode : Settings.Requirement.values()) {
            int required = new Settings.Threshold(mode, 3, 60).required(6);
            assertEquals(switch (mode) { case COUNT -> 3; case PERCENTAGE -> 4; case ALL -> 6; }, required);
        }
        assertEquals(1, new Settings.Threshold(Settings.Requirement.ALL, 3, 50).required(0));
        var all = new Settings.Exclusions(true, true, true, true);
        assertTrue(all.eligible(false, false, false, false));
        assertFalse(all.eligible(true, false, false, false));
        assertFalse(all.eligible(false, true, false, false));
        assertFalse(all.eligible(false, false, true, false));
        assertFalse(all.eligible(false, false, false, true));
        assertTrue(new Settings.Exclusions(false, false, false, false).eligible(true, true, true, true));
    }

    @Test
    void insomniaAudienceAndServerSettingsTakePrecedence() {
        for (var audience : Settings.ResetAudience.values()) {
            var rules = new Settings.Insomnia(true, audience, true, Settings.Preference.ENABLED, true, true);
            assertEquals(audience != Settings.ResetAudience.NONE, rules.resets(Settings.Preference.ENABLED, true, true));
            assertFalse(rules.resets(Settings.Preference.DISABLED, true, true));
            assertEquals(audience == Settings.ResetAudience.ALL_WORLD_PLAYERS,
                rules.resets(Settings.Preference.DEFAULT, false, false));
        }
        var none = new Settings.Insomnia(false, Settings.ResetAudience.ALL_WORLD_PLAYERS, true,
            Settings.Preference.ENABLED, true, true);
        assertFalse(none.resets(Settings.Preference.ENABLED, true, true));
        var denyOptOut = new Settings.Insomnia(true, Settings.ResetAudience.SLEEPING_PLAYERS, true,
            Settings.Preference.ENABLED, false, true);
        assertFalse(denyOptOut.permits(Settings.Preference.DISABLED));
        assertTrue(denyOptOut.resets(Settings.Preference.DISABLED, false, true));
        var denyOptIn = new Settings.Insomnia(true, Settings.ResetAudience.ALL_WORLD_PLAYERS, true,
            Settings.Preference.DISABLED, true, false);
        assertFalse(denyOptIn.resets(Settings.Preference.ENABLED, true, true));
        var disabled = new Settings.Insomnia(true, Settings.ResetAudience.ALL_WORLD_PLAYERS, false,
            Settings.Preference.DISABLED, true, true);
        assertTrue(disabled.resets(Settings.Preference.DISABLED, true, true));
        assertTrue(disabled.permits(Settings.Preference.DEFAULT));
    }
}
