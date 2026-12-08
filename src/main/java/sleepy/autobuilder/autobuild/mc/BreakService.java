package sleepy.autobuilder.autobuild.mc;

import meteordevelopment.meteorclient.utils.player.InvUtils;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.network.packet.c2s.play.PlayerMoveC2SPacket;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import sleepy.autobuilder.SevenBuilderAddon;

/**
 * One-target vanilla mining service for the Auto Builder. It starts a break, keeps the vanilla
 * block-breaking progress alive each client tick, selects the fastest hotbar tool, and releases the
 * selected slot when the target is finished or the job is stopped.
 */
public final class BreakService {
    private static final BreakService INSTANCE = new BreakService();
    private final MinecraftClient mc = MinecraftClient.getInstance();

    private BlockPos target;
    private int toolSlot = -1;
    private boolean swapped;
    private int debugTicks;

    private BreakService() {
    }

    public static BreakService get() {
        return INSTANCE;
    }

    public boolean request(BlockPos pos) {
        if (mc.world == null || mc.player == null || mc.interactionManager == null || pos == null) return false;
        BlockPos immutable = pos.toImmutable();
        if (target != null && !target.equals(immutable)) stop(false);
        target = immutable;

        BlockState state = mc.world.getBlockState(immutable);
        if (state.isAir() || state.isReplaceable()) {
            target = null;
            return false;
        }

        selectTool(state);
        lookAt(immutable);
        Direction side = Direction.UP;
        mc.interactionManager.attackBlock(immutable, side);
        mc.interactionManager.updateBlockBreakingProgress(immutable, side);
        mc.player.swingHand(Hand.MAIN_HAND);
        debugTicks = 0;
        SevenBuilderAddon.LOG.info("[break] start {} state={} held={} distance={}",
                immutable, state, mc.player.getInventory().getStack(mc.player.getInventory().selectedSlot),
                String.format(java.util.Locale.ROOT, "%.2f",
                        mc.player.getEyePos().distanceTo(Vec3d.ofCenter(immutable))));
        return true;
    }

    /** Sends the same direct look packet used by placement so the server sees the target face. */
    private void lookAt(BlockPos pos) {
        if (mc.player == null || mc.getNetworkHandler() == null) return;
        Vec3d eye = mc.player.getEyePos();
        Vec3d center = Vec3d.ofCenter(pos);
        double dx = center.x - eye.x;
        double dy = center.y - eye.y;
        double dz = center.z - eye.z;
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (MathHelper.atan2(dz, dx) * 180.0 / Math.PI) - 90.0f;
        float pitch = (float) -(MathHelper.atan2(dy, horizontal) * 180.0 / Math.PI);
        mc.player.setYaw(yaw);
        mc.player.setPitch(pitch);
        mc.getNetworkHandler().sendPacket(
                new PlayerMoveC2SPacket.LookAndOnGround(yaw, pitch, mc.player.isOnGround()));
    }

    public void tick() {
        if (target == null || mc.world == null || mc.player == null || mc.interactionManager == null) return;
        BlockState state = mc.world.getBlockState(target);
        if (state.isAir() || state.isReplaceable()) {
            stop(false);
            return;
        }

        Direction side = Direction.UP;
        mc.interactionManager.updateBlockBreakingProgress(target, side);
        mc.player.swingHand(Hand.MAIN_HAND);
        if (++debugTicks % 20 == 0) {
            SevenBuilderAddon.LOG.info("[break] tick {} progress={} distance={} held={}",
                    target, mc.interactionManager.getBlockBreakingProgress(),
                    String.format(java.util.Locale.ROOT, "%.2f",
                            mc.player.getEyePos().distanceTo(Vec3d.ofCenter(target))),
                    mc.player.getInventory().getStack(mc.player.getInventory().selectedSlot));
        }
    }

    /**
     * Picks the fastest suitable tool anywhere in the inventory. Vanilla only mines at tool speed
     * from the hotbar, and Meteor's {@code findFastestTool} only scans slots 0-8, so a pickaxe
     * sitting in the main inventory used to be invisible and left the bot punching a shulker box by
     * hand until the break timeout. If the best tool is in the main inventory it is moved into an
     * empty hotbar slot (or swapped with the held slot) before mining starts.
     */
    private void selectTool(BlockState state) {
        if (mc.player == null) return;
        PlayerInventory inventory = mc.player.getInventory();
        int bestSlot = -1;
        float bestScore = 1.0f;
        for (int i = 0; i < 36; i++) {
            ItemStack stack = inventory.getStack(i);
            if (stack.isEmpty() || !stack.isSuitableFor(state)) continue;
            float score = stack.getMiningSpeedMultiplier(state);
            if (score > bestScore) {
                bestScore = score;
                bestSlot = i;
            }
        }
        if (bestSlot < 0) return;

        int hotbarSlot = bestSlot;
        if (hotbarSlot > 8) {
            int empty = -1;
            for (int i = 0; i < 9; i++) {
                if (inventory.getStack(i).isEmpty()) {
                    empty = i;
                    break;
                }
            }
            if (empty >= 0) {
                InvUtils.move().from(bestSlot).to(empty);
                hotbarSlot = empty;
            } else {
                hotbarSlot = inventory.selectedSlot;
                InvUtils.move().from(bestSlot).to(hotbarSlot);
            }
        }
        if (hotbarSlot == toolSlot && swapped) return;
        if (InvUtils.swap(hotbarSlot, true)) {
            toolSlot = hotbarSlot;
            swapped = true;
        }
    }

    public boolean isBusy() {
        if (target == null || mc.world == null) return false;
        BlockState state = mc.world.getBlockState(target);
        return !state.isAir() && !state.isReplaceable();
    }

    public BlockPos target() {
        return target;
    }

    public void stop(boolean abort) {
        if (abort && target != null && mc.interactionManager != null) {
            mc.interactionManager.cancelBlockBreaking();
        }
        target = null;
        toolSlot = -1;
        if (swapped) {
            InvUtils.swapBack();
            swapped = false;
        }
    }
}
