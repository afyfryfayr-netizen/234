package sleepy.autobuilder.autobuild.mc;

import meteordevelopment.meteorclient.utils.player.Rotations;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.client.MinecraftClient;
import net.minecraft.item.Item;
import net.minecraft.state.property.Properties;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

/**
 * Rotation-aware block interaction. Meteor's {@link Rotations} sends the look packet and then runs
 * the callback, so the interaction packet observes the same rotation the server just received.
 */
public final class McInteract {
    private static final MinecraftClient mc = MinecraftClient.getInstance();

    private McInteract() {
    }

    public static boolean withinReach(BlockPos pos, double range) {
        if (mc.player == null || pos == null) return false;
        // Vanilla measures reach to the interaction shape/hit point, not to the block centre.
        // The old centre test rejected a block whose near face was still easily clickable just
        // because the chosen pocket put the eye a few centimetres over the 4.4 centre limit.
        // Use the distance to the closest point of the cell, which matches the server's
        // interaction-range geometry much more closely than the centre distance.
        Vec3d eye = mc.player.getEyePos();
        double dx = Math.max(Math.max(pos.getX() - eye.x, 0.0), eye.x - (pos.getX() + 1.0));
        double dy = Math.max(Math.max(pos.getY() - eye.y, 0.0), eye.y - (pos.getY() + 1.0));
        double dz = Math.max(Math.max(pos.getZ() - eye.z, 0.0), eye.z - (pos.getZ() + 1.0));
        return dx * dx + dy * dy + dz * dz <= range * range;
    }

    public static Direction visibleFace(BlockPos pos) {
        if (mc.world == null) return Direction.UP;
        Direction[] order = {Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST, Direction.DOWN};
        for (Direction side : order) {
            BlockPos neighbour = pos.offset(side);
            if (mc.world.getBlockState(neighbour).isAir() || mc.world.getBlockState(neighbour).isReplaceable()) {
                return side;
            }
        }
        return Direction.UP;
    }

    public static BlockHitResult hitResult(BlockPos pos, Direction side) {
        Vec3d center = Vec3d.ofCenter(pos);
        Vec3d hit = center.add(side.getOffsetX() * 0.49, side.getOffsetY() * 0.49, side.getOffsetZ() * 0.49);
        return new BlockHitResult(hit, side, pos, false);
    }

    /**
     * Looks at the block and, in the rotation callback, right-clicks the chosen face.
     * The callback runs on the client thread after the look packet is sent.
     */
    public static void lookAndUse(BlockPos pos, Runnable after) {
        if (mc.player == null || mc.world == null || mc.getNetworkHandler() == null) {
            if (after != null) after.run();
            return;
        }
        Vec3d eye = mc.player.getEyePos();
        Vec3d target = Vec3d.ofCenter(pos);
        double dx = target.x - eye.x;
        double dy = target.y - eye.y;
        double dz = target.z - eye.z;
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (MathHelper.atan2(dz, dx) * 180.0 / Math.PI) - 90.0f;
        float pitch = (float) (-(MathHelper.atan2(dy, horizontal) * 180.0 / Math.PI));

        Direction side = visibleFace(pos);
        BlockHitResult hit = hitResult(pos, side);
        Rotations.rotate(yaw, pitch, 100, () -> {
            if (mc.player != null && mc.interactionManager != null && mc.world != null && !mc.world.getBlockState(pos).isAir()) {
                mc.interactionManager.interactBlock(mc.player, Hand.MAIN_HAND, hit);
                mc.player.swingHand(Hand.MAIN_HAND);
            }
            if (after != null) after.run();
        });
    }

    public static void lookAt(BlockPos pos) {
        if (mc.player == null) return;
        Vec3d eye = mc.player.getEyePos();
        Vec3d target = Vec3d.ofCenter(pos);
        double dx = target.x - eye.x;
        double dy = target.y - eye.y;
        double dz = target.z - eye.z;
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        Rotations.rotate((float) (MathHelper.atan2(dz, dx) * 180.0 / Math.PI) - 90.0f,
                (float) (-(MathHelper.atan2(dy, horizontal) * 180.0 / Math.PI)), 100);
    }

    /**
     * Opens the closed wooden door nearest to {@code target} that is still within interaction
     * reach of the player. Interior doors are stored closed in the schematic, and the local flood
     * fill correctly treats a closed door as a wall; without this step the bot cannot walk into
     * the next room of a finished floor and every position there is deferred as unreachable.
     * Opening the door is a real right-click interaction. The correction pass closes it again when
     * the schematic expects the door to be shut.
     */
    public static boolean openDoorToward(BlockPos target, int radius, double maxDistance) {
        if (mc.player == null || mc.world == null || target == null) return false;
        BlockPos player = mc.player.getBlockPos();
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        double maxSq = maxDistance * maxDistance;
        for (BlockPos p : BlockPos.iterate(player.add(-radius, -2, -radius), player.add(radius, 2, radius))) {
            BlockState state = mc.world.getBlockState(p);
            if (!(state.getBlock() instanceof DoorBlock)) continue;
            if (state.isOf(Blocks.IRON_DOOR)) continue;
            if (!state.contains(Properties.OPEN) || state.get(Properties.OPEN)) continue;
            if (state.get(Properties.DOUBLE_BLOCK_HALF) != DoubleBlockHalf.LOWER) continue;
            if (mc.player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(p)) > maxSq) continue;
            double score = p.getSquaredDistance(target);
            if (score < bestScore) {
                bestScore = score;
                best = p.toImmutable();
            }
        }
        if (best == null) return false;
        return toggleOpen(best);
    }

    /**
     * Opens the nearest closed wooden door around the player. Unlike {@link #openDoorToward} this
     * does not care where the current target block is: a room sealed by a door blocks the flood
     * fill before the builder can even look for a pocket near the target. Opening the door the
     * player is standing next to is what actually unseals the rest of the floor.
     */
    public static boolean openNearestClosedDoor(int radius, double maxDistance) {
        if (mc.player == null) return false;
        BlockPos door = nearestClosedDoor(mc.player.getBlockPos(), radius, maxDistance);
        return door != null && toggleOpen(door);
    }

    /** Nearest closed wooden door (lower half) inside the box and within eye distance. */
    public static BlockPos nearestClosedDoor(BlockPos around, int radius, double maxDistance) {
        if (mc.player == null || mc.world == null || around == null) return null;
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        double maxSq = maxDistance * maxDistance;
        for (BlockPos p : BlockPos.iterate(around.add(-radius, -2, -radius),
                around.add(radius, 2, radius))) {
            BlockState state = mc.world.getBlockState(p);
            if (!isClosedWoodenDoorBase(state)) continue;
            if (mc.player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(p)) > maxSq) continue;
            double score = p.getSquaredDistance(around);
            if (score < bestScore) {
                bestScore = score;
                best = p.toImmutable();
            }
        }
        return best;
    }

    /** Every closed wooden door base within the box, nearest first. */
    public static java.util.List<BlockPos> closedDoorsNear(BlockPos around, int radius) {
        java.util.List<BlockPos> result = new java.util.ArrayList<>();
        if (mc.player == null || mc.world == null || around == null) return result;
        for (BlockPos p : BlockPos.iterate(around.add(-radius, -2, -radius),
                around.add(radius, 2, radius))) {
            if (isClosedWoodenDoorBase(mc.world.getBlockState(p))) result.add(p.toImmutable());
        }
        result.sort(java.util.Comparator.comparingDouble(p -> p.getSquaredDistance(around)));
        return result;
    }

    private static boolean isClosedWoodenDoorBase(BlockState state) {
        return state.getBlock() instanceof DoorBlock
                && !state.isOf(Blocks.IRON_DOOR)
                && state.contains(Properties.OPEN)
                && !state.get(Properties.OPEN)
                && state.get(Properties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.LOWER;
    }

    /**
     * Right-clicks a block to toggle its {@code open} state (wooden door, trapdoor or fence gate).
     * The packet is sent immediately; the caller verifies the real state afterwards.
     */
    public static boolean toggleOpen(BlockPos pos) {
        if (mc.player == null || mc.world == null || mc.interactionManager == null
                || mc.getNetworkHandler() == null || pos == null) {
            return false;
        }
        if (mc.currentScreen != null) return false;
        BlockState state = mc.world.getBlockState(pos);
        if (state.isAir()) return false;
        Direction side = visibleFace(pos);
        BlockHitResult hit = hitResult(pos, side);
        ActionResult result = mc.interactionManager.interactBlock(mc.player, Hand.MAIN_HAND, hit);
        if (result.isAccepted()) {
            mc.player.swingHand(Hand.MAIN_HAND);
            return true;
        }
        return false;
    }

    /**
     * Selects {@code item} in the hotbar and right-clicks the block. Used for flower pots: the pot
     * is placed first and the plant item is then used on it, exactly like a player would.
     */
    public static boolean useItemOnBlock(BlockPos pos, Item item) {
        return useItemOnBlock(pos, item, false);
    }

    /**
     * Uses an item on a block while sneaking. This is required for waterlogging a wooden trapdoor,
     * door or fence gate: a normal right-click with a bucket is consumed by the block's own
     * open/close interaction, so the trapdoor keeps toggling instead of becoming waterlogged.
     * Sneaking makes {@code shouldCancelInteraction()} true and lets the bucket's use run.
     */
    public static boolean useItemOnBlockSneaking(BlockPos pos, Item item) {
        return useItemOnBlock(pos, item, true);
    }

    private static boolean useItemOnBlock(BlockPos pos, Item item, boolean sneak) {
        if (mc.player == null || mc.world == null || mc.interactionManager == null
                || mc.getNetworkHandler() == null || pos == null || item == null) {
            return false;
        }
        // The direct packet path only selects hotbar slots. Make sure the item is actually in the
        // hotbar first (this is what the old Meteor path did), otherwise a water bucket sitting in
        // the main inventory would silently fail every attempt.
        int slot = InventoryService.ensureHotbar(item);
        if (slot < 0) return false;
        // Send the packets directly instead of relying on Meteor's rotation callback. The callback
        // path silently produced no server-side bucket use for waterlogging, while the batch
        // placement path (look packet -> interact packet) is proven to work.
        Direction side = visibleFace(pos);
        return sleepy.autobuilder.manager.PlacementManager.get()
                .useItemOnBlockDirect(pos, item, slot, side, 0.5, sneak);
    }
}
