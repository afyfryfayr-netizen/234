# 7 Loves Ella Langley Auto Builder

A standalone, fully automatic Litematica schematic builder for **Minecraft 1.21.1**, **Fabric**,
**Java 21**, and **Meteor Client 0.5.8**.

The addon scans a Litematica placement, skips blocks that are already correct, calculates the
materials it needs, builds with Meteor's Printer/PlacementManager and airplace internals, corrects
wrong blocks, restocks from real containers and shulker boxes, travels with Baritone (walking and
Overworld/End elytra where the installed Baritone supports it), and persists progress across
screens, disconnects, deaths, and client restarts.

> **Verification status:** the project compiles for Minecraft 1.21.1 with Java 21, all **106**
> JUnit tests in 16 suites pass (0 failures, 0 errors, 0 skipped), and the 1.0.2 jar was built and
> inspected. The development client, with Litematica, MaLiLib, and official **Baritone 1.11.3**,
> completed the full **Medieval House With Full Interior** acceptance build:
>
> - **6,209 completion entries, 47 ignored, 0 pending, 0 failed** in `progress.json` (6,171 of the
>   completions are the current required correct cells; 38 are cleared extra cells that are now air,
>   as explained in the verification report);
> - the engine's final verification passed twice (00:38:13 and 00:41:46):
>   `checked 32900, correct=6171, missing=0, wrong-type=0, wrong-state=0, ignored=47,
>   protected=0, unavailable=0, unresolved=0` → `Build verified complete against the real world.`;
> - an independent Anvil verifier reading the saved world (not the addon) agreed:
>   **6,132 strict-correct + 57 context-derived = 6,189 required; 0 wrong state, 0 wrong type,
>   0 missing, 0 extra, 0 unavailable**; 29 wheat positions intentionally ignored; 158 tile
>   entities present (NBT contents not compared);
> - 10 real storage chests were used across repeated restocks; one run finished
>   `Restock finished: restock complete`; carried shulkers were placed and unloaded for
>   `stone_bricks` and `dark_oak_planks`;
> - real elytra travel was flown with official Baritone: 16 takeoffs, 16 glides, 16 Baritone
>   path requests, and 16/16 flights reached Baritone's landing phase, consuming 3–6 fireworks
>   per round trip (44 across the 01:16:11–01:32:46 sequence);
> - the shared interaction limiter peaked at **26 interactions in a rolling second** (configured
>   safety cap 27/s, hard ceiling 30/s; the 9-per-300 ms PlacementManager limit is preserved).
>
> A 6x6x2 stone benchmark completed 70/70 in **20 s (NORMAL)** and **18 s (FAST)**. The full build
> required recorded manual interventions: provisioning consumables the storage genuinely lacked,
> one temporary support block for a floating pillar, and position-assist teleports for Baritone's
> unreliable interior routes. All are listed in [docs/INTERVENTIONS.md](docs/INTERVENTIONS.md), and
> [docs/VERIFICATION.md](docs/VERIFICATION.md) records the remaining limitations. Do not treat a
> successful compile as proof of in-game correctness.

## Identity

| Item | Value |
|---|---|
| Displayed name | **7 Loves Ella Langley Auto Builder by 7** (title-screen addon credit; category/HUD use the base name) |
| Mod id | `seven-builder` |
| Version | `1.0.2+1.21.1` |
| Entry point | `sleepy.autobuilder.SevenBuilderAddon` |
| Java package | `sleepy.autobuilder` |
| Mixin config | `sevenbuilder.mixins.json` |
| Access widener | `sevenbuilder.accesswidener` |
| Jar | `7-loves-ella-langley-auto-builder-1.0.2+1.21.1.jar` |
| Category / HUD group | `7 Loves Ella Langley Auto Builder` |

The addon is fully standalone: it does not require the original `sleepy-addon` and does not register
Printer, Airplace, SilentMine, or any other upstream module. It can be installed alongside
`sleepy-addon`; the mod ids, mixin configs, packages, commands, and storage folders are separate.

## Provenance

The placement foundation is adapted from the verified SleepyAddon 1.21.1 source, pinned to commit
`1734d53a479ab5ef08dfbfb534407e0d2852aac6` (not the later 1.21.5/latest tree). Only the
Printer/PlacementManager and airplace placement internals were reused. Schematic processing, build
modes, material planning, inventory management, correction rules, restocking, progress tracking, the
storage waypoint system, and the travel controller in this addon are its own.

Full provenance and license details are in [docs/ATTRIBUTION.md](docs/ATTRIBUTION.md).

## What changed in 1.0.2

- **Scan honesty and diagnostics.** Unavailable Litematica reads are retried and never counted as
  air; incomplete scans are refused; an all-air read of a non-empty schematic is rejected; `dry-run`
  and `.autob scan` expose totals, results, and problems.
- **Shared interaction ceiling.** A 30-per-rolling-second hard ceiling, a configured effective rate,
  a 100 ms burst limit, and a per-position cooldown apply to printer, airplace, and vanilla paths.
  The existing 9-per-300 ms PlacementManager limit remains.
- **Presets and verified throughput.** `SAFE`, `NORMAL`, `FAST`, `TWO_B_TWO_SAFE`, and `CUSTOM`;
  `Printing:` reports verified/s, pending verifications, failures, peak rate, and quota/cooldown
  waits. The clean 6x6x2 benchmark completed 70/70 in 20 s (NORMAL) and 18 s (FAST).
- **Batch placement and concurrent verification.** Compatible default-state placements are batched up
  to `actions-per-tick`, with per-position checks and safe cursor rewind.
- **Official Baritone 1.11.3.** `Path Manager: Baritone`, elytra API detection, walking arrival to the
  block corner, and no silent long-trip walking fallback.
- **Progress identity.** Session keys include the schematic SHA-256, rotation, mirror, and layer axis,
  so a changed schematic/transform starts a new job; legacy sessions still match.
- **Real restock evidence.** A chest at `11,-30,-800` was opened and 64 stone withdrawn; with only 64
  of 70 required, the engine reported 6 missing rather than claiming success.
- **Full-build acceptance.** The complete Medieval House (6,209 completed, 47 ignored) was built in
  the live dev world, restocked repeatedly from real chests, flown to and from storage with elytra,
  paused/resumed/restarted, and verified by both the engine and an independent Anvil verifier. Exact
  counts and remaining limitations are in [docs/VERIFICATION.md](docs/VERIFICATION.md).

## Requirements

| Dependency | Version / notes |
|---|---|
| Minecraft | 1.21.1 |
| Fabric Loader | 0.16.14 or newer |
| Fabric API | Latest 1.21.1 build |
| Java | 21 |
| Meteor Client | 0.5.8 |
| Litematica | 0.19.61 (required to read placements) |
| MaLiLib | 0.21.10 |
| Baritone | Official 1.11.3 for Overworld/End elytra (tested); the legacy `baritone-meteor` fork works for walking and Nether elytra only |

Litematica, MaLiLib, and Baritone are optional at class-loading time, but schematic building cannot
start without Litematica and a loaded schematic world. Travel and restocking require Baritone.

## Installation

1. Install Minecraft 1.21.1 with Fabric Loader 0.16.14+ and Java 21.
2. Install Meteor Client 0.5.8 and Fabric API for 1.21.1.
3. Install Litematica 0.19.61 and MaLiLib 0.21.10.
4. Install a Baritone build for 1.21.1 (see the elytra note below).
5. Copy `7-loves-ella-langley-auto-builder-1.0.2+1.21.1.jar` into your `mods` folder.
6. Launch the game and open Meteor's module list. The module appears under
   **7 Loves Ella Langley Auto Builder → 7 Loves Ella Langley Auto Builder**.

The standalone jar is in [`dist/7-loves-ella-langley-auto-builder-1.0.2+1.21.1.jar`](dist/7-loves-ella-langley-auto-builder-1.0.2+1.21.1.jar),
with its checksum in [`dist/SHA256SUMS.txt`](dist/SHA256SUMS.txt). See
[docs/VERIFICATION.md](docs/VERIFICATION.md) for its exact size and SHA-256.

## Quick start

1. Load a schematic in Litematica and select the placement you want to build. Wait until
   Litematica's schematic world has loaded.
2. Open the module's dashboard in Meteor and press **Storage Waypoints...**. Create at least one
   waypoint:
   - stand next to a container and press **Set Here**, or
   - look at a container and press **Select Targeted Block**.
   Choose the container type, keep **Exact container position** enabled for a real container, and
   press **Create**. Use **Cancel / Reset** to clear the form.
3. Enable **7 Loves Ella Langley Auto Builder** or run `.autob start`.
4. Choose the build mode (`FULL_SCHEMATIC`, `SINGLE_LAYER`, `LAYER_RANGE`, or `SELECTED_REGION`)
   and, for layer modes, the layer coordinate or range.
5. Keep loose blocks or shulker boxes in your inventory. The builder checks real inventory contents
   and real container slots.
6. Optional: set `dry-run` true and run `.autob start` for a scan-only report; `.autob scan` prints
   the last scan counters. Set `dry-run` false before a real build.
7. Use `.autob status`, `.autob materials`, `.autob baritone`, and the HUD to monitor progress.

The module starts automatically when enabled by default (`start-on-activate`). With
`start-on-activate` off, enable the module and press the start key or run `.autob start`.

### Storage waypoints

Storage entries are independent of Meteor's waypoint system and are saved in
`meteor-client/seven-builder/storage.json` with stable UUIDs. The manager supports:

- name, X/Y/Z, dimension, container type, exact-container or general-waypoint mode;
- **Set Here** (player position) and **Select Targeted Block** (ray-traced block);
- create, edit, rename by editing the name, delete, enable/disable, priority up/down;
- **Navigate** to travel to an entry with Baritone;
- visited, last-searched, last-found-material, and failure status;
- automatic skipping of entries in another dimension.

An exact container is opened directly. A general waypoint searches within `stash-radius` for a real
container. Ender chests are not used as storage containers.

### Visual block selection

Every block list (protected blocks, ignored types, always-replace, ignored states, always-correct
states, extra-block ignore) and both rule editors open the same registry-driven block picker:

- actual item icons in a 9-column paged grid;
- name/id search (press Enter or the **Search** button);
- category filter using the addon's block categories;
- multi-select add/remove, selected-block panel, **Confirm Selection**, **Clear Selection**, **Cancel**;
- single-block mode for the state-property and placement-rule editors.

Selections are written back to the Meteor settings and therefore persist in profiles and the normal
Meteor config.

## Common settings

There are **115 settings** in nine groups: General (the default group), Placement, Mismatch
Correction, Breaking & Safety, Materials, Storage & Restocking, Shulker Handling, Travel, and
Keybinds. Use `.autob search <text>` or Meteor's settings search. Set GUI visibility with
`.autob level basic|advanced|expert` or the `settings-level` setting.

| Setting | Default | Purpose |
|---|---|---|
| `mode` | `FULL_SCHEMATIC` | Full schematic, single layer, layer range, or Litematica selected sub-region |
| `actions-per-tick` | `2` | Placement/break starts per client tick; PlacementManager's packet quota still applies |
| `placement-method` | `AUTO` | `AUTO` uses the adapted airplace PlacementManager; `VANILLA` uses Meteor's normal interaction |
| `use-airplace` | `true` | Allow the airplace path |
| `state-aware-placement` | `true` | Try placement sides to reproduce non-default states |
| `dry-run` | `false` | Scan and report without placing or breaking |
| `speed-preset` | `NORMAL` | Coherent starting values for `SAFE`, `NORMAL`, `FAST`, `TWO_B_TWO_SAFE`, or `CUSTOM`; individual settings remain authoritative |
| `verify-delay-ticks` | `5` | Ticks before checking a placement; checks run concurrently instead of serialising printing |
| `verification-timeout-ticks` | `60` | How long a sent placement may remain missing before it counts as a failed attempt; absorbs server lag without duplicate packets |
| `retry-delay-ticks` | `3` | Ticks between placement/state retries for the same position |
| `max-pending-verifications` | `16` | Maximum placements awaiting verification; bounds memory and recovery work |
| `max-interactions-per-second` | `30` | Hard ceiling for block interactions across printer, airplace, and vanilla paths; values above 30 are clamped |
| `safety-margin` | `4` | Held back from the maximum; default effective rate is 26/s |
| `rate-window-ms` | `1000` | Rolling window for the configured rate; the 30/s hard ceiling always uses 1000 ms |
| `burst-size` | `3` | Maximum interactions in any 100 ms burst |
| `per-position-cooldown-ms` | `40` | Minimum time before the same position may be interacted with again |
| `remove-extra-blocks` | `false` | Remove non-schematic blocks **inside the build box only** |
| `default-type-action` | `REPLACE` | Wrong block type: replace, ignore, or report |
| `default-state-action` | `IGNORE` | Property mismatch: ignore by default |
| `protect-containers` | `true` | Never break containers |
| `restock` | `true` | Withdraw missing materials from enabled storage waypoints |
| `restock-threshold` | `64` | Proactive layer-boundary restock when loose stock is below this amount |
| `emergency-threshold` | `8` | Immediate restock when a needed material falls to this amount |
| `unload-shulkers` | `true` | Place carried shulkers above the player, empty and recover them |
| `travel-mode` | `AUTO` | Elytra for trips at least `elytra-min-distance` when supported; walking for short trips |
| `elytra-min-distance` | `100` | Minimum trip length for AUTO to choose elytra |
| `pause-on-death` | `true` | Save and pause on death |
| `auto-resume-saved` | `true` | Resume an incomplete saved job after enabling/reconnecting/restarting |

### State-property modes

`block-property-rules` and the visual state-property editor use three modes:

- `IGNORE` — never compare this property.
- `REPORT` — report the mismatch in chat without changing the world.
- `CORRECT` — force correction even when the global state action is `IGNORE`.

The legacy `REQUIRED` spelling is still parsed as `CORRECT`.

## Commands

Meteor's command prefix is `.` by default. The command is `autobuilder`, with alias `autob`.

| Command | Action |
|---|---|
| `.autob start` | Start a job with the selected Litematica placement |
| `.autob pause` / `.autob resume` / `.autob stop` | Pause, resume, or stop safely; stop saves progress |
| `.autob reset` | Discard the current schematic's saved progress (stop preserves it) |
| `.autob status` | Show state, progress, layer, schematic, materials, `Printing:` counters, TPS/detail, pause/error |
| `.autob scan` | Print the last scan's totals, results, and problems |
| `.autob materials` | Recalculate materials and print the shortage report |
| `.autob restock` | Start a restock now (only while building and not paused) |
| `.autob baritone` | Print Baritone capability diagnostics (mod, API, elytra, terms, dimension) |
| `.autob level basic\|advanced\|expert` | Change settings visibility |
| `.autob search <text>` | Search setting names, titles, and descriptions |
| `.autob set <setting> <value>` | Set a setting by name |
| `.autob stash add <x> <y> <z> [dimension]` | Add a storage waypoint; the current dimension is used when omitted |
| `.autob stash list` | List entries with priority, exact/general mode, and last status |
| `.autob stash remove <index>` / `.autob stash clear` | Remove one entry or all entries |
| `.autob stash goto <index>` | Travel to an entry with Baritone |
| `.autob stash toggle <index>` | Enable or disable an entry |
| `.autob stash rename <index> <name>` | Rename an entry |
| `.autob protect here` / `.autob protect <x> <y> <z>` | Add a position that must never be broken |
| `.autob protect list` / `.autob protect clear` | Manage protected positions |
| `.autob rule protect\|ignore\|replace\|state <block>` | Add block correction/protection rules |
| `.autob rule list` / `.autob rule clear` | Manage block rules |
| `.autob profile list` | List profiles |
| `.autob profile save <name>` | Create/overwrite a profile |
| `.autob profile load <name>` | Load a profile |
| `.autob profile delete <name>` | Delete a profile |
| `.autob profile duplicate <from> <to>` | Duplicate a profile |
| `.autob profile rename <from> <to>` | Rename a profile |
| `.autob profile export <name> <path>` | Export a profile as NBT |
| `.autob profile import <path>` | Import a profile (name from file) |
| `.autob profile import-as <path> <name>` | Import a profile under an explicit name |
| `.autob profile reset` | Reset all Auto Builder settings to defaults |

Profile names are 1–48 characters of letters, digits, spaces, `-`, `_`, or `.`; spaces become
underscores. Profiles live in `meteor-client/seven-builder/profiles/*.nbt`. Relative export/import
paths resolve against the `meteor-client` folder. The visual **Profiles...** screen can create,
load, duplicate, rename, delete, export, import, and reset profiles as well.

## GUI tools

Open the module in Meteor to reach its dashboard:

- **Start / Pause / Resume / Stop / Restock Now**;
- **Storage Waypoints...** — the storage manager described above;
- **Profiles...** — profile create/load/duplicate/rename/delete/export/import/reset;
- **State Property Rules...** — choose a block, see its real state properties, set
  DEFAULT/IGNORE/REPORT/CORRECT;
- **Placement Rules...** — choose blocks and a placement method, or set the `*` fallback;
- **Visual block lists** — one picker per block-list setting.

## Keybinds

The Keybinds group provides `start-key`, `pause-key`, `resume-key`, `stop-key`, `reload-key`, and
`materials-key`. When `start-on-activate` is on, the module's own keybind also starts the selected
placement. Keybinds are unbound by default.

## HUD

Enable the **7 Loves Ella Langley Auto Builder** HUD element from Meteor's HUD editor (group
**7 Loves Ella Langley Auto Builder**). It shows state, progress, current layer,
completed/pending/failed counts, material shortages, and the last error. It hides itself while the
module is inactive and no job is running.

## Travel

Travel uses Baritone through reflection, so the addon loads without Baritone.

- Walking uses `ICustomGoalProcess` with a `GoalNear` target. Arrival is measured to the block corner;
  the development client arrived 2.49 blocks from the corner with a 3.0 tolerance.
- Elytra uses `IBaritone.getElytraProcess().pathTo(BlockPos)` from a Baritone build with
  Overworld/End elytra support. Official Baritone **1.11.3** is the tested build.
- `AUTO` chooses elytra when the trip is at least `elytra-min-distance`; short trips walk.
- A long AUTO trip never silently falls back to walking. If elytra is unavailable, the trip fails
  with a precise reason.
- `elytraAutoJump` is enabled for the flight and restored afterwards.
- The legacy `baritone-meteor` fork is detected as Nether-only and reported by `.autob baritone`.
- Trips have timeouts, retries, stall detection, cancellation, and arrival distance.
- After a restock, the builder travels back to the exact build-site anchor, re-inspects the world,
  and resumes pending positions.

Sustained elytra flight **is** demonstrated with official Baritone 1.11.3. In the recorded
01:12–01:33 sequence the builder made 16 takeoffs, 16 glides, 16 Baritone path requests, and 16/16
landing-phase entries (`Above the landing spot, landing...` + `Landed`), consuming 3–6 fireworks per
round trip. Example: takeoff at `-26,-50,-845` with 242 fireworks, glide, Baritone path to
`504,-59,-798`, landing, and a return flight to `-21,-57,-847`. The flight reserves 192 fireworks,
checks elytra/equipment/clearance before jumping, boosts with fireworks, detects stalls, and never
silently walks a long trip. Baritone auto-jump can still fail on a bad takeoff spot; the addon then
reports the failure or walks to a clear spot instead of claiming flight. Cross-dimension travel is
not attempted; storage entries in another dimension are skipped.

## Safety and recovery

- The scanner never treats unavailable Litematica data as air. A position is only counted as read
  after its expected state is returned; unavailable positions are retried for up to 3 passes and
  never finalized as success.
- A scan that cannot read every position is refused. A non-empty schematic whose readable positions
  are all air is refused with an explicit mismatch error instead of a false "complete".
- Every placement is verified by re-reading the world after a configurable delay; failed states are
  retried, fallback methods are tried, then the position is reported failed.
- The shared 30/s interaction limiter and the existing 9-per-300 ms PlacementManager limiter both
  apply; neither can be exceeded by the other.
- Break attempts, placement attempts, state attempts, unavailable-material rechecks, restock runs,
  shulker retries, and travel retries are all bounded. There are no unbounded retry loops.
- Containers and block entities are protected by default. **A non-empty shulker box is never
  broken**, even if general container protection is disabled.
- Extra-block removal is off by default and is restricted to the selected build box. Blocks outside
  the box are never touched. `extra-block-ignore` protects specific block types even when removal is
  enabled.
- Death, low health/air, nearby players (optional), open screens, and module disable cause safe
  pauses. Restocking and shulker handling have their own death guards.
- Disconnecting saves progress and suspends the job. Reconnecting can resume after Litematica's
  schematic world is ready.
- A shulker failure or abort may leave a placed box in the world; the reported coordinates let you
  recover it manually. The builder never breaks a box it cannot verify as empty.
- State correction is best-effort: placement context cannot reproduce every possible block state.
  Unsupported states are reported/failed rather than silently marked complete.

## Building from source

Requirements: JDK 21 and network access for Gradle dependencies.

```powershell
$env:JAVA_HOME="C:\Program Files\Amazon Corretto\jdk21.0.12_9"
.\gradlew.bat clean test build --no-daemon --console=plain
```

```bash
JAVA_HOME=/path/to/jdk-21 ./gradlew clean test build --no-daemon --console=plain
```

The jar is written to `build/libs/7-loves-ella-langley-auto-builder-1.0.2+1.21.1.jar`. The build uses
Fabric Loom 1.14.10, Gradle 9.2.0, Yarn `1.21.1+build.3`, and the exact Litematica/MaLiLib 1.21.1
jars in `libs/`.

## Documentation

- [Feature list](docs/FEATURES.md)
- [Troubleshooting](docs/TROUBLESHOOTING.md)
- [Testing report and manual checklist](docs/TESTING.md)
- [Manual interventions during acceptance](docs/INTERVENTIONS.md)
- [Provenance, license, and attribution](docs/ATTRIBUTION.md)
- [Requirement-by-requirement verification](docs/VERIFICATION.md)

## Known limitations

These are deliberate, documented limits, not hidden omissions:

1. **The acceptance run used a development world with cheats.** The addon itself never teleports,
   but the recorded repair phase used position-assist teleports (all in `assist_tp.log`) and manual
   provisioning where the storage genuinely lacked consumables. On a normal survival server, travel
   is Baritone walking/elytra; interior routing inside a finished building can still require manual
   guidance.
2. **The 30/s ceiling was not saturated in game.** The shared limiter is enforced at the packet
   boundary and covered by tests; the highest observed peak was **26 interactions in a rolling
   second** (configured cap 27/s, hard ceiling 30/s). A sustained 30/s run was not performed.
3. **Elytra coverage is real but bounded.** Official Baritone 1.11.3 flew 16 takeoffs/glides with
   16/16 landing-phase entries and 3–6 fireworks per round trip. The legacy `baritone-meteor` fork
   supports walking and Nether elytra only; cross-dimension travel is not attempted; flights require
   fireworks (default reserve 192) and a clear takeoff spot.
4. **Restocking is complete when storage has the materials, but the development storage did not
   always.** One run ended `restock complete`; others ended with partial hauls and honest
   `stashes exhausted with items still missing` messages, and 39 consumables were manually
   provisioned (recorded). Container withdrawal uses whole-stack quick-move, so the final stack can
   overshoot a partial target.
5. **Pause/resume/restart is demonstrated, but navigation is the fragile part.** The full build
   survived multiple stop/start cycles, a client restart, automatic scan requeue, and a layer
   rewind; final scans still showed 0 pending. Interior pathing sometimes needed manual/teleport
   assistance, and a restock trip that could not reach a chest is reported rather than hidden.
6. **State reproduction is best-effort.** Side/rotation context and verification handle common
   orientations; unusual states may be reported as failed. Context-derived states (farmland
   moisture, covered grass→dirt, berry growth, connections, stair shape, gate `in_wall`, rail/vine/
   leaf distance) are accepted as equivalent.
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

## License and credits

Original **SleepyAddon** by SleepyAU/SleepyFemboy, released under **CC0-1.0**. This derivative
preserves the original license and attribution. See [docs/ATTRIBUTION.md](docs/ATTRIBUTION.md) and
[LICENSE](LICENSE).

SilentMine was based on/adapted from Gonbleware in the upstream project; it is not bundled in this
standalone addon.
