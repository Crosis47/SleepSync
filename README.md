# SleepSync

**Shared rest. Seamless sunrises.**

SleepSync manages multiplayer sleep on Paper. A world can require a fixed number of sleepers, a fraction of its eligible players, or everyone eligible. By default, one sleeper starts a three-second warmup and a five-second clock transition. By default, a player who uses three single-sleeper skips must wait one night before they can advance the clock again. Other players can still sleep to skip that night.

## Installation

1. Run Paper 26.3 build 271 or later with Java 25 or later.
2. Copy the SleepSync JAR to `plugins/` and restart the server.
3. Edit `plugins/SleepSync/config.yml`. Use `/sleepsync reload` to apply a validated configuration. Successful reloads cancel running sessions before applying the new settings. Players already in bed in a newly enabled world start counting toward the participation time at reload. Players in worlds that stay enabled keep their time already spent in bed. An invalid file leaves the running configuration in place.

SleepSync works with ordinary Java bed interactions and Bedrock clients connected through Geyser. It has no required plugins. Multiverse worlds can be targeted by their loaded names or namespaced keys. LuckPerms can grant or revoke SleepSync's Bukkit permissions normally.

## Clock and world settings

`TIME_WARP` uses Paper's native world clock rate. The sky and other time-of-day mechanics progress faster while redstone, mobs, furnaces and the rest of the server simulation retain their usual tick rate. Easing, pace, and maximum clock rate are configurable. The warp follows actual server ticks and may take longer at low TPS or when the configured rate cap requires it. `INSTANT` makes one forward jump to the selected morning. Neither mode changes the server tick rate. Paper's server tick sprint API has server-wide scope and no owner-specific handle for safe cleanup, so SleepSync does not offer `TICK_SPRINT`.

Paper defaults to independent clocks. When `time.affects-all-worlds` in `config/paper-global.yml` is true, worlds that use the same clock share ownership and Night Protection. A shared clock uses the lowest enabled skip limit and the longest configured wait. Restart the server after changing Paper's setting. All loaded worlds using a shared clock must be enabled and supported before SleepSync will move that clock. Only the initiating world's players receive shared rest and weather benefits. Daytime thunder sleep can clear weather without advancing the clock.

Set defaults under `defaults` and override individual settings under `worlds`, for example:

```yaml
worlds:
  survival:
    sleep:
      requirement:
        mode: PERCENTAGE
        percentage: 50
    time-warp:
      duration-seconds: 6.5
  creative_plots:
    enabled: false
```

SleepSync manages normal worlds using the default Overworld clock and its 24,000-tick day. Custom timelines that change the day length are unsupported. A warp leaves paused clocks and disabled daylight progression alone. The two respect settings can relax those conditions for `INSTANT`. SleepSync never unpauses a clock or changes the daylight or insomnia gamerules. The default maximum rate is 250 clock ticks per game tick. Paper's rate setter accepts positive finite floats. SleepSync caps its configurable maximum at 24,000 to avoid requesting more than a day per tick.

AFK exclusions use Paper's native idle duration. Sleeping players remain active for this check. Eligibility changes from ordinary player events are applied on the next server tick. Idle and permission changes, for which there is no general Bukkit event, are checked once a second while players are in bed. Empty worlds and awake players need no high-frequency task.

SleepSync leaves an external rate change in place during a warp and keeps the evidence needed to recover any warp rate Paper might still load after a crash. It checks Paper 26.3's clock file after queued saves finish. Once that file is readable, SleepSync keeps only evidence that matches the saved clock and any rate it still controls in a running warp. These checks use Paper's normal saves.

Recovery on load requires the live clock to match Paper's saved rate and absolute time, and the journal for that clock to identify a single previous rate. Paper stores no writer identity. An external write with the same rate and matching absolute time can look identical to a SleepSync write, including after a time rewind. If matching records disagree about the previous rate, SleepSync leaves the clock alone. If Paper's clock storage cannot be verified, such as when the file is missing or unreadable or Paper's storage internals differ, SleepSync retains the evidence and skips recovery until it can verify a saved clock on load.

## Shared rest and Night Protection

- Shared rest resets the vanilla insomnia statistic after a completed sleep. The reset audience defaults to everyone currently in the initiating world, including players excluded from the quorum. You can restrict it to eligible players, sleepers, or nobody.
- Players can opt out of shared resets to keep attracting phantoms. Personal sleep still has its usual vanilla effect. SleepSync does not remove phantoms, change spawning rules, or reset insomnia on a naturally completed protected night.
- Each player has their own single-sleeper skip streak per clock. A sleeper must meet `sleep.participation-seconds` to count. A skip with multiple qualifying sleepers uses no individual allowance.
- `max-consecutive-single-sleeper-skips` sets a player's allowance. After using it, they can still use a bed, but their sleep is excluded from both sides of the night-skip requirement. Other players can advance the night by meeting the world's ordinary requirement.
- `cooldown-nights` sets how many completed nights since a player's last single-sleeper skip reset their streak, even if it was only partly used. A full natural night or a successful skip with another qualifying sleeper counts. Nights also count while that player is offline, provided the world clock advances. A time command, interrupted warp, or daytime storm clearing does not count.
- `exempt-solo-players` gives a lone eligible player free skips while they have skips available. A player already waiting must finish their remaining nights even if they are the only player online.
- `state.properties` stores personal skip streaks, UUID-based insomnia preferences and unfinished clock recovery. Back it up with the plugin folder.
- A shared clock saves Night Protection if any loaded, enabled member with Night Protection enabled has `persist-state: true`. When no member saves, changes stay in memory and the last saved streaks stay on disk. If a clock starts in memory-only mode, its first persistent member adopts the saved streaks if present. As long as a member stays loaded after adoption, the live streaks carry through membership and configuration changes and are saved again when persistence resumes.

After a clock rewind and restart, Night Protection keeps recorded streaks and nights waited. When a later unsaved rewind follows a saved one, SleepSync can resume counting from the earlier rewind if Paper loads the same verified clock save. If SleepSync cannot verify the applicable save, it keeps the conservative boundary to avoid reopening credited nights. Rewinds and restarts award no night credit.

SleepSync reads state formats 1, 2 and 3, including format 3 files with the older single-rewind entries. When upgrading from 0.1.x, personal streaks start fresh because the old world-wide streak had no player attribution. Existing insomnia preferences and clock recovery records migrate automatically. The first state write after migration uses format 3. The pre-review 0.2.1 build at `1efe791` only reads formats 1 and 2, so back up `state.properties` before upgrading and restore that backup if you downgrade to that build. Earlier format 3 builds can read the file and ignore the additional save evidence for consecutive rewinds.

Existing configs can still use `protected-nights`. If both names appear at the same level, `cooldown-nights` takes precedence. The old `policy`, `required-percentage`, `required-players` and `reset-counter-on` keys under `night-protection` are obsolete.

MiniMessage templates are under `messages`. Chat and titles carry announcements, and action bars and boss bars carry progress. Template fields include `<world>`, `<player>`, `<sleepers>`, `<required>`, `<eligible>`, `<remaining>`, `<progress>`, `<rate>`, `<consecutive>`, `<limit>` and `<cooldown_nights>`. Existing templates can still use `<protected_nights>`. Insomnia templates support `<preference>` and `<effective>`. An empty template silences that message.

A blank `messages.weather` silences all successful daytime weather announcements. Clearing both rain and thunder uses `messages.weather`. For a successful single-field clear, an explicit `messages.weather-rain` or `messages.weather-thunder` takes precedence, including a blank value. If that entry is absent, SleepSync uses a customized `messages.weather` or, with the stock storm wording, the bundled rain or thunder message. When a requested field remains active, `messages.cancelled` reports which requested weather remains.

## Commands

| Command | Permission |
| --- | --- |
| `/sleepsync help` | Everyone |
| `/sleepsync status [world]` | `sleepsync.status` |
| `/sleepsync insomnia [on|off|default]` | `sleepsync.insomnia.preference` |
| `/sleepsync protection status [world] [player]` | `sleepsync.protection.status` |
| `/sleepsync protection reset\|activate\|deactivate [world] [player]` | `sleepsync.protection.manage` |
| `/sleepsync cancel [world]` | `sleepsync.cancel` |
| `/sleepsync reload` | `sleepsync.reload` |

The status and insomnia permissions are enabled for ordinary players. Protection status shows your streak in game and a clock summary from the console. With the manage permission, specify a world and an online player name or UUID to inspect or change that player's streak. `activate` begins the player's wait and `deactivate` clears their streak. `reset [world]` clears every player's streak on that clock. Console commands with a world argument require a loaded world name. You can grant `sleepsync.admin` for all administrative commands. Grant `sleepsync.sleep.exempt` to exclude a player from the quorum when permission exclusions are enabled. Use `sleepsync.notify` and its `.chat`, `.actionbar`, `.bossbar` and `.title` children to control notifications.

## Build and verify

Run `sh gradlew clean build` with JDK 25 installed. On Windows use `gradlew.bat`. The plugin JAR is in `build/libs/`.

Paper integration tests use two offline headless Java clients on loopback. Supply the [Paper 26.3 server JAR](https://papermc.io/downloads/paper) and a [Geyser-Spigot JAR](https://geysermc.org/download) whose bundled MCProtocolLib targets Java 26.3. Geyser supplies the test client library and is not installed on the test server. After reading and accepting the [Minecraft EULA](https://aka.ms/MinecraftEULA), run:

```text
sh gradlew paperTest -Psleepsync.test.acceptEula=true -Psleepsync.test.paperJar=/path/paper.jar -Psleepsync.test.clientJar=/path/Geyser-Spigot.jar
```

The Paper harness covers actual bed entry, plugin vetoes, cancellation during warmup and warp, external rates, pause, shared-rest preferences, Night Protection, weather, reload, shared clocks and crash recovery. Failed runs retain logs under `build/paper-test-tmp/`.

### Java and Bedrock checks

1. Connect a Java player and a Bedrock player through Geyser. Set the Overworld to nighttime. Enter a bed with one player and watch the sky from the other. Check that the warmup and warp render clearly, morning arrives smoothly and the configured original rate returns. Repeat with each client as the sleeper.
2. Give both players a nonzero `TIME_SINCE_REST` on a test server using an API probe. Set the awake player to `insomnia on` and confirm a reset. Repeat with `insomnia off` and confirm their statistic keeps increasing. Have the opted-out player sleep personally and check the vanilla reset and respawn location.
3. Keep two eligible players present while the same player skips three nights. On the fourth night, verify that player cannot skip alone. Have the other player skip it, then confirm the first player's allowance resets. Repeat with a natural night while the first player is offline. Check natural phantom spawning after an opted-out player has remained awake for the vanilla threshold in suitable conditions.
4. Start a warp, then wake, disconnect, or leave the world with enough sleepers to break the quorum. Verify the clock continues forward at its original rate and the awake observer retains their insomnia.


