# Attribution, Provenance, and License

## Original project

**SleepyAddon** by **SleepyAU / SleepyFemboy**.

- Repository: <https://github.com/SleepyAU/CleaningMeteorAddon>
- Release: tag **`6`**, release name **"MOSSSS"**
- Release URL: <https://github.com/SleepyAU/CleaningMeteorAddon/releases/tag/6>
- Tag commit: `d84a78381f8e9223e718fd93860042a00e5aad5e`
- Release date recorded during verification: 2026-08-05
- License: **CC0 1.0 Universal** (public domain dedication)

The upstream project is a Meteor Client cleaning/utility addon. This derivative uses only the
Printer/PlacementManager and airplace placement internals from it. It does **not** bundle or register
Printer, Airplace, SilentMine, Moss tools, or any other upstream module.

## Exact 1.21.1 basis

The release tag's **source tree** targets Minecraft 1.21.5, so it cannot be used directly to produce
the release's 1.21.1 artifact. The 1.21.1 asset was built from the matching `origin/1.21.1` branch:

| Item | Value |
|---|---|
| 1.21.1 asset | `sleepy-addon-0.0.1+1.21.1.jar` |
| Asset SHA-256 | `FE80AA2CADEDCFA98799D71EDAEEFDAD5A32090736EB7F03E7FC48F211D41464` |
| Matching source branch | `origin/1.21.1` |
| Matching source commit | `1734d53a479ab5ef08dfbfb534407e0d2852aac6` |
| Commit relationship | Created four seconds before tag commit `d84a7838…` |
| Source commit message | `Updated SilentMine for updated GrimAnticheat logic on 2b2t,` |

**Verification performed:**

1. Fetched the tag, the `1.21.1` branch, and the official release asset.
2. Rebuilt the pristine `1734d53a…` source with the 1.21.1 toolchain.
3. Compared every class in the rebuilt jar with the official 1.21.1 asset.
4. All **65 classes matched byte-for-byte**, except line endings in `LICENSE_sleepy-addon` and
   `sleepy.mixins.json`.
5. The asset hash above was recomputed and matched the release artifact.

This establishes that the placement foundation is the exact source that produced the official
1.21.1 asset, not newer upstream code and not the 1.21.5 tag source.

### Preserved trees

The repository keeps the originals side by side for auditability:

| Directory | Contents |
|---|---|
| `upstream-original/` | Tag `6` source tree (1.21.5 target), commit `d84a78381f8e9223e718fd93860042a00e5aad5e` |
| `upstream-1.21.1-pristine/` | Pristine 1.21.1 source, commit `1734d53a479ab5ef08dfbfb534407e0d2852aac6` (plus its build output/log) |
| `release-6/` | Official 1.21.1 release asset used for the hash/class comparison |
| `SleepyAutoBuilder/` | Active standalone derivative project |
| `dist/` | Final built derivative jar |

These originals are kept separate so the derivative can always be compared against the exact
upstream baseline.

## What this project changed

**7 Loves Ella Langley Auto Builder** is a substantial standalone derivative, not a rebrand of the
upstream 1.21.1 build:

- Renamed the displayed name everywhere to **7 Loves Ella Langley Auto Builder**.
- Renamed the mod id to `seven-builder`, the entry point to `sleepy.autobuilder.SevenBuilderAddon`,
  the mixin config to `sevenbuilder.mixins.json`, and the access widener to
  `sevenbuilder.accesswidener`.
- Removed the upstream feature/event/util packages, extra HUDs, commands, the old `SleepyAddon`
  entry point, and the upstream `MixinClientPlayerEntity`.
- Kept only the adapted Printer/PlacementManager and airplace placement internals.
- Implemented its own schematic processing, build modes, material planner, inventory management,
  correction rules, restocking, progress tracking, and travel controller.
- Added the persistent storage waypoint system and graphical manager.
- Added the registry-driven visual block picker and used it for every block list and rule editor.
- Added the state-property editor with `IGNORE` / `REPORT` / `CORRECT` modes.
- Added the placement-rule editor and the profiles GUI.
- Added real container restocking with exact and general waypoints, status tracking, and shulker
  content inspection.
- Added Overworld/End elytra support through the official Baritone API, with legacy Nether-only
  detection.
- Updated build metadata to Minecraft 1.21.1, Java 21, Meteor 0.5.8, Yarn `1.21.1+build.3`,
  Fabric Loader 0.16.14, Litematica 0.19.61, and MaLiLib 0.21.10.
- Added JUnit 5 tests for the pure core (106 tests in 16 suites) and Gradle test/build configuration.
- Added the shared 30/s interaction limiter, speed presets, compatible-placement batching, scan
  diagnostics/all-air rejection, official Baritone 1.11.3 integration, and the 1.0.2 fixes.
- Added this documentation, including a requirement-by-requirement verification report.

The upstream PlacementManager packet quota and airplace behavior are reused rather than
reimplemented. All other behavior described in [FEATURES.md](FEATURES.md) belongs to this addon.

## License

The original project is released under **CC0 1.0 Universal**. The active project retains that
license:

- `LICENSE` contains the CC0 1.0 legal code inherited from upstream.
- The built jar includes `LICENSE_7-loves-ella-langley-auto-builder`.
- `fabric.mod.json` declares `"license": "CC0-1.0"`.

To the extent possible under law, the original authors and the contributors to this derivative waive
all copyright and related or neighboring rights to the work. The software is provided **as-is**,
without warranty of any kind. See `LICENSE` for the full text.

CC0 permits modification and redistribution without attribution, but attribution is retained here
voluntarily and because the user explicitly required preservation of the original license and
attribution.

## Credits

- **SleepyAU / SleepyFemboy** — original SleepyAddon, Printer, Airplace, PlacementManager, and the
  1.21.1 baseline.
- **Meteor Development** — Meteor Client, its module/settings/event APIs, `BlockUtils`, `InvUtils`,
  `Rotations`, HUD, commands, and profiles infrastructure.
- **Litematica / MaLiLib authors (masa and contributors)** — schematic placement and schematic-world
  APIs, accessed reflectively.
- **Baritone authors** — optional walking/elytra pathing, accessed reflectively.
- **Gonbleware** — SilentMine was based on/adapted from
  <https://github.com/Shays-Forks/meteor-client-gonbleware-fork> in the upstream project. SilentMine
  is not bundled in this standalone addon.
- **JUnit / Gradle / Fabric Loom** — build and test tooling.

## Dependency licensing notes

This project does not bundle Meteor, Litematica, MaLiLib, Baritone, or Minecraft classes in its jar.
Dependencies are provided by the user's modpack/installation and remain under their respective
licenses. The Litematica/MaLiLib jars in `libs/` are used only as compile-time references.

## Reporting attribution issues

If you believe this derivative misattributes or improperly uses upstream work, contact the project
maintainer with the specific file/commit and it will be corrected. The preserved upstream trees and
the verification report exist so provenance can be checked without relying on this summary.
