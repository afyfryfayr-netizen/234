package sleepy.autobuilder.manager;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.ShapeContext;
import net.minecraft.block.FluidBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.Entity;
import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.UseAction;
import net.minecraft.network.packet.c2s.play.ClientCommandC2SPacket;
import net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket;
import net.minecraft.network.packet.c2s.play.PlayerInteractBlockC2SPacket;
import net.minecraft.network.packet.c2s.play.PlayerInteractItemC2SPacket;
import net.minecraft.network.packet.c2s.play.PlayerMoveC2SPacket;
import net.minecraft.network.packet.c2s.play.UpdateSelectedSlotC2SPacket;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import sleepy.autobuilder.SevenBuilderAddon;
import sleepy.autobuilder.autobuild.core.InteractionRateLimiter;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Central placement manager (blocks and item air-interacts) adapted from SleepyAddon's Printer and
 * Airplace internals.
 *
 * <p>Burst placement selects a hotbar slot once, sends air-place interacts from the main hand and
 * restores the slot. Rate-limited by the shared action limiter (9 packets per 300 ms). Hotbar-only;
 * this class never swaps items out of containers.</p>
 */
public final class PlacementManager {
    private record BlockHitTarget(Direction direction, Vec3d hitPos, double distanceSq) {}

    public static final int BLOCK_INTERACT_LIMIT = 9;
    public static final int BLOCK_INTERACT_WINDOW_MS = 300;
    public static final int MAX_INTERACTIONS_PER_SECOND = InteractionRateLimiter.HARD_MAX_PER_SECOND;
    public static final int APPROX_BLOCK_INTERACTS_PER_SECOND = BLOCK_INTERACT_LIMIT * 1000 / BLOCK_INTERACT_WINDOW_MS;
    private static final int DEFAULT_MAX_INTERACTIONS_PER_SECOND = 30;
    private static final int DEFAULT_SAFETY_MARGIN = 4;
    private static final int DEFAULT_RATE_WINDOW_MS = 1000;
    private static final int DEFAULT_BURST_SIZE = 3;
    private static final int DEFAULT_PER_POSITION_COOLDOWN_MS = 40;
    private static final int HUD_SECOND_WINDOW_MS = 1000;
    private static final double PLACE_RANGE = 4.5;
    private static final double PLACE_RANGE_SQ = PLACE_RANGE * PLACE_RANGE;

    public enum PlacementDenyReason {
        NONE,
        INVALID_INPUT,
        NOT_REPLACEABLE,
        OUT_OF_RANGE,
        BLOCKED_BY_ENTITY,
        WORLD_REJECTED,
        EATING
    }

    public record PlacementCheck(boolean placeable, PlacementDenyReason reason) {
        public static PlacementCheck allow() {
            return new PlacementCheck(true, PlacementDenyReason.NONE);
        }

        public static PlacementCheck deny(PlacementDenyReason reason) {
            return new PlacementCheck(false, reason == null ? PlacementDenyReason.INVALID_INPUT : reason);
        }

        public boolean blockedByEntity() {
            return reason == PlacementDenyReason.BLOCKED_BY_ENTITY;
        }
    }

    private static final PlacementManager INSTANCE = new PlacementManager();
    public static PlacementManager get() { return INSTANCE; }

    private final MinecraftClient mc = MinecraftClient.getInstance();
    private final Deque<Long> blockInteractPackets = new ArrayDeque<>();
    private final ThreadLocal<Integer> ownedBlockInteracts = ThreadLocal.withInitial(() -> 0);
    private final InteractionRateLimiter rateLimiter = new InteractionRateLimiter();
    private volatile InteractionRateLimiter.Config rateConfig = new InteractionRateLimiter.Config(
            DEFAULT_MAX_INTERACTIONS_PER_SECOND, DEFAULT_SAFETY_MARGIN,
            DEFAULT_RATE_WINDOW_MS, DEFAULT_BURST_SIZE);
    private volatile int perPositionCooldownMs = DEFAULT_PER_POSITION_COOLDOWN_MS;
    private volatile long rateDenied;
    private volatile long cooldownDenied;
    private volatile long cancelledInteractions;
    private volatile int peakLastSecond;

    /** True while this thread is sending a block-interact packet owned by the placement manager. */
    public boolean isSendingOwnedBlockInteract() {
        return ownedBlockInteracts.get() > 0;
    }

    /**
     * Configures the shared limiter. The hard 30/s ceiling is applied inside
     * {@link InteractionRateLimiter} and cannot be raised by any profile.
     */
    public void configureRate(int maxPerSecond, int safetyMargin, int windowMs, int burstSize,
                              int positionCooldownMs) {
        rateConfig = new InteractionRateLimiter.Config(maxPerSecond, safetyMargin, windowMs, burstSize);
        perPositionCooldownMs = Math.max(0, Math.min(1000, positionCooldownMs));
    }

    /** Compatibility overload used by older code: no safety margin and a wide burst. */
    public void configureRate(int maxPerWindow, int windowMs) {
        configureRate(maxPerWindow, 0, windowMs, MAX_INTERACTIONS_PER_SECOND, perPositionCooldownMs);
    }

    public InteractionRateLimiter.Config getRateConfig() {
        return rateConfig;
    }

    /** Remaining action tokens across every limit (9/300 ms, 30/s, configured window, burst). */
    public int getRemainingQuota() {
        long now = System.currentTimeMillis();
        synchronized (blockInteractPackets) {
            pruneOldPacketsLocked(now);
            int legacy = BLOCK_INTERACT_LIMIT - countPacketsSinceLocked(now, BLOCK_INTERACT_WINDOW_MS);
            int shared = rateLimiter.remaining(now, rateConfig);
            return Math.max(0, Math.min(legacy, shared));
        }
    }

    public int getUsedQuota() {
        long now = System.currentTimeMillis();
        synchronized (blockInteractPackets) {
            pruneOldPacketsLocked(now);
            return countPacketsSinceLocked(now, BLOCK_INTERACT_WINDOW_MS);
        }
    }

    public int getPlacedLastSecond() {
        return rateLimiter.usedLastSecond(System.currentTimeMillis());
    }

    /** Highest number of block-interact attempts observed in any rolling second this run. */
    public int getPeakLastSecond() {
        return peakLastSecond;
    }

    /** Resets only the diagnostic counters; the limiter history is intentionally preserved. */
    public void resetDiagnostics() {
        peakLastSecond = 0;
        rateDenied = 0;
        cooldownDenied = 0;
        cancelledInteractions = 0;
    }

    public long getRateDenied() {
        return rateDenied;
    }

    public long getCooldownDenied() {
        return cooldownDenied;
    }

    public long getCancelledInteractions() {
        return cancelledInteractions;
    }

    /** Called by the connection mixin when a placement packet was cancelled by the limiter. */
    public void markInteractionCancelled() {
        cancelledInteractions++;
    }

    public boolean canSendBlockInteractPacket() {
        return getRemainingQuota() > 0;
    }

    /**
     * Same as {@link #tryPlace} but checks the world against the actual state that will be
     * placed. A wall sign, ladder, lantern or wall banner in a non-default orientation cannot be
     * validated with the block's default state because its default state may require support on a
     * completely different face. The placement packet itself is still a normal block interact.
     */
    public boolean tryPlaceState(BlockPos pos, BlockState expected) {
        List<BlockPos> r = placeManyFromHotbarSlotState(Collections.singletonList(pos), expected,
                findHotbarSlot(expected == null ? null : expected.getBlock()), null, null, null, null);
        return !r.isEmpty();
    }

    public boolean tryConsumeBlockInteractPacket() {
        return tryConsumeBlockInteractPacket(null);
    }

    /**
     * Reserves one block-interact token. The position is used for the per-position cooldown; the
     * packet mixin calls this for every placement method, so printer, airplace and vanilla paths
     * share the same counters.
     */
    public boolean tryConsumeBlockInteractPacket(BlockPos pos) {
        long now = System.currentTimeMillis();
        synchronized (blockInteractPackets) {
            pruneOldPacketsLocked(now);
            if (countPacketsSinceLocked(now, BLOCK_INTERACT_WINDOW_MS) >= BLOCK_INTERACT_LIMIT) {
                rateDenied++;
                return false;
            }
            if (pos != null && isOnCooldown(pos)) {
                cooldownDenied++;
                return false;
            }
            if (!rateLimiter.tryAcquire(now, rateConfig)) {
                rateDenied++;
                return false;
            }
            blockInteractPackets.addLast(now);
            if (pos != null) posCooldown.put(pos.toImmutable(), now);
            int used = rateLimiter.usedLastSecond(now);
            if (used > peakLastSecond) peakLastSecond = used;
            return true;
        }
    }

    /* ── Per-position cooldown (configurable; NOT cleared by block updates) ── */
    private final Map<BlockPos, Long> posCooldown = new ConcurrentHashMap<>();

    /** Intentionally does not clear cooldowns; packets must not bypass per-pos cooldown. */
    public void notifyBlockUpdate(BlockPos pos, BlockState newState) {
        // No-op by design.
    }

    /** Allow specific positions to skip the per-pos cooldown once. */
    public void clearCooldownFor(BlockPos pos) {
        if (pos != null) posCooldown.remove(pos);
    }

    /** Batch variant. */
    public void clearCooldownFor(Collection<BlockPos> poses) {
        if (poses == null) return;
        for (BlockPos p : poses) clearCooldownFor(p);
    }

    public boolean isOnCooldown(BlockPos pos) {
        if (pos == null) return true;
        int cooldown = perPositionCooldownMs;
        if (cooldown <= 0) return false;
        Long last = posCooldown.get(pos);
        if (last == null) return false;
        return (System.currentTimeMillis() - last) < cooldown;
    }

    public void markCooldownFor(BlockPos pos) {
        if (pos != null) posCooldown.put(pos.toImmutable(), System.currentTimeMillis());
    }

    private int perPosCooldownMs() {
        return perPositionCooldownMs;
    }

    /* ── Multi-place API (air place only) ────────────────────────────────── */

    /**
     * Places up to the current rolling-window quota in one burst.
     * Hotbar-only: the block must be present in 0..8.
     * Internal safety:
     * - hard caps place range to 4.5 blocks (eye-pos to block AABB, squared)
     * - skips positions that fail canPlace / entity-occupancy checks
     * - fixed 40 ms per-position cooldown
     *
     * @return positions we actually sent interacts for (server acceptance still depends on server).
     */
    public List<BlockPos> placeMany(List<BlockPos> positions, Block block) {
        return placeMany(positions, block, null);
    }

    public List<BlockPos> placeMany(List<BlockPos> positions, Block block, Direction side) {
        return placeManyFromHotbarSlot(positions, block, findHotbarSlot(block), side);
    }

    public List<BlockPos> placeManyFromHotbarSlot(List<BlockPos> positions, Block block, int hotbarSlot) {
        return placeManyFromHotbarSlot(positions, block, hotbarSlot, null);
    }

    public List<BlockPos> placeManyFromHotbarSlot(List<BlockPos> positions, Block block, int hotbarSlot, Direction side) {
        return placeManyFromHotbarSlot(positions, block, hotbarSlot, side, null, null, null);
    }

    /**
     * Places positions with an optional look rotation and hit-height override. Rotation is required
     * for block states derived from the player's yaw/pitch (campfires, barrels, furnaces, stairs,
     * doors, trapdoors, ladders, wall signs). The look packet is sent immediately before each
     * interact so the server's placement context observes it; interact packets carry no rotation.
     */
    public List<BlockPos> placeManyFromHotbarSlot(List<BlockPos> positions, Block block, int hotbarSlot,
                                                  Direction side, Float yaw, Float pitch, Double hitY) {
        return block == null
                ? List.of()
                : placeManyFromHotbarSlotState(positions, block.getDefaultState(), hotbarSlot,
                side, yaw, pitch, hitY);
    }

    /**
     * State-aware batch placement. The expected state is used for the support/replaceability
     * checks, so directional blocks (wall signs, ladders, lanterns, trapdoors) are accepted by
     * {@code world.canPlace} even when their default state points the wrong way. The actual state
     * still comes from the server's placement context; every position is verified afterwards.
     */
    public List<BlockPos> placeManyFromHotbarSlotState(List<BlockPos> positions, BlockState expectedState,
                                                       int hotbarSlot, Direction side, Float yaw,
                                                       Float pitch, Double hitY) {
        if (mc.player == null || mc.world == null || mc.getNetworkHandler() == null
                || positions == null || positions.isEmpty() || expectedState == null) {
            return List.of();
        }
        Block block = expectedState.getBlock();
        if (block == null) return List.of();

        int hb = resolveHotbarBlockSlot(block, hotbarSlot);
        if (hb == -1) {
            if (block instanceof net.minecraft.block.WallSignBlock
                    || block instanceof net.minecraft.block.WallBannerBlock) {
                SevenBuilderAddon.LOG.info("[batch] no hotbar item for {} requestedSlot={} expected={}",
                        block, hotbarSlot, expectedState);
            }
            return List.of();
        }

        int allowed = Math.max(0, getRemainingQuota());
        if (allowed == 0) return List.of();
        if (shouldStopForEating()) return List.of();

        List<BlockPos> candidates = collectPlaceablePositions(positions, expectedState, allowed);
        if (candidates.isEmpty()) {
            if (block instanceof net.minecraft.block.WallSignBlock
                    || block instanceof net.minecraft.block.WallBannerBlock) {
                for (BlockPos p : positions) {
                    BlockPos ip = p == null ? null : p.toImmutable();
                    SevenBuilderAddon.LOG.info(
                            "[batch] {} rejected at {} expected={} actual={} canPlace={} cooldown={}",
                            block, ip, expectedState, ip == null ? null : mc.world.getBlockState(ip),
                            ip != null && mc.world.canPlace(expectedState, ip,
                                    net.minecraft.block.ShapeContext.absent()),
                            ip != null && isOnCooldown(ip));
                }
            }
            return List.of();
        }

        int originalSlot = selectedSlot();
        boolean slotChanged = originalSlot != hb;

        if (slotChanged) {
            setSelectedSlot(hb);
            mc.getNetworkHandler().sendPacket(new UpdateSelectedSlotC2SPacket(hb));
        }

        List<BlockPos> placed = new ArrayList<>(Math.min(candidates.size(), allowed));

        // Hold sneak for the whole batch. A placement clicked against a barrel, chest, furnace or
        // other container normally opens its screen server-side, which blocks movement and every
        // later interaction; sneaking keeps the right-click a pure placement. One press/release per
        // batch is cheap and does not change the resulting block state.
        // Always tell the server. A local isSneaking flag can be stale (another feature may have
        // released the key server-side), and a chest only merges into a double chest when the
        // server sees shouldCancelInteraction() == true at the interact. Sending PRESS_SHIFT_KEY
        // unconditionally is idempotent and cheap.
        mc.player.setSneaking(true);
        mc.getNetworkHandler().sendPacket(new ClientCommandC2SPacket(
                mc.player, ClientCommandC2SPacket.Mode.PRESS_SHIFT_KEY));
        try {
            for (BlockPos pos : candidates) {
                if (getRemainingQuota() <= 0) break;
                if (yaw != null || pitch != null) {
                    float useYaw = yaw == null ? mc.player.getYaw() : yaw;
                    float usePitch = pitch == null ? mc.player.getPitch() : pitch;
                    mc.player.setYaw(useYaw);
                    mc.player.setPitch(usePitch);
                    mc.getNetworkHandler().sendPacket(
                            new PlayerMoveC2SPacket.LookAndOnGround(useYaw, usePitch, mc.player.isOnGround()));
                    if (block instanceof net.minecraft.block.BarrelBlock) {
                        SevenBuilderAddon.LOG.info(
                                "[cli] barrel look {} yaw={} pitch={} playerYaw={} playerPitch={} eye={} spaceEmpty={}",
                                pos, useYaw, usePitch, mc.player.getYaw(), mc.player.getPitch(),
                                mc.player.getEyePos(),
                                mc.world.isSpaceEmpty(mc.player, mc.player.getBoundingBox()));
                    }
                }
                BlockHitResult bhr = buildAirPlaceHit(pos, side, hitY);

                if (!sendSequencedInteract(Hand.MAIN_HAND, bhr)) break;

                posCooldown.put(pos, System.currentTimeMillis());

                placed.add(pos);
            }
        } finally {
            mc.player.setSneaking(false);
            mc.getNetworkHandler().sendPacket(new ClientCommandC2SPacket(
                    mc.player, ClientCommandC2SPacket.Mode.RELEASE_SHIFT_KEY));
        }

        if (slotChanged && selectedSlot() != originalSlot) {
            setSelectedSlot(originalSlot);
            mc.getNetworkHandler().sendPacket(new UpdateSelectedSlotC2SPacket(originalSlot));
        }

        return placed;
    }

    /**
     * Uses an item on an existing block by sending the look, optional sneak and interact packets
     * directly, without going through Meteor's rotation callback. This is the same proven packet
     * path as {@link #placeManyFromHotbarSlotState}: the server sees the exact look direction and,
     * for sneaking interactions, the PRESS_SHIFT_KEY command before the interact.
     *
     * @return true only when the interact packet was actually accepted by the shared limiter
     */
    public boolean useItemOnBlockDirect(BlockPos pos, Item item, Direction side, double hitFraction,
                                        boolean sneak) {
        return useItemOnBlockDirect(pos, item, -1, side, hitFraction, sneak);
    }

    /**
     * Same as {@link #useItemOnBlockDirect(BlockPos, Item, Direction, double, boolean)} but accepts
     * a preferred hotbar slot. The caller is responsible for moving the item into that slot.
     */
    public boolean useItemOnBlockDirect(BlockPos pos, Item item, int preferredHotbarSlot,
                                        Direction side, double hitFraction, boolean sneak) {
        if (mc.player == null || mc.world == null || mc.getNetworkHandler() == null
                || pos == null || item == null) {
            return false;
        }
        // A container/inventory screen would normally swallow block interactions; do not bypass it
        // with raw packets.
        if (mc.currentScreen != null) {
            SevenBuilderAddon.LOG.info("[use] fail screen item={} pos={}", item, pos);
            return false;
        }
        if (mc.world.getBlockState(pos).isAir()) {
            SevenBuilderAddon.LOG.info("[use] fail air item={} pos={}", item, pos);
            return false;
        }
        if (getRemainingQuota() <= 0) {
            SevenBuilderAddon.LOG.info("[use] fail quota item={} pos={}", item, pos);
            return false;
        }
        int hb = resolveHotbarItemSlot(item, preferredHotbarSlot);
        if (hb == -1) {
            SevenBuilderAddon.LOG.info("[use] fail hotbar item={} pos={} preferred={}", item, pos,
                    preferredHotbarSlot);
            return false;
        }

        int originalSlot = selectedSlot();
        boolean slotChanged = originalSlot != hb;
        if (slotChanged) {
            setSelectedSlot(hb);
            mc.getNetworkHandler().sendPacket(new UpdateSelectedSlotC2SPacket(hb));
        }

        Direction face = side == null ? Direction.UP : side;
        double y = pos.getY() + MathHelper.clamp(hitFraction, 0.05, 0.95);
        Vec3d hit = new Vec3d(pos.getX() + 0.5 + face.getOffsetX() * 0.49,
                y + face.getOffsetY() * 0.49,
                pos.getZ() + 0.5 + face.getOffsetZ() * 0.49);
        BlockHitResult bhr = new BlockHitResult(hit, face, pos.toImmutable(), false);

        // Send a real look packet first. Several item uses (bucket, flint and steel) do not depend
        // on rotation, but the server's placement context does, and sending it keeps every
        // interaction consistent with the batch placement path.
        Vec3d eye = mc.player.getEyePos();
        double dx = hit.x - eye.x;
        double dy = hit.y - eye.y;
        double dz = hit.z - eye.z;
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (MathHelper.atan2(dz, dx) * 180.0 / Math.PI) - 90.0f;
        float pitch = (float) (-(MathHelper.atan2(dy, horizontal) * 180.0 / Math.PI));
        mc.player.setYaw(yaw);
        mc.player.setPitch(pitch);
        mc.getNetworkHandler().sendPacket(
                new PlayerMoveC2SPacket.LookAndOnGround(yaw, pitch, mc.player.isOnGround()));

        // Always tell the server. Do not rely on the local isSneaking flag: the client may still
        // believe it is sneaking from an earlier action while the server has already reset it.
        boolean pressedShift = false;
        if (sneak) {
            mc.player.setSneaking(true);
            mc.getNetworkHandler().sendPacket(new ClientCommandC2SPacket(
                    mc.player, ClientCommandC2SPacket.Mode.PRESS_SHIFT_KEY));
            pressedShift = true;
        }

        boolean sent;
        try {
            sent = sendSequencedInteract(Hand.MAIN_HAND, bhr);
            // A water bucket is not used by the block-interaction path at all: BucketItem only
            // overrides Item.use(), which vanilla clients trigger with PlayerInteractItemC2SPacket
            // after the block interaction returns PASS. Without this second packet the server saw
            // 20 valid-looking interacts that did nothing.
            if (sent && needsItemUsePacket(item)) {
                sent = sendSequencedItemUse(Hand.MAIN_HAND, yaw, pitch);
            }
        } finally {
            if (pressedShift) {
                mc.player.setSneaking(false);
                mc.getNetworkHandler().sendPacket(new ClientCommandC2SPacket(
                        mc.player, ClientCommandC2SPacket.Mode.RELEASE_SHIFT_KEY));
            }
        }

        SevenBuilderAddon.LOG.info("[use] {} item={} pos={} side={} sneak={} slot={} changed={}",
                sent ? "sent" : "cancelled", item, pos, face, sneak, hb, slotChanged);

        if (slotChanged && selectedSlot() != originalSlot) {
            setSelectedSlot(originalSlot);
            mc.getNetworkHandler().sendPacket(new UpdateSelectedSlotC2SPacket(originalSlot));
        }
        return sent;
    }

    /** Items whose server-side action is {@code Item.use}, not {@code Item.useOnBlock}. */
    private boolean needsItemUsePacket(Item item) {
        return item == Items.WATER_BUCKET || item == Items.BUCKET
                || item == Items.POWDER_SNOW_BUCKET || item == Items.MILK_BUCKET;
    }

    private boolean sendSequencedItemUse(Hand hand, float yaw, float pitch) {
        if (mc.getNetworkHandler() == null) return false;
        try {
            if (mc.interactionManager != null && mc.world != null) {
                mc.interactionManager.sendSequencedPacket(
                        mc.world,
                        sequence -> new PlayerInteractItemC2SPacket(hand, sequence, yaw, pitch)
                );
            } else {
                mc.getNetworkHandler().sendPacket(
                        new PlayerInteractItemC2SPacket(hand, 0, yaw, pitch));
            }
            return true;
        } catch (Throwable t) {
            SevenBuilderAddon.LOG.warn("[use] item-use packet failed", t);
            return false;
        }
    }

    /**
     * Uses an item on an existing block, without requiring the target to be air. This is used to
     * merge a bottom/top slab into a double slab and to add candles to a candle block.
     */
    public boolean useBlockWithItem(BlockPos pos, Item item, Direction side, double hitFraction) {
        if (mc.player == null || mc.world == null || mc.getNetworkHandler() == null
                || pos == null || item == null) {
            return false;
        }
        if (getRemainingQuota() <= 0) return false;
        int hb = resolveHotbarItemSlot(item, findHotbarSlot(item));
        if (hb == -1) return false;

        int originalSlot = selectedSlot();
        boolean slotChanged = originalSlot != hb;
        if (slotChanged) {
            setSelectedSlot(hb);
            mc.getNetworkHandler().sendPacket(new UpdateSelectedSlotC2SPacket(hb));
        }

        Direction face = side == null ? Direction.UP : side;
        double y = pos.getY() + MathHelper.clamp(hitFraction, 0.05, 0.95);
        Vec3d hit = new Vec3d(pos.getX() + 0.5 + face.getOffsetX() * 0.49,
                y + face.getOffsetY() * 0.49,
                pos.getZ() + 0.5 + face.getOffsetZ() * 0.49);
        BlockHitResult bhr = new BlockHitResult(hit, face, pos.toImmutable(), false);
        boolean sent = sendSequencedInteract(Hand.MAIN_HAND, bhr);

        if (slotChanged && selectedSlot() != originalSlot) {
            setSelectedSlot(originalSlot);
            mc.getNetworkHandler().sendPacket(new UpdateSelectedSlotC2SPacket(originalSlot));
        }
        return sent;
    }

    /** Back-compat single placement; internally uses the burst. */
    public boolean tryPlace(BlockPos pos, Block block) {
        List<BlockPos> r = placeMany(Collections.singletonList(pos), block);
        return !r.isEmpty();
    }

    public boolean tryPlace(BlockPos pos, Block block, Direction side) {
        List<BlockPos> r = placeMany(Collections.singletonList(pos), block, side);
        return !r.isEmpty();
    }

    /* ================================ helpers =============================== */

    /** Returns the placement status for this position/block using the manager's safety checks. */
    public PlacementCheck checkPlacement(BlockPos pos, Block block) {
        return checkPlacement(pos, block == null ? null : block.getDefaultState());
    }

    /**
     * State-aware placement check. The expected state is what the server will try to place, so
     * support-dependent blocks are validated against the face they will actually attach to.
     */
    public PlacementCheck checkPlacement(BlockPos pos, BlockState state) {
        if (mc.world == null || mc.player == null || pos == null || state == null
                || state.isAir()) {
            return PlacementCheck.deny(PlacementDenyReason.INVALID_INPUT);
        }

        if (shouldStopForEating()) {
            return PlacementCheck.deny(PlacementDenyReason.EATING);
        }

        BlockState st = mc.world.getBlockState(pos);
        boolean isFluidBlock = st.getBlock() instanceof FluidBlock;
        if (!(st.isAir() || st.isReplaceable() || isFluidBlock)) {
            return PlacementCheck.deny(PlacementDenyReason.NOT_REPLACEABLE);
        }

        if (!inPlaceRange(pos)) {
            return PlacementCheck.deny(PlacementDenyReason.OUT_OF_RANGE);
        }

        if (isBlockedByEntity(pos)) {
            return PlacementCheck.deny(PlacementDenyReason.BLOCKED_BY_ENTITY);
        }

        if (!mc.world.canPlace(state, pos, ShapeContext.absent())) {
            return PlacementCheck.deny(PlacementDenyReason.WORLD_REJECTED);
        }

        return PlacementCheck.allow();
    }

    /**
     * Basic placeability check:
     * - world not null
     * - block at pos is air or replaceable
     * - within MAX_PLACE_RANGE from eye (squared distance to AABB)
     * - no non-spectator, alive entity occupying the block AABB
     * - world.canPlace(...) says yes
     */
    private boolean basicPlaceableCheck(BlockPos pos, Block block) {
        return checkPlacement(pos, block).placeable();
    }

    private List<BlockPos> collectPlaceablePositions(List<BlockPos> positions, Block block, int limit) {
        return collectPlaceablePositions(positions,
                block == null ? null : block.getDefaultState(), limit);
    }

    private List<BlockPos> collectPlaceablePositions(List<BlockPos> positions, BlockState state,
                                                     int limit) {
        if (positions == null || positions.isEmpty() || state == null || limit <= 0) return List.of();

        List<BlockPos> candidates = new ArrayList<>(Math.min(positions.size(), limit));
        final int cooldownMs = perPosCooldownMs();
        long now = System.currentTimeMillis();

        for (BlockPos raw : positions) {
            if (candidates.size() >= limit) break;
            if (raw == null) continue;

            BlockPos pos = raw.toImmutable();

            Long last = posCooldown.get(pos);
            if (last != null && (now - last) < cooldownMs) continue;
            if (!checkPlacement(pos, state).placeable()) continue;

            candidates.add(pos);
        }

        return candidates;
    }

    /** Hard range check: distance^2 from player eye position to the target block's AABB. */
    private boolean inPlaceRange(BlockPos pos) {
        if (mc.player == null || pos == null) return false;
        Vec3d eye = mc.player.getEyePos();
        Box box = new Box(pos);
        double dx = eye.x < box.minX ? box.minX - eye.x : eye.x > box.maxX ? eye.x - box.maxX : 0.0;
        double dy = eye.y < box.minY ? box.minY - eye.y : eye.y > box.maxY ? eye.y - box.maxY : 0.0;
        double dz = eye.z < box.minZ ? box.minZ - eye.z : eye.z > box.maxZ ? eye.z - box.maxZ : 0.0;
        return dx * dx + dy * dy + dz * dz <= PLACE_RANGE_SQ;
    }

    /**
     * Reject placing into an AABB currently occupied by collidable entities
     * (living, crystal, boats, minecarts).
     */
    public boolean isBlockedByEntity(BlockPos pos) {
        if (mc.world == null || pos == null) return true;
        Box box = new Box(pos);
        List<Entity> list = mc.world.getOtherEntities(
            null,
            box,
            this::isBlockingEntity
        );
        return !list.isEmpty();
    }

    private boolean isBlockingEntity(Entity e) {
        if (e == null) return false;
        if (e.isSpectator() || !e.isAlive() || e.isRemoved()) return false;
        return (e instanceof net.minecraft.entity.LivingEntity)
            || (e instanceof net.minecraft.entity.decoration.EndCrystalEntity)
            || (e instanceof net.minecraft.entity.vehicle.BoatEntity)
            || (e instanceof net.minecraft.entity.vehicle.AbstractMinecartEntity);
    }

    /* ── Helpers ─────────────────────────────────────────────────────────── */
    /** Returns 0..8 if found in hotbar, else -1. */
    private int findHotbarSlot(Block block) {
        if (mc.player == null) return -1;
        for (int i = 0; i < 9; i++) {
            ItemStack s = mc.player.getInventory().getStack(i);
            if (s.getItem() instanceof BlockItem bi && bi.getBlock() == block) return i;
        }
        return -1;
    }

    private int resolveHotbarBlockSlot(Block block, int requestedSlot) {
        if (mc.player == null || block == null) return -1;
        // Resolve by the item the block is placed with, not by the BlockItem's block identity.
        // Wall signs, wall banners, wall torches and redstone wall torches share their item with
        // the standing/original block: Blocks.DARK_OAK_WALL_SIGN.asItem() is the dark oak sign
        // item, whose BlockItem still points at Blocks.DARK_OAK_SIGN. Comparing BlockItem#getBlock
        // therefore rejected every wall-mounted placement even though the correct item was held.
        Item placementItem = block.asItem();
        if (placementItem == null || placementItem == Items.AIR) return -1;
        if (requestedSlot >= 0 && requestedSlot <= 8) {
            ItemStack stack = mc.player.getInventory().getStack(requestedSlot);
            if (stack.isOf(placementItem)) return requestedSlot;
        }
        return findHotbarSlot(placementItem);
    }

    private int findHotbarSlot(Item item) {
        if (mc.player == null || item == null) return -1;
        for (int i = 0; i < 9; i++) {
            if (mc.player.getInventory().getStack(i).isOf(item)) return i;
        }
        return -1;
    }

    private int resolveHotbarItemSlot(Item item, int requestedSlot) {
        if (mc.player == null || item == null) return -1;
        if (requestedSlot >= 0 && requestedSlot <= 8
            && mc.player.getInventory().getStack(requestedSlot).isOf(item)) {
            return requestedSlot;
        }
        return findHotbarSlot(item);
    }

    private void sendOffhandSwap() {
        mc.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
            PlayerActionC2SPacket.Action.SWAP_ITEM_WITH_OFFHAND, BlockPos.ORIGIN, Direction.DOWN));
    }

    private boolean sendSequencedInteract(Hand hand, BlockHitResult bhr) {
        if (mc.getNetworkHandler() == null || hand == null) return false;
        if (!canSendBlockInteractPacket()) return false;
        long cancelledBefore = cancelledInteractions;
        ownedBlockInteracts.set(ownedBlockInteracts.get() + 1);
        try {
            if (mc.interactionManager != null && mc.world != null) {
                mc.interactionManager.sendSequencedPacket(
                    mc.world,
                    sequence -> new PlayerInteractBlockC2SPacket(hand, bhr, sequence)
                );
            } else {
                mc.getNetworkHandler().sendPacket(new PlayerInteractBlockC2SPacket(hand, bhr, 0));
            }
            // The connection mixin may cancel the packet when the shared limiter is saturated.
            return cancelledInteractions == cancelledBefore;
        } finally {
            ownedBlockInteracts.set(ownedBlockInteracts.get() - 1);
        }
    }

    private BlockHitResult buildAirPlaceHit(BlockPos pos) {
        return buildAirPlaceHit(pos, null, null);
    }

    private BlockHitResult buildAirPlaceHit(BlockPos pos, Direction side) {
        return buildAirPlaceHit(pos, side, null);
    }

    private BlockHitResult buildAirPlaceHit(BlockPos pos, Direction side, Double hitY) {
        if (pos == null) {
            return new BlockHitResult(Vec3d.ZERO, Direction.UP, BlockPos.ORIGIN, false);
        }

        Vec3d eye = getPlacementEye(pos);
        if (side == null) {
            BlockHitTarget target = bestPlacementSupportHitToBlock(eye, pos);
            return resolveRealPlacementSupport(pos, target.direction(), target.hitPos(), hitY);
        }

        BlockHitTarget target = bestHitToBlockFace(eye, pos, side);
        return resolveRealPlacementSupport(pos, side, target.hitPos(), hitY);
    }

    private Vec3d getPlacementEye(BlockPos pos) {
        return mc.player != null ? mc.player.getEyePos() : Vec3d.ofCenter(pos);
    }

    private BlockHitResult resolveRealPlacementSupport(BlockPos destination, Direction packetSide,
                                                       Vec3d airPlaceHit, Double hitY) {
        Direction resolvedSide = packetSide == null ? Direction.UP : packetSide;
        Vec3d adjustedAirHit = airPlaceHit == null ? Vec3d.ZERO : airPlaceHit;
        if (hitY != null && destination != null) {
            adjustedAirHit = new Vec3d(adjustedAirHit.x, destination.getY() + hitY, adjustedAirHit.z);
        }
        if (mc.world == null || destination == null) {
            return new BlockHitResult(
                adjustedAirHit,
                resolvedSide,
                destination == null ? BlockPos.ORIGIN : destination,
                false
            );
        }

        BlockPos support = destination.offset(resolvedSide.getOpposite());
        if (!mc.world.isInBuildLimit(support)) {
            return new BlockHitResult(adjustedAirHit, resolvedSide, destination, false);
        }

        BlockState supportState = mc.world.getBlockState(support);
        if (supportState.isAir() || supportState.isReplaceable()) {
            return new BlockHitResult(adjustedAirHit, resolvedSide, destination, false);
        }

        Direction destinationFace = resolvedSide.getOpposite();
        BlockHitTarget destinationHit = bestHitToBlockFace(getPlacementEye(destination), destination, destinationFace);
        Vec3d baseHit = destinationHit.hitPos();
        if (hitY != null) {
            baseHit = new Vec3d(baseHit.x, destination.getY() + hitY, baseHit.z);
        }
        Vec3d sharedFaceHit = baseHit.add(Vec3d.of(destinationFace.getVector()).multiply(0.001D));
        return new BlockHitResult(sharedFaceHit, resolvedSide, support, false);
    }

    private BlockHitTarget bestPlacementSupportHitToBlock(Vec3d eye, BlockPos pos) {
        BlockHitTarget nearestDestinationFace = bestHitToBlock(eye, pos);
        return new BlockHitTarget(
            nearestDestinationFace.direction().getOpposite(),
            nearestDestinationFace.hitPos(),
            nearestDestinationFace.distanceSq()
        );
    }

    private BlockHitTarget bestHitToBlock(Vec3d eye, BlockPos pos) {
        if (eye == null || pos == null) {
            return new BlockHitTarget(Direction.UP, Vec3d.ZERO, Double.POSITIVE_INFINITY);
        }

        double minX = pos.getX();
        double minY = pos.getY();
        double minZ = pos.getZ();
        double maxX = minX + 1.0D;
        double maxY = minY + 1.0D;
        double maxZ = minZ + 1.0D;
        return closestHitToBox(eye.x, eye.y, eye.z, minX, minY, minZ, maxX, maxY, maxZ);
    }

    private BlockHitTarget bestHitToBlockFace(Vec3d eye, BlockPos pos, Direction side) {
        if (eye == null || pos == null) {
            Direction resolvedSide = side == null ? Direction.UP : side;
            return new BlockHitTarget(resolvedSide, Vec3d.ZERO, Double.POSITIVE_INFINITY);
        }

        Direction resolvedSide = side == null ? Direction.UP : side;
        double minX = pos.getX();
        double minY = pos.getY();
        double minZ = pos.getZ();
        double maxX = minX + 1.0D;
        double maxY = minY + 1.0D;
        double maxZ = minZ + 1.0D;
        return hitOnFace(eye.x, eye.y, eye.z, minX, minY, minZ, maxX, maxY, maxZ, resolvedSide);
    }

    private BlockHitTarget closestHitToBox(double x, double y, double z,
                                           double minX, double minY, double minZ,
                                           double maxX, double maxY, double maxZ) {
        BlockHitTarget best = null;
        for (Direction direction : Direction.values()) {
            best = closerHit(best, hitOnFace(x, y, z, minX, minY, minZ, maxX, maxY, maxZ, direction));
        }
        return best == null ? new BlockHitTarget(Direction.UP, Vec3d.ZERO, Double.POSITIVE_INFINITY) : best;
    }

    private BlockHitTarget closerHit(BlockHitTarget best, BlockHitTarget candidate) {
        if (best == null) return candidate;
        if (candidate == null) return best;
        return candidate.distanceSq() < best.distanceSq() ? candidate : best;
    }

    private BlockHitTarget hitOnFace(double x, double y, double z,
                                     double minX, double minY, double minZ,
                                     double maxX, double maxY, double maxZ,
                                     Direction side) {
        Direction resolvedSide = side == null ? Direction.UP : side;
        double inset = 0.001D;
        double clampInset = 0.05D;
        double hitX;
        double hitY;
        double hitZ;

        switch (resolvedSide) {
            case DOWN -> {
                hitX = MathHelper.clamp(x, minX + clampInset, maxX - clampInset);
                hitY = minY + inset;
                hitZ = MathHelper.clamp(z, minZ + clampInset, maxZ - clampInset);
            }
            case UP -> {
                hitX = MathHelper.clamp(x, minX + clampInset, maxX - clampInset);
                hitY = maxY - inset;
                hitZ = MathHelper.clamp(z, minZ + clampInset, maxZ - clampInset);
            }
            case NORTH -> {
                hitX = MathHelper.clamp(x, minX + clampInset, maxX - clampInset);
                hitY = MathHelper.clamp(y, minY + clampInset, maxY - clampInset);
                hitZ = minZ + inset;
            }
            case SOUTH -> {
                hitX = MathHelper.clamp(x, minX + clampInset, maxX - clampInset);
                hitY = MathHelper.clamp(y, minY + clampInset, maxY - clampInset);
                hitZ = maxZ - inset;
            }
            case WEST -> {
                hitX = minX + inset;
                hitY = MathHelper.clamp(y, minY + clampInset, maxY - clampInset);
                hitZ = MathHelper.clamp(z, minZ + clampInset, maxZ - clampInset);
            }
            case EAST -> {
                hitX = maxX - inset;
                hitY = MathHelper.clamp(y, minY + clampInset, maxY - clampInset);
                hitZ = MathHelper.clamp(z, minZ + clampInset, maxZ - clampInset);
            }
            default -> {
                hitX = MathHelper.clamp(x, minX + clampInset, maxX - clampInset);
                hitY = maxY - inset;
                hitZ = MathHelper.clamp(z, minZ + clampInset, maxZ - clampInset);
            }
        }

        Vec3d hitPos = new Vec3d(hitX, hitY, hitZ);
        return new BlockHitTarget(resolvedSide, hitPos, distanceSqToPoint(x, y, z, hitX, hitY, hitZ));
    }

    private double distanceSqToPoint(double x, double y, double z, double pointX, double pointY, double pointZ) {
        double dx = x - pointX;
        double dy = y - pointY;
        double dz = z - pointZ;
        return dx * dx + dy * dy + dz * dz;
    }

    /* ── Hit face helper (kept for possible non-airplace use) ─────────────── */
    /**
     * Chooses a face pointing roughly toward the player.
     * Currently unused for OFF_HAND airplace (we hardcode UP there), but left for potential vanilla-style paths.
     */
    private Direction faceTowardPlayer(BlockPos pos) {
        if (mc.player == null) return Direction.DOWN;
        Vec3d eye = mc.player.getEyePos();
        Vec3d center = Vec3d.ofCenter(pos);
        Vec3d delta = center.subtract(eye);
        Direction dir = Direction.getFacing(delta.x, delta.y, delta.z);
        return dir == null ? Direction.DOWN : dir;
    }

    private boolean stacksSameItem(ItemStack a, ItemStack b) {
        if (a == null || b == null) return false;
        if (a.isEmpty() && b.isEmpty()) return true;
        if (a.isEmpty() || b.isEmpty()) return false;
        return a.getItem() == b.getItem();
    }

    private int selectedSlot() {
        return mc.player.getInventory().selectedSlot;
    }

    private void setSelectedSlot(int slot) {
        mc.player.getInventory().selectedSlot = slot;
    }

    private boolean shouldStopForEating() {
        if (mc.player == null) return false;
        if (!mc.player.isUsingItem()) return false;
        ItemStack active = mc.player.getActiveItem();
        if (active == null || active.isEmpty()) return false;
        UseAction action = active.getUseAction();
        if (action == UseAction.EAT || action == UseAction.DRINK) return true;
        return active.contains(DataComponentTypes.FOOD);
    }

    /* ── Optional vanilla fallback (unused under your “no fallback” policy) ─ */
    public boolean vanillaPlaceAgainstAnyNeighbor(BlockPos target, Block block) {
        if (shouldStopForEating()) return false;
        if (mc.world == null) return false;
        for (Direction side : Direction.values()) {
            if (vanillaPlaceAgainst(target, side, block)) return true;
        }
        return false;
    }

    private boolean vanillaPlaceAgainst(BlockPos target, Direction side, Block block) {
        if (shouldStopForEating()) return false;
        if (mc.player == null || mc.interactionManager == null || mc.world == null) return false;

        BlockPos neighbor = target.offset(side.getOpposite()); // click neighbor face that points to target
        BlockState ns = mc.world.getBlockState(neighbor);
        if (ns.getCollisionShape(mc.world, neighbor).isEmpty()) return false; // need something solid to click

        Vec3d hit = Vec3d.ofCenter(target).add(Vec3d.of(side.getVector()).multiply(0.5));
        BlockHitResult bhr = new BlockHitResult(hit, side, neighbor, false);

        var res = mc.interactionManager.interactBlock(mc.player, Hand.MAIN_HAND, bhr);
        return res.isAccepted();
    }

    /**
     * Air-interact at given positions using the provided item (hotbar/offhand).
     * Respects action limit and place range; performs the same offhand-swap flow as placeMany.
     */
    public List<BlockPos> airInteractMany(List<BlockPos> positions, Item item) {
        return airInteractManyFromSlot(positions, item, findHotbarSlot(item), false);
    }

    public List<BlockPos> airInteractManyFromSlot(List<BlockPos> positions, Item item, int hotbarSlot, boolean preferOffhand) {
        if (positions == null || positions.isEmpty()) return List.of();
        List<BlockHitResult> hits = new ArrayList<>(positions.size());
        for (BlockPos raw : positions) {
            if (raw == null) continue;
            hits.add(new BlockHitResult(Vec3d.ofCenter(raw), Direction.UP, raw.toImmutable(), false));
        }
        return airInteractManyHitsFromSlot(hits, item, hotbarSlot, preferOffhand);
    }

    public List<BlockPos> airInteractManyHits(List<BlockHitResult> hits, Item item) {
        return airInteractManyHitsFromSlot(hits, item, findHotbarSlot(item), false);
    }

    public List<BlockPos> airInteractManyHitsFromSlot(List<BlockHitResult> hits, Item item, int hotbarSlot, boolean preferOffhand) {
        if (mc.player == null || mc.world == null || mc.getNetworkHandler() == null) return List.of();
        if (hits == null || hits.isEmpty() || item == null) return List.of();
        if (shouldStopForEating()) return List.of();

        Hand useHand = null;
        int slot = resolveHotbarItemSlot(item, hotbarSlot);

        ItemStack offhandStack = mc.player.getOffHandStack();
        boolean offhandHasItem = offhandStack.isOf(item);
        boolean useOffhandPath = preferOffhand || (slot == -1 && offhandHasItem);

        if (useOffhandPath && offhandHasItem) {
            useHand = Hand.OFF_HAND;
        } else if (slot != -1) {
            useHand = useOffhandPath ? Hand.OFF_HAND : Hand.MAIN_HAND;
        }

        if (useHand == null && offhandHasItem) {
            useHand = Hand.OFF_HAND;
        }

        if (useHand == null) return List.of();

        int allowed = Math.max(0, getRemainingQuota());
        if (allowed == 0) return List.of();

        // Snapshot selection/offhand similar to placeMany
        int originalSlot = selectedSlot();
        ItemStack offhandSnapshot = mc.player.getOffHandStack().copy();
        boolean slotChanged = slot != -1 && originalSlot != slot;

        if (slotChanged) {
            setSelectedSlot(slot);
            mc.getNetworkHandler().sendPacket(new UpdateSelectedSlotC2SPacket(slot));
        }

        boolean swapped = false;
        if (useHand == Hand.OFF_HAND && !offhandHasItem) {
            sendOffhandSwap();
            swapped = true;
        }

        List<BlockPos> sent = new ArrayList<>(Math.min(hits.size(), allowed));
        for (BlockHitResult hit : hits) {
            if (sent.size() >= allowed || getRemainingQuota() <= 0) break;
            if (hit == null) continue;

            BlockPos pos = hit.getBlockPos();
            if (pos == null) continue;
            pos = pos.toImmutable();
            if (!mc.world.isInBuildLimit(pos) || !inPlaceRange(pos)) continue;

            if (!sendSequencedInteract(useHand, hit)) break;
            sent.add(pos);
        }

        if (swapped) sendOffhandSwap();

        if (slotChanged && selectedSlot() != originalSlot) {
            setSelectedSlot(originalSlot);
            mc.getNetworkHandler().sendPacket(new UpdateSelectedSlotC2SPacket(originalSlot));
        }

        if (swapped && !stacksSameItem(mc.player.getOffHandStack(), offhandSnapshot)) {
            sendOffhandSwap();
            if (slotChanged && selectedSlot() != originalSlot) {
                setSelectedSlot(originalSlot);
                mc.getNetworkHandler().sendPacket(new UpdateSelectedSlotC2SPacket(originalSlot));
            }
        }

        return sent;
    }

    private void pruneOldPacketsLocked(long now) {
        long cutoff = now - HUD_SECOND_WINDOW_MS;
        while (!blockInteractPackets.isEmpty() && blockInteractPackets.peekFirst() <= cutoff) {
            blockInteractPackets.removeFirst();
        }
    }

    private int countPacketsSinceLocked(long now, int windowMs) {
        long cutoff = now - windowMs;
        int count = 0;
        for (long packetTime : blockInteractPackets) {
            if (packetTime > cutoff) count++;
        }
        return count;
    }
}
