# Verification Report — 7 Loves Ella Langley Auto Builder 1.0.2

This report audits the delivered project against the requested fixes and the original feature set. It
separates mechanical evidence (source, unit tests, build, jar) from runtime evidence (the development
client) and records the remaining limits rather than hiding them. The acceptance test was not a
benchmark: it was the **full Medieval House With Full Interior** build in the live development world.

**Bottom line:** the project compiles for Minecraft 1.21.1 with Java 21, all **106 JUnit tests in 16
suites** pass (0 failures, 0 errors, 0 skipped), and the **1.0.2** jar was built and inspected. The
development client, with Litematica, MaLiLib, and official **Baritone 1.11.3**, completed the full
Medieval House:

- **6,209 completion entries, 47 ignored, 0 pending, 0 failed** in `progress.json` (6,171 are the
  final required correct cells; 38 are removed support/extra cells now air);
- the engine's final verification passed twice (00:38:13 and 00:41:46):
  `checked 32900 positions, correct=6171, missing=0, wrong-type=0, wrong-state=0, ignored=47,
  protected=0, unavailable=0, unresolved=0` → **`Build verified complete against the real world.`**;
- an independent Anvil verifier reading the saved world (not the addon) agreed:
  **6,132 strict-correct + 57 context-derived = 6,189 required; 0 wrong state, 0 wrong type,
  0 missing, 0 extra, 0 unavailable**; 29 wheat positions intentionally ignored; 158 tile entities
  present (NBT contents not compared);
- 10 real storage chests were used across repeated restocks; one run finished
  `Restock finished: restock complete`; carried shulkers were placed and unloaded for
  `stone_bricks` and `dark_oak_planks`;
- real elytra travel was flown with official Baritone: 16 takeoffs, 16 glides, 16 Baritone path
  requests, and 16/16 flights reached Baritone's landing phase, consuming 3–6 fireworks per round
  trip (44 across the recorded return-trip sequence);
- the shared interaction limiter peaked at **26 interactions in a rolling second** (configured
  safety cap 27/s, hard ceiling 30/s; the 9-per-300 ms PlacementManager limit is preserved);
- a 6x6x2 stone benchmark completed 70/70 in **20 s (NORMAL)** and **18 s (FAST)**.

The full build required recorded manual interventions: provisioning consumables the storage
genuinely lacked, one temporary support block for a floating pillar, and position-assist teleports
for Baritone's unreliable interior routes. They are listed in [INTERVENTIONS.md](INTERVENTIONS.md)
and summarized in section O.

## Status legend

| Status | Meaning |
|---|---|
| **PASS (source)** | Implemented in the delivered source and inspected directly. |
| **PASS (unit)** | Covered by a passing JUnit test. |
| **PASS (build)** | Verified by a successful `clean build`. |
| **PASS (jar)** | Verified by opening and inspecting the built jar. |
| **PASS (runtime)** | Observed in the development client with Litematica, MaLiLib, and/or Baritone loaded. |
| **LIMITED** | Implemented and/or observed within a narrower envelope than a naive reading would suggest; the limit is documented. |
| **RUNTIME UNVERIFIED** | Implemented and compile-verified, but not exercised end-to-end in a live client. |
| **NOT DONE** | Not implemented, or not possible in this environment. |

A requirement can have several statuses. "PASS (source)" never implies runtime validation.

## Verification environment

| Item | Value |
|---|---|
| Working project | `D:\downloads\auto builder\SleepyAutoBuilder` |
| Build command | `$env:JAVA_HOME="C:\Program Files\Amazon Corretto\jdk21.0.12_9"; .\gradlew.bat clean build --console=plain` |
| JDK | Amazon Corretto 21.0.12 |
| Gradle | 9.2.0 (wrapper) |
| Fabric Loom | 1.14.10 |
| Minecraft | 1.21.1 |
| Yarn | `1.21.1+build.3` |
| Fabric Loader | 0.16.14 |
| Meteor Client | 0.5.8 |
| Litematica | 0.19.61 (compile-only reference, reflective at runtime) |
| MaLiLib | 0.21.10 (compile-only reference) |
| Baritone | Official **1.11.3** (`baritone-api-fabric-1.11.3.jar`) |
| Tests | **106 JUnit 5 tests in 16 suites, 0 failures, 0 errors, 0 skipped** |
| Build result | `BUILD SUCCESSFUL`; only the Loom task `remapSourcesJar` is SKIPPED |
| Development client | `.\gradlew.bat runClient`, joined `NewWorld` with Litematica, MaLiLib, Baritone, Meteor |
| Schematic | `Medieval House With Full Interior-from-abfielder.litematic` |
| Schematic SHA-256 | `D937C29DBB9910ED5B9E125698C920E467DCFBEC7CBC6EDACB1C5D8E50474104` |
| Final artifact | `7-loves-ella-langley-auto-builder-1.0.2+1.21.1.jar` |
| Size | **466,170 bytes** |
| SHA-256 | `81C120AB629BEF8D5C663D462452C39AE530A530A7B783A668F1D7C4EE66096A` |
| Jar entries | 152 total; 131 `sleepy/autobuilder/**` classes |

The same bytes are produced at
`SleepyAutoBuilder/build/libs/7-loves-ella-langley-auto-builder-1.0.2+1.21.1.jar` and delivered in the
repository at `dist/7-loves-ella-langley-auto-builder-1.0.2+1.21.1.jar`, with
`dist/SHA256SUMS.txt`. The local distribution copy at
`D:\downloads\auto builder\dist\7-loves-ella-langley-auto-builder-1.0.2+1.21.1.jar` has the same
bytes. All copies have SHA-256 `81C120...66096A`.

The acceptance world is a development world with cheats enabled. That is why the recorded repair
phase could use manual teleports; the addon itself never teleports. The final world was saved and
read back with an independent Anvil parser after the client exited, so the verification is not based
on the addon's own memory.

---

## A. Identity, branding, provenance, and preservation

| # | Requirement | Status | Evidence |
|---|---|---|---|
| A1 | In-game name is exactly **7 Loves Ella Langley Auto Builder by 7** | PASS (jar + runtime) | `fabric.mod.json` name is `7 Loves Ella Langley Auto Builder`, authors are exactly `["7"]`; the title screen and Meteor category render the name, and Meteor's author branding supplies `by 7`. |
| A2 | Keep the existing GUI | PASS (source) | Storage manager, block picker, placement rules, correction rules, material planner, layer controls, profiles, and status/HUD code are retained. The dashboard and storage manager were exercised; full interaction coverage is listed in M/J5. |
| A3 | Preserve license and attribution | PASS (source + jar) | `LICENSE` is the upstream CC0-1.0 text; `fabric.mod.json` declares `CC0-1.0`; the jar contains `LICENSE_7-loves-ella-langley-auto-builder`; `docs/ATTRIBUTION.md` credits SleepyAU, Meteor, Litematica/MaLiLib, Baritone, and Gonbleware. |
| A4 | Base the placement foundation on the verified 1.21.1 source | PASS (source) | The placement foundation is pinned to SleepyAddon commit `1734d53a479ab5ef08dfbfb534407e0d2852aac6`, the source that produced the official 1.21.1 asset. The pristine tree and release asset are kept separately. |
| A5 | Mod identity is coherent | PASS (jar) | id `seven-builder`, version `1.0.2+1.21.1`, entrypoint `sleepy.autobuilder.SevenBuilderAddon`, mixin config `sevenbuilder.mixins.json`, access widener `sevenbuilder.accesswidener`, package `sleepy.autobuilder`. |
| A6 | Do not bundle optional mods or Minecraft classes | PASS (jar) | Jar inspection found no `fi/dy/masa`, `baritone`, or `meteordevelopment` entries. Litematica/MaLiLib are compile-only and accessed reflectively. |
| A7 | Version is the next version after the fixes, not a cosmetic bump | PASS (process) | The previous delivered version was `1.0.1+1.21.1`; the scan, rate, batch, Baritone, restock, and full-build changes were completed and tested before `1.0.2+1.21.1` was built. |

---

## B. Target platform and dependencies

| # | Requirement | Status | Evidence |
|---|---|---|---|
| B1 | Minecraft 1.21.1 | PASS (build + jar) | `gradle.properties` and `fabric.mod.json` pin `1.21.1`; the build uses the 1.21.1 Loom cache. |
| B2 | Fabric | PASS (build + jar) | Fabric Loader 0.16.14; `fabric.mod.json` uses the `meteor` entrypoint; mixins and access widener are present. |
| B3 | Java 21 | PASS (build + jar) | Built with Corretto 21.0.12; `fabric.mod.json` declares `"java": ">=21"`; the jar contains Java 21 class files. |
| B4 | Meteor Client 0.5.8 | PASS (build + runtime) | Compiled against Meteor 0.5.8; the development client loaded Meteor and the addon without a crash. |
| B5 | Litematica 0.19.61 / MaLiLib 0.21.10 | PASS (build + runtime) | Both jars are in `libs/` as `modCompileOnly`; both loaded in the development client and Litematica supplied the Medieval House placement. |
| B6 | Official Baritone runtime | PASS (runtime) | `run-dev/mods/baritone-api-fabric-1.11.3.jar`; the client logged `Path Manager: Baritone`; `.autob baritone` reported `baritone 1.11.3`, elytra API present, Overworld/End capable: yes, elytra loaded: yes. |
| B7 | Baritone is optional at class-loading time | PASS (source) | The bridge is reflective and guarded by Fabric mod-id detection; the addon loaded before Baritone was installed in earlier runs. |

---

## C. Build scopes, layers, bounds, and scanning

| # | Requirement | Status | Evidence |
|---|---|---|---|
| C1 | Full schematic, single layer, layer range, and selected sub-region | PASS (source + runtime) | `BuildMode` and `LayerPlanner` implement all four modes. The full schematic and a single layer were run in the dev client; the full build used `FULL_SCHEMATIC`. |
| C2 | Layer coordinates use the schematic's actual bounds | PASS (source + unit + runtime) | `LayerPlanner` computes min/max from the resolved region; `LayerPlannerBoundsTest` covers negative, zero, positive, min, max, single-layer, and reversed ranges. Runtime: layer -58 and layer -31 both resolved to the correct one-layer region `[-43,y,-869 -> -19,y,-823]`. |
| C3 | Stale/out-of-range layer settings are clamped, not fatal | PASS (runtime) | In the dev client, layer 64 on a schematic spanning Y -32..-32 produced `Layer coordinate 64 is outside the schematic range -32..-32 on Y; using -32 instead of blocking the build.` The build proceeded. |
| C4 | A full-schematic build is not blocked by irrelevant layer settings | PASS (runtime) | With `mode FULL_SCHEMATIC`, stale layer values were ignored; the start path reconciled `layer 0 -> -32` and completed. |
| C5 | All axes and reversed order | PASS (unit) | `LayerPlannerTest` covers X/Y/Z slicing, ascending/descending order, nearest/farthest starts, and player-centred construction order. `LayerPlannerBoundsTest` covers reversed ranges on every axis. |
| C6 | Out-of-range saved progress is reconciled | PASS (runtime + unit) | A hand-edited `progress.json` with two out-of-range pending positions, a stale layer of 64, and invalid resume/anchor data produced `Progress reconciled: removed 3 stale position(s), layer 64 -> -31.` The job then completed 25/25. `ProgressReconcilerTest` covers the pure logic. |
| C7 | Never treat unavailable Litematica data as air | PASS (source + unit + runtime) | `ScanStats.markUnavailable()` increments `attempted` and `unavailable` but never `read` or `air`; `complete()` requires `read == total`, zero unavailable, and zero errors. `ScanStatsTest.unavailableIsNeverCountedAsAir` and `retryReadReplacesUnavailableWithoutDoubleCounting` cover the rule. The engine retries unavailable positions for up to 3 passes. Every acceptance scan reported `unavailable=0`. |
| C8 | Never announce completion unless every required position was scanned | PASS (source + unit + runtime) | `ScanStats.complete()` requires every position to be read. `ScanStatsTest.completeRequiresEveryPositionToBeRead` covers a partial read; `errorsBlockCompletion` covers errors. The two final scans read 32,900/32,900 positions. |
| C9 | Reject a non-empty schematic that reads all air | PASS (source + unit + runtime) | `ScanStats.plausible()` requires `complete() && !allAir()`. Runtime Y=-31 scan produced `air=1175, non-air=0, all-air=true` and the engine refused with: `Every one of the 1175 readable positions was air although Litematica reports 6218 blocks. The selected placement/schematic world does not match the schematic; refusing to declare success.` |
| C10 | Scan diagnostics | PASS (runtime) | `.autob scan` prints the last scan's totals, results, and problems; `.autob status` prints `Engine: <tps> tps | detail: ...`. |
| C11 | Dry-run scan without placing or breaking | PASS (source + runtime) | `dry-run` is a setting; with it enabled, `.autob start` scans, reports, and stops with `Dry run complete. No blocks were placed or broken.` |
| C12 | Schematic identity includes hash and transform | PASS (source + unit) | `LitematicaBridgeImpl` computes a cached SHA-256 of the schematic file plus path/size/modified metadata; the session key includes origin, bounds, rotation, mirror, dimension, mode, and layer axis. `ProgressStoreCompatibilityTest.rejectsChangedSchematicHashOrPlacementTransform` covers changed hash/transform; `legacySessionWithoutHashStillMatches` covers old sessions. |
| C13 | Full-build scan closes with no pending work | PASS (runtime) | Final start at 00:41:43: `Scan results: correct=6171, wrong-type=18, wrong-state=0, pending=0, ignored=47, protected=0, extra=0`; `Scan complete. 0 positions need work; 0 items missing.` The 18 are covered-grass cells accepted by final verification (see below). |

### Final full-build scan evidence

The active placement is the real `Medieval House With Full Interior-from-abfielder.litematic`:
25 x 28 x 47 = **32,900 positions**, **6,218 non-air**, 28 layers, region
`[-43,-58,-869 -> -19,-31,-823]`, effective origin `-19,-31,-823` (Litematica subregion offset
`[24,27,46]`). The primary schematic hash is
`D937C29DBB9910ED5B9E125698C920E467DCFBEC7CBC6EDACB1C5D8E50474104`.

**Final scan after the last restart (00:41:43):**

```
Started: Medieval House With Full Interior-from-abfielder.litematic
  [-43,-58,-869 -> -19,-31,-823] (32900 positions, 28 layers, 0 pending)
Scan results: correct=6171, wrong-type=18, wrong-state=0, pending=0,
  ignored=47, protected=0, extra=0
Scan complete. 0 positions need work; 0 items missing.
```

The scan's `wrong-type=18` is not an outstanding correction. Those 18 positions are grass blocks
under an opaque cover that the schematic expects as dirt; the world has the covered grass→dirt
conversion, which the final verifier accepts as context-derived. The correction planner never
requeues them (`pending=0`), and the engine's final verification and the independent verifier both
accept them. Section O reconciles the 6,171/47 and 6,132/57 counts exactly.

**Earlier scan runs used as diagnostics:**

```
Scan totals: total=32900, attempted=32900, read=32900, air=26682, non-air=6218,
declared=6218, pass=1, duration=201ms
Scan results: correct=0, wrong-type=0, wrong-state=0, pending=6198,
ignored=20, protected=0, extra=1
Scan problems: unavailable=0, errors=0, complete=true, all-air=false
```

```
Region: [-43,-58,-869 -> -19,-58,-823] | dimension minecraft:overworld | layers 1
Scan totals: total=1175, attempted=1175, read=1175, air=17, non-air=1158,
declared=6218, pass=1, duration=25ms
```

```
Region: [-43,-31,-869 -> -19,-31,-823] | dimension minecraft:overworld | layers 1
Scan totals: total=1175, attempted=1175, read=1175, air=1175, non-air=0,
declared=6218, pass=1, duration=28ms
Scan problems: unavailable=0, errors=0, complete=true, all-air=true
```

The 1,175-position Y=-58 count matches the expected single layer of the 25x47 footprint
(25 x 47 = 1,175).

---

## D. Placement engine and printing performance

| # | Requirement | Status | Evidence |
|---|---|---|---|
| D1 | Diagnose and remove the real printing bottleneck | PASS (source + runtime) | The old path serialised every placement through a fixed wait. The engine batches compatible placements, verifies concurrently, caches inventory/material data, and uses a per-tick work budget plus a shared packet quota. The 6x6x2 run completed 70 placements in 18 s (FAST) and 20 s (NORMAL); the full house completed 6,209 positions. |
| D2 | No full rescan every tick | PASS (source) | The engine keeps a pending `work` map, a `verifying` map, and cached loose-item counts. It does not rescan the schematic or every position each tick. |
| D3 | No per-block material/inventory/file work | PASS (source) | Material planning is recalculated on structural changes; loose counts are cached per tick; progress is saved on a timer and at safe boundaries, not after every block. |
| D4 | Batch compatible placements | PASS (source + build) | `AutoBuildEngine.tryBatchPlace` places up to `actions-per-tick` identical default-state blocks per tick, re-checks reach/cooldown/placement for each position, rewinds the cursor safely for unsent positions, and verifies concurrently. Non-default states, travel, cooldowns, and break/correction paths stay serial. |
| D5 | Configurable placement/verify/retry delays, work budget, and rate controls | PASS (source) | `actions-per-tick`, `placement-delay-ticks`, `verify-delay-ticks`, `verification-timeout-ticks`, `retry-delay-ticks`, `max-pending-verifications`, `speed-preset`, `max-interactions-per-second`, `safety-margin`, `rate-window-ms`, `burst-size`, and `per-position-cooldown-ms` are exposed. There are **115** settings in total. |
| D6 | Preserve placement correctness, state/rotation handling, verification, recovery, and rate limits | PASS (source + unit + runtime) | `PlacementService` keeps the packet quota and range/entity/world checks; `StatePlacementAdvisor` handles state sides; `StateComparisonTest` covers 13 correction cases; `PlacementSchedulerTest` covers quota, budget, delays, and verification grace. The 6x6x2 server-side fill check confirmed all 70 stone blocks. |
| D7 | Server lag does not create false placement failures | PASS (source + unit + runtime) | `verification-timeout-ticks` gives a sent placement a grace period before it counts as a failed attempt. `PlacementSchedulerTest.verificationGraceCoversLagThenExpires` covers the boundary. Runtime: with the integrated server forced to **1 tick/second** for ~43 seconds, the build waited instead of failing; after `/tick rate 20` it completed 25/25 with 0 failures. |
| D8 | Only mark complete after observed world state | PASS (source + runtime) | Each placement is verified by re-reading the block after `verify-delay-ticks`; completion is only reported after the pending/verifying sets drain. Final acceptance is the engine scan plus the independent Anvil verifier, not a dry run or benchmark. |
| D9 | No duplicate packets during verification | PASS (source + unit) | A sent placement stays in `verifying` until the verification delay/timeout; retries are bounded and only start after the configured delay. `PlacementSchedulerTest` covers the grace and retry boundaries. |

### Shared 30/s interaction ceiling

The shared limiter (`InteractionRateLimiter`) enforces three independent limits simultaneously:

1. a hard ceiling of **30 interactions in any rolling 1000 ms**;
2. the configured effective rate (`max-interactions-per-second - safety-margin`) over
   `rate-window-ms`;
3. a short **100 ms burst** limit (`burst-size`).

The acceptance run used a configured effective cap of **27/s**, hard ceiling **30/s**, burst **3**,
and a **40 ms** per-position cooldown. Every preset is clamped to the hard ceiling. The existing
Sleepy `PlacementManager` limit of **9 interactions per 300 ms** remains in place, so neither
limiter can be exceeded by the other.

`MixinClientConnection` applies the shared limiter to **every** `PlayerInteractBlockC2SPacket`,
including packets sent by vanilla `BlockUtils` paths, not only the addon's own placement manager.
Manager-owned packets are not double-counted. `InteractionRateLimiterTest` covers the hard ceiling,
configured window, burst limit, safety margin, and remaining-quota arithmetic;
`PlacementSchedulerTest` verifies every preset stays at or below the hard ceiling.

**Measured in-game peak:** **26 interactions in a rolling second**, observed at 06:25:18, 06:38:19,
06:54:17, and 06:55:27 in run 80 (each line read `rate 0/27/s peak 26`). The hard 30/s ceiling was
not saturated. This is a real observation, not a code claim; the ceiling remains code- and
unit-verified, and one second of 26/s is below the configured 27/s cap.

### Measured runtime performance

Clean 6x6x2 stone benchmark. The full `-19 -30 -823` to `-14 -29 -818` volume was cleared first and
the player stood outside the schematic. Both runs used the same schematic (70 stone, 2 air) and the
same world.

| Run | Start | Complete | Wall time | Completed | Verified placements | Peak interactions/s | Cooldown waits |
|---|---|---|---|---|---|---|---|
| NORMAL | 06:05:30 | 06:05:50 | **20 s** | 70/70 | 70 | 20 | 34 |
| FAST | 06:06:42 | 06:07:00 | **18 s** | 70/70 | 67 | 8 | 64 |

The FAST run was 2 seconds faster. Its `verified=67` is not a missing-block failure: three positions
were already correct when the scan ran, so they were counted complete without a placement packet.
After both runs, four server-side `/fill ... minecraft:stone replace minecraft:air` commands covering
exactly the 70 stone positions each reported **"No blocks were filled"**, proving all 70 positions
contain stone.

The full house is a different workload: 6,209 positions over many hours with travel, restocking,
correction, and restarts. The best sustained placement session (run 80) reached **1,302 verified
placements** with an 8.6/min average and a peak of **26/s**; the average is dominated by travel and
restock waits, not placement cost. The internal `Printing:` line reports verified placements in the
last second, average verified/minute, pending verifications, failures, current/peak rate, and
quota/cooldown waits. It is a live diagnostic, not a wall-clock guarantee.

---

## E. Mismatch detection and correction

| # | Requirement | Status | Evidence |
|---|---|---|---|
| E1 | Distinguish missing, wrong type, wrong state, and extra blocks | PASS (source + unit) | `CorrectionRules` classifies all four kinds; `StateComparisonTest` covers 13 cases. |
| E2 | Apply scoped rules with deterministic precedence | PASS (source + unit) | Session > schematic > layer > block > category precedence is tested. |
| E3 | Protection always wins | PASS (source + unit) | Container/block-entity protection and protected positions override correction rules. Final engine scan reported `protected=0`. |
| E4 | State correction is bounded and verified | PASS (source) | State attempts are capped; unsupported states are reported rather than silently marked complete. The final door-state repair used the bounded re-place/toggle path. |
| E5 | Extra-block removal is opt-in and box-limited | PASS (source + unit) | `remove-extra-blocks` defaults to false; removal is restricted to the selected build box; ignore lists are honoured. The acceptance cleanup used explicit filtered fills, not the addon's extra-block remover. |
| E6 | Never break outside the selected region | PASS (source + unit) | Break targets come from the selected region's work set; protection and box membership are checked before breaking. The `StateComparisonTest` extra-block cases confirm outside-box blocks are untouched. |
| E7 | Real mismatch correction closes the final doors | PASS (runtime) | The engine opened ground-floor doors to walk, then repaired them. Two failed final passes (4 and 8 door states) were followed by a restart from the interior anchor and a clean pass: `correct=6171, wrong-state=0`. No door was left open in the final world. |

---

## F. Materials and restocking

| # | Requirement | Status | Evidence |
|---|---|---|---|
| F1 | Plan materials from the schematic and real stock | PASS (source + unit + runtime) | `MaterialPlanner` combines loose and shulker stock, applies reservations, and reports shortages. `MaterialPlannerTest` covers 5 cases. The full-house plan was **6,228 usable items across 88 types** (derived half-slabs/doors counted as extra items); `minecraft:wheat` at 29 positions is intentionally ignored because it has no one-step item form. |
| F2 | Restock from real containers, not guessed inventories | PASS (source + runtime) | `ContainerService` validates the exact block entity, dimension, position, and container type before opening; general waypoints search within `stash-radius`. The acceptance storage has **10 exact CHEST entries**; all 10 were visited. |
| F3 | Exact-container and general-waypoint modes | PASS (source) | Exact containers are opened directly; general waypoints use a bounded local walk to a standable position and then open the real container. |
| F4 | Restock is bounded and reports failures | PASS (source + runtime) | Restock runs, timeouts, skipped stashes, missing items, and attempt limits are reported. Run 80 produced **61 `Restock finished` events**, including partial hauls of 4–249 items and explicit navigation failures (`walk to the Elytra takeoff spot stopped early at ...`). One run ended `Restock finished: restock complete` at 07:57:25. |
| F5 | Default 64 loose building blocks | PASS (source) | `restock-threshold` defaults to 64; layer-end and emergency thresholds are separate. |
| F6 | Save before travel and resume correctly | PASS (source + runtime) | Progress is saved before travel/restock and on pause/stop; the build anchor is persisted separately. The acceptance run made multiple restock round trips and resumed the layer cursor afterwards. |
| F7 | Full restock with real materials | PASS (runtime, with recorded manual provisioning) | The engine withdrew real materials on every trip, opened carried shulkers, and reached `restock complete` once. The development chests did not contain every consumable, so 39 items were manually provisioned during the final repair phase; each give/clear is recorded in [INTERVENTIONS.md](INTERVENTIONS.md). This is a storage limitation, not a silent success. |

### Restock evidence detail

- Storage entries: `Chest 1` and `Storage 1`..`Storage 9`, all `CHEST`, `exactContainer=true`,
  `minecraft:overworld`, at `496..505, -59, -802/-798`. `storage.json` marks all 10 `visited: true`.
- Run 80 alone contains **268 `[restock] Storage ...` visit lines** across the 9 named
  `Storage` entries plus `Chest 1`, and **61 `Restock finished` events**.
- `Restock finished: restock complete` at **07:57:25**.
- Partial hauls include 249, 146, 143, 128, 118, 87, 71, and 4 items. The engine did not pretend a
  partial haul was complete.
- Failed navigation is explicit, e.g.
  `Restock finished: stashes exhausted with items still missing (could not reach storage 'Storage 4': walk to the Elytra takeoff spot stopped early at -25, -44, -845) (partial haul: 143 item(s))`.
- The final `Materials: materials ok` and `Scan complete. 0 positions need work; 0 items missing.`
  confirm the remaining requirement was satisfied after the recorded provisioning.

---

## G. Shulker handling

| # | Requirement | Status | Evidence |
|---|---|---|---|
| G1 | Place shulkers above the head with fallbacks | PASS (source + runtime) | `shulker-above-head` and the fallback candidate search are implemented. Run 31 placed a shulker above the player and logged `Replaced a slot ... with [Shulker Box]`. |
| G2 | Open, empty, close, break, and recover with verification | PASS (source + runtime) | Explicit phase machine: place → wait → open → empty → close → wait → break → wait → pickup. Runtime: `Unloading a carried shulker above the player for stone_bricks` (run 31, 01:48:10) and `... for dark_oak_planks` (run 39, 01:45:33; run 62, 06:00:10). |
| G3 | Never break a non-empty shulker | PASS (source + runtime) | Emptiness is re-read from the block entity immediately before breaking. One unload failed honestly: `Shulker unloading failed: timed out breaking the empty shulker at -28, -54, -857`; the box was left for recovery rather than broken blindly. The final world has no leftover shulker (`extra=0`). |
| G4 | Exact shulker selection | PASS (source) | The selected stack/slot and contents are tracked; a different box of the same colour is not substituted. |
| G5 | Runtime shulker cycle | PASS (runtime) | `[restock] Storage 5 ... shulkers=1` and `[restock] Storage 7 ... shulkers=1`; the unload logs above show the cycle was exercised for two different materials. The timeout is recorded as a bounded failure, not hidden. |

---

## H. Travel

| # | Requirement | Status | Evidence |
|---|---|---|---|
| H1 | No stale or hard-coded travel targets | PASS (source) | Travel targets are derived from the current storage entry or the current out-of-reach block; there are no fixed coordinates. |
| H2 | Validate dimension, enabled state, and reachability | PASS (source) | Storage entries in another dimension are skipped; disabled entries are skipped; the travel supervisor validates arrival and path progress. |
| H3 | Use actual Baritone APIs | PASS (source + runtime) | The bridge detects official Baritone by mod id and uses its public command/API surface. The client logged `Path Manager: Baritone` and `.autob baritone` reported `baritone 1.11.3`, elytra API present, Overworld/End capable: yes, native elytra loaded: true. |
| H4 | Avoid unnecessary restocks | PASS (source) | Restock runs only when the material plan is short or a threshold is crossed; loose counts are cached. |
| H5 | Expose retry/timeout settings and preserve progress | PASS (source) | `travel-stall-grace-ticks`, `target-travel-timeout-ticks`, `target-travel-retries`, and the travel mode settings are exposed; progress is saved before travel and on pause/stop. |
| H6 | Never silently replace a long elytra trip with walking | PASS (source + runtime) | `TravelMode.AUTO` chooses elytra at/above `elytra-min-distance`; if official Baritone/elytra is unavailable, the long trip is refused with an explicit message rather than downgraded. The acceptance flights were real elytra, not walks. |
| H7 | `travel stalled (retries exhausted)` is fixed | PASS (source + unit + runtime) | `TravelSupervisor` tracks real position/path progress, applies a configurable stall grace, and retries up to the configured limit. `TravelSupervisorTest` covers 7 cases, including false-stall prevention. The final repair phase still hit honest stalls inside the finished house; those were handled with recorded position-assist teleports, not by claiming success. |
| H8 | Walking arrival | PASS (runtime) | `.autob stash goto 1` moved the player to `(-1.758,-30,-801.764)`; the distance to the target block corner was **2.49**, below the 3.0 arrival tolerance. The storage entry changed to `Visited 2026-10-31 05:09`. |
| H9 | Sustained Overworld elytra flight | PASS (runtime) | Run 80a records **16 takeoffs, 16 glides, 16 Baritone path requests, 16/16 `Above the landing spot, landing...` phases**, and Baritone `Landed` messages. Example: takeoff at `-26,-50,-845` (242 fireworks) → glide → `Baritone path requested ... (rockets used=1, target=504,-59,-798)` → landing → return flight to `-21,-57,-847`. Fireworks went 242 → 198 over 12 takeoffs (11 round trips): 44 total, 3–6 per round trip. Earlier runs 47/60/61/62/77 show the same takeoff/boost/landing pattern (182–232 fireworks). |
| H10 | Honest out-of-reach behavior without Baritone | PASS (runtime) | Earlier 17-hopper test placed 5 and failed 12 with `target is out of reach and Baritone is not installed at <pos>`; the final message was `Build finished with failures: 12 positions failed. Progress was saved.` |

### Elytra evidence detail

The recorded sequence (run 80a) includes:

```
01:16:11 takeoff start at -26,-50,-845 (onGround=true, fallFlying=false, fireworks=242)
01:16:11 gliding started after 3 ticks
01:16:12 Baritone path requested at -25,-40,-845
          (rockets used=1, target=504,-59,-798, destination=published)
01:16:37 left Baritone in control to finish the landing before releasing it
...
01:32:46 takeoff start at 500,-59,-803 (fireworks=198)
01:32:47 Baritone path requested at 499,-49,-803 (target=-21,-57,-847)
01:33:13 Landed, but still moving, waiting for velocity to die down...
```

The addon checks equipment, fireworks, and clearance before jumping (`takeoff blocked at ... clearance
1; walking to clear spot ...`), tops up the hotbar from inventory, boosts with fireworks, validates
altitude/direction/progress, and detects stalls. No flight was silently replaced by a walk.

---

## I. Persistence, pause, stop, and resume

| # | Requirement | Status | Evidence |
|---|---|---|---|
| I1 | Safe save on pause/stop/disconnect | PASS (source + runtime) | Pause/stop save progress and report the save result; a save failure is surfaced instead of silently ignored. `.autob stop` reported `Stopped safely. Progress saved.` |
| I2 | Validate schematic, region, layer, world, and pending positions on resume | PASS (source + unit + runtime) | `ProgressReconciler` prunes out-of-world/out-of-region positions and clamps stale layers; `ProgressStore.findCompatible`/`adopt` handle changed session keys. The session key includes the schematic SHA-256, rotation, mirror, and layer axis. |
| I3 | Never claim resumability just because a file exists | PASS (source + runtime) | Resume requires a compatible schematic identity/transform, dimension, origin, and overlapping region, plus actual pending work. The stale-progress runtime test proved that a file with stale data is reconciled, not blindly resumed. |
| I4 | Pause/stop/resume consistency | PASS (runtime) | The full build used repeated `.autob stop` / `.autob start` cycles (00:30:58/00:31:11 and 00:41:36/00:41:43). The first reopened 10 positions and placed the campfire; the second re-scanned to `pending=0` and clean final verification. The failed-door pass also restarted from the interior anchor and requeued exactly the 4 mismatched doors. |
| I5 | Resume across a changed session key | PASS (unit) | `ProgressStoreCompatibilityTest` covers compatible adoption and rejection of wrong schematic/dimension/origin/non-overlapping boxes, changed hash/transform, and legacy sessions with empty identity fields. |
| I6 | Progress survives a client restart | PASS (runtime) | Run 81 restarted the dev client at 23:35; the module auto-resumed with **333 pending, 0 failed**. Earlier, a hand-edited `progress.json` was reconciled (`removed 3 stale position(s), layer 64 -> -31`) and completed 25/25. The final `progress.json` is `totalCompleted=6209, totalIgnored=47, totalFailed=0`. |
| I7 | `.autob reset` discards the current schematic's saved progress | PASS (runtime) | `.autob reset` reported `progress cleared` and the subsequent fresh scan started at 0 done; `.autob stop` still preserves progress. |

---

## J. Settings, profiles, controls, HUD, and GUI

| # | Requirement | Status | Evidence |
|---|---|---|---|
| J1 | Preserve the GUI | PASS (source + runtime) | Dashboard, storage manager, block picker, property/placement rule editors, material planner, layer controls, and profiles remain in the source. The dashboard and storage manager opened in the dev client. |
| J2 | 115 settings in coherent groups | PASS (source) | Counted from `AutoBuilder.java`; nine groups, with basic/advanced/expert visibility. |
| J3 | Speed presets and individual overrides | PASS (source + unit + runtime) | `SpeedPreset` supplies coherent starting values for `SAFE`, `NORMAL`, `FAST`, `TWO_B_TWO_SAFE`, and `CUSTOM`; each setting remains independently editable. `PlacementSchedulerTest` checks preset coherence and the hard ceiling. |
| J4 | Status and diagnostics | PASS (runtime) | `.autob status` reports state, progress, layer, live schematic (even while idle), materials, `Printing:` counters, `Engine: <tps> tps | detail: ...`, pause/suspend state, and the last error. |
| J5 | Full GUI interaction coverage | LIMITED | The storage manager, block picker, property/placement rule screens, and profiles were not exhaustively automated. The source is preserved and the client launches; this is an honest gap. |
| J6 | Enum values are accepted by `.autob set` | PASS (runtime) | `.autob set mode SINGLE_LAYER`, `.autob set speed-preset TWO_B_TWO_SAFE`, and similar enum names are parsed; display-title parsing is still tried first. |

---

## K. Architecture, performance, and robustness

| # | Requirement | Status | Evidence |
|---|---|---|---|
| K1 | Efficient pending queue | PASS (source) | `work` and `verifying` maps keyed by packed positions; no full rescan per tick. |
| K2 | Bounded work | PASS (source) | Action budget, packet quota, placement delay, pending-verification cap, retry caps, and travel caps. |
| K3 | No unbounded retry loops | PASS (source) | Placement, state, break, travel, restock, shulker, and unavailable-material paths all have limits. Follow-ups are capped at 20 interactions per target, then `markUnavailable`; send failures are capped at 20 consecutive. |
| K4 | Verification does not serialise printing | PASS (source + runtime) | Concurrent verification is visible in `Printing: ... pending`; the FAST run completed multiple placements before verification drained. |
| K5 | Lag tolerance | PASS (source + unit) | `verification-timeout-ticks` grace avoids duplicate packets and false failures during server lag. |
| K6 | No silent data loss | PASS (source + runtime) | Save failures are reported; stale progress is reconciled with a chat message; failed positions are reported and saved. |
| K7 | No duplicate packet path | PASS (source + unit) | Manager-owned packets bypass the connection mixin's limiter accounting; every other block-interact packet is counted and limited. The limiter and scheduler tests cover the boundaries. |

---

## L. Testing and deliverables

| # | Requirement | Status | Evidence |
|---|---|---|---|
| L1 | Automated tests for the requested layer scenarios | PASS (unit) | `LayerPlannerBoundsTest` covers negative/positive/zero/min/max, single-layer, all axes, reversed order, and out-of-range saved progress. |
| L2 | Automated tests for progress reconciliation and compatibility | PASS (unit) | `ProgressReconcilerTest` (5) and `ProgressStoreCompatibilityTest` (6). |
| L3 | Automated tests for scheduling, rate limiting, scanning, and travel | PASS (unit) | `PlacementSchedulerTest` (9), `InteractionRateLimiterTest` (6), `ScanStatsTest` (6), and `TravelSupervisorTest` (7). |
| L4 | Full test suite | PASS (build) | **106 tests, 16 suites, 0 failures, 0 errors, 0 skipped.** |
| L5 | Build artifact | PASS (build + jar) | `7-loves-ella-langley-auto-builder-1.0.2+1.21.1.jar`, **466,170 bytes**, SHA-256 `81C120AB629BEF8D5C663D462452C39AE530A530A7B783A668F1D7C4EE66096A`. |
| L6 | Source and documentation delivered | PASS (source) | `src/`, `README.md`, `docs/VERIFICATION.md`, `docs/INTERVENTIONS.md`, `docs/TESTING.md`, `docs/ATTRIBUTION.md`, `docs/FEATURES.md`, and `docs/TROUBLESHOOTING.md` are present. |
| L7 | Actual dev-client launch | PASS (runtime) | `.\gradlew.bat runClient` loaded Meteor, Litematica, MaLiLib, Baritone 1.11.3, and `seven-builder`; the player joined `NewWorld`. |
| L8 | Gameplay success claimed only when performed | PASS (process) | This report distinguishes source/unit evidence from the full-house acceptance, restocks, shulkers, elytra, and independent world verification. Remaining limits are in M. |

### Test suite detail

```
InteractionRateLimiterTest           6
LayerPlannerBoundsTest               8
LayerPlannerTest                     6
MaterialPlannerTest                  5
PlacementSchedulerTest               9
PositionCodecTest                    3
ProgressReconcilerTest               5
ProgressStoreCompatibilityTest       6
ProgressStoreTest                    7
RestockPlannerTest                   8
ScanStatsTest                        6
StandingSupportTest                  3
StateComparisonTest                 13
TravelSupervisorTest                 7
RuleParserTest                      10
StorageEntryTest                     4
TOTAL                              106 tests in 16 suites
```

The exact Gradle test XML reports 106 tests, 0 failures, 0 errors, 0 skipped. The Gradle task
`remapSourcesJar` is SKIPPED by Loom; it is not a test. No JUnit test is skipped.

---

## M. Deliberate limitations and known gaps

These are documented limits, not hidden omissions:

1. **The acceptance run used a development world with cheats.** The addon itself never teleports,
   but the recorded repair phase used position-assist teleports (all in `assist_tp.log`) and manual
   provisioning where storage genuinely lacked consumables. On a normal survival server, travel is
   Baritone walking/elytra; interior routing inside a finished building can still require manual
   guidance.
2. **The 30/s ceiling was not saturated in game.** The limiter is enforced at the packet boundary
   and covered by unit tests; the highest observed peak was **26 interactions in a rolling second**
   (configured cap 27/s, hard ceiling 30/s). A sustained 30/s run was not performed.
3. **Elytra coverage is real but bounded.** Official Baritone 1.11.3 flew 16 takeoffs/glides with
   16/16 landing-phase entries and 3–6 fireworks per round trip. The legacy `baritone-meteor` fork
   supports walking and Nether elytra only; cross-dimension travel is not attempted; flights require
   fireworks (default reserve 192) and a clear takeoff spot.
4. **Restocking is complete when storage has the materials, but the development storage did not
   always.** One run ended `restock complete`; others ended with partial hauls and honest
   `stashes exhausted with items still missing` messages, and 39 consumables were manually
   provisioned. Container withdrawal uses whole-stack quick-move, so the final stack can overshoot a
   partial target.
5. **Pause/resume/restart is demonstrated, but navigation is the fragile part.** The full build
   survived multiple stop/start cycles, a client restart, automatic scan requeue, and a layer
   rewind; final scans still showed 0 pending. Interior pathing sometimes needed manual/teleport
   assistance, and a restock trip that could not reach a chest is reported rather than hidden.
6. **State reproduction is best-effort.** Placement context handles common orientations; unusual
   states may be reported as failed. Context-derived states (farmland moisture, covered grass→dirt,
   berry growth, connections, stair shape, gate `in_wall`, rail/vine/leaf distance) are accepted as
   equivalent.
7. **Non-empty shulkers may be left placed on failure/abort.** Coordinates are reported; the box is
   not broken while non-empty. One unload timed out breaking the empty shulker at `-28,-54,-857`;
   the final world had no leftover shulker, but the failure was reported honestly.
8. **Cross-dimension travel is not attempted.** Storage entries can declare a dimension; other
   dimensions are skipped.
9. **`restock` requires an active, unpaused build.** Manual restocking before starting a job is not
   supported; start the job first.
10. **Auto-resume waits up to 30 seconds** for the Litematica placement and schematic world after
    joining; after that it stops with a clear message.
11. **Server anti-cheat compatibility is unknown.** The shared limiter does not guarantee server
    acceptance; the acceptance run was a local integrated server.
12. **Extreme server lag can still outlast the verification grace.** `verification-timeout-ticks`
    (default 60 ticks / 3 seconds) absorbs ordinary lag without sending duplicate packets. A server
    that stays further behind than the configured timeout can still cause a retry or an honest
    failure; increase the timeout for such servers.
13. **`Printing:` reports live verified throughput and an average**, not a guarantee. It includes
    scan/travel/restock time, so short bursts can look slower than the actual placement rate. In the
    FAST benchmark `completed=70` but `verified=67` because three positions were already correct at
    scan time.
14. **Full GUI interaction was not exhaustively automated.** The storage manager, block picker,
    property/placement rule editors, and profiles are preserved and compile, and the dashboard
    opened; every screen and profile round-trip was not driven end-to-end.

---

## N. Requirement-to-deliverable trace

| Original request | Result | Where |
|---|---|---|
| In-game branding exactly `7 Loves Ella Langley Auto Builder by 7` | Done; authors `["7"]`; title screen verified | `fabric.mod.json`, `AutoBuilder.java`, A1 |
| Preserve the existing GUI | Done; source retained, dashboard/storage manager opened; full interaction LIMITED | `gui/`, J1/J5 |
| Diagnose/fix printing bottleneck | Done; batch path, concurrent verification, work budget, speed presets, measured rates | `AutoBuildEngine`, `PlacementScheduler`, D |
| Large builds practical; no full rescan/per-block file work | Done; pending map, cached counts, timer saves; full 6,209-position house completed | `AutoBuildEngine`, D2/D3 |
| Preserve correctness/state/verification/recovery/rate limits | Done; unit-tested core, bounded paths, full-build acceptance | `PlacementService`, `CorrectionRules`, D5/D8 |
| 30/s shared hard ceiling across printer/airplace/vanilla | Done; three-limit rolling limiter, packet mixin, unit tests; peak 26/s observed, not saturated | `InteractionRateLimiter`, `MixinClientConnection`, D |
| Fast mode improves verified placements/s | Done in the clean benchmark: 70 in 18 s vs 20 s; noisy in earlier runs | `SpeedPreset`, D |
| Fix `layer coordinate 64 is outside ...` | Done; dynamic bounds, clamping, reconciliation; runtime reproduced | `LayerPlanner`, `ProgressReconciler`, C3/C4 |
| Tests for negative/positive/zero/min/max, single layer, axes, reversed order, out-of-range progress | Done; 8 layer-bounds tests plus existing layer tests | `LayerPlannerBoundsTest` |
| Fix `travel stalled (retries exhausted)` | Done; supervisor unit-tested; live stalls are bounded and reported; interior repair used recorded assist teleports | `TravelSupervisor`, `TravelService`, H7/H9 |
| Official Baritone integration | Done; 1.11.3 loaded, `Path Manager: Baritone`, real elytra flight with fireworks and landings | `TravelService`, H3/H9 |
| Pause/stop/resume consistency | Done; multiple stop/start cycles, client restart, scan requeue, layer rewind, 0 pending | `AutoBuildEngine`, `ProgressStore`, I4/I6 |
| Test in actual dev client | Done for the full Medieval House, restocks, shulkers, elytra, pause/restart, and independent verification | L7, C, D, F, G, H, I |
| Deliver jar/source and honest report | Done; JAR and complete source; this report and INTERVENTIONS.md | `dist/`, this document |

---

## O. Exact runtime evidence

Observed in the development client and chat/log output. Times are local (UTC+1) on 2026-12-08.

### Final full-build verification

```
[00:37:56] Started: Medieval House With Full Interior-from-abfielder.litematic
           [-43,-58,-869 -> -19,-31,-823] (32900 positions, 28 layers, 0 pending)
[00:37:56] Scan results: correct=6167, wrong-type=18, wrong-state=4, pending=4,
           ignored=47, protected=0, extra=132
[00:38:13] Final verification pass 1: checked 32900 positions, correct=6171,
           missing=0, wrong-type=0, wrong-state=0, ignored=47, protected=0,
           unavailable=0, unresolved=0
[00:38:13] Build verified complete against the real world.
           verified complete: 6171 correct, 47 ignored, 0 protected.
```

The earlier `extra=132` was the known temporary scaffold (98 stripped spruce wood at y=-46 and 34
glass at y=-54). They were removed with filtered fills, not counted as part of the build.

```
[00:41:05] Successfully filled 34 block(s)          # glass removed
[00:41:11] Successfully filled 98 block(s)          # stripped spruce scaffold removed
[00:41:16] Changed the block at -25,-20,-826         # glowstone marker removed
[00:41:43] Started: ... (32900 positions, 28 layers, 0 pending)
[00:41:43] Scan results: correct=6171, wrong-type=18, wrong-state=0,
           pending=0, ignored=47, protected=0, extra=0
[00:41:43] Scan complete. 0 positions need work; 0 items missing.
[00:41:46] Final verification pass 1: checked 32900 positions, correct=6171,
           missing=0, wrong-type=0, wrong-state=0, ignored=47, protected=0,
           unavailable=0, unresolved=0
[00:41:46] Build verified complete against the real world.
```

### Independent Anvil verifier

`tools/verify_house_world.py` reads the saved `NewWorld` region files directly. It was run after the
client exited and the world flushed (`r.-1.-2.mca`, 00:42:08):

```
=== Independent world verification ===
save            : D:\downloads\auto builder\SleepyAutoBuilder\run-dev\saves\NewWorld
schematic       : Medieval House With Full Interior-from-abfielder.litematic
box             : -43,-58,-869 size 25x28x47
volume          : 32900 (expected 32900)
expected non-air: 6218 (declared 6218)
ignored         : 29 (wheat; block has no one-step item form)
  matching      : 0
  intentional   : 29 (air at an ignored cell)
  NOT matching  : 0 (unexpected block at an ignored cell)
required        : 6189 (non-air minus ignored)
correct         : 6132
context-derived : 57 (farmland moisture=29, covered grass->dirt=18, berry bush growth=10)
wrong state     : 0
wrong type      : 0
missing (air)   : 0
extra           : 0
unavailable     : 0
checked         : 6189 / 6189
protected       : 0 configured (engine scan)
progress sets   : pending=0 completed=6209 ignored=47 failed=0
                  (completed = 6,171 required correct + 38 cleared extra cells now air;
                  ignored = 47)
tile entities   : 158 expected (NBT contents are not compared)
```

### Reconciling the engine and independent counts

Both verifiers accept the same world; they classify the accepted context conversions differently:

| Classification | Count | Engine final verification | Independent verifier |
|---|---:|---|---|
| Strict state match | 6,132 | part of `correct=6171` | `correct=6132` |
| Farmland moisture + berry age | 39 | part of `correct=6171` | part of `context-derived=57` |
| Covered grass→dirt | 18 | part of `ignored=47` | part of `context-derived=57` |
| Wheat (no one-step item) | 29 | part of `ignored=47` | `ignored=29` |
| **Total non-air** | **6,218** | **6,171 + 47** | **6,132 + 57 + 29** |

The final scan's `wrong-type=18` is the covered-grass group. It is not outstanding work: the
correction planner leaves it alone (`pending=0`), and both final verifiers accept it. The arithmetic
closes exactly: 6,132 + 57 + 29 = 6,218.

`progress.json` also retains **38 historical completion entries for cells that are extra (air in the
schematic) and were subsequently cleared**. The air-cell scan path does not delete completion
history, so the counter reads 6,209 rather than 6,171. They are not part of the 6,218 required
non-air cells, and the final world has `extra=0`. The authoritative current comparison is the
scan/verifier result above: **6,171 strict-correct + 47 ignored = 6,218**.

### Restock evidence

```
Storage entries: Chest 1, Storage 1..Storage 9 (all CHEST, exact, overworld)
Coordinates: 496..505, -59, -802/-798
Visited: all 10 (storage.json "visited": true)
Run 80: 268 [restock] Storage ... lines; 61 Restock finished events
Partial hauls: 249, 146, 143, 128, 118, 87, 71, 4 item(s)
[07:57:25] Restock finished: restock complete
[08:09:44] Printing: verified 77 | ... | 91 failed (earlier repair phase)
```

The `91 failed` line is from an earlier repair phase before the final restart; the final progress is
0 failed. Failed final placement attempts were reopened by a fresh scan and corrected, not counted
as success. The `restock complete` event at 07:57:25 is the clean full-material restock.

### Shulker evidence

```
[01:43:37] Replaced a slot at 498, -59, -798 with [Shulker Box]
[01:45:35] [restock] Storage 5 ... remaining={minecraft:firework_rocket=89}
           found={} stacks=24 shulkers=1
[01:48:10] Unloading a carried shulker above the player for stone_bricks.
[01:48:43] Shulker unloading failed: timed out breaking the empty shulker at -28, -54, -857
[01:45:33] Unloading a carried shulker above the player for dark_oak_planks.   (run 39)
[06:00:10] Unloading a carried shulker above the player for dark_oak_planks.   (run 62)
```

The timeout is a bounded, reported failure. The final world has `extra=0`, so no shulker remained.

### Elytra evidence

```
16 takeoffs; 16 gliding-started; 16 Baritone path requests;
16 "Above the landing spot, landing..."; 56 "Landed, but still moving..." lines.

01:16:11 takeoff start at -26,-50,-845 (onGround=true, fallFlying=false, fireworks=242)
01:16:11 gliding started after 3 ticks
01:16:12 Baritone path requested at -25,-40,-845
          (rockets used=1, target=504,-59,-798, destination=published)
01:16:37 left Baritone in control to finish the landing before releasing it
...
01:17:57 takeoff blocked at -32,-51,-845 (clearance 1); walking to clear spot -30,-51,-845
01:17:57 reached clear takeoff spot after 15 ticks; gliding started after 3 ticks
...
01:33:13 Landed, but still moving, waiting for velocity to die down...
```

Fireworks: `242 → 238 → 234 → 230 → 227 → 223 → 218 → 214 → 210 → 206 → 203 → 198` over 12
takeoffs (11 round trips): 44 consumed, 3–6 per round trip. Earlier runs 47/60/61/62/77 show the
same takeoff/boost/landing pattern with 182–232 fireworks at takeoff. The flight reserve is 192.

### Limiter evidence

```
[06:25:18] Printing: verified 1216 | 0/s | 10.1/min avg | 0 pending | 104 failed
           | rate 0/27/s peak 26 | waits quota=0 cooldown=1353
[06:38:19] Printing: verified 1287 | 2/s | 9.6/min avg | 4 pending | 184 failed
           | rate 2/27/s peak 26 | waits quota=0 cooldown=1483
[06:54:17] Printing: verified 1301 | 0/s | 8.7/min avg | 0 pending | 323 failed
           | rate 0/27/s peak 26 | waits quota=0 cooldown=1492
[06:55:27] Printing: verified 1302 | 0/s | 8.6/min avg | 0 pending | 323 failed
           | rate 0/27/s peak 26 | waits quota=0 cooldown=1492
```

The peak of 26 interactions in a rolling second is below the configured 27/s cap and the hard 30/s
ceiling. The `failed` counts belong to the earlier repair phase and were subsequently reopened and
corrected; final progress is 0 failed.

### 6x6x2 benchmark and server check

```
NORMAL: start 06:05:30, complete 06:05:50, 20 s, 70/70, verified 70, peak 20, cooldown waits 34
FAST:   start 06:06:42, complete 06:07:00, 18 s, 70/70, verified 67, peak 8,  cooldown waits 64
/fill ... minecraft:stone replace minecraft:air  -> "No blocks were filled" (all four sub-regions)
```

### Pause, restart, and recovery evidence

```
[23:35] client restart; auto-resume: 333 pending, 0 failed
[00:30:58] Stopped safely. Progress saved.
[00:31:11] Started: ... (2 pending) -> scan reopened 10 positions
[00:31:11] Batch placed 1 block(s) ... (campfire)
[00:37:28] State: Failed (4 open door states)
[00:37:56] Started: ... (0 pending) -> scan found 4 door positions
[00:38:13] Final verification pass 1: correct=6171, wrong-state=0
[00:41:36] Stopped safely. Progress saved.
[00:41:43] Started: ... (0 pending) -> scan extra=0, pending=0
[00:41:46] Final verification pass 1: correct=6171, wrong-state=0
```

### Manual interventions

The full run-81 intervention log is in [INTERVENTIONS.md](INTERVENTIONS.md). It records every
teleport, the temporary support `setblock`, the provisioning `give`/`clear`, the filtered fills, the
glowstone marker removal, and the graceful save/quit. The raw assist records are in
`assist_tp.log` (70 entries across runs; 38 during the 00:02–00:19 repair phase and 2 during the
final door pass).

---

## P. Final verdict

The requested code and documentation changes are present, the project builds, **106 tests pass**
(0 failures, 0 errors, 0 skipped), the jar identity is correct, and the development client completed
the **full Medieval House With Full Interior** acceptance build. The engine's final scan and an
independent Anvil verifier both report **0 missing, 0 wrong type, 0 wrong state, 0 extra, 0
unavailable**; the 47 engine-ignored positions and the 57 independent context-derived positions are
fully reconciled. Restocking, shulker unloads, real elytra flight with fireworks, landing, pause/
resume/restart, and final cleanup were all exercised.

The honest remaining gaps are: no sustained 30/s saturation (peak 26/s), bounded elytra coverage
(official Baritone 1.11.3; no cross-dimension travel), manual provisioning where the dev storage
lacked consumables, manual position-assist teleports for interior navigation, exhaustive GUI
automation, and remote-server anti-cheat compatibility. No claim of universal correctness is made
beyond the evidence above.
