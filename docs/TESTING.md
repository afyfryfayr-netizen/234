# Testing Report — 7 Loves Ella Langley Auto Builder

## Summary

| Item | Result |
|---|---|
| Build target | Minecraft 1.21.1, Fabric, Java 21 |
| Compiler | Amazon Corretto JDK 21.0.12 |
| Gradle | 9.2.0 (wrapper) |
| Fabric Loom | 1.14.10 |
| Meteor Client | 0.5.8 |
| Yarn mappings | `1.21.1+build.3` |
| Fabric Loader | 0.16.14 |
| Litematica / MaLiLib | 0.19.61 / 0.21.10 (compile-only, reflective at runtime) |
| Automated tests | **106 passed, 0 failed, 0 errors, 0 skipped (16 suites)** |
| `clean test build` | **SUCCESSFUL** |
| Jar inspection | Passed (identity, entry point, mixins, resources, no bundled optional mods) |
| Development client launch | Passed; see [VERIFICATION.md](VERIFICATION.md) for the observed runtime evidence |
| Full-build acceptance | **Medieval House: 6,209 completion entries, 47 ignored, 0 pending, 0 failed** (6,171 currently required correct; 38 cleared extras now air) |
| Engine final verification | **`correct=6171, missing=0, wrong-type=0, wrong-state=0, ignored=47`** (twice) |
| Independent Anvil verifier | **6,132 strict + 57 context-derived = 6,189; 0 wrong state/type, 0 missing, 0 extra** |
| Current-build scans | Full 32,900; single layer Y=-58 1,175; Y=-31 all-air rejection |
| Current-build 6x6x2 benchmark | NORMAL 70/70 in 20 s; FAST 70/70 in 18 s; server confirmed all 70 stone |
| Official Baritone 1.11.3 | Loaded; `Path Manager: Baritone`; 16 elytra takeoffs/glides and 16/16 landing phases |
| Restock and shulkers | 10 chests visited; 61 restock-finish events; `restock complete` once; shulker unloads for two materials |
| Limiter | Peak **26 interactions/s** (cap 27/s, hard ceiling 30/s); 9-per-300 ms preserved |
| Pause/resume, layer clamp, stale progress | Repeated stop/start, client restart, scan requeue, layer rewind; 0 pending |
| Full GUI interaction | LIMITED: dashboard/storage manager opened; not exhaustively automated |

The full build command:

```powershell
$env:JAVA_HOME="C:\Program Files\Amazon Corretto\jdk21.0.12_9"
.\gradlew.bat clean test build --no-daemon --console=plain
```

The latest test result set:

```
InteractionRateLimiterTest           6 tests
LayerPlannerBoundsTest               8 tests
LayerPlannerTest                     6 tests
MaterialPlannerTest                  5 tests
PlacementSchedulerTest               9 tests
PositionCodecTest                    3 tests
ProgressReconcilerTest               5 tests
ProgressStoreCompatibilityTest       6 tests
ProgressStoreTest                    7 tests
RestockPlannerTest                   8 tests
ScanStatsTest                        6 tests
StandingSupportTest                  3 tests
StateComparisonTest                 13 tests
TravelSupervisorTest                 7 tests
RuleParserTest                       10 tests
StorageEntryTest                     4 tests
TOTAL                              106 tests in 16 suites, 0 failures, 0 errors, 0 skipped
```

The exact Gradle test XML reports 106 tests, 0 failures, 0 errors, 0 skipped. The Gradle task
`remapSourcesJar` is SKIPPED by Loom; it is not a test and no JUnit test is skipped.

## Current runtime evidence

The 1.0.2 development client was exercised with the real Medieval House schematic through the full
acceptance build:

- Full dry-run: 32,900/32,900 positions read, 6,218 non-air, 201 ms, `unavailable=0`, `all-air=false`.
- Single Y=-58 layer: 1,175/1,175 read, 1,158 non-air, 25 ms, `unavailable=0`, `all-air=false`.
- Y=-31 all-air layer: 1,175/1,175 read, all air; the engine refused with an explicit mismatch error.
- Accepted 6x6x2 stone benchmark: NORMAL 70/70 in 20 s; FAST 70/70 in 18 s. Four server-side `/fill`
  checks over the exact 70 stone positions each returned "No blocks were filled".
- Full Medieval House build: **6,209 completion entries, 47 ignored, 0 pending, 0 failed** (6,171
  currently required correct; 38 cleared extras now air). The engine's final
  verification passed twice with `correct=6171, missing=0, wrong-type=0, wrong-state=0, ignored=47,
  protected=0, unavailable=0, unresolved=0`, reporting
  `Build verified complete against the real world.` An independent Anvil verifier reading the saved
  world agreed: **6,132 strict-correct + 57 context-derived = 6,189 required**, 0 wrong state,
  0 wrong type, 0 missing, 0 extra, 0 unavailable, 29 wheat ignored.
- Official Baritone 1.11.3: `Path Manager: Baritone`; `.autob baritone` reported the elytra API
  present and Overworld/End capable; a walking trip arrived 2.49 blocks from the target corner.
  Real elytra travel: **16 takeoffs, 16 glides, 16 Baritone path requests, 16/16 landing phases**,
  consuming 3–6 fireworks per round trip (44 across the recorded 01:16–01:33 sequence).
- Restock/shulkers: 10 real CHEST entries all visited, 61 `Restock finished` events across run 80,
  `Restock finished: restock complete` at 07:57:25, partial hauls reported honestly, and carried
  shulkers unloaded for `stone_bricks` and `dark_oak_planks`.
- Limiter: peak **26 interactions in a rolling second** (configured 27/s, hard ceiling 30/s); the
  PlacementManager limit of 9 per 300 ms is preserved.
- Pause/resume: repeated `.autob stop`/`start`, a client restart that auto-resumed with 333 pending,
  automatic scan requeue, and a layer rewind; the final scans still showed 0 pending.

The full build was not unattended: 39 consumables the development storage genuinely lacked were
provisioned manually, one temporary support block was placed for a floating pillar (and removed),
and position-assist teleports were used for Baritone's unreliable interior routes. Every action is
recorded in [INTERVENTIONS.md](INTERVENTIONS.md). Exhaustive GUI automation and remote-server
anti-cheat compatibility remain unverified; see [VERIFICATION.md](VERIFICATION.md).

## What the automated tests cover

### `LayerPlannerTest` (6)

- Y layers are one block tall.
- X and Z layers are vertical slices.
- Ascending/descending layer order.
- Nearest/farthest starts.
- Player-centred construction order is deterministic.

### `LayerPlannerBoundsTest` (8)

- Negative, zero, and positive coordinates on every axis.
- Single-layer schematics are not blocked by stale layer settings.
- A range entirely outside the schematic becomes the nearest valid single layer.
- Reversed ranges are normalised after clamping.
- Reversed layer order still covers the whole range.
- A zero-sized region still produces one valid layer.
- `layerContains` requires both region and layer-range membership.
- Already-valid ranges are not marked as adjusted.

### `MaterialPlannerTest` (5)

- Correct/ignored positions do not add material requirements.
- Loose + shulker stock combine.
- Reservations reduce available stock.
- Boundary satisfaction.
- Missing lines follow priority order.

### `PositionCodecTest` (3)

- Positive/negative coordinate round trips.
- Exact/ordered set encoding.
- Empty payload handling.

### `PlacementSchedulerTest` (9)

- Packet quota is checked before the local action budget.
- Action budget and verification window block new starts.
- Placement delay uses tick time; zero delay never blocks.
- Due times follow the configured verify/retry/placement delays.
- Limits clamp unsafe inputs to safe ranges.
- Speed presets produce coherent limits.
- Every preset stays at or below the 30/s hard ceiling.
- Verification grace covers server lag, never expires before the verify delay, and then expires.

### `InteractionRateLimiterTest` (6)

- The 30/s hard ceiling is never exceeded over a rolling 1000 ms window.
- The configured window (maximum minus safety margin) is enforced.
- The 100 ms burst limit prevents a single tick from flooding the server.
- `remaining()` reflects all three limits.
- The safety margin reduces the effective rate.
- The 2b2t-safe profile stays at or below 25/s with burst 3.

### `ScanStatsTest` (6)

- A complete scan reports every required category.
- Errors block completion.
- An all-air scan is rejected as implausible.
- Completion requires every position to be read.
- Unavailable Litematica data is never counted as air.
- A retry read replaces an unavailable position without double-counting.

### `StandingSupportTest` (3)

- Rejects low plates that are their own feet cell (carpet, snow layer, closed bottom trapdoor,
  bottom slab, bed).
- Accepts real floor tops from 0.8 through a full block, stair, or top slab.
- Rejects supports that intrude into the feet cell (wall/fence post, closed door).

### `ProgressReconcilerTest` (5)

- Removes stale positions and clamps out-of-range layer state.
- Prunes positions outside the world height with inclusive bounds.
- Leaves a valid session untouched.
- Layer filtering works on the X and Z axes.
- Null sessions are handled safely.

### `ProgressStoreCompatibilityTest` (6)

- Finds the newest compatible session when the key changes.
- Adopts a compatible session under the new key and removes an empty placeholder.
- Rejects wrong schematic, dimension, origin, or non-overlapping boxes.
- Rejects a changed schematic hash or placement transform (rotation/mirror/axis).
- Still matches a legacy session whose identity fields are empty.
- Ignores sessions with no pending work.

### `ProgressStoreTest` (7)

- Save/reload all position sets exactly.
- Completed positions are not re-added as pending.
- Pending clears on complete/ignore.
- Failed positions can be retried as pending.
- Progress percent counts ignored/failed as actioned.
- Removing a session persists.
- The saved build anchor survives a reload.

### `RestockPlannerTest` (8)

- Exact loose counts for small requirements.
- Carried-shulker budget.
- Partial shulker use for small jobs.
- Large-job full-shulker preference and shortage reporting.
- Fill percentage from actual contents.
- Multiple partial shulkers combined.
- No-supply missing entry.
- Whole-stack mode.

### `StateComparisonTest` (13)

- Identical states produce `NONE`.
- Missing block uses type rules without breaking.
- Wrong type vs wrong state.
- Ignore-type and always-replace lists.
- Scope precedence (session > schematic > layer > block > category).
- Protection always wins.
- Container protection default.
- Ignored properties terminal; required/CORRECT properties override ignore.
- Block state rule can enable correction.
- Extra removal off by default and rule-controlled.
- `extra-block-ignore` prevents removal of listed types.
- Legacy `REQUIRED` parses as `CORRECT`.
- A `CORRECT` property forces correction when the global state action is `IGNORE`.

### `TravelSupervisorTest` (7)

- Arrival within tolerance.
- Stalled travel detection; active path/movement prevents a false stall.
- Configurable stall grace allows path-calculation pauses.
- Timeout/retry/failure limit.
- Explicit failure recovery.
- Stop is terminal.

### `RuleParserTest` (10)

- Scope parsing by first pipe.
- Invalid entries ignored.
- Protected positions respect dimension.
- Placement rules accept category prefix and precedence (`block > #category > *`).
- Layer/category keys.
- Block property rules (including `REPORT` and legacy `REQUIRED`).
- Modern per-property `REPORT` mode.
- Scope actions/properties.
- Placement rule fallback to module default.

### `StorageEntryTest` (4)

- Independent identity and coordinates.
- Dimension matching (blank = any; explicit dimensions compared).
- Status text for visited/searched/found materials.
- Tolerant storage-type parsing and container classification.

## What the automated tests do **not** cover

These are Minecraft-facing or runtime-only paths. They have no dedicated JUnit test; where noted,
they were exercised in the development client during the full-build acceptance:

- `AutoBuildEngine` state transitions and recovery timing — exercised by the full build, repeated
  stops/starts, a client restart, and a layer rewind; still no deterministic unit harness.
- The batch placement path (`tryBatchPlace`) under real server latency — exercised; its per-position
  checks are source-reviewed, but no unit test drives the engine loop.
- Real placement packets, PlacementManager quota, airplace behavior, and server acceptance —
  exercised for 6,209 positions; the shared limiter is unit-tested at the packet boundary.
- Sustained 30/s interaction saturation — **not** exercised. Peak observed was 26/s; the hard ceiling
  remains code- and unit-verified only.
- Meteor `BlockUtils.place` behavior — exercised through normal placement paths.
- Litematica reflection and real placement/sub-region data — exercised with the real Medieval House;
  changed-schematic restarts remain covered by unit tests only.
- Inventory/hotbar movement, shulker contents, container menus, quick-move clicks — exercised across
  repeated restocks and two carried-shulker unloads; all container types were not tested.
- Shulker placement/open/empty/break/pickup cycles — exercised; one break timed out and was reported
  rather than hidden.
- Baritone walking/elytra, terms, and pathing — walking and real elytra flight were exercised; bad
  takeoff spots and unreachable interiors still occur and require manual guidance.
- Storage GUI interactions, block picker interactions, and profile GUI interactions — **not**
  exhaustively automated; the screens compile and the dashboard/storage manager opened.
- Chat commands, keybinds, HUD rendering, and profile NBT against a real Meteor settings tree — chat
  commands were exercised; keybinds, HUD rendering, and every profile round-trip were not.
- Death/disconnect/screen pause behavior — a graceful client restart and stop/start were exercised;
  death and disconnect mid-cycle were not.
- Server anti-cheat compatibility — **not** tested; the acceptance run was a local integrated server.

## Jar verification

The built jar was opened and inspected:

- `fabric.mod.json` has id `seven-builder`, version `1.0.2+1.21.1`, name
  **7 Loves Ella Langley Auto Builder**, environment `client`, entry point
  `sleepy.autobuilder.SevenBuilderAddon`.
- `sevenbuilder.mixins.json` and `sevenbuilder.accesswidener` are present; the mixin config lists only
  `MixinClientConnection`.
- No `sleepy/addon/...` classes remain, and no Minecraft, Litematica, MaLiLib, Baritone, or Meteor
  classes are bundled.
- 131 `sleepy/autobuilder/...` classes are present (152 jar entries total).
- `LICENSE_7-loves-ella-langley-auto-builder` is present.
- The jar is **466,170 bytes**; SHA-256 is
  `81C120AB629BEF8D5C663D462452C39AE530A530A7B783A668F1D7C4EE66096A`.

The same bytes are copied to
`D:\downloads\auto builder\dist\7-loves-ella-langley-auto-builder-1.0.2+1.21.1.jar`; both copies
have the SHA-256 above. See [VERIFICATION.md](VERIFICATION.md) for the full artifact record.

## Manual in-game checklist

Use a **singleplayer creative test world** first, then a private server with the same mods. The
runtime result observed during this build is in [VERIFICATION.md](VERIFICATION.md).

### A. Registration and UI

1. Launch 1.21.1 with Fabric, Meteor, Litematica, MaLiLib, and the addon.
2. Confirm the category and module are both named **7 Loves Ella Langley Auto Builder**.
3. Confirm `.autob status` works and the HUD element can be enabled.
4. Check `logs/latest.log` for addon/mixin errors.
5. Open the module dashboard; confirm every button opens its screen and **Back** returns.

### B. Storage waypoints

1. Open **Storage Waypoints...**.
2. Stand next to a chest and press **Set Here**; confirm coordinates and dimension fill in.
3. Look at a barrel and press **Select Targeted Block**; confirm the block and type fill in.
4. Press **Create**; confirm the entry appears with `exact` mode and status `Not visited`.
5. Edit the entry, change the name/priority, and confirm the list updates.
6. Disable the entry; confirm restocking skips it.
7. Press **Navigate** with Baritone installed; confirm travel and the visited status.
8. Delete the entry; confirm the form resets.
9. Restart the client; confirm the entry is still present.
10. Create a general waypoint with no container at the exact position; confirm restocking searches
    within `stash-radius`.

### C. Basic build

1. Create a 3×3×3 schematic or a small wall; place/select it in Litematica.
2. Supply the blocks in the hotbar/inventory.
3. `.autob set dry-run true`, `.autob start`; confirm the scan counters and `.autob scan` report,
   and that no block is placed or broken.
4. Set `dry-run` false, `.autob start`.
5. Expected: scan progress, then building; correct placements are skipped; job reaches `Complete`;
   HUD counts match.
6. Break one placed block and resume: expected revalidation detects it and rebuilds.
7. Scan a layer that should be all air; confirm the all-air refusal instead of a false completion.
8. Scan a full schematic and a single layer; confirm the totals match the selected scope, not the
   whole schematic volume.

### D. Scope modes

1. `SINGLE_LAYER` on Y, X, and Z; confirm only that layer is touched.
2. `LAYER_RANGE` ascending/descending; confirm inclusive bounds and clamping.
3. `SELECTED_REGION`: select a Litematica sub-region; confirm only it is built.
4. `FULL_SCHEMATIC` with air inside the bounding box; confirm no extra blocks are placed/removed
   unless enabled.

### D2. Rate, presets, and verified throughput

1. Run `SAFE`, `NORMAL`, `FAST`, `TWO_B_TWO_SAFE`, and `CUSTOM` on the same cleared area.
2. Watch `.autob status` `Printing:` and `Engine:` lines; record wall time, verified placements,
   peak rate, quota waits, and cooldown waits.
3. Confirm no rolling second exceeds 30 interactions, including vanilla/airplace paths.
4. Confirm FAST improves verified placements/s on the same workload, not merely a setting value.
5. Confirm the existing 9-per-300 ms limiter and the shared 30/s limiter are both respected.
6. If a server accepts it, attempt a sustained saturation run; otherwise document the observed peak
   and do not claim 30/s saturation.

### E. Mismatch handling

1. Pre-place correct blocks: confirm they are counted complete and not re-placed.
2. Put a wrong block type in a target: default should replace it.
3. Put the right block with a wrong property: default should ignore it.
4. Open **State Property Rules...**, choose the block, set a property to `CORRECT`; confirm the
   engine corrects it even with `default-state-action=IGNORE`.
5. Set a property to `REPORT`; confirm a chat report without a world change.
6. Protect a wrong block/position: confirm it is left alone and reported.
7. Enable `remove-extra-blocks` with an extra block inside the box: confirm removal. Add an extra
   block outside the box: confirm it is untouched.
8. Add the extra block type to **Extra block ignore**; confirm it is not removed.
9. Confirm a non-empty shulker is never broken even with `protect-containers` and
   `protect-block-entities` off.

### F. Visual block picker

1. Open any block list's **Pick Blocks...** button.
2. Confirm real item icons, paging, category filtering, and name/id search.
3. Select and deselect multiple blocks; confirm the selected panel and count update.
4. Press **Confirm Selection**; confirm the setting count updates and the selection persists after a
   restart.
5. Press **Cancel**; confirm no change.
6. Open the property/placement rule screens; confirm their single-block picker returns to the rule
   screen, not the module screen.

### G. Materials and restocking

1. Remove a needed material: confirm the position becomes pending, not silently complete.
2. Confirm bounded rechecks (`unavailable-recheck-seconds`, `max-unavailable-rechecks`) and eventual
   failure.
3. Place a chest with loose materials at a storage waypoint; trigger a shortage; confirm travel,
   container open, withdrawal, and collected count.
4. Add two waypoints; confirm both are visited in priority order and skipped entries report why.
5. Test an entry in another dimension (should skip, not teleport).
6. Test exact/partial shulker planning and the whole-stack overshoot behavior.
7. Test the 64-block layer-end threshold and the emergency threshold.
8. Fill the inventory to the reserve limit: confirm withdrawal stops safely.
9. After a successful restock, confirm the builder travels back to the exact build anchor and
   resumes pending positions.
10. Put at least 70 of a required item in the chest and repeat: confirm a complete restock and that
    the 6-missing report from the 64-item test does not appear.

### H. Shulkers

1. Carry a shulker with needed items; trigger a shortage; confirm placement above the player, open,
   empty, close, break, pickup, and verification.
2. Block the position above the head; confirm fallback positions.
3. Fill the inventory while emptying: confirm the box is left placed and its coordinates are
   reported.
4. Kill the player/disconnect/stop during the cycle: confirm safe abort and coordinates.
5. Try to force a non-empty box into a break path: confirm the builder refuses.
6. Verify the exact box chosen is the one placed (two boxes of the same color with different
   contents).

### I. Travel

1. Build site >24 blocks away with Baritone installed: confirm walking travel.
2. Out-of-reach target: confirm travel then placement.
3. Official Baritone 1.11.3, Overworld, distance ≥ `elytra-min-distance`, elytra + fireworks:
   confirm a real takeoff, firework boosts, altitude/direction progress, and a landing before arrival
   is reported. This was flown 16 times in acceptance; a fresh world/site is still worth re-checking.
4. Overworld with the legacy `baritone-meteor` fork: `.autob baritone` should say
   `Overworld/End capable: no`; `AUTO` should fail with the legacy-build message, not walk a long
   trip.
5. Missing fireworks/elytra/terms: confirm precise failure messages.
6. No Baritone: confirm sites/targets fail clearly, not silently.
7. Force `WALK` on a long trip; confirm it walks instead of flying.

### J. Persistence and safety

1. Pause/resume and stop/restart; confirm progress survives.
2. Disconnect mid-build and reconnect; confirm suspended state and auto-resume (within 30 seconds of
   Litematica readiness).
3. Restart the client; re-enable the module; confirm saved progress resumes at the anchor.
4. Die with `pause-on-death`; respawn; test manual resume and `auto-resume-after-death`.
5. Open a screen during building; confirm pause and selected auto-resume behavior.
6. Low health/air/nearby player pauses.
7. Disable the module during building and during a shulker cycle; confirm no silent loss/left-box
   message.

### K. Profiles, commands, keybinds, HUD

1. Use **Profiles...** to save/load/duplicate/rename/delete/export/import/reset.
2. Confirm invalid/duplicate names are rejected without overwriting.
3. Confirm load/import changes only this addon's settings.
4. Test every command in the README, including `stash goto/toggle/rename` and `baritone`.
5. Bind and test start/pause/resume/stop/reload/materials keys.
6. Confirm HUD progress/layer/material/error lines.

### L. Load/performance

1. Try a job above `max-scan-volume`; confirm refusal with guidance.
2. Lower `scan-budget-per-tick`; confirm less stutter.
3. Disable `plan-materials`; confirm reactive recovery still works.
4. Watch memory/CPU on a large layer; report any freeze.

## How to report failures

Include the versions, exact steps, `.autob status`, `.autob baritone`, chat output, `latest.log`,
crash report, and whether the schematic world/placement was ready. Runtime behavior is the least
verified part; concrete reproductions are essential.
