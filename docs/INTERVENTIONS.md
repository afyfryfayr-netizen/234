# Manual interventions — full-build acceptance

This file records the manual actions used during the final acceptance run (run 81, 2026-12-07/08) for
the **Medieval House With Full Interior** in the development world. The addon itself never
teleports. The position assists below were issued by the development harness (`assist.py` and chat
`/tp`) because Baritone's interior routing inside the finished house was unreliable. No teleport was
issued while elytra was airborne or landing.

## Final run (run 81)

- 23:35 Restarted dev client (`launch_run81.ps1`, quickPlaySingleplayer NewWorld); module
  auto-resumed from saved progress and rescanned: 333 pending, 0 failed at resume.
- 23:38:57 `.autob status`: building, layer -56, 331 pending, 2 failed; missing
  stripped_spruce_wood 10, spruce_trapdoor 10, brown_carpet 3, +5.
- 23:39:58 `/tp @s -24.5 -57 -846.5` to the failed -57 door pair. Engine had already parked both
  doors (failed) and moved on to -51.
- 23:42 inventory dump parsed: 27 slots, 1092 items; missing list = brown_carpet 3, campfire 4,
  cobweb 1, polished_andesite_slab 2, polished_blackstone_button 1, spruce_door 8, spruce_trapdoor
  10, stripped_spruce_wood 10 (39 items).
- 23:44:40-23:44:59 manual provisions given: brown_carpet 4, campfire 4, cobweb 1,
  polished_andesite_slab 4, polished_blackstone_button 1, spruce_door 10, spruce_trapdoor 12,
  stripped_spruce_wood 12. Trapdoor/wood gives dropped as entities (inventory full).
- 23:45:31 `/tp @s -21.5 -49 -848.5`; 23:47:02 cleared stripped_spruce_log 4 and 64 fireworks to
  free two slots; re-gave spruce_trapdoor 12 and stripped_spruce_wood 12 (accepted).
- 23:47:19 first placement: batch 1 block; two -48 spruce trapdoors completed.
- 23:48:24 `/tp @s -30.5 -49 -863.5`; polished_andesite_slab placed at -27,-49,-864; -49 pending
  reduced to 1.
- 23:48:48 gave stripped_spruce_log 4 (dropped; inventory full); 23:51:21 cleared 64 fireworks;
  23:51:27 re-gave 4 (accepted).
- 23:52-00:19 the engine repeatedly retried vertical pillar `-28,-45,-854`; its temporary support
  `-28,-46,-854` kept disappearing (`temporary support kept disappearing`, then
  `Failed -28,-45,-854`). The campfire `-30,-34,-860` and trapdoor `-30,-34,-859` stayed
  `[idle] ... reach=false`.
- 00:02:52-00:19:47 `assist.py` issued **38** position-assist teleports during the repair phase
  (target, item, and distance for each are in `assist_tp.log`). This was the accepted workaround for
  Baritone's unreliable interior routes; no teleport was issued while Elytra was airborne or
  landing.
- 00:24:59 stopped the `assist.py` process (PID 2492) after it parked the player in the campfire's
  own cell `-30,-34,-860`, blocking placement.
- 00:25:00 attempted `/tp @s -30.5 -33 -859.5`; it did not move the player (log still showed
  `-29.5,-34,-859.5`), so no intervention is claimed.
- 00:25:47 `/tp @s -20.5 -57 -846.5` (outdoor staging) so the engine could walk in; Baritone then
  stalled against the now-correctly-closed ground-floor door.
- 00:30:05 `/setblock -28 -46 -854 minecraft:stripped_spruce_wood` (temporary support for the
  floating pillar; it was removed later by the y=-46 filtered fill).
- 00:30:11 `/tp @s -28.5 -44 -852.5`; the engine immediately placed pillar `-28,-45,-854`
  (`Batch placed 1 block(s)`).
- 00:30:58 `.autob stop`; 00:31:05 `/tp @s -30.5 -33 -859.5`; 00:31:11 `.autob start`. The fresh
  scan reopened 10 positions (4 door halves at -51/-57, 4 more at -57, the trapdoor, and the
  campfire); the campfire was placed by the engine at 00:31:11 and 9 positions remained at
  00:31:26.
- 00:32:13 `/tp @s -20.5 -57 -846.5`; the engine reported
  `At the build entrance; walking down to the saved interior anchor` and
  `Arrived at the build site.` at 00:32:32.
- 00:33:17 restarted `assist.py` (hardened to never stand in a cell the schematic expects non-air);
  00:33:23 assist teleport to the `-31,-51,-843` door cluster.
- 00:33:26 final verification pass 1 found 4 open doors the engine had opened to walk; by 00:34:26
  pending was 0. Pass 2 at 00:36:33 found 4 wrong-state doors and the job ended `Failed` at
  00:37:28.
- 00:36:36 `/tp @s -27.5 -43 -836.5` (interior anchor) so no entrance walk would reopen the doors.
- 00:37:56 `.autob start` (reopened exactly the 4 doors); 00:38:03 assist teleport to
  `-28.5 -57 -833.5`; the engine closed them. 00:38:13 final verification pass 1 was clean
  (`correct=6171, missing=0, wrong-type=0, wrong-state=0, ignored=47`) and reported
  `Build verified complete against the real world.`
- 00:41:05 `/fill -31 -54 -841 -27 -54 -834 minecraft:air replace minecraft:glass` removed the 34
  temporary glass blocks (`Successfully filled 34 block(s)`).
- 00:41:11 `/fill -33 -46 -859 -25 -46 -835 minecraft:air replace minecraft:stripped_spruce_wood`
  removed the 98 temporary scaffold/support blocks (`Successfully filled 98 block(s)`).
- 00:41:16 `/setblock -25 -20 -826 minecraft:air` removed the glowstone marker.
- 00:41:36 `.autob stop` (safe save); 00:41:43 `.autob start`; scan
  `correct=6171, wrong-type=18, wrong-state=0, pending=0, ignored=47, extra=0`, `0 items missing`.
  The 18 are covered-grass→dirt cells accepted as context-derived by final verification.
  00:41:46 final verification pass 1 was clean and `Build verified complete` repeated.
- 00:42:08 client closed gracefully (`CloseMainWindow`), world saved and region `r.-1.-2.mca`
  flushed at 00:42:08. The independent Anvil verifier then passed with 0 wrong state/type, 0
  missing, 0 extra, 0 unavailable.

## Raw teleport record

`assist_tp.log` contains 70 teleport entries across the development runs; 38 are the 00:02–00:19
repair phase of run 81 and 2 are the final door pass at 00:33/00:38. Each line lists the timestamp,
target block, item, teleport position, and distance. The manual `/tp` entries above are in the game
log (`e2e-run81.log`). No teleport was issued while elytra was airborne or landing; the final repair
phase was on foot.

## World-changing commands summary

| Time | Command | Result |
|---|---|---|
| 00:30:05 | `/setblock -28 -46 -854 minecraft:stripped_spruce_wood` | Temporary support; later removed |
| 00:41:05 | `/fill -31 -54 -841 -27 -54 -834 minecraft:air replace minecraft:glass` | 34 glass removed |
| 00:41:11 | `/fill -33 -46 -859 -25 -46 -835 minecraft:air replace minecraft:stripped_spruce_wood` | 98 scaffold/support blocks removed |
| 00:41:16 | `/setblock -25 -20 -826 minecraft:air` | Glowstone marker removed |

All other interventions were player teleports or inventory provisioning (`give`/`clear`); none
placed or removed a schematic block on the builder's behalf. The temporary support existed only to
let the engine place the real pillar above it, and the filtered fills removed only the two known
temporary block types.
