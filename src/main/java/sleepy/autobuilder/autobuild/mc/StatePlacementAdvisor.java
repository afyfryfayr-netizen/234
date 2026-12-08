package sleepy.autobuilder.autobuild.mc;

import net.minecraft.block.BlockState;
import net.minecraft.block.enums.BlockHalf;
import net.minecraft.block.enums.DoorHinge;
import net.minecraft.block.enums.SlabType;
import net.minecraft.registry.Registries;
import net.minecraft.state.property.Properties;
import net.minecraft.state.property.Property;
import net.minecraft.util.math.Direction;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Determines how to reproduce a non-default block state. Minecraft derives orientation from the
 * placement context, so at minimum we must control:
 *
 * <ul>
 *   <li>the clicked face (sent inside {@code PlayerInteractBlockC2SPacket}),</li>
 *   <li>the player yaw/pitch used by {@code getHorizontalPlayerFacing()} /
 *       {@code getPlayerLookDirection()}, sent as a look packet immediately before the interact,</li>
 *   <li>the hit position Y for stairs, slabs and wall-mounted trapdoors,</li>
 *   <li>a follow-up right-click for blocks whose {@code open} state is not set at placement.</li>
 * </ul>
 *
 * The engine still verifies every placement; a plan is only a best-effort first attempt, with
 * alternate plans for the retry cycle.
 */
public final class StatePlacementAdvisor {
    private static final Set<String> SUPPORTED_PROPERTIES = Set.of(
            "axis", "facing", "horizontal_facing", "half", "type", "rotation", "hinge",
            "waterlogged", "open", "powered", "lit", "shape", "north", "south", "east", "west",
            "up", "down", "in_wall", "snowy", "conditional", "extended", "disarmed",
            "note", "instrument", "age", "stage", "moisture", "level", "distance", "persistent",
            "drag", "attachment", "orientation", "vertical_direction", "thickness", "tilt",
            "face", "hanging", "candles", "has_book",
            "slot_0_occupied", "slot_1_occupied", "slot_2_occupied", "slot_3_occupied",
            "slot_4_occupied", "slot_5_occupied",
            "has_bottle_0", "has_bottle_1", "has_bottle_2"
    );

    /**
     * A concrete placement attempt. {@code yaw}/{@code pitch} are sent as a
     * {@code PlayerMoveC2SPacket.LookAndOnGround} before the interact packet; {@code hitY} is a
     * fraction of the destination block (0..1) used instead of the eye-derived hit height.
     */
    public record Plan(Direction side, Float yaw, Float pitch, Double hitY) {
        public static final Plan NONE = new Plan(null, null, null, null);

        public boolean rotated() {
            return yaw != null || pitch != null;
        }
    }

    private StatePlacementAdvisor() {
    }

    public static boolean isDefaultState(BlockState state) {
        return state != null && state.equals(state.getBlock().getDefaultState());
    }

    public static boolean isSupported(BlockState state, boolean stateAware) {
        if (state == null) return false;
        if (isDefaultState(state)) return true;
        if (!stateAware) return false;
        Map<Property<?>, Comparable<?>> entries = state.getEntries();
        Map<Property<?>, Comparable<?>> defaults = state.getBlock().getDefaultState().getEntries();
        for (Map.Entry<Property<?>, Comparable<?>> entry : entries.entrySet()) {
            String name = entry.getKey().getName();
            if (SUPPORTED_PROPERTIES.contains(name)) continue;
            if (!entry.getValue().equals(defaults.get(entry.getKey()))) return false;
        }
        return true;
    }

    /**
     * True when one placement cannot produce the saved state and a real follow-up interaction is
     * needed: candle count/lighting, a book in a lectern, bottles in a brewing stand, merging a
     * double slab, or waterlogging. Those positions must not enter the fast batch path because the
     * batch has no place to run the second interaction.
     */
    public static boolean needsFollowUp(BlockState state) {
        if (state == null) return false;
        String id = Registries.BLOCK.getId(state.getBlock()).getPath();
        if (id.endsWith("_candle")) {
            int candles = state.contains(Properties.CANDLES) ? state.get(Properties.CANDLES) : 1;
            boolean lit = state.contains(Properties.LIT) && state.get(Properties.LIT);
            return candles > 1 || lit;
        }
        if (id.equals("lectern")) {
            return state.contains(Properties.HAS_BOOK) && state.get(Properties.HAS_BOOK);
        }
        if (id.equals("brewing_stand")) {
            return (state.contains(Properties.HAS_BOTTLE_0) && state.get(Properties.HAS_BOTTLE_0))
                    || (state.contains(Properties.HAS_BOTTLE_1) && state.get(Properties.HAS_BOTTLE_1))
                    || (state.contains(Properties.HAS_BOTTLE_2) && state.get(Properties.HAS_BOTTLE_2));
        }
        if (id.equals("sweet_berry_bush") && state.contains(Properties.AGE_3)) {
            return state.get(Properties.AGE_3) > 0;
        }
        if (state.contains(Properties.SLAB_TYPE)
                && state.get(Properties.SLAB_TYPE) == SlabType.DOUBLE) {
            return true;
        }
        return state.contains(Properties.WATERLOGGED) && state.get(Properties.WATERLOGGED);
    }

    /** The real interaction still required to turn an already placed block into the saved state. */
    public enum FollowUp {
        NONE, CANDLE_COUNT, CANDLE_LIGHT, WATERLOG, BOOK, BOTTLES, BONE_MEAL
    }

    /**
     * Compares an already placed block with the saved state and returns the interaction that can
     * finish it without breaking/re-placing. Returns {@code NONE} when the block types differ, when
     * the saved state is already reproduced, or when the difference cannot be fixed by a
     * non-destructive interaction (for example removing candles or bottles).
     */
    public static FollowUp neededFollowUp(BlockState expected, BlockState actual) {
        if (expected == null || actual == null) return FollowUp.NONE;
        if (expected.getBlock() != actual.getBlock()) return FollowUp.NONE;
        String id = Registries.BLOCK.getId(expected.getBlock()).getPath();

        // A placed sweet berry bush always starts at age 0. Bone meal is the real in-game action
        // that advances it one growth stage per use, so the saved age is reachable without
        // breaking the bush or using commands.
        if (id.equals("sweet_berry_bush") && expected.contains(Properties.AGE_3)
                && actual.contains(Properties.AGE_3)) {
            int want = expected.get(Properties.AGE_3);
            int have = actual.get(Properties.AGE_3);
            if (have < want) return FollowUp.BONE_MEAL;
            return FollowUp.NONE;
        }

        if (expected.contains(Properties.CANDLES) && actual.contains(Properties.CANDLES)) {
            int want = expected.get(Properties.CANDLES);
            int have = actual.get(Properties.CANDLES);
            boolean wantLit = expected.contains(Properties.LIT) && expected.get(Properties.LIT);
            boolean haveLit = actual.contains(Properties.LIT) && actual.get(Properties.LIT);
            if (haveLit && (!wantLit || have != want)) {
                // A lit candle cannot be extended; breaking and replacing is the only exact fix.
                return FollowUp.NONE;
            }
            if (have < want) return FollowUp.CANDLE_COUNT;
            if (have == want && wantLit && !haveLit) return FollowUp.CANDLE_LIGHT;
            return FollowUp.NONE;
        }

        if (expected.contains(Properties.WATERLOGGED) && actual.contains(Properties.WATERLOGGED)
                && expected.get(Properties.WATERLOGGED) && !actual.get(Properties.WATERLOGGED)) {
            return FollowUp.WATERLOG;
        }

        if (id.equals("lectern")
                && expected.contains(Properties.HAS_BOOK) && actual.contains(Properties.HAS_BOOK)
                && expected.get(Properties.HAS_BOOK) && !actual.get(Properties.HAS_BOOK)) {
            return FollowUp.BOOK;
        }

        if (id.equals("brewing_stand")) {
            int want = bottleMask(expected);
            int have = bottleMask(actual);
            if (have != want && (have & ~want) == 0) return FollowUp.BOTTLES;
        }
        return FollowUp.NONE;
    }

    public static int bottleMask(BlockState state) {
        if (state == null) return 0;
        int mask = 0;
        if (state.contains(Properties.HAS_BOTTLE_0) && state.get(Properties.HAS_BOTTLE_0)) mask |= 1;
        if (state.contains(Properties.HAS_BOTTLE_1) && state.get(Properties.HAS_BOTTLE_1)) mask |= 2;
        if (state.contains(Properties.HAS_BOTTLE_2) && state.get(Properties.HAS_BOTTLE_2)) mask |= 4;
        return mask;
    }

    /** Back-compat helper: the clicked face of the first plan. */
    public static Direction sideFor(BlockState state, int attempt) {
        return planFor(state, attempt).side();
    }

    public static Plan planFor(BlockState state, int attempt) {
        if (state == null) return Plan.NONE;
        int index = Math.max(0, attempt);

        String id = Registries.BLOCK.getId(state.getBlock()).getPath();
        Direction horizontal = state.contains(Properties.HORIZONTAL_FACING)
                ? state.get(Properties.HORIZONTAL_FACING) : null;
        Direction facing = state.contains(Properties.FACING)
                ? state.get(Properties.FACING) : null;
        boolean top = isTopHalf(state);

        // Trapdoors: a vertical click derives facing from the player yaw and half from the clicked
        // face (UP -> bottom, DOWN -> top); a horizontal click derives facing from the clicked face
        // and half from the hit height. Prefer the vertical form, then alternate.
        if (id.endsWith("_trapdoor")) {
            Direction desired = horizontal == null ? Direction.NORTH : horizontal;
            if ((index & 1) == 1) {
                return new Plan(desired, null, null, top ? 0.75 : 0.25);
            }
            return new Plan(top ? Direction.DOWN : Direction.UP,
                    yaw(desired.getOpposite()), 0.0f, null);
        }

        // Stairs: half comes from the clicked face (DOWN -> top, UP -> bottom), facing from yaw.
        if (id.endsWith("_stairs")) {
            Direction desired = horizontal == null ? Direction.NORTH : horizontal;
            if ((index & 1) == 1) {
                return new Plan(null, yaw(desired), 0.0f, top ? 0.75 : 0.25);
            }
            return new Plan(top ? Direction.DOWN : Direction.UP, yaw(desired), 0.0f, null);
        }

        if (id.endsWith("_slab")) {
            SlabType type = state.contains(Properties.SLAB_TYPE)
                    ? state.get(Properties.SLAB_TYPE) : SlabType.BOTTOM;
            if (type == SlabType.DOUBLE) {
                // The engine merges an existing slab by right-clicking it with the same item.
                return new Plan(Direction.UP, null, null, 0.75);
            }
            return new Plan(type == SlabType.TOP ? Direction.DOWN : Direction.UP,
                    null, null, null);
        }

        // Farmland turns itself into dirt when the block above it is solid at placement time.
        // Always place it against the top face of the block below so the server evaluates the
        // real support and keeps the farmland state.
        if (id.equals("farmland")) {
            return new Plan(Direction.UP, null, null, null);
        }

        // Barrels derive facing from the full 3D player look direction, opposite side.
        if (id.equals("barrel")) {
            Direction desired = facing == null ? Direction.NORTH : facing;
            if (desired.getAxis().isVertical()) {
                return new Plan(Direction.UP, 0.0f, desired == Direction.UP ? 90.0f : -90.0f, null);
            }
            return new Plan(Direction.UP, yaw(desired.getOpposite()), 0.0f, null);
        }

        // Campfires use the player's horizontal facing directly.
        if (id.endsWith("campfire")) {
            Direction desired = horizontal == null ? Direction.NORTH : horizontal;
            return new Plan(Direction.UP, yaw(desired), 0.0f, null);
        }

        // Furnaces, smokers, blast furnaces, chests, lecterns and chiseled bookshelves use the
        // opposite of the player facing.
        if (id.endsWith("furnace") || id.equals("smoker") || id.equals("chest")
                || id.equals("trapped_chest") || id.equals("ender_chest")
                || id.equals("lectern") || id.equals("chiseled_bookshelf")) {
            Direction desired = horizontal == null ? Direction.NORTH : horizontal;
            return new Plan(Direction.UP, yaw(desired.getOpposite()), 0.0f, null);
        }

        // Doors face the player. Vanilla derives the hinge from the clicked face's hit position
        // relative to the door block (DoorBlock#getHinge): for a west-facing door, hitZ<0.5 gives
        // RIGHT and hitZ>=0.5 gives LEFT. Because the click is sent on a neighbouring support
        // block, the clicked side must be the one whose hit lands on the correct half of the door
        // cell. Fence gates have no hinge, so they keep the simple top-face plan.
        if (id.endsWith("_door")) {
            Direction desired = horizontal == null ? Direction.NORTH : horizontal;
            Direction side = Direction.UP;
            if (state.contains(Properties.DOOR_HINGE)) {
                boolean right = state.get(Properties.DOOR_HINGE) == DoorHinge.RIGHT;
                side = switch (desired) {
                    case WEST -> right ? Direction.SOUTH : Direction.NORTH;
                    case EAST -> right ? Direction.NORTH : Direction.SOUTH;
                    case NORTH -> right ? Direction.WEST : Direction.EAST;
                    case SOUTH -> right ? Direction.EAST : Direction.WEST;
                    default -> Direction.UP;
                };
            }
            return new Plan(side, yaw(desired), 0.0f, null);
        }
        if (id.endsWith("_fence_gate")) {
            Direction desired = horizontal == null ? Direction.NORTH : horizontal;
            return new Plan(Direction.UP, yaw(desired), 0.0f, null);
        }

        // A wall button is mounted on the block behind it. Clicking the support's outward face
        // makes the server set facing to that clicked side; clicking the top face would instead
        // create a floor button. Picking the wall up front also lets the support gate see the real
        // support instead of deferring on an air cell on the opposite side.
        if (id.endsWith("_button") && state.contains(Properties.BLOCK_FACE)
                && state.get(Properties.BLOCK_FACE) == net.minecraft.block.enums.BlockFace.WALL) {
            Direction desired = horizontal == null ? Direction.NORTH : horizontal;
            return new Plan(desired, null, null, null);
        }

        // Beds face the player; the head half is derived.
        if (id.endsWith("_bed")) {
            Direction desired = horizontal == null ? Direction.NORTH : horizontal;
            return new Plan(Direction.UP, yaw(desired), 0.0f, null);
        }

        // Ladders face away from the wall; the clicked face is the ladder's facing.
        if (id.equals("ladder")) {
            Direction desired = horizontal == null ? Direction.NORTH : horizontal;
            return new Plan(desired, yaw(desired), 0.0f, null);
        }

        // Wall signs and wall banners: WallSignBlock#canPlaceAt requires a solid block at
        // pos.offset(facing.getOpposite()), so a sign facing east is attached to the wall on its
        // west side. The clicked block is therefore the support at that side and the clicked face
        // points back at the target cell, i.e. the plan side equals the sign's facing. A top-face
        // click would place a standing sign instead (SignItem only tries the wall form for a
        // horizontal hit). Looking toward the support makes WallSignBlock pick the valid
        // placement direction first, instead of relying on its fallback direction order.
        if (id.endsWith("_wall_sign") || id.endsWith("_wall_banner")) {
            Direction desired = horizontal == null ? Direction.NORTH : horizontal;
            return new Plan(desired, yaw(desired.getOpposite()), 0.0f, null);
        }

        if (id.endsWith("lantern")) {
            boolean hanging = state.contains(Properties.HANGING) && state.get(Properties.HANGING);
            return new Plan(hanging ? Direction.DOWN : Direction.UP, null, null, null);
        }

        // Leaves ignore their derived distance (handled by the engine as an ignored mismatch).
        if (id.endsWith("_leaves")) {
            return new Plan(Direction.UP, null, null, null);
        }

        // Candles/candle cakes: the base block is placed normally; count/lighting are follow-ups.
        if (id.endsWith("_candle")) {
            return new Plan(Direction.UP, null, null, null);
        }

        if (state.contains(Properties.AXIS)) {
            List<Direction> sides = candidateSides(state);
            return new Plan(sides.get(Math.floorMod(index, sides.size())), null, null, null);
        }

        return Plan.NONE;
    }

    private static boolean isTopHalf(BlockState state) {
        if (state.contains(Properties.BLOCK_HALF)) {
            return state.get(Properties.BLOCK_HALF) == BlockHalf.TOP;
        }
        if (state.contains(Properties.SLAB_TYPE)) {
            return state.get(Properties.SLAB_TYPE) == SlabType.TOP;
        }
        return false;
    }

    /** Yaw that makes the player's horizontal facing equal to {@code direction}. */
    public static float yaw(Direction direction) {
        return direction == null ? 0.0f : direction.asRotation();
    }

    public static List<Direction> candidateSides(BlockState state) {
        List<Direction> sides = new ArrayList<>();
        if (state == null) return sides;

        if (state.contains(Properties.AXIS)) {
            // A pillar copies the axis of the clicked face, so both opposite faces are valid.
            // Offering only the first one made a floating vertical log impossible to reproduce:
            // every attempt clicked a face whose support block did not exist, and the airplace
            // fallback landed on a horizontal neighbour, producing axis=x/z instead of axis=y.
            switch (state.get(Properties.AXIS)) {
                case X -> {
                    sides.add(Direction.EAST);
                    sides.add(Direction.WEST);
                }
                case Y -> {
                    sides.add(Direction.UP);
                    sides.add(Direction.DOWN);
                }
                case Z -> {
                    sides.add(Direction.SOUTH);
                    sides.add(Direction.NORTH);
                }
            }
        }
        if (state.contains(Properties.HORIZONTAL_FACING)) {
            Direction facing = state.get(Properties.HORIZONTAL_FACING);
            sides.add(facing.getOpposite());
            sides.add(facing);
        } else if (state.contains(Properties.FACING)) {
            Direction facing = state.get(Properties.FACING);
            sides.add(facing.getOpposite());
            sides.add(facing);
        }
        if (state.contains(Properties.SLAB_TYPE) && state.get(Properties.SLAB_TYPE).name().equals("TOP")) {
            sides.add(Direction.DOWN);
        }
        if (state.contains(Properties.BLOCK_HALF) && state.get(Properties.BLOCK_HALF).name().equals("TOP")) {
            sides.add(Direction.DOWN);
        }
        if (sides.isEmpty()) {
            sides.add(Direction.UP);
            sides.add(Direction.NORTH);
            sides.add(Direction.SOUTH);
            sides.add(Direction.EAST);
            sides.add(Direction.WEST);
        }
        return sides;
    }
}
