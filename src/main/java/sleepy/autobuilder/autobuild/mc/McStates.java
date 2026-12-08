package sleepy.autobuilder.autobuild.mc;

import net.minecraft.block.BedBlock;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.ChorusPlantBlock;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.FenceBlock;
import net.minecraft.block.FenceGateBlock;
import net.minecraft.block.FarmlandBlock;
import net.minecraft.block.MultifaceGrowthBlock;
import net.minecraft.block.PaneBlock;
import net.minecraft.block.RailBlock;
import net.minecraft.block.SlabBlock;
import net.minecraft.block.ShulkerBoxBlock;
import net.minecraft.block.StairsBlock;
import net.minecraft.block.SweetBerryBushBlock;
import net.minecraft.block.TrapdoorBlock;
import net.minecraft.block.TripwireBlock;
import net.minecraft.block.WallBlock;
import net.minecraft.block.enums.BedPart;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.block.enums.SlabType;
import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.state.property.Properties;
import net.minecraft.state.property.Property;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import sleepy.autobuilder.autobuild.core.BlockKey;
import sleepy.autobuilder.autobuild.core.StateSignature;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Conversions between Minecraft states/items and the pure core model.
 */
public final class McStates {
    private McStates() {
    }

    public static String itemId(Item item) {
        if (item == null || item == Items.AIR) return null;
        return Registries.ITEM.getId(item).toString();
    }

    public static String itemId(BlockState state) {
        if (state == null) return null;
        return itemId(state.getBlock().asItem());
    }

    public static String blockId(Block block) {
        if (block == null) return null;
        return Registries.BLOCK.getId(block).toString();
    }

    public static StateSignature signature(BlockState state) {
        if (state == null) return null;
        Map<String, String> properties = new LinkedHashMap<>();
        for (Map.Entry<Property<?>, Comparable<?>> entry : state.getEntries().entrySet()) {
            properties.put(entry.getKey().getName(), String.valueOf(entry.getValue()));
        }
        return new StateSignature(BlockKey.of(blockId(state.getBlock())), properties);
    }

    public static Block block(String id) {
        if (id == null) return null;
        try {
            Identifier identifier = id.contains(":") ? Identifier.of(id) : Identifier.of("minecraft", id);
            Block block = Registries.BLOCK.get(identifier);
            return block == Blocks.AIR ? null : block;
        } catch (RuntimeException e) {
            return null;
        }
    }

    public static Item item(String id) {
        if (id == null) return null;
        try {
            Identifier identifier = id.contains(":") ? Identifier.of(id) : Identifier.of("minecraft", id);
            Item item = Registries.ITEM.get(identifier);
            return item == Items.AIR ? null : item;
        } catch (RuntimeException e) {
            return null;
        }
    }

    public static BlockState defaultState(String id) {
        Block block = block(id);
        return block == null ? null : block.getDefaultState();
    }

    public static boolean isShulker(ItemStack stack) {
        return stack != null && !stack.isEmpty()
                && stack.getItem() instanceof BlockItem blockItem
                && blockItem.getBlock() instanceof ShulkerBoxBlock;
    }

    public static boolean isShulkerItem(Item item) {
        return item instanceof BlockItem blockItem && blockItem.getBlock() instanceof ShulkerBoxBlock;
    }

    public static boolean isAir(BlockState state) {
        return state == null || state.isAir();
    }

    public static boolean sameBlockType(BlockState expected, BlockState actual) {
        return expected != null && actual != null && expected.getBlock() == actual.getBlock();
    }

    // -----------------------------------------------------------------------------------------
    // Multi-block and special placements
    // -----------------------------------------------------------------------------------------

    /**
     * True for a schematic position that Minecraft creates as the second half of a multi-block
     * placement: the upper half of a door, the head of a bed or the upper half of a tall plant.
     * Those positions must never be placed directly with their own item.
     */
    public static boolean isDerivedHalf(BlockState expected) {
        if (expected == null) return false;
        if (expected.contains(Properties.DOUBLE_BLOCK_HALF)
                && expected.get(Properties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER) {
            return true;
        }
        return expected.contains(Properties.BED_PART)
                && expected.get(Properties.BED_PART) == BedPart.HEAD;
    }

    /** The base position that creates {@code pos} when placed. Returns {@code null} for normal blocks. */
    public static net.minecraft.util.math.BlockPos derivedBase(BlockState expected,
                                                               net.minecraft.util.math.BlockPos pos) {
        if (expected == null || pos == null) return null;
        if (expected.contains(Properties.DOUBLE_BLOCK_HALF)
                && expected.get(Properties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER) {
            return pos.down();
        }
        if (expected.contains(Properties.BED_PART)
                && expected.get(Properties.BED_PART) == BedPart.HEAD) {
            // The bed's facing points from the foot towards the head, so the foot is behind it.
            if (expected.contains(Properties.HORIZONTAL_FACING)) {
                return pos.offset(expected.get(Properties.HORIZONTAL_FACING).getOpposite());
            }
            return pos.north();
        }
        return null;
    }

    /** True when the schematic block is a potted plant (a flower pot with a plant in it). */
    public static boolean isPotted(BlockState expected) {
        return expected != null && blockId(expected.getBlock()) != null
                && blockId(expected.getBlock()).startsWith("minecraft:potted_");
    }

    /**
     * Item id required to create a potted plant: the flower pot, not the plant block (which has no
     * item form). The plant item is tracked separately by {@link #pottedPlantItem(BlockState)}.
     */
    public static String pottedPlacementItemId(BlockState expected) {
        return isPotted(expected) ? "minecraft:flower_pot" : null;
    }

    /** Item id of the plant that must be used on the placed flower pot. */
    public static String pottedPlantItem(BlockState expected) {
        if (!isPotted(expected)) return null;
        String block = blockId(expected.getBlock());
        String base = block.substring("minecraft:potted_".length());
        return switch (base) {
            case "azalea_bush" -> "minecraft:azalea";
            case "flowering_azalea_bush" -> "minecraft:flowering_azalea";
            case "dead_bush" -> "minecraft:dead_bush";
            default -> "minecraft:" + base;
        };
    }

    /**
     * Blocks whose schematic state cannot be recreated by placing an item in one step. The wheat
     * crop grows through eight age stages and has no block item (its item form is wheat seeds,
     * which would only create age 0). Treating it as a normal placement would make the builder
     * request seeds it can never turn into the saved state. It is ignored and reported instead of
     * being silently counted as complete.
     */
    private static final Set<String> IGNORED_EXPECTED_BLOCKS = Set.of("minecraft:wheat");

    public static boolean isIgnoredExpected(BlockState expected) {
        return expected != null && IGNORED_EXPECTED_BLOCKS.contains(blockId(expected.getBlock()));
    }

    /** State that should actually be placed in the world for a schematic state. */
    public static BlockState placementState(BlockState expected) {
        if (isPotted(expected)) return Blocks.FLOWER_POT.getDefaultState();
        return expected;
    }

    /** Item id consumed when the given schematic position is placed. */
    public static String placementItemId(BlockState expected) {
        if (expected == null || isDerivedHalf(expected) || isIgnoredExpected(expected)) return null;
        if (isPotted(expected)) return pottedPlacementItemId(expected);
        return itemId(expected);
    }

    /**
     * Every item actually consumed by one schematic position. Door upper halves and bed heads are
     * created by their base half and must not add a second item; a potted plant consumes a flower
     * pot plus the plant item. This is the single source of truth for material planning.
     */
    public static Map<String, Integer> placementItems(BlockState expected) {
        if (expected == null || expected.isAir() || isDerivedHalf(expected)
                || isIgnoredExpected(expected)) return Map.of();
        if (isPotted(expected)) {
            Map<String, Integer> items = new LinkedHashMap<>();
            items.put(pottedPlacementItemId(expected), 1);
            String plant = pottedPlantItem(expected);
            if (plant != null) items.merge(plant, 1, Integer::sum);
            return items;
        }
        String id = itemId(expected);
        if (id == null) return Map.of();
        // A candle block with candles=2..4 consumes that many candle items: the first use places
        // one candle and every follow-up use adds another. A double slab consumes two slab items
        // (the first places the half, the second merges it), even though the schematic contains a
        // single double-slab position. Both counts must be part of material planning or the last
        // candle/slab positions run out of items even though every position was "counted".
        int count = 1;
        if (expected.contains(Properties.CANDLES)) {
            count = Math.max(1, expected.get(Properties.CANDLES));
        } else if (expected.contains(Properties.SLAB_TYPE)
                && expected.get(Properties.SLAB_TYPE) == SlabType.DOUBLE) {
            count = 2;
        }
        return Map.of(id, count);
    }

    /** Block used for the world.canPlace / replaceability checks of a schematic position. */
    public static Block placementBlock(BlockState expected) {
        BlockState placement = placementState(expected);
        return placement == null ? null : placement.getBlock();
    }

    // -----------------------------------------------------------------------------------------
    // State-reproduction helpers
    // -----------------------------------------------------------------------------------------

    /**
     * True when the only remaining difference is the {@code open} bit of a block that a player can
     * toggle by hand (wooden door, trapdoor or fence gate). These must be fixed by a right-click
     * instead of a break/re-place loop.
     */
    public static boolean isOpenOnlyMismatch(BlockState expected, BlockState actual) {
        if (expected == null || actual == null) return false;
        if (expected.getBlock() != actual.getBlock()) return false;
        if (!expected.contains(Properties.OPEN) || !actual.contains(Properties.OPEN)) return false;
        if (expected.get(Properties.OPEN).equals(actual.get(Properties.OPEN))) return false;
        if (!isHandOpenable(expected)) return false;
        for (Map.Entry<Property<?>, Comparable<?>> entry : expected.getEntries().entrySet()) {
            Property<?> property = entry.getKey();
            if (property == Properties.OPEN) continue;
            if (!entry.getValue().equals(actual.get(property))) return false;
        }
        return true;
    }

    public static boolean isHandOpenable(BlockState state) {
        if (state == null) return false;
        Block block = state.getBlock();
        if (block == Blocks.IRON_DOOR || block == Blocks.IRON_TRAPDOOR) return false;
        return block instanceof DoorBlock || block instanceof TrapdoorBlock
                || block instanceof FenceGateBlock;
    }

    /** True when an existing single slab must be merged into a double slab at the same position. */
    public static boolean isSlabMerge(BlockState expected, BlockState actual) {
        if (expected == null || actual == null) return false;
        if (expected.getBlock() != actual.getBlock()) return false;
        if (!(actual.getBlock() instanceof SlabBlock)) return false;
        if (!expected.contains(Properties.SLAB_TYPE) || !actual.contains(Properties.SLAB_TYPE)) {
            return false;
        }
        return expected.get(Properties.SLAB_TYPE) == SlabType.DOUBLE
                && actual.get(Properties.SLAB_TYPE) != SlabType.DOUBLE;
    }

    /**
     * The only remaining difference is caused by neighbours rather than by the placement itself.
     * Wall/fence/pane connections, stair shapes, fence-gate {@code in_wall}, rail shapes, vine
     * faces and tripwire connections are all recalculated by vanilla when a neighbour changes, so
     * breaking and re-placing the block would not reproduce the saved state while those neighbours
     * are still missing. The engine defers these positions and re-checks them in the final world
     * verification pass once the whole region exists.
     */
    public static boolean isContextDerivedOnly(BlockState expected, BlockState actual,
                                               Set<String> differingProperties) {
        if (expected == null || actual == null) return false;
        if (expected.getBlock() != actual.getBlock()) return false;
        if (differingProperties == null || differingProperties.isEmpty()) return false;
        Block block = expected.getBlock();
        for (String property : differingProperties) {
            if (!isContextDerivedProperty(block, property)) return false;
        }
        return true;
    }

    public static boolean isContextDerivedProperty(Block block, String property) {
        if (block == null || property == null) return false;
        if (block instanceof WallBlock) {
            return switch (property) {
                case "up", "north", "south", "east", "west" -> true;
                default -> false;
            };
        }
        if (block instanceof FenceBlock || block instanceof PaneBlock
                || block instanceof TripwireBlock || block instanceof ChorusPlantBlock) {
            return switch (property) {
                case "north", "south", "east", "west" -> true;
                default -> false;
            };
        }
        if (block instanceof StairsBlock) return property.equals("shape");
        if (block instanceof FenceGateBlock) return property.equals("in_wall");
        // Farmland moisture is driven by nearby water, not by the placement interaction. A farm
        // next to the pond moistens to 7 even though the schematic saved 0; breaking and replacing
        // it would only repeat the same tick. Report it instead of calling it a failed placement.
        if (block instanceof FarmlandBlock) return property.equals("moisture");
        // Sweet berry bushes grow on random ticks. The schematic saved one age, but a planted
        // bush can reach age 3 long before the build is finished, and an exterior planter often
        // has no standing spot to break/replace it from. Growth is world state, not a failed
        // placement; accept the age difference like farmland moisture.
        if (block instanceof SweetBerryBushBlock) return property.equals("age");
        if (block instanceof RailBlock) return property.equals("shape");
        if (block instanceof MultifaceGrowthBlock) {
            return switch (property) {
                case "up", "down", "north", "south", "east", "west" -> true;
                default -> false;
            };
        }
        return false;
    }

    /**
     * True when at least one schematic neighbour that can change {@code expected}'s derived state is
     * not yet the expected block in the world. While such a neighbour is missing, a derived-state
     * mismatch must be deferred instead of "corrected" by breaking the block.
     */
    public static boolean hasIncompleteNeighbour(BlockState expected, BlockPos pos,
                                                 java.util.function.Function<BlockPos, BlockState> expectedAt,
                                                 java.util.function.Function<BlockPos, BlockState> actualAt) {
        if (expected == null || pos == null) return false;
        boolean wall = expected.getBlock() instanceof WallBlock;
        boolean fenceLike = expected.getBlock() instanceof FenceBlock
                || expected.getBlock() instanceof PaneBlock;
        boolean stairs = expected.getBlock() instanceof StairsBlock;
        boolean gate = expected.getBlock() instanceof FenceGateBlock;
        if (!wall && !fenceLike && !stairs && !gate
                && !(expected.getBlock() instanceof RailBlock)
                && !(expected.getBlock() instanceof MultifaceGrowthBlock)) {
            return false;
        }
        for (Direction direction : Direction.values()) {
            BlockPos neighbour = pos.offset(direction);
            BlockState wanted = expectedAt.apply(neighbour);
            BlockState actual = actualAt.apply(neighbour);
            if (wanted == null) continue;
            if (wanted.isAir()) continue;
            if (actual == null || actual.getBlock() != wanted.getBlock()) return true;
        }
        return false;
    }

    /**
     * Leaves derive {@code distance} from the nearest log and recalculate it on neighbour updates.
     * A distance-only difference is not a placement failure; report it instead of breaking leaves.
     */
    public static boolean isLeafDistanceOnly(BlockState expected, BlockState actual,
                                             Set<String> differingProperties) {
        if (expected == null || actual == null) return false;
        if (expected.getBlock() != actual.getBlock()) return false;
        if (!(blockId(expected.getBlock()) != null
                && blockId(expected.getBlock()).endsWith("_leaves"))) return false;
        return differingProperties != null && !differingProperties.isEmpty()
                && differingProperties.stream().allMatch("distance"::equals);
    }
}
