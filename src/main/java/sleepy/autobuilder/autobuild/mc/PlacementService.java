package sleepy.autobuilder.autobuild.mc;

import meteordevelopment.meteorclient.utils.player.FindItemResult;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.meteorclient.utils.world.BlockUtils;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.enums.SlabType;
import net.minecraft.client.MinecraftClient;
import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.state.property.Properties;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import sleepy.autobuilder.SevenBuilderAddon;
import sleepy.autobuilder.autobuild.PlacementMethod;
import sleepy.autobuilder.manager.PlacementManager;

import java.util.List;

/**
 * One-block placement facade over the existing Printer/PlacementManager systems.
 *
 * <p>The checked variant distinguishes quota/cooldown from a real failure. The engine must not count
 * a rate-limit rejection as a failed placement attempt, otherwise a fast pipeline would exhaust
 * max-place-attempts while it is merely waiting for the next packet window.</p>
 */
public final class PlacementService {
    private static final MinecraftClient mc = MinecraftClient.getInstance();

    private static final Direction[] HORIZONTALS = {
            Direction.EAST, Direction.WEST, Direction.NORTH, Direction.SOUTH
    };

    /**
     * True when a chunk section is present on the client. {@code getBlockState} on a cold chunk
     * returns air, and treating that as "missing support" would push the builder away from a
     * perfectly valid wall just because its chunk has not streamed in yet.
     */
    private static boolean loaded(BlockPos pos) {
        return mc.world != null
                && mc.world.getChunkManager().isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4);
    }

    /** A neighbour a placement packet can genuinely be clicked against. */
    private static boolean realSupport(BlockPos pos) {
        if (mc.world == null || pos == null || !mc.world.isInBuildLimit(pos)) return false;
        if (!loaded(pos)) return false;
        BlockState state = mc.world.getBlockState(pos);
        return !state.isAir() && !state.isReplaceable() && state.getFluidState().isEmpty();
    }

    private static boolean missingCell(BlockPos pos) {
        if (mc.world == null || pos == null) return true;
        if (!loaded(pos)) return true;
        BlockState state = mc.world.getBlockState(pos);
        return state.isAir() || state.isReplaceable() || !state.getFluidState().isEmpty();
    }

    private static boolean topHalf(BlockState state) {
        if (state == null) return false;
        if (state.contains(Properties.BLOCK_HALF)) {
            return state.get(Properties.BLOCK_HALF)
                    == net.minecraft.block.enums.BlockHalf.TOP;
        }
        return state.contains(Properties.SLAB_TYPE)
                && state.get(Properties.SLAB_TYPE) == SlabType.TOP;
    }

    /**
     * Picks a horizontal neighbour to click when the vertical face a top/bottom half block wants
     * does not exist yet. The search prefers the requested facing (trapdoors derive their
     * {@code facing} from the clicked side) and full cubes, because the server checks the hit
     * position against the clicked block.
     */
    private static Direction horizontalSupportSide(BlockPos pos, Direction preferred,
                                                   boolean requirePreferred) {
        if (preferred != null && preferred.getAxis().isHorizontal()
                && realSupport(pos.offset(preferred.getOpposite()))) {
            return preferred;
        }
        if (requirePreferred) return null;
        Direction best = null;
        double bestScore = Double.MAX_VALUE;
        net.minecraft.util.math.Vec3d eye = mc.player == null ? null : mc.player.getEyePos();
        for (Direction direction : HORIZONTALS) {
            BlockPos supportPos = pos.offset(direction.getOpposite());
            if (!realSupport(supportPos)) continue;
            double distance = eye == null ? 0.0
                    : eye.squaredDistanceTo(net.minecraft.util.math.Vec3d.ofCenter(supportPos));
            // A full cube gives the most reliable side face for the server's own ray check.
            double score = distance
                    + (mc.world.getBlockState(supportPos).isFullCube(mc.world, supportPos) ? 0.0 : 100.0);
            if (score < bestScore) {
                bestScore = score;
                best = direction;
            }
        }
        return best;
    }

    /**
     * Minecraft derives a stair/slab/trapdoor half from the clicked face and place-time hit
     * height. Clicking the bottom face of the block above produces a top half, but that block
     * usually belongs to the next layer and is still air. The server silently drops such an
     * interaction, the batch still counts it as sent, and the same position is retried forever
     * (observed as hundreds of {@code top} stairs never completing). Vanilla also accepts a
     * horizontal click with a hit height above the cell centre, so use the nearest real
     * neighbour instead whenever the vertical face is missing.
     */
    private static StatePlacementAdvisor.Plan worldAwarePlan(BlockPos pos, BlockState expected,
                                                             StatePlacementAdvisor.Plan plan) {
        if (plan == null || mc.world == null || pos == null || expected == null) return plan;
        String id = net.minecraft.registry.Registries.BLOCK
                .getId(expected.getBlock()).getPath();
        boolean chest = id.equals("chest") || id.equals("trapped_chest");
        boolean stairs = id.endsWith("_stairs");
        boolean slab = id.endsWith("_slab");
        boolean trapdoor = id.endsWith("_trapdoor");
        boolean fenceGate = id.endsWith("_fence_gate");
        boolean barrel = id.equals("barrel");
        if (chest && expected.contains(Properties.CHEST_TYPE)
                && expected.get(Properties.CHEST_TYPE) != net.minecraft.block.enums.ChestType.SINGLE) {
            // A double chest is created by placing the second half while clicking the side of the
            // first one. Once both halves exist, a type correction must click the partner's inward
            // face; a top-face click would only produce another SINGLE chest and loop.
            Direction facing = expected.contains(Properties.HORIZONTAL_FACING)
                    ? expected.get(Properties.HORIZONTAL_FACING) : Direction.NORTH;
            for (Direction d : new Direction[]{facing.rotateYClockwise(), facing.rotateYCounterclockwise()}) {
                BlockPos partner = pos.offset(d);
                BlockState partnerState = mc.world.getBlockState(partner);
                if (partnerState.getBlock() == expected.getBlock()) {
                    // Vanilla derives a merged chest's facing from the partner's facing, but the
                    // yaw still decides the fallback single-chest facing and the direction order.
                    // It must face the expected way (opposite the player look), not the direction
                    // toward the partner.
                    StatePlacementAdvisor.Plan merge = new StatePlacementAdvisor.Plan(d.getOpposite(),
                            StatePlacementAdvisor.yaw(facing.getOpposite()), 0.0f, null);
                    SevenBuilderAddon.LOG.info(
                            "[chest] merge plan {} expected={} partner={} {} side={} yaw={}",
                            pos, expected.get(Properties.CHEST_TYPE), partner, partnerState,
                            merge.side(), merge.yaw());
                    return merge;
                }
            }
            SevenBuilderAddon.LOG.info(
                    "[chest] no partner chest for {} expected={} facing={} neighbours={} {}",
                    pos, expected.get(Properties.CHEST_TYPE), facing,
                    mc.world.getBlockState(pos.offset(facing.rotateYClockwise())),
                    mc.world.getBlockState(pos.offset(facing.rotateYCounterclockwise())));
        }
        if (!stairs && !slab && !trapdoor && !fenceGate && !barrel) return plan;

        boolean top = topHalf(expected);
        Direction side = plan.side();
        // Only vertical clicks need this correction; a horizontal click already has a support.
        if (side != null && side.getAxis().isHorizontal()) return plan;

        boolean aboveMissing = missingCell(pos.up());
        boolean belowMissing = missingCell(pos.down());

        // Fence gates are not required to stand on a block (FenceGateBlock has no canPlaceAt
        // override), so a floating gate over air is valid. The schematic has two open gates doing
        // exactly that under the basement bar. Clicking the missing cell below can never work;
        // click any real horizontal neighbour instead and keep the yaw-derived facing.
        if (fenceGate && side == Direction.UP && belowMissing) {
            Direction best = horizontalSupportSide(pos, null, false);
            if (best != null) {
                return new StatePlacementAdvisor.Plan(best, plan.yaw(), 0.0f, null);
            }
        }

        // A horizontal barrel derives its facing from the player look, not from the clicked face,
        // so a side click is equivalent to a top click and does not depend on the shape of an open
        // gate below it. Prefer the real side face whenever one exists.
        if (barrel && side == Direction.UP && expected.contains(Properties.FACING)
                && expected.get(Properties.FACING).getAxis().isHorizontal()) {
            Direction best = horizontalSupportSide(pos, null, false);
            if (best != null) {
                return new StatePlacementAdvisor.Plan(best, plan.yaw(), plan.pitch(), null);
            }
        }
        if (top && (side == Direction.DOWN || side == null) && aboveMissing) {
            Direction preferred = trapdoor && expected.contains(Properties.HORIZONTAL_FACING)
                    ? expected.get(Properties.HORIZONTAL_FACING) : null;
            Direction best = horizontalSupportSide(pos, preferred, trapdoor);
            if (best != null) {
                return new StatePlacementAdvisor.Plan(best, plan.yaw(), 0.0f, 0.75);
            }
            return plan;
        }
        if (!top && (side == Direction.UP || side == null) && belowMissing) {
            Direction preferred = trapdoor && expected.contains(Properties.HORIZONTAL_FACING)
                    ? expected.get(Properties.HORIZONTAL_FACING) : null;
            Direction best = horizontalSupportSide(pos, preferred, trapdoor);
            if (best != null) {
                return new StatePlacementAdvisor.Plan(best, plan.yaw(), 0.0f, 0.25);
            }
        }
        return plan;
    }

    /**
     * The plan actually used for a position. The serial and batch placement paths must both go
     * through this so a state that depends on a clicked face never targets a face that the
     * half-built world does not have yet.
     */
    public static StatePlacementAdvisor.Plan planForWorld(BlockPos pos, BlockState expected, int attempt) {
        return worldAwarePlan(pos, expected, StatePlacementAdvisor.planFor(expected, attempt));
    }

    /**
     * True when a concrete plan's clicked side has a real support block. A {@code null} side lets
     * the packet builder choose the nearest face, which is acceptable for default states only.
     */
    public static boolean planSupported(BlockPos pos, StatePlacementAdvisor.Plan plan) {
        if (pos == null) return false;
        if (plan == null || plan.side() == null) return true;
        return realSupport(pos.offset(plan.side().getOpposite()));
    }
    public enum Outcome {
        PLACED,
        NO_ITEM,
        OUT_OF_REACH,
        DENIED,
        NO_QUOTA,
        COOLDOWN,
        FAILED
    }

    public record Result(Outcome outcome, PlacementManager.PlacementDenyReason denyReason) {
        public Result {
            outcome = outcome == null ? Outcome.FAILED : outcome;
            denyReason = denyReason == null ? PlacementManager.PlacementDenyReason.NONE : denyReason;
        }

        public static Result placed() {
            return new Result(Outcome.PLACED, PlacementManager.PlacementDenyReason.NONE);
        }

        public static Result of(Outcome outcome) {
            return new Result(outcome, PlacementManager.PlacementDenyReason.NONE);
        }

        public boolean success() {
            return outcome == Outcome.PLACED;
        }

        public String reason() {
            return switch (outcome) {
                case PLACED -> "placed";
                case NO_ITEM -> "no item in inventory";
                case OUT_OF_REACH -> "out of reach";
                case NO_QUOTA -> "waiting for packet quota";
                case COOLDOWN -> "per-position cooldown";
                case DENIED -> denyReason.name().toLowerCase(java.util.Locale.ROOT);
                case FAILED -> "placement failed";
            };
        }
    }

    private PlacementService() {
    }

    public static boolean place(BlockPos pos, BlockState expected, int attempt, PlacementMethod method,
                                boolean useAirplace, Direction forcedSide, boolean stateAware) {
        return placeChecked(pos, expected, attempt, method, useAirplace, forcedSide, stateAware).success();
    }

    public static Result placeChecked(BlockPos pos, BlockState expected, int attempt,
                                      PlacementMethod method, boolean useAirplace,
                                      Direction forcedSide, boolean stateAware) {
        if (pos == null || expected == null || expected.isAir()) return Result.of(Outcome.FAILED);
        Block block = expected.getBlock();
        Item item = block.asItem();
        if (item == null || item == Items.AIR) return Result.of(Outcome.NO_ITEM);

        StatePlacementAdvisor.Plan plan = forcedSide != null
                ? new StatePlacementAdvisor.Plan(forcedSide, null, null, null)
                : stateAware ? planForWorld(pos, expected, attempt)
                : StatePlacementAdvisor.Plan.NONE;
        Direction side = plan.side();

        if (method == PlacementMethod.VANILLA || !useAirplace) {
            FindItemResult hotbar = InvUtils.findInHotbar(item);
            if (!hotbar.found()) {
                int slot = InventoryService.ensureHotbar(item);
                if (slot < 0) return Result.of(Outcome.NO_ITEM);
                hotbar = InvUtils.findInHotbar(item);
            }
            if (!hotbar.found()) return Result.of(Outcome.NO_ITEM);
            long cancelledBefore = PlacementManager.get().getCancelledInteractions();
            boolean placed = BlockUtils.place(pos, hotbar, true, 50, true, true, true);
            if (PlacementManager.get().getCancelledInteractions() > cancelledBefore) {
                return Result.of(Outcome.NO_QUOTA);
            }
            return placed ? Result.placed() : Result.of(Outcome.FAILED);
        }

        if (PlacementManager.get().getRemainingQuota() <= 0) return Result.of(Outcome.NO_QUOTA);
        if (PlacementManager.get().isOnCooldown(pos)) return Result.of(Outcome.COOLDOWN);

        int slot = InventoryService.ensureHotbar(item);
        if (slot < 0) return Result.of(Outcome.NO_ITEM);

        PlacementManager.PlacementCheck check = PlacementManager.get().checkPlacement(pos,
                McStates.placementState(expected));
        if (!check.placeable()) {
            Outcome outcome = check.reason() == PlacementManager.PlacementDenyReason.OUT_OF_RANGE
                    ? Outcome.OUT_OF_REACH : Outcome.DENIED;
            return new Result(outcome, check.reason());
        }

        List<BlockPos> sent = PlacementManager.get().placeManyFromHotbarSlotState(
                List.of(pos.toImmutable()), McStates.placementState(expected), slot,
                side, plan.yaw(), plan.pitch(), plan.hitY());
        if (!sent.isEmpty()) return Result.placed();
        if (PlacementManager.get().getRemainingQuota() <= 0) return Result.of(Outcome.NO_QUOTA);
        if (PlacementManager.get().isOnCooldown(pos)) return Result.of(Outcome.COOLDOWN);
        return Result.of(Outcome.FAILED);
    }

    /**
     * Merges an existing bottom/top slab into a double slab, or adds one candle to a candle block,
     * by using the item on the existing block. Returns false when the item is not in the hotbar or
     * the shared limiter refuses the interaction.
     */
    public static boolean useOnExisting(BlockPos pos, Block block, boolean useAirplace) {
        if (pos == null || block == null) return false;
        Item item = block.asItem();
        if (item == null || item == Items.AIR) return false;
        if (!useAirplace) return false;
        int slot = InventoryService.ensureHotbar(item);
        if (slot < 0) return false;
        return PlacementManager.get().useBlockWithItem(pos, item, Direction.UP, 0.75);
    }

    /**
     * Places one block using exactly the given hotbar slot. Unlike {@link #place}, this never falls
     * back to another stack of the same item; callers that selected one specific shulker rely on
     * this so the box with the wanted contents is the one that gets placed.
     */
    public static boolean placeFromHotbarSlot(BlockPos pos, BlockState expected, int hotbarSlot,
                                              boolean useAirplace, Direction forcedSide, boolean stateAware) {
        if (pos == null || expected == null || expected.isAir()) return false;
        if (hotbarSlot < 0 || hotbarSlot > 8) return false;
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player == null || mc.world == null) return false;
        ItemStack stack = mc.player.getInventory().getStack(hotbarSlot);
        if (stack.isEmpty() || !(stack.getItem() instanceof BlockItem blockItem)
                || blockItem.getBlock() != expected.getBlock()) {
            return false;
        }
        StatePlacementAdvisor.Plan plan = forcedSide != null
                ? new StatePlacementAdvisor.Plan(forcedSide, null, null, null)
                : stateAware ? planForWorld(pos, expected, 0)
                : StatePlacementAdvisor.Plan.NONE;
        Direction side = plan.side();
        if (!useAirplace) {
            long cancelledBefore = PlacementManager.get().getCancelledInteractions();
            boolean placed = BlockUtils.place(pos, new FindItemResult(hotbarSlot, stack.getCount()),
                    true, 50, true, true, true);
            return placed && PlacementManager.get().getCancelledInteractions() == cancelledBefore;
        }
        if (PlacementManager.get().getRemainingQuota() <= 0) return false;
        if (PlacementManager.get().isOnCooldown(pos)) return false;
        List<BlockPos> sent = PlacementManager.get().placeManyFromHotbarSlotState(
                List.of(pos.toImmutable()), McStates.placementState(expected), hotbarSlot, side,
                plan.yaw(), plan.pitch(), plan.hitY());
        return !sent.isEmpty();
    }

    public static boolean canPlace(BlockPos pos, BlockState expected) {
        if (pos == null || expected == null || expected.isAir()) return false;
        return PlacementManager.get().checkPlacement(pos, McStates.placementState(expected)).placeable();
    }

    public static PlacementManager.PlacementDenyReason denyReason(BlockPos pos, BlockState expected) {
        if (pos == null || expected == null) return PlacementManager.PlacementDenyReason.INVALID_INPUT;
        return PlacementManager.get().checkPlacement(pos, McStates.placementState(expected)).reason();
    }
}
