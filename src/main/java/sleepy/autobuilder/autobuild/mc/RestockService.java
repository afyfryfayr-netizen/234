package sleepy.autobuilder.autobuild.mc;

import net.minecraft.client.MinecraftClient;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemStack;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.util.math.BlockPos;
import sleepy.autobuilder.SevenBuilderAddon;
import sleepy.autobuilder.autobuild.TravelMode;
import sleepy.autobuilder.autobuild.core.BlockKey;
import sleepy.autobuilder.autobuild.core.RestockPlanner;
import sleepy.autobuilder.autobuild.storage.StorageEntry;
import sleepy.autobuilder.autobuild.storage.StorageManager;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Executes a real stash run: travel to configured stashes, inspect actual container slots, use the
 * pure {@link RestockPlanner} to choose loose stacks and shulker boxes, withdraw them through the
 * container screen, and report exactly what was collected.
 */
public final class RestockService {
    public enum Phase { IDLE, TRAVEL, OPENING, APPROACH, PLAN, WITHDRAW, CLOSE, WAIT_CLOSED, NEXT, WAIT_GROUND, DONE, FAILED }

    public record Policy(
            TravelMode travelMode,
            int travelTimeoutTicks,
            int travelRetries,
            int travelStallGraceTicks,
            double arrivalDistance,
            boolean acceptElytraTerms,
            double elytraMinDistance,
            double stashRadius,
            int openTimeoutTicks,
            int withdrawPerTick,
            int reserveSlots,
            boolean restockShulkers,
            int maxCarriedShulkers,
            int twoStackThreshold,
            int preferredFillPercent,
            boolean preferFullShulkers,
            boolean preferPartialShulkers,
            boolean exactStackCollection,
            boolean preferExactStackCollection,
            List<String> materialPriority,
            Map<String, Integer> layerNeeds
    ) {
        public Policy {
            withdrawPerTick = Math.max(1, withdrawPerTick);
            reserveSlots = Math.max(0, reserveSlots);
            stashRadius = Math.max(1.0, Math.min(32.0, stashRadius));
            travelStallGraceTicks = Math.max(20, travelStallGraceTicks);
            materialPriority = materialPriority == null ? List.of() : List.copyOf(materialPriority);
            Map<String, Integer> normalisedNeeds = new LinkedHashMap<>();
            if (layerNeeds != null) {
                for (Map.Entry<String, Integer> entry : layerNeeds.entrySet()) {
                    if (entry.getKey() == null || entry.getValue() == null || entry.getValue() <= 0) continue;
                    normalisedNeeds.merge(BlockKey.normalise(entry.getKey()), entry.getValue(), Integer::sum);
                }
            }
            layerNeeds = Map.copyOf(normalisedNeeds);
        }

        /**
         * How many free inventory slots a stash stop should open up before withdrawing. The
         * inventory is small (36 slots) and a single layer can need far more than that, so a
         * trip that only tops up one or two free slots cannot fetch the missing materials and
         * immediately reports "inventory full". Later-layer stacks are deposited at the current
         * chest to make room; they stay available for the next trip.
         */
        public int roomTargetSlots() {
            return Math.min(16, Math.max(reserveSlots + 2, 12));
        }
    }

    private static final MinecraftClient mc = MinecraftClient.getInstance();

    private final ContainerService container = new ContainerService();
    private final TravelService travel = new TravelService();

    private boolean active;
    private boolean done;
    private boolean success;
    private Phase phase = Phase.IDLE;
    private int phaseTicks;
    private int stashIndex;
    private Map<String, Integer> wanted = new LinkedHashMap<>();
    private Map<String, Integer> remaining = new LinkedHashMap<>();
    private Map<String, Integer> beforeLoose = new LinkedHashMap<>();
    private Map<String, Integer> beforeShulker = new LinkedHashMap<>();
    private Map<String, Integer> collected = new LinkedHashMap<>();
    private Map<String, Integer> shulkerCredit = new LinkedHashMap<>();
    /**
     * Wanted types that a storage container actually offered during this trip, whether or not they
     * ended up in the inventory. A full inventory must not be mistaken for "the chests have none",
     * which previously silenced a material for ten minutes even though it was sitting in a chest.
     */
    private final Map<String, Integer> offered = new LinkedHashMap<>();
    private List<StorageEntry> stashes = List.of();
    private List<Integer> withdrawQueue = List.of();
    private int withdrawIndex;
    private int shulkersWithdrawn;
    private BlockPos approachTarget;
    private String message = "";
    private String error = "";
    private final List<String> skipped = new ArrayList<>();
    private final Set<Integer> depositTried = new HashSet<>();
    private int depositSettleTicks;
    private int depositSlot = -1;
    private int depositCount;
    private int depositedStacks;
    private int openAttempts;

    public boolean start(Map<String, Integer> wanted, List<StorageEntry> stashEntries, Policy policy) {
        if (active) return false;
        this.wanted = normalise(wanted);
        this.remaining = new LinkedHashMap<>(this.wanted);
        if (this.wanted.isEmpty()) {
            error = "nothing to restock";
            return false;
        }
        if (mc.world == null) {
            error = "not in a world";
            return false;
        }
        String dimension = mc.world.getRegistryKey().getValue().toString();
        List<StorageEntry> usable = new ArrayList<>();
        this.skipped.clear();
        if (stashEntries != null) {
            for (StorageEntry entry : stashEntries) {
                if (entry == null || !entry.enabled) continue;
                if (!entry.dimensionMatches(dimension)) {
                    skipped.add("storage '" + entry.name + "' is in " + entry.shortDimension());
                    StorageManager.get().recordFailure(entry.id, "skipped: wrong dimension");
                    continue;
                }
                if (!mc.world.isInBuildLimit(entry.pos())) {
                    skipped.add("storage '" + entry.name + "' is outside the world build height");
                    StorageManager.get().recordFailure(entry.id, "skipped: outside world build height");
                    continue;
                }
                // If the chunk is loaded AND the storage is near the player, an exact storage
                // entry must still point at a real, supported container. Do not spend a long trip
                // on a stale/hard-coded coordinate. Distant chunks are deliberately not validated
                // here: a client can keep a chunk reference while its blocks are not yet populated
                // (notably right after a teleport), which previously marked every real chest as
                // stale before the trip even started. Arrival/open still validates for real.
                boolean nearby = mc.player != null
                        && mc.player.getBlockPos().getSquaredDistance(entry.pos()) <= 64L * 64L;
                if (entry.exactContainer && nearby && ContainerService.isChunkLoaded(entry.pos())
                        && !container.isSupportedContainer(entry.pos())) {
                    String reason = "no supported container at " + entry.pos().toShortString()
                            + " (stale or changed storage)";
                    skipped.add("storage '" + entry.name + "': " + reason);
                    StorageManager.get().recordFailure(entry.id, reason);
                    continue;
                }
                usable.add(entry);
            }
        }
        if (usable.isEmpty()) {
            if (stashEntries == null || stashEntries.isEmpty()) {
                error = "no storage waypoints configured";
            } else if (!skipped.isEmpty()) {
                error = skipped.getFirst();
            } else {
                error = "no enabled storage waypoint is in the current dimension (" + dimension + ")";
            }
            return false;
        }
        this.stashes = usable;
        this.beforeLoose = InventoryService.looseCounts();
        this.beforeShulker = InventoryService.shulkerContentsCounts();
        this.collected = new LinkedHashMap<>();
        this.shulkerCredit = new LinkedHashMap<>();
        this.offered.clear();
        this.shulkersWithdrawn = 0;
        this.stashIndex = 0;
        this.withdrawQueue = List.of();
        this.withdrawIndex = 0;
        this.approachTarget = null;
        this.depositTried.clear();
        this.depositSettleTicks = 0;
        this.depositSlot = -1;
        this.depositCount = 0;
        this.depositedStacks = 0;
        this.message = "";
        this.error = "";
        this.done = false;
        this.success = false;
        this.active = true;
        this.phase = Phase.TRAVEL;
        this.phaseTicks = 0;
        beginStash(policy);
        return true;
    }

    public void tick(Policy policy) {
        if (!active) return;
        phaseTicks++;
        if (mc.player == null || mc.world == null) {
            fail("left the world");
            return;
        }
        if (mc.player.isDead()) {
            fail("player died during restocking");
            return;
        }
        switch (phase) {
            case TRAVEL -> {
                TravelService.Status status = travel.tick();
                switch (status.result()) {
                    case ARRIVED -> {
                        StorageEntry entry = currentStash();
                        if (entry == null) {
                            nextStash(policy);
                            return;
                        }
                        // Travel can finish while the player is still falling (elytra flight was
                        // stopped but the ground was not reached). Opening a chest from mid-air is
                        // not reliable, so land first and re-enter the arrival flow.
                        if (airborne()) {
                            travel.cancel();
                            phase = Phase.WAIT_GROUND;
                            phaseTicks = 0;
                            return;
                        }
                        if (entry.exactContainer && !container.canReach(entry.pos())) {
                            if (!startApproach(entry, entry.pos(), policy)) nextStash(policy);
                            return;
                        }
                        StorageManager.get().markVisited(entry.id);
                        phase = Phase.OPENING;
                        phaseTicks = 0;
                    }
                    case FAILED -> {
                        StorageEntry entry = currentStash();
                        if (entry != null) {
                            StorageManager.get().recordFailure(entry.id, "travel failed: " + status.message());
                            skipped.add("could not reach storage '" + entry.name + "': " + status.message());
                        }
                        nextStash(policy);
                    }
                    default -> {
                    }
                }
            }
            case OPENING -> {
                StorageEntry stash = currentStash();
                if (stash == null) {
                    nextStash(policy);
                    return;
                }
                if (container.isOpening()) {
                    ContainerService.OpenResult result = container.tickOpen();
                    if (result == ContainerService.OpenResult.OPENED) {
                        StorageManager.get().markVisited(stash.id);
                        phase = Phase.PLAN;
                        phaseTicks = 0;
                    } else if (result == ContainerService.OpenResult.FAILED) {
                        // A single missed use packet on a laggy integrated server must not write off
                        // a storage chest that was reachable moments ago. Re-aim once before moving
                        // on; the screen check inside beginOpen prevents a second use when the first
                        // open finally arrives.
                        if (openAttempts++ < 1) {
                            return;
                        }
                        StorageManager.get().recordFailure(stash.id, "could not open: " + container.error());
                        skipped.add("storage '" + stash.name + "': " + container.error());
                        nextStash(policy);
                    }
                } else if (stash.exactContainer) {
                    if (!openAt(stash, stash.pos(), policy)) nextStash(policy);
                } else {
                    // General waypoint: find the real container around the waypoint first. It may be
                    // outside interaction reach, so walk to it (never elytra for a <=32 block hop).
                    BlockPos target = container.findNearestContainer(stash.pos(), policy.stashRadius());
                    if (target == null) {
                        String reason = "no container found within "
                                + String.format("%.1f", policy.stashRadius()) + " blocks";
                        StorageManager.get().recordFailure(stash.id, reason);
                        skipped.add("storage '" + stash.name + "': " + reason);
                        nextStash(policy);
                    } else if (container.canReach(target)) {
                        if (!openAt(stash, target, policy)) nextStash(policy);
                    } else {
                        BlockPos walkTarget = TravelService.standableBeside(target, 2);
                        if (walkTarget == null) walkTarget = TravelService.standableNear(target, 2);
                        if (walkTarget == null) walkTarget = target;
                        TravelService.StartResult result = travel.start(walkTarget, TravelMode.WALK, 1.5,
                                Math.min(400, Math.max(60, policy.travelTimeoutTicks())), 1,
                                policy.acceptElytraTerms(), policy.elytraMinDistance(),
                                policy.travelStallGraceTicks());
                        switch (result) {
                            case STARTED -> {
                                approachTarget = target;
                                phase = Phase.APPROACH;
                                phaseTicks = 0;
                            }
                            case ALREADY_THERE -> {
                                if (!openAt(stash, target, policy)) nextStash(policy);
                            }
                            case FAILED -> {
                                StorageManager.get().recordFailure(stash.id,
                                        "could not approach container: " + travel.error());
                                skipped.add("storage '" + stash.name + "': could not approach container at "
                                        + target.toShortString() + ": " + travel.error());
                                nextStash(policy);
                            }
                        }
                    }
                }
            }
            case APPROACH -> {
                TravelService.Status status = travel.tick();
                if (status.result() == TravelService.TickResult.ARRIVED) {
                    StorageEntry entry = currentStash();
                    if (entry == null) {
                        nextStash(policy);
                        return;
                    }
                    BlockPos target = approachTarget;
                    approachTarget = null;
                    if (target == null || !container.canReach(target)) {
                        String reason = "reached the waypoint but the container is still out of reach";
                        StorageManager.get().recordFailure(entry.id, reason);
                        skipped.add("storage '" + entry.name + "': " + reason);
                        nextStash(policy);
                    } else if (openAt(entry, target, policy)) {
                        phase = Phase.OPENING;
                        phaseTicks = 0;
                    } else {
                        nextStash(policy);
                    }
                } else if (status.result() == TravelService.TickResult.FAILED) {
                    StorageEntry entry = currentStash();
                    String reason = "could not approach container: " + status.message();
                    if (entry != null) {
                        StorageManager.get().recordFailure(entry.id, reason);
                        skipped.add("storage '" + entry.name + "': " + reason);
                    }
                    approachTarget = null;
                    nextStash(policy);
                }
            }
            case PLAN -> {
                // A full inventory is the common case after several layers. Before planning a
                // withdrawal, move unrelated block stacks back into the open container. This frees
                // real slots without dropping anything, and the materials stay available for a
                // later trip. Items the current layer still needs are never deposited.
                if (makeRoom(policy)) return;
                planWithdrawals(policy);
                if (withdrawQueue.isEmpty()) {
                    StorageEntry entry = currentStash();
                    if (entry != null) skipped.add("storage '" + entry.name + "' had nothing useful");
                    phase = Phase.CLOSE;
                    phaseTicks = 0;
                } else {
                    phase = Phase.WITHDRAW;
                    phaseTicks = 0;
                }
            }
            case WITHDRAW -> {
                if (!container.isOpen()) {
                    StorageEntry entry = currentStash();
                    if (entry != null) StorageManager.get().recordFailure(entry.id, "container closed during withdrawal");
                    skipped.add("container closed during withdrawal");
                    nextStash(policy);
                    return;
                }
                boolean noRoom = false;
                int moved = 0;
                while (withdrawIndex < withdrawQueue.size() && moved < policy.withdrawPerTick()) {
                    int slot = withdrawQueue.get(withdrawIndex++);
                    ItemStack stack = slot < container.handler().slots.size() ? container.handler().getSlot(slot).getStack() : ItemStack.EMPTY;
                    if (stack.isEmpty()) continue;
                    String id = McStates.itemId(stack.getItem());
                    if (InventoryService.freeSlots() <= policy.reserveSlots() && !canMergeIntoPlayer(stack)) {
                        // No empty slot and no partial stack that can absorb this item. A quick
                        // move would leave the stack in the chest and burn ticks on every entry.
                        noRoom = true;
                        break;
                    }
                    if (policy.restockShulkers() && McStates.isShulker(stack) && id != null) {
                        int credit = 0;
                        for (Map.Entry<String, Integer> entry : InventoryService.contents(stack).entrySet()) {
                            if (remaining.containsKey(entry.getKey())) {
                                credit += entry.getValue();
                            }
                        }
                        if (credit > 0) shulkersWithdrawn++;
                    }
                    if (container.quickMove(slot)) moved++;
                }
                if (noRoom) skipped.add("inventory full during withdrawal");
                if (noRoom || withdrawIndex >= withdrawQueue.size()) {
                    phase = Phase.CLOSE;
                    phaseTicks = 0;
                } else if (phaseTicks > 1200) {
                    StorageEntry entry = currentStash();
                    if (entry != null) StorageManager.get().recordFailure(entry.id, "withdrawal timed out");
                    skipped.add("timed out withdrawing from storage '" + (entry == null ? "?" : entry.name) + "'");
                    phase = Phase.CLOSE;
                    phaseTicks = 0;
                }
            }
            case CLOSE -> {
                if (container.isOpen()) {
                    container.close();
                    phase = Phase.WAIT_CLOSED;
                    phaseTicks = 0;
                } else {
                    phase = Phase.WAIT_CLOSED;
                    phaseTicks = 0;
                }
            }
            case WAIT_CLOSED -> {
                if (mc.currentScreen == null) {
                    updateCollected();
                    if (satisfied()) {
                        finish(true, "restock complete");
                    } else {
                        nextStash(policy);
                    }
                } else if (phaseTicks > 80) {
                    fail("container screen did not close");
                }
            }
            case WAIT_GROUND -> {
                // Landing is a real phase: a restock trip may arrive above a chest while still
                // falling. Wait for a stable ground contact instead of opening from the air and
                // then silently failing the approach. A player cannot remain airborne forever, so
                // a long timeout indicates a stuck elytra loop or a lethal drop; report it clearly.
                if (!airborne()) {
                    beginStash(policy);
                    return;
                }
                if (phaseTicks > 600) {
                    StorageEntry entry = currentStash();
                    String reason = "did not land before opening storage"
                            + (entry == null ? "" : " '" + entry.name + "'")
                            + " (onGround=" + mc.player.isOnGround()
                            + ", fallFlying=" + mc.player.isFallFlying() + ")";
                    if (entry != null) StorageManager.get().recordFailure(entry.id, reason);
                    skipped.add(reason);
                    nextStash(policy);
                }
            }
            case NEXT -> {
                if (stashIndex >= stashes.size()) {
                    String summary = remaining.isEmpty()
                            ? "restock complete"
                            : "stashes exhausted with items still missing";
                    if (!remaining.isEmpty() && !skipped.isEmpty()) {
                        summary += " (" + skipped.getFirst() + ")";
                    }
                    finish(remaining.isEmpty(), summary);
                } else {
                    beginStash(policy);
                }
            }
            default -> {
            }
        }
    }

    private void beginStash(Policy policy) {
        if (stashIndex >= stashes.size()) {
            String summary = remaining.isEmpty() ? "restock complete" : "storage waypoints exhausted";
            if (!remaining.isEmpty() && !skipped.isEmpty()) summary += " (" + skipped.getFirst() + ")";
            finish(remaining.isEmpty(), summary);
            return;
        }
        StorageEntry stash = stashes.get(stashIndex);
        if (mc.player == null) {
            fail("not in a world");
            return;
        }
        openAttempts = 0;
        double distance = mc.player.getPos().distanceTo(net.minecraft.util.math.Vec3d.ofCenter(stash.pos()));
        double arrival = Math.max(2.5, policy.arrivalDistance());
        if (distance <= Math.max(3.5, arrival)) {
            if (airborne()) {
                travel.cancel();
                phase = Phase.WAIT_GROUND;
                phaseTicks = 0;
                return;
            }
            if (stash.exactContainer && !container.canReach(stash.pos())) {
                if (!startApproach(stash, stash.pos(), policy)) nextStash(policy);
                return;
            }
            if (!openAt(stash, stash.pos(), policy)) nextStash(policy);
            return;
        }

        BlockPos travelTarget = stash.pos();
        if (stash.exactContainer) {
            BlockPos standable = TravelService.standableBeside(stash.pos(), 2);
            if (standable == null) standable = TravelService.standableNear(stash.pos(), 2);
            if (standable != null) travelTarget = standable;
        }
        TravelService.StartResult result = travel.start(travelTarget, policy.travelMode(), arrival,
                policy.travelTimeoutTicks(), policy.travelRetries(), policy.acceptElytraTerms(),
                policy.elytraMinDistance(), policy.travelStallGraceTicks());
        switch (result) {
            case STARTED -> {
                phase = Phase.TRAVEL;
                phaseTicks = 0;
            }
            case ALREADY_THERE -> {
                if (airborne()) {
                    travel.cancel();
                    phase = Phase.WAIT_GROUND;
                    phaseTicks = 0;
                    return;
                }
                StorageManager.get().markVisited(stash.id);
                if (stash.exactContainer && !container.canReach(stash.pos())) {
                    if (!startApproach(stash, stash.pos(), policy)) nextStash(policy);
                } else {
                    phase = Phase.OPENING;
                    phaseTicks = 0;
                }
            }
            case FAILED -> {
                StorageManager.get().recordFailure(stash.id, "travel failed: " + travel.error());
                skipped.add("could not travel to storage '" + stash.name + "': " + travel.error());
                nextStash(policy);
            }
        }
    }

    /**
     * Starts a short local walk to a standable position beside an exact container. This is always
     * walking, never elytra, and never travels to the container block itself.
     */
    private boolean startApproach(StorageEntry stash, BlockPos containerPos, Policy policy) {
        if (container.canReach(containerPos)) return openAt(stash, containerPos, policy);
        BlockPos standable = TravelService.standableBeside(containerPos, 2);
        if (standable == null) {
            String reason = "no standable floor position beside the container at "
                    + containerPos.toShortString();
            StorageManager.get().recordFailure(stash.id, reason);
            skipped.add("storage '" + stash.name + "': " + reason);
            return false;
        }
        TravelService.StartResult result = travel.start(standable, TravelMode.WALK, 1.5,
                Math.min(400, Math.max(60, policy.travelTimeoutTicks())), 1,
                policy.acceptElytraTerms(), policy.elytraMinDistance(),
                policy.travelStallGraceTicks());
        switch (result) {
            case STARTED -> {
                approachTarget = containerPos;
                phase = Phase.APPROACH;
                phaseTicks = 0;
                return true;
            }
            case ALREADY_THERE -> {
                return openAt(stash, containerPos, policy);
            }
            case FAILED -> {
                String reason = "could not approach container: " + travel.error();
                StorageManager.get().recordFailure(stash.id, reason);
                skipped.add("storage '" + stash.name + "': " + reason);
                return false;
            }
            default -> {
                return false;
            }
        }
    }

    private boolean airborne() {
        return mc.player != null && (mc.player.isFallFlying() || !mc.player.isOnGround());
    }

    private boolean openAt(StorageEntry stash, BlockPos pos, Policy policy) {
        if (stash == null || pos == null) return false;
        if (!container.beginOpen(pos, policy.openTimeoutTicks())) {
            String reason = "could not open: " + container.error();
            StorageManager.get().recordFailure(stash.id, reason);
            skipped.add("storage '" + stash.name + "': " + reason);
            return false;
        }
        depositTried.clear();
        depositSettleTicks = 0;
        depositSlot = -1;
        depositCount = 0;
        phase = Phase.OPENING;
        phaseTicks = 0;
        return true;
    }

    private void nextStash(Policy policy) {
        if (container.isOpen() || container.isOpening()) container.close();
        travel.cancel();
        stashIndex++;
        // A failed elytra leg can leave the player gliding. Starting the next leg immediately
        // produced one takeoff per stash in a single second in the acceptance world. Land first,
        // then begin the next stash from a stable position.
        phase = airborne() ? Phase.WAIT_GROUND : Phase.NEXT;
        phaseTicks = 0;
        // NEXT/WAIT_GROUND is handled on the following tick so screen close can settle.
    }

    /**
     * Moves one unrelated block stack from the player's inventory into the open container when the
     * inventory has no room left. Returns true while room-making is still in progress (including a
     * short settle delay), so PLAN is re-entered instead of planning against a full inventory.
     *
     * <p>Only block items are considered. Tools, armor, food, fireworks, the elytra and carried
     * shulker boxes are left untouched. Anything the current layer still needs, or that this trip
     * was asked to collect, is never deposited.</p>
     */
    private boolean makeRoom(Policy policy) {
        if (mc.player == null) return false;
        if (InventoryService.freeSlots() >= policy.roomTargetSlots()) return false;
        if (depositSettleTicks > 0) {
            depositSettleTicks--;
            if (depositSettleTicks == 0 && depositSlot >= 0) {
                ItemStack now = mc.player.getInventory().getStack(depositSlot);
                if (now.isEmpty() || now.getCount() < depositCount) depositedStacks++;
                depositSlot = -1;
            }
            return true;
        }
        ScreenHandler handler = container.handler();
        if (handler == null) return false;
        int containerSlots = container.containerSlots();
        Map<String, Integer> inventoryTotals = InventoryService.looseCounts();
        for (int inv = 0; inv < 36; inv++) {
            if (depositTried.contains(inv)) continue;
            ItemStack stack = mc.player.getInventory().getStack(inv);
            if (!depositCandidate(stack, policy, inventoryTotals)) continue;
            int handlerSlot = playerHandlerSlot(inv, containerSlots);
            depositTried.add(inv);
            if (handlerSlot < 0 || handlerSlot >= handler.slots.size()) continue;
            depositSlot = inv;
            depositCount = stack.getCount();
            if (!container.quickMove(handlerSlot)) {
                depositSlot = -1;
                continue;
            }
            depositSettleTicks = 2;
            this.message = "making room: depositing " + shortId(McStates.itemId(stack.getItem()))
                    + " (" + depositedStacks + " stack(s) moved, "
                    + InventoryService.freeSlots() + " free)";
            return true;
        }
        if (InventoryService.freeSlots() <= policy.reserveSlots()) {
            this.message = "inventory full; no unrelated block stack left to deposit";
        }
        return false;
    }

    /**
     * A stack may be deposited when it is not needed by the layer currently being built, or when
     * the inventory holds a genuine surplus over that layer's need. "wanted" is only the shortfall
     * of this trip, so it must not be used as the keep set: a type with 200 carried items and a
     * layer need of 300 still has no surplus. Depositing the whole stack is safe because the items
     * remain in the chest for a later trip.
     */
    private boolean depositCandidate(ItemStack stack, Policy policy, Map<String, Integer> inventoryTotals) {
        if (stack == null || stack.isEmpty()) return false;
        if (!(stack.getItem() instanceof BlockItem)) return false;
        if (McStates.isShulker(stack)) return false;
        String id = McStates.itemId(stack.getItem());
        if (id == null) return false;
        String key = BlockKey.normalise(id);
        int layerNeed = policy.layerNeeds().getOrDefault(key, 0);
        if (layerNeed <= 0) {
            // Materials for later layers are stored at the current chest instead of clogging the
            // inventory while the current layer is starving. They remain available for a later
            // trip, and non-block equipment was already excluded above.
            return true;
        }
        int total = inventoryTotals.getOrDefault(key, 0);
        int surplus = total - layerNeed;
        return surplus > 0 && stack.getCount() <= surplus;
    }

    /**
     * True when a whole stack being withdrawn can partially merge into a carried stack of the same
     * item even though every inventory slot is occupied. Vanilla quick-move can transfer the part
     * that fits and leave the remainder in the chest, which lets a nearly full inventory still pick
     * up the last few items of a material.
     */
    private boolean canMergeIntoPlayer(ItemStack incoming) {
        if (incoming == null || incoming.isEmpty() || mc.player == null) return false;
        String incomingId = McStates.itemId(incoming.getItem());
        if (incomingId == null) return false;
        for (int i = 0; i < 36; i++) {
            ItemStack stack = mc.player.getInventory().getStack(i);
            if (stack.isEmpty()) return true;
            if (stack.getCount() >= stack.getMaxCount()) continue;
            if (incomingId.equals(McStates.itemId(stack.getItem()))) return true;
        }
        return false;
    }

    /**
     * Maps a player inventory index (0..35, hotbar first) to the matching slot in an open container
     * screen: container slots come first, then 27 main-inventory slots, then 9 hotbar slots.
     */
    private static int playerHandlerSlot(int inventoryIndex, int containerSlots) {
        if (inventoryIndex < 0 || inventoryIndex >= 36 || containerSlots < 0) return -1;
        int offset = inventoryIndex >= 9 ? inventoryIndex - 9 : 27 + inventoryIndex;
        return containerSlots + offset;
    }

    private static String shortId(String id) {
        if (id == null) return "?";
        return id.startsWith("minecraft:") ? id.substring("minecraft:".length()) : id;
    }

    /**
     * True when at least one carried block stack could be deposited to make room. The engine uses
     * this to avoid a long round trip to storage when the inventory is full only of materials that
     * the current layer still needs; those slots will free up naturally as the builder places them.
     */
    public static boolean hasDepositCandidates(Map<String, Integer> layerNeeds) {
        if (mc.player == null) return false;
        Map<String, Integer> needs = new LinkedHashMap<>();
        if (layerNeeds != null) {
            for (Map.Entry<String, Integer> entry : layerNeeds.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null || entry.getValue() <= 0) continue;
                needs.merge(BlockKey.normalise(entry.getKey()), entry.getValue(), Integer::sum);
            }
        }
        Map<String, Integer> totals = InventoryService.looseCounts();
        for (int i = 0; i < 36; i++) {
            ItemStack stack = mc.player.getInventory().getStack(i);
            if (stack.isEmpty()) continue;
            if (!(stack.getItem() instanceof BlockItem)) continue;
            if (McStates.isShulker(stack)) continue;
            String id = McStates.itemId(stack.getItem());
            if (id == null) continue;
            String key = BlockKey.normalise(id);
            int need = needs.getOrDefault(key, 0);
            if (need <= 0) return true;
            int surplus = totals.getOrDefault(key, 0) - need;
            if (surplus > 0 && stack.getCount() <= surplus) return true;
        }
        return false;
    }

    private void planWithdrawals(Policy policy) {
        List<ItemStack> contents = container.contents();
        List<RestockPlanner.StackOffer> stacks = new ArrayList<>();
        List<Integer> stackSlots = new ArrayList<>();
        List<RestockPlanner.ShulkerOffer> shulkers = new ArrayList<>();
        List<Integer> shulkerSlots = new ArrayList<>();
        Map<String, Integer> found = new LinkedHashMap<>();

        for (int i = 0; i < contents.size(); i++) {
            ItemStack stack = contents.get(i);
            if (stack.isEmpty()) continue;
            String id = McStates.itemId(stack.getItem());
            if (id == null) continue;
            if (policy.restockShulkers() && McStates.isShulker(stack)) {
                Map<String, Integer> inner = InventoryService.contents(stack);
                if (!inner.isEmpty()) {
                    shulkers.add(new RestockPlanner.ShulkerOffer(id, inner, 27));
                    shulkerSlots.add(i);
                    for (Map.Entry<String, Integer> entry : inner.entrySet()) {
                        if (remaining.containsKey(entry.getKey())) {
                            found.merge(entry.getKey(), entry.getValue(), Integer::sum);
                        }
                    }
                }
            } else {
                stacks.add(new RestockPlanner.StackOffer(id, stack.getCount()));
                stackSlots.add(i);
                String key = BlockKey.normalise(id);
                if (remaining.containsKey(key)) found.merge(key, stack.getCount(), Integer::sum);
            }
        }

        for (Map.Entry<String, Integer> entry : found.entrySet()) {
            offered.merge(entry.getKey(), Math.max(0, entry.getValue()), Integer::sum);
        }
        StorageEntry stash = currentStash();
        if (stash != null) {
            StorageManager.get().recordSearch(stash.id, found,
                    found.isEmpty() ? "no needed materials" : "found materials");
            SevenBuilderAddon.LOG.info("[restock] {} at {} remaining={} found={} stacks={} shulkers={}",
                    stash.name, stash.pos().toShortString(), remaining, found, stacks.size(), shulkers.size());
        }

        RestockPlanner.RestockOptions options = new RestockPlanner.RestockOptions(
                policy.twoStackThreshold(),
                policy.preferredFillPercent(),
                policy.maxCarriedShulkers(),
                policy.reserveSlots(),
                policy.exactStackCollection(),
                policy.preferExactStackCollection(),
                policy.preferFullShulkers(),
                policy.preferPartialShulkers(),
                true,
                policy.materialPriority()
        );
        RestockPlanner.RestockPlan plan = RestockPlanner.plan(remaining, stacks, shulkers, options,
                InventoryService.carriedShulkerCount(), InventoryService.freeSlots());
        List<Integer> queue = new ArrayList<>();
        for (RestockPlanner.CollectPlan item : plan.items()) {
            for (RestockPlanner.StackTake take : item.stackTakes()) {
                if (take.offerIndex() >= 0 && take.offerIndex() < stackSlots.size()) {
                    int slot = stackSlots.get(take.offerIndex());
                    if (!queue.contains(slot)) queue.add(slot);
                }
            }
            for (RestockPlanner.ShulkerTake take : item.shulkerTakes()) {
                if (take.offerIndex() >= 0 && take.offerIndex() < shulkerSlots.size()) {
                    int slot = shulkerSlots.get(take.offerIndex());
                    if (!queue.contains(slot)) queue.add(slot);
                }
            }
        }
        // A quick-move transfers one whole stack into one inventory slot (or merges it into an
        // existing partial stack). Cap the queue to the slots that are actually free; otherwise
        // the trip plans far more stacks than the inventory can hold and ends with
        // "inventory full" after only the first few. When no slot is free, keep two entries so a
        // partial stack can still absorb a few items.
        int freeNow = InventoryService.freeSlots();
        int capacity = Math.max(0, freeNow - policy.reserveSlots());
        int queueLimit = capacity > 0 ? capacity : 2;
        if (queue.size() > queueLimit) {
            queue = new ArrayList<>(queue.subList(0, queueLimit));
        }
        this.withdrawQueue = queue;
        this.withdrawIndex = 0;
        int planned = 0;
        for (RestockPlanner.CollectPlan item : plan.items()) planned += item.planned();
        this.message = "storage '" + (stash == null ? "?" : stash.name) + "': withdrawing " + planned
                + " items in " + queue.size() + " stacks (" + freeNow + " free slots)";
    }

    private void updateCollected() {
        Map<String, Integer> loose = InventoryService.looseCounts();
        Map<String, Integer> shulkerContents = InventoryService.shulkerContentsCounts();
        collected.clear();
        shulkerCredit.clear();
        for (String id : wanted.keySet()) {
            String key = BlockKey.normalise(id);
            int now = loose.getOrDefault(key, 0);
            int before = beforeLoose.getOrDefault(key, 0);
            int gained = Math.max(0, now - before);
            if (gained > 0) collected.put(id, gained);

            // Credit only shulker contents that actually appeared during this run. Crediting a box
            // before the server confirms the withdrawal could mark the restock satisfied without
            // the items ever entering the inventory.
            int shulkerNow = shulkerContents.getOrDefault(key, 0);
            int shulkerBefore = beforeShulker.getOrDefault(key, 0);
            int shulkerGain = Math.max(0, shulkerNow - shulkerBefore);
            if (shulkerGain > 0) shulkerCredit.put(id, shulkerGain);
        }
        remaining = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : wanted.entrySet()) {
            int have = collected.getOrDefault(entry.getKey(), 0) + shulkerCredit.getOrDefault(entry.getKey(), 0);
            int left = Math.max(0, entry.getValue() - have);
            if (left > 0) remaining.put(entry.getKey(), left);
        }
    }

    private boolean satisfied() {
        updateCollected();
        return remaining.isEmpty();
    }

    private void finish(boolean ok, String msg) {
        updateCollected();
        done = true;
        active = false;
        success = ok;
        message = msg;
        phase = ok ? Phase.DONE : Phase.FAILED;
        if (container.isOpen() || container.isOpening()) container.close();
        travel.cancel();
    }

    private void fail(String reason) {
        // A failure can happen after several useful stacks were already withdrawn (for example a
        // container closing early). Capture the real inventory delta first; otherwise the engine
        // sees a completely empty haul and applies the long "storage has none" cooldown even
        // though this trip made progress.
        if (mc.player != null) updateCollected();
        error = reason;
        done = true;
        active = false;
        success = false;
        phase = Phase.FAILED;
        if (container.isOpen() || container.isOpening()) container.close();
        travel.cancel();
    }

    private StorageEntry currentStash() {
        return stashIndex >= 0 && stashIndex < stashes.size() ? stashes.get(stashIndex) : null;
    }

    private static Map<String, Integer> normalise(Map<String, Integer> input) {
        Map<String, Integer> result = new LinkedHashMap<>();
        if (input == null) return result;
        for (Map.Entry<String, Integer> entry : input.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null || entry.getValue() <= 0) continue;
            result.merge(BlockKey.normalise(entry.getKey()), entry.getValue(), Integer::sum);
        }
        return result;
    }

    public boolean isActive() {
        return active;
    }

    public boolean isDone() {
        return done;
    }

    public boolean wasSuccessful() {
        return success;
    }

    public String message() {
        return message;
    }

    public String error() {
        return error;
    }

    public Phase phase() {
        return phase;
    }

    public Map<String, Integer> remaining() {
        return Map.copyOf(remaining);
    }

    public Map<String, Integer> collected() {
        return Map.copyOf(collected);
    }

    public Map<String, Integer> shulkerCredit() {
        return Map.copyOf(shulkerCredit);
    }

    /** Wanted types that at least one opened container actually offered during this trip. */
    public Map<String, Integer> offered() {
        return Map.copyOf(offered);
    }

    public int shulkersWithdrawn() {
        return shulkersWithdrawn;
    }

    public List<String> skipped() {
        return List.copyOf(skipped);
    }

    public boolean ownsScreen() {
        return container.isOpen() || container.isOpening();
    }

    public void clearDone() {
        done = false;
        success = false;
        error = "";
        message = "";
        phase = Phase.IDLE;
    }

    public void cancel() {
        if (container.isOpen() || container.isOpening()) container.close();
        travel.cancel();
        done = true;
        active = false;
        success = false;
        phase = Phase.IDLE;
        error = "restock cancelled";
    }

    public Set<String> missingItems() {
        return new LinkedHashSet<>(remaining.keySet());
    }
}
