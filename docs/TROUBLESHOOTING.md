# Troubleshooting — 7 Loves Ella Langley Auto Builder

This guide assumes Minecraft 1.21.1, Fabric Loader 0.16.14+, Java 21, Meteor Client 0.5.8,
Litematica 0.19.61, MaLiLib 0.21.10, and a 1.21.1 Baritone build. Check `logs/latest.log` first. The
addon logs under the `seven-builder` mod id and the `sleepy.autobuilder` logger.

## The addon does not appear

**Symptoms:** no `7 Loves Ella Langley Auto Builder` category, no module, no `.autob` command.

1. Confirm the jar is `7-loves-ella-langley-auto-builder-1.0.2+1.21.1.jar` and is in the correct
   `mods` folder.
2. Confirm Fabric Loader 0.16.14+, Java 21, Meteor 0.5.8, and Minecraft 1.21.1.
3. Search `logs/latest.log` for `seven-builder`, `SevenBuilderAddon`, `Mixin`, `NoClassDefFoundError`,
   or `entrypoint`.
4. Confirm no other mod uses the `seven-builder` id or the `sevenbuilder.mixins.json` config.
5. The original `sleepy-addon` may stay installed; if it is present, its own category and modules are
   separate. Do not install two copies of this addon.

## Startup crash mentioning a mixin

- The addon has one mixin, `sevenbuilder.mixins.json`, targeting `ClientConnection.sendInternal`.
- If the mixin fails to apply, the Minecraft version is wrong or another mod transformed the same
  method incompatibly. Check the mixin report in `logs/latest.log`.
- Remove the addon to confirm it is the cause, then report the full stack trace and mod list.

## `start` fails immediately

The engine refuses to start for a clear reason. Check the chat message and `.autob status`.

| Message / symptom | Meaning / fix |
|---|---|
| `No Litematica placement selected` | Select a placement in Litematica's placement list. |
| `Litematica is not installed` | Install Litematica 0.19.61 and MaLiLib 0.21.10 for 1.21.1. |
| `schematic world is not loaded` | Wait for Litematica to finish loading the schematic, then retry. |
| `selected region is empty` | `SELECTED_REGION` needs a Litematica sub-region selection. |
| `scan volume ... exceeds max-scan-volume` | Switch to a layer or region mode, or raise the limit deliberately. |
| `another job is already running` | Stop the current job before starting a different one. |

## The module is enabled but nothing is built

1. Check `start-on-activate`. If it is off, press the start key or run `.autob start`.
2. Check `.autob status` for a pause reason (screen, death, low health/air, nearby players,
   travel failure).
3. Confirm the target positions are not already correct, ignored, protected, or failed.
4. Confirm materials are available. `.autob materials` prints the shortage report.
5. Confirm you are within placement range or enable `auto-travel-to-targets` and install Baritone.
6. If the job is waiting for materials, restock or add the missing items, then resume.

## Materials are low and restocking does not start

| Message | Fix |
|---|---|
| `no enabled storage waypoint is in ...` | Create/enable a waypoint in the current dimension (Storage Waypoints GUI or `.autob stash add`). |
| `no storage waypoints configured` | Add at least one entry. |
| `restocking is disabled` | Enable `restock`. |
| `max restock attempts reached` | The job hit `max-restock-attempts`; resume with more materials or start a new job. |
| `no carried shulker covers a missing material` | The wanted item is not in any carried shulker; use a storage waypoint. |

The restock service only runs while the build is active and not paused. Start the job first.

## A storage waypoint cannot be opened

- **Exact mode** requires the configured block to still be a supported container at those
  coordinates. The GUI refuses to save an exact entry when the block is not a container in the
  current dimension.
- **General mode** searches within `stash-radius` (default 8). Increase it if the container is
  farther away, or switch to exact mode.
- Ender chests are intentionally not supported as storage containers.
- The container must be reachable within interaction range after travel. If the arrival point is
  obstructed, Baritone may report arrival while the container is still out of reach; move the
  waypoint to a clear standing position.
- Check the entry's status line in the GUI: `could not open`, `travel failed`, or
  `wrong dimension`.

## A storage entry is in the wrong dimension

Storage entries always store a dimension. Entries whose dimension does not match the current world
are skipped and their status is updated. Cross-dimension travel is not attempted. Create a separate
entry in each dimension you use.

## Baritone travel does not start

Run `.autob baritone` and read the report.

| Report | Meaning / fix |
|---|---|
| `Baritone: not installed` | Install a 1.21.1 Baritone build. |
| `Elytra API: missing` | This Baritone has no elytra process. Walking can still work. |
| `Overworld/End capable: no` | This is the legacy Nether-only `baritone-meteor` fork. Overworld/End elytra is refused. Install official Baritone 1.21.1. |
| `Elytra loaded: no` | Baritone's native pathfinder is unavailable. Check the Baritone log and platform/native support. |
| `terms accepted: no` | Accept Baritone's elytra terms, or enable `accept-baritone-elytra-terms`. |
| `Elytra equipped: no` | Wear an elytra in the chest slot. |
| `fireworks: 0` | Carry firework rockets. |

A long `AUTO` trip never silently walks when elytra is unavailable; it fails with the reason above.
Use `travel-mode WALK` if you intentionally want to walk.

## Travel gets stuck or times out

- `travel-timeout-ticks` (default 1200) and `travel-retries` (default 2) bound each trip.
- Stall detection reports when the player stops making progress.
- Increase the timeout for very long trips, or move the storage waypoint closer.
- Check that the destination is reachable: unloaded chunks, walls, or a closed dimension can prevent
  Baritone from pathing.
- Pause/stop cancels travel and restores Baritone's `elytraAutoJump` setting.

## Placement is rejected or keeps failing

- The adapted PlacementManager rejects out-of-range positions, colliding entities, protected blocks,
  and positions where the block cannot be placed.
- `max-place-attempts` and `max-state-attempts` are finite. A position that exhausts them is reported
  failed and is not silently marked complete.
- `state-aware-placement` cannot reproduce every state. Try `VANILLA` for that block in the
  Placement Rules screen, or place it manually.
- Check `use-airplace`: some servers reject airplace interactions. Disable it if placements are
  rejected.
- The 9-packets-per-300 ms limiter is intentional. Raising `actions-per-tick` does not bypass it.

## Wrong blocks are not corrected

- `default-state-action` is `IGNORE` by default. Wrong states are reported only if a rule says
  `REPORT` or `CORRECT`.
- Wrong types use `default-type-action` (`REPLACE` by default). Check `ignore-type-blocks`,
  `always-replace-blocks`, and scope rules.
- Extra blocks are not removed unless `remove-extra-blocks` is enabled. `extra-block-ignore` can
  suppress removal for specific types.
- Protected blocks, protected positions, containers, and block entities are never broken.
- A non-empty shulker is never broken, regardless of settings.

## A shulker was left in the world

The addon never breaks a shulker it cannot verify as empty. On failure or abort it reports the
coordinates and leaves the box placed. Recover it manually. Check the log/chat for the coordinates
and the phase that failed (place, open, empty, close, break, pickup).

## Progress did not resume

- Progress is stored in `meteor-client/seven-builder/progress.json`.
- A corrupt file is moved aside and reported; the job then starts fresh.
- Resume requires the same session: schematic name, origin, dimension, region, mode, layer axis,
  rotation, and mirror. Changing the placement or mode starts a new session.
- `resume-progress` must be enabled. `auto-resume-saved` controls automatic resume after enabling,
  reconnecting, or restarting.
- Litematica must finish loading before resume; the addon waits up to 30 seconds, then stops with a
  message.

## Profiles

- Profile directory: `meteor-client/seven-builder/profiles`.
- Profiles are NBT files and are isolated from Meteor's global profiles.
- Invalid names are rejected. Names are 1–48 characters of letters, digits, spaces, `-`, `_`, or `.`;
  spaces become underscores.
- Import/export paths may be absolute or relative to `meteor-client`.

## The block picker is empty or a block is missing

- The picker lists the real block registry, excluding air. Use the search box (Enter or **Search**)
  and the category dropdown.
- Some blocks have no item form; they are shown with a barrier icon but can still be selected.
- Selections are saved through the normal Meteor settings, so they persist in profiles and the
  Meteor config.

## The HUD does not show

- Enable the **7 Loves Ella Langley Auto Builder** HUD element in Meteor's HUD editor, under the
  group with the same name.
- The element hides itself while the module is inactive and no job is running.

## Reporting a problem

Include:

1. Minecraft, Fabric Loader, Java, Meteor, Litematica/MaLiLib, and Baritone versions.
2. The full `logs/latest.log` (or the relevant stack trace).
3. `.autob status` and `.autob baritone` output.
4. The storage entry status and coordinates, if the problem is restocking.
5. Whether the original `sleepy-addon` is also installed.
