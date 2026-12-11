# SleepSync Codebase Review

## 1. Review Summary

SleepSync 0.2.1 has a small production dependency footprint and useful coverage on real Paper, but its recovery journal and Night Protection can diverge from world state after a crash, clock rewind, or shared-world startup. The working tree was clean at `1efe7910fe10331f3cc1401c166bc4bca832be74` and the plan covers **0 P0, 3 P1, 6 P2, and 2 P3 findings** with **6 PATCH tasks and 2 TEST tasks**. A temporary Temurin 25.0.5.1 JDK resolved the initial toolchain failure, after which `clean build` passed all 19 unit tests and `paperTest` passed both suites on Paper 26.3 build 271 with Geyser-Spigot build 1333 supplying the Java protocol client. The JAR contains only SleepSync and its resources, and the Gradle 10 compatibility warning was reproduced. Graphical Java and Bedrock behavior, other Paper builds, and server tick latency remain unverified.

## 2. Implementation Plan

Default model: **GPT6.2 Sol** (`gpt-6.2-sol`).

| Order / task | Objective | Finding IDs | Requires / gates | Effort | Codex chat |
|---|---|---|---|---|---|
| 1 / PATCH-01 | Preserve recovery across an unsaved external rate change | P1-01 | — | High | New |
| 2 / PATCH-02 | Keep Night Protection correct after rewinds and failed saves | P1-02, P2-01 | — | High | New |
| 3 / PATCH-03 | Reconcile world registration and reload | P1-03, P2-02 | PATCH-02 | Medium | PATCH-02 |
| 4 / PATCH-04 | Settle daytime storm sessions once and report the outcome accurately | P2-03 | — | Medium | New |
| 5 / PATCH-05 | Clear stale progress and simplify one-shot notices | P2-04, P3-01 | — | Low | New |
| 6 / PATCH-06 | Fix Gradle resource expansion and consolidate unit-test settings | P3-02 | — | Low | New |
| 7 / TEST-01 | Measure main-thread journal cost | P2-05 | PATCH-01 | Medium | PATCH-01 |
| 8 / TEST-02 | Run integrated release validation | — | PATCH-01, PATCH-02, PATCH-03, PATCH-04, PATCH-05, PATCH-06, TEST-01; GATE-01 for client sign-off | Medium | New |

### PATCH-01 — Preserve recovery across an unsaved external rate change

- **P1-01 (confirmed)** After Paper saves an accelerated clock, a later unsaved external rate change makes SleepSync delete the only record that could restore the original rate after a crash. `SleepEngine.restore()` and `recover()`, lines 605–619 and 229–242.

**Model:** GPT6.2 Sol — High

**Implementation Prompt — Start a fresh Codex chat**

```text
Fix SleepSync crash recovery in SleepEngine.applyRate(), restore() and recover() and StateStore.Recovery/journal(). The existing PaperProbe proves that save-all flush can persist a live accelerated rate on Paper 26.3 build 271. If another plugin then sets a different rate, restore() correctly leaves that rate alone in memory but immediately deletes the journal. If the process dies before Paper saves again, the previous accelerated snapshot comes back without recovery evidence.

Preserve the evidence needed for that Paper snapshot while relinquishing live ownership. Verify when Paper actually persists the clock before retiring evidence. Check the adjacent case where a new warp could replace the only evidence for an older persisted rate and cover it if reproduced. Bind rate and clock-time matching to the correct domain and original rate. A mismatch must never cause a write, and multiple possible original rates must not trigger a guess. A clean restart from a saved external rate must keep it. Keep retention bounded by available save evidence, preserve read compatibility with state formats 1 and 2, and retain durable journal-before-rate ordering. Do not force a world save on the hot path. Document residual ambiguity, including identical rate and time matches. If the runtime cannot establish a safe retirement point for a case, report it and retain conservative matching.

Extend StateTest and the existing PaperIntegration/PaperProbe recovery run in disposable worlds. Compare forced termination after a saved accelerated snapshot plus unsaved takeover with restart after the external rate is saved. Assert that the live external change survives, and retain the ordinary interrupted-warp recovery, graceful cancellation and shared-clock cases. Run clean build and relevant paperTest cases using JDK 25, Paper 26.3 and the documented Java protocol-client JAR. Do not deploy or change Paper settings on an existing server.

Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Explain what was wrong, what is better now, and why the improvement matters to someone with no programming knowledge. Use short, benefit-oriented statements. Focus exclusively on practical outcomes such as improved security, reliability, performance, usability, compatibility, or maintainability. Do not describe implementation mechanisms or use programming jargon. Reserve all technical details for Changed Files. For validation-only work, explain what confidence the results provide and what remains uncertain.
  Format as a bold section heading followed by short bullets: `- **Benefit:** Plain-language outcome and why it helps.` Use specific benefit labels (e.g., Better reliability), only for applicable outcomes; omit technical details and unsupported claims. Use the same style for validation-only results.
- Changed Files: Group related technical changes; state if none.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

### PATCH-02 — Keep Night Protection correct after rewinds and failed saves

- **P1-02 (confirmed)** A backward `/time set` or equivalent API call can stop night accounting until the clock catches up to its old day number. `NightState.observeNight()`, `finishNaturally()` and `skip()`, lines 31–47, and `SleepEngine.timeChanged()`, lines 917–925.
- **P2-01 (confirmed)** A failed state write on an administrative protection change still produces a success message and can reverse on restart. `SleepCommands.protection()`, lines 139–142, and `SleepEngine.protectionAction()` and `updateNight()`, lines 876–888 and 739–745.

**Model:** GPT6.2 Sol — High

**Implementation Prompt — Start a fresh Codex chat**

```text
Fix Night Protection accounting in NightState, SleepEngine.timeChanged()/trackNight()/protectionAction()/updateNight(), StateStore.night() and SleepCommands.protection(). NightState.resolved suppresses double credit by absolute day. A committed rewind to before that day currently clears only natural-night observation, leaving valid skips and natural nights locked out. Verify the applied time change and reconcile the deduplication boundary when the clock actually moves backward. Preserve each UUID's streak and wait progress, discard interrupted natural-night observation, and let the next qualifying skip or fully observed natural night count once. A time command, declined update, forward jump, interrupted warp or restart/load itself must award zero nights. Keep same-night duplicate protection and existing save compatibility, aliases and permission checks. Cover restart after a persisted rewind and avoid granting credit merely because Paper and plugin snapshots were saved at different times.

For explicit reset, activate and deactivate, make command feedback match the persistence policy. When persistence is enabled, acknowledge success and publish the new streak only after a successful write. On failure, roll back only the attempted administrative change, preserve earlier pending automatic updates for retry and report failure. Preserve intentional in-memory operation when persist-state is false. Keep target and world resolution.

Use StateTest for accounting, round trips and synthetic write failure, and PaperProbe for a real backward command, subsequent qualifying skip or natural night, and an administrator change. Include a player with skips left, a player on cooldown, forward time changes, duplicate suppression and write-failure feedback. Run clean build and relevant paperTest cases on disposable Paper 26.3 with JDK 25. Keep unrelated recovery records and insomnia preferences intact.

Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Explain what was wrong, what is better now, and why the improvement matters to someone with no programming knowledge. Use short, benefit-oriented statements. Focus exclusively on practical outcomes such as improved security, reliability, performance, usability, compatibility, or maintainability. Do not describe implementation mechanisms or use programming jargon. Reserve all technical details for Changed Files. For validation-only work, explain what confidence the results provide and what remains uncertain.
  Format as a bold section heading followed by short bullets: `- **Benefit:** Plain-language outcome and why it helps.` Use specific benefit labels (e.g., Better reliability), only for applicable outcomes; omit technical details and unsupported claims. Use the same style for validation-only results.
- Changed Files: Group related technical changes; state if none.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

### PATCH-03 — Reconcile world registration and reload

- **P1-03 (confirmed)** The first registered world can erase saved shared-clock streaks before a second world enables persistence for the domain. `SleepEngine.start()`, `addWorld()` and `updateDomainRules()`, lines 176–178 and 205–270.
- **P2-02 (confirmed)** Enabling a world on reload misses players already sleeping there, so they must leave and reenter bed before SleepSync counts them. `SleepEngine.reload()`, `refresh()` and `enter()`, lines 191–202, 334–343 and 967–982.

**Model:** GPT6.2 Sol — Medium

**Implementation Prompt — Continue in PATCH-02's Codex chat**

```text
Reconcile SleepEngine world registration and configuration reload. Verify NightState handles committed backward clock changes without losing streaks and administrator changes acknowledge durable state when persistence is enabled. Keep those semantics and existing StateStore formats. start() calls addWorld() sequentially. addWorld() loads saved state and may clear it when the first member has persist-state false, although updateDomainRules() ORs persistence across enabled protection members. Defer the initial persistence decision until all currently loaded worlds are registered. A persistent member must retain shared saved state regardless of iteration order. Cover subsequent loads, unloads and reloads without clearing saved state merely because a shared domain is temporarily incomplete. Define how persisted state is adopted when a persistent member loads late and retain deliberate memory-only operation. Keep recovery and shared-clock vetoes intact, including the disabled-world block, lowest skip limit and longest wait.

When a disabled world becomes managed on successful reload, reconcile its bed map with players already sleeping, using the registration seeding rule. Start a valid participation timestamp for newly adopted sleepers and preserve existing confirmed entry timestamps for worlds that stay managed. Exclude stale beds from disabled or unloaded worlds. Keep invalid reloads inert and successful reloads cancelling active sessions. Reuse PaperIntegration/PaperProbe and cover mixed-persistence startup in both registration orders, late membership and an already-sleeping player in a newly enabled world. Assert correct saved streaks and one session with the required participation time. Run clean build and paperTest with JDK 25 and disposable Paper 26.3 worlds. Update README.md where the persistence or reload contract needs clarification.

Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Explain what was wrong, what is better now, and why the improvement matters to someone with no programming knowledge. Use short, benefit-oriented statements. Focus exclusively on practical outcomes such as improved security, reliability, performance, usability, compatibility, or maintainability. Do not describe implementation mechanisms or use programming jargon. Reserve all technical details for Changed Files. For validation-only work, explain what confidence the results provide and what remains uncertain.
  Format as a bold section heading followed by short bullets: `- **Benefit:** Plain-language outcome and why it helps.` Use specific benefit labels (e.g., Better reliability), only for applicable outcomes; omit technical details and unsupported claims. Use the same style for validation-only results.
- Changed Files: Group related technical changes; state if none.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

### PATCH-04 — Settle daytime storm sessions once and report the outcome accurately

- **P2-03 (confirmed)** A weather veto can cause the same sleepers to trigger repeated attempts, and a partial clear can announce that the storm cleared. `SleepEngine.finish()` and `clearWeather()`, lines 623–678, and the periodic `track()` refresh, lines 681–686.

**Model:** GPT6.2 Sol — Medium

**Implementation Prompt — Start a fresh Codex chat**

```text
Fix daytime CLEAR_WEATHER completion in SleepEngine.refresh(), canStart(), finish(), clearWeather() and the weather event handlers. Update the weather message in config.yml as needed. finish() ends a declined clear without suppressing reentry while the same players remain in bed and thunder persists. clearWeather() treats either flag changing as success, so a partial clear can emit the full-storm announcement. Judge completion by the requested rain and thunder outcomes. Respect externally changed or vetoed states and prevent retries and repeated notices for unchanged bed and weather conditions after a declined attempt. A new attempt should be possible on bed reentry or a new weather episode. Give accurate feedback for a deliberate one-field clear and for a partial veto. Grant shared rest on successful daytime completion. Keep night completion independent of weather success and retain VANILLA mode, clock state, weather gamerules, per-world scope, customized messages and permissions.

Paper 26.3 CraftWorld weather setters can reset duration counters even when the underlying event is vetoed. Avoid repeated setter calls and test with a cooperating veto listener. Extend the existing PaperProbe weather scenario for both fields allowed, both vetoed, rain-only and thunder-only configurations, and one of two requested changes vetoed. Inspect attempt/notice counts over several tracker intervals, assert zero daytime time skip and Night Protection credit, and verify reentry can succeed after the veto is lifted. Run clean build and paperTest on JDK 25 with disposable Paper 26.3 worlds.

Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Explain what was wrong, what is better now, and why the improvement matters to someone with no programming knowledge. Use short, benefit-oriented statements. Focus exclusively on practical outcomes such as improved security, reliability, performance, usability, compatibility, or maintainability. Do not describe implementation mechanisms or use programming jargon. Reserve all technical details for Changed Files. For validation-only work, explain what confidence the results provide and what remains uncertain.
  Format as a bold section heading followed by short bullets: `- **Benefit:** Plain-language outcome and why it helps.` Use specific benefit labels (e.g., Better reliability), only for applicable outcomes; omit technical details and unsupported claims. Use the same style for validation-only results.
- Changed Files: Group related technical changes; state if none.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

### PATCH-05 — Clear stale progress and simplify one-shot notices

- **P2-04 (confirmed)** With a boss bar enabled, a blank warp template leaves the warmup bar visible until the session ends. `Messages.Delivery.show()`, lines 46–65.
- **P3-01 (confirmed)** The participation notice creates boss-bar delivery state for a chat/title-only call through a single-use wrapper. `SleepEngine.reportParticipation()` and `notice()`, lines 784–794.

**Model:** GPT6.2 Sol — Low

**Implementation Prompt — Start a fresh Codex chat**

```text
In Messages.Delivery.show() and SleepEngine.show()/reportParticipation()/notice(), clear SleepSync's own boss bar when progress transitions to an empty template. The blank-template early return currently retains previous viewers and text. Handle the phase change promptly rather than waiting for session finish or the next periodic warp update. Keep other plugins' bars untouched. Send one-shot participation through the shared stateless announcement path and delete the single-use notice() wrapper. Preserve one render per audience, chat/title permission checks, current placeholders, blank-template behavior, boss-bar viewer cleanup on world changes and unparsed MiniMessage substitutions. Avoid blanket action-bar clears.

Run clean build. Use the existing Paper test setup or a graphical check in a disposable world with boss bars enabled, warmup nonempty and warp blank. The warmup bar must clear when the warp starts; a nonempty warp must advance the bar, and cancel must remove it. Verify the participation notice reaches the appropriate chat/title recipients. Report visual checks separately if the available headless client cannot assert display state.

Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Explain what was wrong, what is better now, and why the improvement matters to someone with no programming knowledge. Use short, benefit-oriented statements. Focus exclusively on practical outcomes such as improved security, reliability, performance, usability, compatibility, or maintainability. Do not describe implementation mechanisms or use programming jargon. Reserve all technical details for Changed Files. For validation-only work, explain what confidence the results provide and what remains uncertain.
  Format as a bold section heading followed by short bullets: `- **Benefit:** Plain-language outcome and why it helps.` Use specific benefit labels (e.g., Better reliability), only for applicable outcomes; omit technical details and unsupported claims. Use the same style for validation-only results.
- Changed Files: Group related technical changes; state if none.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

### PATCH-06 — Fix Gradle resource expansion and consolidate unit-test settings

- **P3-02 (confirmed)** `build.gradle:31` reads `project.version` during resource task execution, raising a Gradle 10 incompatibility warning; the consecutive `test` blocks configure the same task.

**Model:** GPT6.2 Sol — Low

**Implementation Prompt — Start a fresh Codex chat**

```text
In SleepSync build.gradle, resolve the project version during configuration and reuse that value for the processResources input and plugin.yml expansion. Gradle 9.5.1 with --warning-mode all reports an execution-time Task.project lookup in the filesMatching('plugin.yml') closure. Consolidate the duplicate test configuration blocks while retaining JUnit Platform and the PaperIntegration exclusion from ordinary test. Preserve the separate paperTest task, JDK 25, pinned dependencies, archive reproducibility and the descriptor version.

Run clean build --warning-mode all with JDK 25. Verify the execution-time warning is gone, the unit tests run and the plugin JAR has the configured descriptor version and no test or Paper classes. Verify paperTest still selects PaperIntegration with the documented tooling when available. Keep the current Gradle wrapper version.

Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Explain what was wrong, what is better now, and why the improvement matters to someone with no programming knowledge. Use short, benefit-oriented statements. Focus exclusively on practical outcomes such as improved security, reliability, performance, usability, compatibility, or maintainability. Do not describe implementation mechanisms or use programming jargon. Reserve all technical details for Changed Files. For validation-only work, explain what confidence the results provide and what remains uncertain.
  Format as a bold section heading followed by short bullets: `- **Benefit:** Plain-language outcome and why it helps.` Use specific benefit labels (e.g., Better reliability), only for applicable outcomes; omit technical details and unsupported claims. Use the same style for validation-only results.
- Changed Files: Group related technical changes; state if none.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

### TEST-01 — Measure main-thread journal cost

- **P2-05 (confirmed work, unmeasured impact)** Each newly seen warp rate can synchronously serialize and sort the entire state, force a temporary file to storage and atomically replace it. `SleepEngine.applyRate()`, lines 561–589, and `StateStore.journal()` and `flush()`, lines 132–177.

**Model:** GPT6.2 Sol — Medium

**Testing Prompt — Continue in PATCH-01's Codex chat**

```text
Validate SleepSync's native warp journal cost on disposable Paper 26.3 with JDK 25. First verify that SleepEngine and StateStore preserve journal evidence when a live external rate takes over after an accelerated Paper save, keep exact clock/time/rate matching, and durably journal changes before writing the native rate. Stop and report a missing prerequisite. Profile the shipped default profile and the supported one-tick update interval with synthetic state at a documented scale, compared with ordinary ticks on the same storage. Use repeated matched runs and existing JVM/server diagnostics, with temporary instrumentation only if necessary. Record state size, distinct journal writes, main-thread time attributable to serialization and file force, and observed tick-time tail. Distinguish Paper saves from plugin writes. No production edits, permanent profiler, fixture framework or deployment.

If the journal produces repeatable material tick stalls, propose the smallest follow-up based on the measured bottleneck and preserve durable-before-rate writes and conservative matching. If the signal is immaterial, close the investigation within the tested envelope. If representative storage or state volume is unavailable, report the coverage gap.

Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Explain what was wrong, what is better now, and why the improvement matters to someone with no programming knowledge. Use short, benefit-oriented statements. Focus exclusively on practical outcomes such as improved security, reliability, performance, usability, compatibility, or maintainability. Do not describe implementation mechanisms or use programming jargon. Reserve all technical details for Changed Files. For validation-only work, explain what confidence the results provide and what remains uncertain.
  Format as a bold section heading followed by short bullets: `- **Benefit:** Plain-language outcome and why it helps.` Use specific benefit labels (e.g., Better reliability), only for applicable outcomes; omit technical details and unsupported claims. Use the same style for validation-only results.
- Changed Files: Group related technical changes; state if none.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

### TEST-02 — Run integrated release validation

Verify the shipped artifact and the interactions among clock recovery, Night Protection, reload, weather and notifications.

**Model:** GPT6.2 Sol — Medium

**Testing Prompt — Start a fresh Codex chat**

```text
Run a validation-only release check for SleepSync. Verify the checkout contains conservative crash recovery after an unsaved external takeover, Night Protection that survives rewinds and failed administrative writes, shared persistence independent of registration order, reload adoption of existing sleepers, single-attempt daytime storm outcomes, blank progress boss-bar cleanup and warning-free plugin resource expansion. Stop on missing corrective prerequisites, or verify and report equivalent fixes. Obtain the journal measurement outcome if available and record any open performance decision rather than rerunning the profile.

Use JDK 25 to run clean build --warning-mode all and the existing loopback paperTest with an authorized Minecraft EULA setting, a disposable Paper 26.3 build 271 server and a compatible Java protocol-client JAR. Inspect test XML and retained failure logs. Verify unit regressions and both baseline Paper suites plus any newly registered suites actually run. Check independent and shared clock scope, pause/veto behavior, cleanup and crash restart, clock rewind, old-state readability, failed versus successful reload, weather-only completion, permissions and personal insomnia opt-out. Inspect the packaged descriptor and JAR contents. No source edits, live deployment or claims about visual behavior based on headless Java tests. GATE-01 is release sign-off for graphical Java and Bedrock behavior and does not block this automated run. Report it as outstanding if it was not performed.

Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Explain what was wrong, what is better now, and why the improvement matters to someone with no programming knowledge. Use short, benefit-oriented statements. Focus exclusively on practical outcomes such as improved security, reliability, performance, usability, compatibility, or maintainability. Do not describe implementation mechanisms or use programming jargon. Reserve all technical details for Changed Files. For validation-only work, explain what confidence the results provide and what remains uncertain.
  Format as a bold section heading followed by short bullets: `- **Benefit:** Plain-language outcome and why it helps.` Use specific benefit labels (e.g., Better reliability), only for applicable outcomes; omit technical details and unsupported claims. Use the same style for validation-only results.
- Changed Files: Group related technical changes; state if none.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

## 3. Outstanding Reviewer Actions & Risks

- **GATE-01 — Client release sign-off, after TEST-02.** On a disposable Paper 26.3 server using Geyser, join with one graphical Java and one Bedrock client. Let each initiate a warp and verify readable progress, a smooth sunrise and restoration of the prior rate. With boss bars on, set `messages.warp` blank and verify the warmup bar clears on both clients when the warp starts. In a fresh session, break quorum before dawn by leaving bed or disconnecting. Expect cancellation feedback, no lingering bar, normal clock advancement and no shared insomnia reset for the observer. Hold client compatibility sign-off if either platform fails. The automated harness uses only the Java protocol.
- **P2-06 — External `CUSTOM` time-event mutation (confirmed integration limit, fix deferred).** `SleepEngine.advanceOnce()`, `vetoVanillaSkip()` and `timeChanged()` (lines 592–603 and 896–925) identify writes by session, domain and reason. A nested same-domain `CUSTOM` write can match that guard, and a later `HIGHEST` handler can overwrite the clamp. Paper 26.3 build 271 `CraftWorld.setFullTime()` applies the final event amount before SleepSync can detect an altered target. Use a disposable probe with the actual time controller if one is part of the target deployment. Require forward-only bounded movement and honest completion feedback before signing off that combination. Defer a general change until a supported Paper mechanism can distinguish the event and enforce the bound. The default native warp with correction set to zero avoids this final setter.
