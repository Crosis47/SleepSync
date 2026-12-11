# SleepSync Post-Implementation Audit

## 1. Audit Summary & Current Readiness

[SleepSync-Codebase-Review.md](SleepSync-Codebase-Review.md) (blob `eb45928ad953882322f4886ddd08b51150c58663`) identifies clean `1efe7910fe10331f3cc1401c166bc4bca832be74` as the baseline, corroborated by its source references and Gradle warning location. The audited `main` working tree had that same HEAD, 12 unstaged modifications, the untracked production file `PaperClockSave.java`, the untracked original review and an empty index.

**PASS** `gradlew.bat -I audit.init.gradle clean build --warning-mode all` on Temurin 25.0.5.1 ran 25 unit tests with zero skips, emitted no Gradle compatibility warning and packaged the expected `0.2.1` JAR. **FAIL** `gradlew.bat -I audit.init.gradle paperTest --warning-mode all` with the documented EULA/JAR properties had 9 passes, 1 weather probe failure and zero skips on disposable Paper 26.3 build 271 with the Geyser-Spigot 1333 Java protocol client. A separate Java probe against the rebuilt JAR also reproduced the two-rewind failure.

**Not ready — corrective work required**

**Findings** · 0 P0, 1 P1, 3 P2, 0 P3 · One configuration regression, one new product defect, one new test defect and a measured journal cost

**Plan** · 3 PATCH tasks, 1 TEST task · Graphical Java and Bedrock sign-off open

## 2. Original Finding Verification

- **Verified resolved (7)** — Original `P1-01`, `P1-03`, `P2-01`, `P2-02`, `P2-04`, `P3-01` and `P3-02`.
- **Partially resolved (3)** — Original `P1-02` handles a single saved rewind and rejects a stale Paper snapshot, with a two-rewind restart failure remaining (`P1-01` / PATCH-01). Original `P2-03` settles the requested weather changes and suppresses repeat attempts, with template compatibility and test timing defects remaining (`P2-01` and `P2-02` / PATCH-02). Original `P2-05` was measured, and full-state serialization still consumes significant tick time at the larger synthetic scale (`P2-03` / PATCH-03).
- **Intentionally deferred (1)** — Original `P2-06` concerns nested or late-mutated `CUSTOM` clock events during the final setter. The event guard and final amount handling on Paper 26.3 build 271 still leave that interaction open. See Section 4.
- **Original task and checkpoint exceptions** — The six PATCH completion summaries broadly match the checkout. Cleanup assigned to Original PATCH-05 and PATCH-06 is present. Original TEST-01 ran as a temporary instrumented profile. Original TEST-02 reported 9/10 in its full run and a passing isolated weather retry. The weather timing failure was independently reproduced during this audit. The original graphical gate was reported as **NOT RUN**. The first audit `clean` cleared the prior ignored `build/release-validation/paperTest-full.xml` before inspection. The prior tally is from its completion summary, and the [current Paper XML](/C:/Users/crosi/AppData/Local/Temp/sleepsync-audit-72329031/build/test-results/paperTest/TEST-crosis47.minecraft.sleepsync.PaperIntegration.xml) and [weather failure log](/C:/Users/crosi/AppData/Local/Temp/sleepsync-audit-72329031/build/paper-test-tmp/junit-18139194692336619948/weather.log) are retained in the disposable audit directory.

## 3. Corrective Implementation Plan

Default model **GPT6.2 Sol** (`gpt-6.2-sol`).

| Order / task | Objective | Finding IDs | Requires / gates | Effort | Codex chat |
|---|---|---|---|---|---|
| 1 / PATCH-01 | Preserve the saved boundary across successive rewinds | P1-01 | — | High | New |
| 2 / PATCH-02 | Restore weather template compatibility and stabilize the weather probe | P2-01, P2-02 | — | Medium | New |
| 3 / PATCH-03 | Reduce synchronous journal serialization | P2-03 | PATCH-01 | High | New |
| 4 / TEST-01 | Verify corrections and the packaged plugin together | — | PATCH-01, PATCH-02, PATCH-03 | Medium | New |

### PATCH-01 — Preserve the saved boundary across successive rewinds

- **P1-01 (New patch-induced defect, confirmed, Original P1-02)** — In a round trip through the built `StateStore`, one saved rewind followed by an unsaved rewind changed the deduplication boundary on restart from day 16 to day 20. Player streaks survived, but qualifying nights after the saved rewind can stop counting until the old boundary is reached. [NightState.timeChanged and resume](src/main/java/crosis47/minecraft/sleepsync/NightState.java#L52) · [SleepEngine.reconcileDomain](src/main/java/crosis47/minecraft/sleepsync/SleepEngine.java#L249)

**Model** GPT6.2 Sol — High

**Implementation Prompt — Start a fresh Codex chat**

```text
Fix consecutive rewind restart accounting in SleepSync. Inspect NightState.timeChanged(), resume() and complete(), SleepEngine.reconcileDomain(), timeChanged(), verifyTimeChange() and appliedTimeChange(), PaperClockSave.read()/lastSaved(), and StateStore's rewind persistence. HEAD 1efe7910fe10331f3cc1401c166bc4bca832be74 is the pre-review baseline. Use the current working tree, which includes single-rewind support and version 3 state. Preserve unrelated pending changes. If an equivalent fix is present, verify it.

Reproduce with an isolated StateStore and controlled Paper snapshots. Begin with resolved day 20 and a player's nonzero streak, rewind from day 21 to day 16, credit one qualified skip of day 16, and save Paper at day 17. Without restarting, rewind again from day 17 to day 12, write SleepSync state and stop before Paper saves again. On restart Paper loads day 17. The existing code overwrites the first rewind's evidence and resumes resolved day 20 instead of day 16. The single-rewind control with the same saved timestamp and clock returns day 16.

Retain or reconcile sufficient save evidence for the applicable boundary before replacing pending rewind evidence. Require evidence tied to the saved clock and keep the conservative fallback where Paper's snapshot is stale or cannot be verified. Preserve the recorded per-player streaks and wait counts, discard interrupted natural-night observation, and award no credit for the rewind, administrative update, or restart itself. Verify no duplicate credit for the already resolved night and exactly one credit for the next qualifying night. Preserve independent/shared domains, late persistence adoption, failed admin write rollback, clock recovery, and reading state formats 1, 2 and current 3, including older rewind values. Document state compatibility and downgrade implications, including that the clean 0.2.1 baseline cannot read version 3 once migration writes it.

Extend StateTest for both second-rewind saved and unsaved cases, both rewinds unsaved, and an unavailable save observation. Extend the existing PaperIntegration/PaperProbe rewind fixture with the real second rewind and restart. Use authorized EULA settings and disposable Paper 26.3 build 271 worlds with JDK 25. Run clean build --warning-mode all and the relevant rewind, membership and recovery Paper cases. Preserve the snapshot-mismatch and administrative write-failure assertions.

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

### PATCH-02 — Restore weather template compatibility and stabilize the weather probe

- **P2-01 (Regression, confirmed, Original P2-03)** — Before the patch every successful daytime clear used `messages.weather`. The current branch uses bundled `weather-rain` or `weather-thunder` for single-field clears despite an existing nonblank custom `weather` message. The Paper weather probe explicitly configures a custom legacy notice and expects the bundled notices in the single-field cases. [SleepEngine.finish](src/main/java/crosis47/minecraft/sleepsync/SleepEngine.java#L749) · [PaperProbe.weather](src/test/java/crosis47/minecraft/sleepsync/PaperProbe.java#L298)
- **P2-02 (New patch-induced test defect, confirmed, Original P2-03 and TEST-02)** — `PaperProbe.weatherAttempt()` asserts first-attempt counts at a fixed 20-tick checkpoint. This audit reproduced `0/0` during the partial thunder veto case while the player slept and the storm remained. The prior full run failed at the same checkpoint and logged completion afterward. [PaperProbe.weatherAttempt](src/test/java/crosis47/minecraft/sleepsync/PaperProbe.java#L356)

**Model** GPT6.2 Sol — Medium

**Implementation Prompt — Start a fresh Codex chat**

```text
Fix daytime weather message compatibility and the timing-sensitive Paper check in SleepSync. Inspect Settings.load() and its messages defaults/overrides, SleepEngine.finish(), clearWeather() and weather attempt suppression, Messages.announce(), src/main/resources/config.yml, README.md, and PaperProbe.weather()/weatherAttempt() through PaperIntegration.daytimeWeatherCompletionAndVetoes(). The clean 1efe791 baseline used messages.weather for all successful daytime clears. On the current checkout, the selected key for a successful single-field clear bypasses a custom messages.weather unless it is blank. Preserve the existing blank weather success-notice mute. For a successful single-field clear, honor an explicit per-field template, including an intentionally blank one, when the legacy master permits notices. Otherwise preserve a materially customized legacy template and use an accurate bundled single-field message with the ordinary defaults, including unchanged copies of the old stock template. Keep dual-field success and partial veto reporting accurate, and document the precedence.

Replace the fixed 20-tick first-attempt assertion with a bounded wait driven by actual weather setter events. Fail clearly on timeout. As soon as the first attempt is observed, retain the exact per-field counts, reset vetoed timers as the fixture intends, and observe long enough to detect repeated attempts, perturbed timers or duplicated notices. Preserve zero daytime clock movement and Night Protection credit, permission enforcement, shared rest only on success, a retry after bed reentry or a new episode, and independence from night completion. Never relax exact assertions to mask a product failure.

Extend SettingsTest or the existing Paper fixture for legacy customization, current stock text, explicit overrides and blank mute. Exercise both requested fields allowed or vetoed, both partial vetoes and the single-field cases. Run clean build --warning-mode all with JDK 25 and repeat the focused daytimeWeatherCompletionAndVetoes Paper test on loopback Paper 26.3 build 271 with the documented compatible Java client and authorized EULA setting. Report actual counts and any remaining intermittent behavior.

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

### PATCH-03 — Reduce synchronous journal serialization

- **P2-03 (Unresolved original finding, confirmed measured cost, Original P2-05)** — The prior temporary JFR profile used four matched warp/ordinary pairs per interval and size on local NTFS with no Paper saves during sampling. At 10,000 synthetic profiles (about 948 KiB of state), default/fine warp tick p99 was 32.0/49.0 ms versus 1.9/2.2 ms at idle. Rate-write serialization p99 was 32.3/30.2 ms, and file force was 3.6/3.8 ms. At 1,000 profiles warp p99 was 9.2/13.8 ms. Some slow ticks included an additional full write from journal retirement. The maximum across retained pairs was 49.9 ms. The audit recalculated the figures and confirmed the profiled StateStore source differed by timing instrumentation. The profile measures cost against idle on one host. A pre-patch timing comparison and production-equivalent headroom remain unmeasured. [SleepEngine.applyRate](src/main/java/crosis47/minecraft/sleepsync/SleepEngine.java#L663) · [SleepEngine.retireRecovery](src/main/java/crosis47/minecraft/sleepsync/SleepEngine.java#L809) · [StateStore.flush](src/main/java/crosis47/minecraft/sleepsync/StateStore.java#L232)

**Model** GPT6.2 Sol — High

**Implementation Prompt — Start a fresh Codex chat**

```text
Reduce SleepSync's measured clock journal serialization cost without weakening crash recovery. In the current checkout verify consecutive rewind checkpoint accounting is fixed, including saved first rewind/unsaved second rewind, since StateStore may now carry additional rewind evidence. Verify applyRate() still obtains a successful durable journal write before changing the clock and recover()/retireRecovery() use conservative saved-clock matching. If either prerequisite fails, report the blocker.

In SleepEngine.applyRate()/retireRecovery() and StateStore.journal()/flush(), identify avoidable reconstruction and serialization of unchanged preferences and night/rewind state in clock-only writes. Prefer a small same-format optimization, such as reusing the encoded non-clock portion until it changes. Remove a separate retirement write if it can safely share a required rate write without losing the last known saved snapshot, live ownership evidence, or bounded cleanup. Inspect actual cost before changing this path. Preserve atomic replacement, file force and journal-before-rate ordering, exact clock/snapshot association, ambiguity handling, the saved external rate, late/shared-world adoption, all supported state formats, and retention of earlier pending writes on a failed admin change. Explicitly verify invalidation for preference and automatic/admin night mutations, rollback, migration and dirty retries.

Use StateTest and the existing disposable recovery integration suite to prove durability and unchanged behavior, including saved warp then unsaved takeover, saved external rate, a second warp before restart, and stale or ambiguous snapshots. Then remeasure four or more matched, warmed runs per configuration on the same storage and synthetic state before and after the correction. Use the shipped 4-tick and supported 1-tick intervals and the 10,000-player stress fixture (one preference plus one streak per UUID, roughly 0.9 MiB) with a 1,000-player comparison where practical. Review earlier temporary JFR material if available, or use temporary instrumentation with the existing Paper harness. Distinguish ordinary and warp ticks, file force and serialization, retirement versus rate writes, and any Paper autosaves. Show a repeatable reduction in attributable cost and report tick tail, write counts, headroom and limitations. Stop if the optimized path compromises a recovery invariant or a performance conclusion cannot be supported. Keep JDK 25, Paper 26.3 build 271, and clean build --warning-mode all. No deployment or permanent profiler.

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

### TEST-01 — Verify corrections and the packaged plugin together

Independently verify the corrected restart and weather cases, the journal optimization, and the existing recovery, membership and notification guarantees.

**Model** GPT6.2 Sol — Medium

**Testing Prompt — Start a fresh Codex chat**

```text
Run independent validation only on the corrected SleepSync checkout. First verify these prerequisites in source and tests: with a saved first and unsaved second rewind, restart selects the earlier saved Night Protection boundary and awards no credit at load; old customized weather success text still works for single-field clears, explicit single-field overrides work, and blank weather still mutes; the weather probe waits on actual attempts with bounded timing and keeps exact checks; clock-only journaling avoids redundant work and still durably records changes before native writes. Check the matched journal measurements for the 4-tick and 1-tick configurations and documented state sizes. If a prerequisite is absent, stop and identify it. If benchmark evidence is missing, record the specific gap and its effect on readiness.

Use JDK 25 to run gradlew clean build --warning-mode all. Before cleaning, preserve prior evidence or direct Gradle build output to a disposable directory. Verify plugin.yml and the JAR match the configured version, include the intended resources and production classes, and exclude tests and Paper classes. Check that state formats 1, 2 and 3 still read, and inspect the failing-write, dirty-retry and ambiguous recovery assertions. Run the complete loopback paperTest with Paper 26.3 build 271, the documented compatible Java protocol client (Geyser-Spigot 1333 was used for 26.3), and the user's authorized EULA setting. Inspect suite XML to confirm test selection, counts, skips and failures. Do not substitute a passing isolated rerun for an all-green full run.

Require the actual rewind/restart cases, failed admin writes, both shared registration orders and late membership, valid and invalid reload, saved and unsaved external takeover, older snapshot surviving a later warp, weather and permissions, progress cleanup, pause/cancellation and personal insomnia opt-out. Use disposable worlds and synthetic players. Note GATE-01 as the outstanding graphical Java and Bedrock release check unless separately verified. No production or test edits and no live deployment.

Report readiness as Ready within verified scope, Conditionally ready — named checks required, Not ready — corrective work required, or Insufficient evidence. Explicitly select NO — Stop after final validation if the corrected behavior and interactions are verified and no systemic risk remains, NOT YET — Targeted follow-up only if evidence or localized corrections remain, or YES — Repeat the comprehensive review if systemic or cross-subsystem findings make targeted follow-up inadequate. State confidence and any blocking evidence. Keep any further work narrowly tied to a demonstrated problem.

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

## 4. Outstanding Reviewer Actions & Risks

- **GATE-01 — Graphical client release sign-off, after successful TEST-01.** Use disposable Paper 26.3 with Geyser and one graphical Java and one Bedrock client. Have each client initiate a warp and check readable progress, smooth sunrise and restoration of the previous rate. Enable boss bars, use nonempty warmup and blank warp text, and require the warmup bar to disappear at the transition on both clients. In a fresh session, break quorum before dawn and require cancellation feedback, removal of SleepSync's bar, restored clock progression and no shared insomnia reset for the observer. Hold client sign-off if either platform fails.
- **Original P2-06 — Time-controller integration.** If deploying with another plugin that rewrites `CUSTOM` skips, verify that combination in a disposable world with the intended clock settings. Check that SleepSync's final adjustment stays bounded and forward-only and that completion feedback matches the observed result. Keep this integration outside sign-off if it fails. The shipped native warp with zero final correction avoids that setter.
- **Runtime envelope.** Paper build 271 was used for the headless checks. Other builds and production storage/load remain unmeasured. Paper's saved clock has no writer identity, so identical time/rate matches retain the documented ambiguity.

## 5. Final Recommendation — Repeat the Initial Comprehensive Review?

**NO — Stop after final validation. Confidence: Medium.** The evidence confines the corrections to rewind checkpoint selection, weather configuration and test timing, and synchronous state writes. Complete the three patches, integrated TEST-01 and applicable sign-off checks before claiming release readiness. Reconsider a comprehensive review only if those checks expose common persistence or clock-contract failures across otherwise independent paths, or a broader compatibility break outside the validated surface.
