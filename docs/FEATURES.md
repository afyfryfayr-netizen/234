# Features — 7 Loves Ella Langley Auto Builder

This is the functional specification of the standalone addon. It describes what the source does and
marks the few areas whose live behavior could not be fully exercised in the development environment.
The authoritative verification status is in [VERIFICATION.md](VERIFICATION.md).

## 1. Standalone identity and coexistence

- Displayed name everywhere: **7 Loves Ella Langley Auto Builder** (module, category, HUD group, HUD
  element title, screens, docs, chat prefixes).
- Mod id `seven-builder`, entry point `sleepy.autobuilder.SevenBuilderAddon`, package
  `sleepy.autobuilder`, mixin config `sevenbuilder.mixins.json`, access widener
  `sevenbuilder.accesswidener`.
- No dependency on `sleepy-addon`. The addon does not register Printer, Airplace, SilentMine, Moss
  tools, or any other upstream module.
- Separate mod id, mixin config, packages, command names, settings, storage folder, and profiles, so
  it can be installed alongside the original `sleepy-addon` without duplicate mixins, classes, or
  registrations.
- Reuses only the adapted Printer/PlacementManager and airplace placement internals from the pinned
  SleepyAddon 1.21.1 source (`1734d53a479ab5ef08dfbfb534407e0d2852aac6`). Schematic processing,
  modes, material planning, inventory management, correction, restocking, progress, travel, and all
  GUIs are implemented in this addon.

## 2. Schematic access and build scopes

- Reads the selected Litematica placement and its schematic world reflectively, so Litematica is
  optional at class-loading time.
- Build modes:
  - `FULL_SCHEMATIC` — the whole placement bounding box;
  - `SINGLE_LAYER` — one absolute layer on the chosen axis;
  - `LAYER_RANGE` — an inclusive absolute range on the chosen axis;
  - `SELECTED_REGION` — Litematica's selected sub-region, with a clear failure when none is selected.
- Layer axis `Y`, `X`, or `Z`; layer order ascending or descending.
- Construction order inside a layer: nearest, farthest, X-then-Z, or Z-then-X.
- Rotation and mirror are read from the placement and included in the session identity.
- Incremental scanning with `scan-budget-per-tick`; a hard `max-scan-volume` refusal for oversized
  boxes instead of an out-of-memory attempt.
- Every scanned position is compared to the live world. Correct positions are marked complete and
  never scheduled. Wrong types and wrong states are classified separately.
- A position is only counted as read after Litematica actually returned its expected state. Missing
  chunks/placements are counted as `unavailable`, retried for up to 3 passes, and never folded into
  air.
- A scan that cannot read every position is rejected. A non-empty schematic whose readable positions
  are all air is rejected with an explicit mismatch error instead of a false completion.
- `dry-run` scans and reports without placing or breaking; `.autob scan` prints the last scan's
  totals, results, and problems.
- The scan identity includes the schematic file SHA-256 plus path/size/modified metadata, origin,
  bounds, sub-regions, selected region, rotation, mirror, dimension, mode, and layer axis.

## 3. Placement engine

- `AUTO` uses the adapted airplace `PlacementManager`; `VANILLA` uses Meteor's normal interaction.
- Airplace can be disabled with `use-airplace`.
- Compatible default-state placements are batched up to `actions-per-tick` per client tick, with
  per-position reach/cooldown/placement checks and concurrent verification. Non-default states,
  travel, cooldowns, and break/correction paths stay serial.
- Placement success is verified by re-reading the block after `verify-delay-ticks`; completion is only
  reported after observed world state.
- Bounded retries: `max-place-attempts`, `max-state-attempts`, `break-timeout-ticks`,
  `max-break-attempts`, and a configurable `fallback-placement` between AUTO and VANILLA.
- `state-aware-placement` chooses candidate click faces/sides for common state properties and
  verifies the result.
- Per-block placement rules (`block-method-rules`) with visual editing; block rules beat category
  rules, which beat the `*` fallback and the module default.
- The adapted PlacementManager keeps its 9-block-interact-packets-per-300 ms limiter. The shared
  interaction limiter adds a hard 30/s ceiling, a configured effective rate, and a 100 ms burst
  limit. It is applied to every `PlayerInteractBlockC2SPacket`, including vanilla paths, so no path
  can exceed the shared ceiling.
- Speed presets: `SAFE`, `NORMAL`, `FAST`, `TWO_B_TWO_SAFE`, `CUSTOM`. Every preset is clamped to the
  30/s hard ceiling; individual settings remain editable.

## 4. Mismatch detection and correction

- `TYPE_MISMATCH` when the block differs; `STATE_MISMATCH` when the block matches but relevant
  properties differ; `EXTRA` for non-schematic blocks inside the box.
- Actions: replace, ignore, report, correct, remove.
- Priority, highest first: safety/protection → explicit block safety lists → session → schematic →
  layer → block → category → global.
- State properties support three modes:
  - `IGNORE` — never compare;
  - `REPORT` — report without changing the world;
  - `CORRECT` — force correction even when the global state action is `IGNORE`.
  The legacy `REQUIRED` spelling is parsed as `CORRECT`.
- Visual state-property editor shows the selected block's real properties and their default values.
- Protection: `protected-blocks`, `protected-positions` (with dimension), `protect-containers`,
  `protect-block-entities`, plus hard refusal for unbreakable blocks and non-empty shulkers.
- Extra-block removal is off by default, restricted to the selected box, and can be suppressed per
  block type with `extra-block-ignore` (also editable visually).
- Reports are de-duplicated and capped, so a bad area cannot flood chat.

## 5. Materials

- `MaterialPlanner` aggregates required items from missing and wrong positions, excluding positions
  that are already correct, ignored, or protected.
- Loose inventory stock comes from real player slots 0–35; shulker stock comes from real
  block-entity inventories of carried shulker items.
- A shortage report lists missing materials in the configured `material-priority` order.
- `plan-materials` can be disabled for users who only want placement/correction behavior.
- Materials are refreshed after placement, restock, shulker unload, and layer changes.
- Positions that cannot be served immediately stay pending and are rechecked at
  `unavailable-recheck-seconds` for at most `max-unavailable-rechecks`, then reported failed.

## 6. Storage waypoints and restocking

- Persistent, independent storage entries in `meteor-client/seven-builder/storage.json` (Gson,
  atomic replace, stable UUIDs, duplicate-id protection, sanitised names/coordinates).
- Graphical manager with:
  - name, X/Y/Z, dimension, container type;
  - **Set Here** (player block position) and **Select Targeted Block** (ray-traced block);
  - **Create**, **Save Changes**, **Cancel / Reset**;
  - exact-container or general-waypoint mode;
  - edit, rename by editing the name, delete, enable/disable, priority up/down, **Navigate**;
  - visited, last-searched, last-found-material, and failure status per entry.
- Container type detection for chests, trapped chests, barrels, shulker boxes, hoppers, droppers,
  dispensers, furnaces and other supported containers. Ender chests are never used as storage.
- Exact mode opens the configured block directly. General mode searches within `stash-radius` for a
  real container and opens it.
- Entries are filtered by enabled state and current dimension; other dimensions are skipped with a
  reason. Cross-dimension travel is not attempted.
- The restock service opens real containers, inspects actual slots, plans withdrawals with
  `RestockPlanner`, and moves whole stacks through the container screen.
- Defaults: `restock-threshold` 64, `two-stack-threshold` 2 stacks, `restock-target-stacks` 2,
  `emergency-threshold` 8, shulker restocking enabled, at most 4 carried shulkers, `stash-radius` 8.
- Restock runs are bounded by `max-restock-attempts`; failures are reported per entry and the service
  continues to the next entry when materials are still missing.
- After a successful restock the builder returns to the saved build-site anchor, refreshes the
  material plan, rechecks pending positions, and resumes.
- The development client opened an exact chest at `11,-30,-800` and withdrew 64 real stone; with only
  64 of 70 required, the engine reported the remaining 6 rather than marking the job complete.
- In the full-build acceptance run, all 10 real storage chests (`Chest 1`, `Storage 1`..`Storage 9`)
  were visited, 61 restock attempts were logged, one run reached `Restock finished: restock complete`,
  and partial hauls were reported with the missing items rather than treated as success.

## 7. Shulker handling

- Carried shulkers are unloaded when a needed material is inside one.
- Explicit phase machine: place → wait placed → open → wait screen → empty → close → wait closed →
  break → wait break → pickup → done.
- `shulker-above-head` and `shulker-fallback` choose placement positions.
- Inventory space is prechecked for the box's distinct contents plus the reserve.
- The exact chosen stack and its contents are tracked; another box of the same color is not
  substituted.
- A non-empty shulker is never broken. Emptiness is re-read from the real block entity immediately
  before breaking; failure leaves the box placed and reports coordinates.
- Bounded place retries, open timeout, pickup timeout, and break timeout.
- Safe abort on death, disconnect, stop, or an unexpected screen.

## 8. Travel

- Reflective Baritone adapter; the addon loads without Baritone.
- Walking: `ICustomGoalProcess` + `GoalNear`. Arrival is measured to the target block corner, matching
  `GoalNear`; the development client arrived 2.49 blocks from the corner with a 3.0 tolerance.
- Elytra: `IBaritone.getElytraProcess().pathTo(BlockPos)` from an Overworld/End-capable Baritone.
- `AUTO` uses elytra at or above `elytra-min-distance`; short trips walk. A long trip never silently
  falls back to walking.
- `ELYTRA` and `WALK` force a mode.
- Capability diagnostics via `.autob baritone`: mod id/version, elytra API, Overworld capability,
  native elytra loaded, terms accepted, elytra equipped, firework count, dimension, detail. Official
  Baritone 1.11.3 is the tested build.
- Legacy `baritone-meteor` is detected as Nether-only and reported instead of being used in the
  Overworld/End.
- `elytraAutoJump` is enabled for the flight and restored afterward.
- Timeouts, retries, stall detection, arrival distance, cancellation, and stuck detection are
  provided by `TravelSupervisor`.
- The exact build-site anchor is persisted separately from resume coordinates. A restock trip
  returns to that anchor, re-inspects, and resumes.
- No cross-dimension travel.

## 9. Progress and recovery

- Progress saved to `meteor-client/seven-builder/progress.json` with atomic replace and
  corruption-tolerant loading.
- Saved position sets: completed, pending, ignored, failed, plus the build anchor and session key.
- Session identity includes schematic name, SHA-256 plus path/size/modified metadata, origin,
  dimension, region, mode, layer axis, rotation, and mirror, so a changed placement or schematic
  starts a new job instead of corrupting saved progress. Legacy sessions with empty identity fields
  still match.
- Resume re-scans instead of trusting stale completed flags, so removed blocks are rebuilt.
- Autosave is throttled (`auto-save-seconds`, default 15); stop/pause/death/disconnect/completion
  force a save.
- Death, disconnect, and client restart are handled; `auto-resume-saved` and
  `auto-resume-after-death` control automatic resume.
- A bounded join wait (up to 30 seconds) prevents an endless wait for Litematica readiness.

## 10. Profiles

- Standalone NBT profiles in `meteor-client/seven-builder/profiles`, isolated from Meteor's global
  profiles.
- Create/save, load, delete, duplicate, rename, export, import, import-as, and reset.
- Visual **Profiles...** screen with the same operations.
- Loading a profile changes only this addon's settings.

## 11. Settings, controls, commands, HUD

- 115 settings in nine groups: General, Placement, Mismatch Correction, Breaking & Safety, Materials,
  Storage & Restocking, Shulker Handling, Travel, Keybinds.
- Basic/advanced/expert visibility via `settings-level` and `.autob level`.
- `.autob search <text>` searches names, titles, and descriptions.
- Six configurable keybinds: start, pause, resume, stop, reload, materials.
- Commands: start/pause/resume/stop/reset/status/scan/materials/restock/baritone/level/search/set, storage
  add/list/remove/clear/goto/toggle/rename, protect, rule, profile.
- HUD element with state, progress, layer, counts, material shortage, and last error; hidden while
  inactive with no job.
- The module dashboard provides Start/Pause/Resume/Stop/Restock, storage waypoints, profiles,
  state-property rules, placement rules, and all six visual block-list pickers.

## 12. Architecture and performance

- Pure `core` package with no Minecraft imports: layer planning, material planning, restock planning,
  correction rules, position codec, progress model, travel supervisor.
- `rules` package: parser and placement-rule resolution.
- `mc` package: Minecraft/Litematica/Baritone adapters.
- `storage` package: persistent waypoints, detection, navigation, GUI.
- `gui` package: block picker, property rules, placement rules, profiles.
- Incremental scanning, per-layer work lists, a pending-position map, concurrent verification,
  compatible-placement batching, throttled material refresh, throttled progress writes, and bounded
  per-tick actions.
- Speed presets (`SAFE`, `NORMAL`, `FAST`, `TWO_B_TWO_SAFE`, `CUSTOM`) plus individual
  action/placement/verify/retry, interaction-rate, window, burst, and per-position-cooldown settings.
- `verification-timeout-ticks` absorbs server lag without resending placement packets or counting a
  delayed acknowledgement as a failed attempt.
- Hard volume guard before allocating a huge scan list.
- Scan diagnostics: totals, read/air/non-air, declared count, pass, duration, result categories,
  unavailable/errors, completion, and all-air state.

## 13. Explicit non-features

- No bundled Printer, Airplace, SilentMine, Moss tools, or other upstream modules.
- No cross-dimension travel or portal automation.
- No Baritone block-placement API; placement is always the addon's own placement service.
- No claim that every block state is reproducible by click context.
- No manual pre-job restocking; `.autob restock` requires an active, unpaused build.
