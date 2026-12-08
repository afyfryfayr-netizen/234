package sleepy.autobuilder.autobuild.mc;

import meteordevelopment.meteorclient.utils.player.InvUtils;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.block.BlockState;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.TrapdoorBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.ClientCommandC2SPacket;
import net.minecraft.network.packet.c2s.play.UpdateSelectedSlotC2SPacket;
import net.minecraft.state.property.Properties;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.util.shape.VoxelShape;
import sleepy.autobuilder.SevenBuilderAddon;
import sleepy.autobuilder.autobuild.TravelMode;
import sleepy.autobuilder.autobuild.core.StandingSupport;
import sleepy.autobuilder.autobuild.core.TravelSupervisor;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Baritone travel adapter with explicit capability diagnostics.
 *
 * <p>Walking uses Baritone's custom-goal process. Elytra travel uses
 * {@code IBaritone.getElytraProcess().pathTo(BlockPos)} from an Overworld-capable Baritone build.
 * The legacy {@code baritone-meteor} fork bundled by Meteor 0.5.8 only supports elytra in the
 * Nether; it is detected and reported rather than silently replaced with walking.</p>
 *
 * <p>Baritone is optional at runtime and is accessed reflectively so the addon can load without it.
 * A long AUTO trip never falls back to walking: it either flies or reports a precise failure.</p>
 */
public final class TravelService {
    public enum StartResult { STARTED, ALREADY_THERE, FAILED }
    public enum TickResult { IDLE, TRAVELING, ARRIVED, RETRYING, FAILED }

    public record Status(TickResult result, TravelSupervisor.Phase phase, double distance, int attempt,
                         int maxAttempts, String message) {
    }

    /** Snapshot of the installed Baritone build and the elytra preconditions. */
    public record Capabilities(
            boolean baritonePresent,
            String modId,
            String modVersion,
            boolean elytraApiPresent,
            boolean overworldElytra,
            boolean elytraLoaded,
            boolean termsAccepted,
            boolean elytraEquipped,
            int fireworks,
            String dimension,
            String detail
    ) {
        public boolean legacyNetherOnly() {
            return elytraApiPresent && !overworldElytra;
        }
    }

    private static final MinecraftClient mc = MinecraftClient.getInstance();
    private static volatile Bridge cachedBridge;
    private static volatile String lastBridgeError = "";

    private boolean active;
    private BlockPos target;
    private boolean elytra;
    private double arrivalDistance = 3.0;
    private int ticks;
    private String error = "";
    private TravelSupervisor supervisor;
    private TravelSupervisor.Status lastStatus;
    private Bridge bridge;
    private Object elytraProcess;
    private boolean autoJumpChanged;
    private boolean previousAutoJump;
    private boolean elytraPathStarted;
    /** True once Baritone's elytra process has actually reported active during this trip. */
    private boolean elytraSawProcessActive;
    private int elytraPathRequestTick;
    private int takeoffTicks;
    private int takeoffRocketCooldown;
    private int takeoffRocketsFired;
    private int takeoffStartY;
    private int takeoffJumpCooldown;
    private int takeoffGlidePacketCooldown;
    private boolean takeoffJumpHeld;
    private boolean takeoffGlidingLogged;
    private boolean takeoffScreenWaitLogged;
    /** Non-null while the player must walk to a spot with real sky clearance before takeoff. */
    private BlockPos takeoffWalkTarget;
    private int takeoffWalkStartTick;
    private String fireworkFailure = "";
    private int stallGraceTicks = 60;
    private Vec3d lastProgressPos;
    private int lastProgressTick;

    public StartResult start(BlockPos target, TravelMode mode, double arrivalDistance, int timeoutTicks,
                             int retries, boolean acceptElytraTerms, double elytraMinDistance) {
        return start(target, mode, arrivalDistance, timeoutTicks, retries, acceptElytraTerms,
                elytraMinDistance, 60);
    }

    public StartResult start(BlockPos target, TravelMode mode, double arrivalDistance, int timeoutTicks,
                             int retries, boolean acceptElytraTerms, double elytraMinDistance,
                             int stallGraceTicks) {
        cancel();
        error = "";
        if (mc.player == null || mc.world == null) {
            error = "not in a world";
            return StartResult.FAILED;
        }
        if (target == null) {
            error = "travel target is missing";
            return StartResult.FAILED;
        }

        this.target = target.toImmutable();
        // Baritone's GoalNear uses an integer radius. Use the same ceiling for the supervisor's
        // arrival test; otherwise Baritone stops just outside a fractional tolerance and the trip is
        // falsely reported as stalled.
        this.arrivalDistance = Math.max(1.0, Math.ceil(Math.max(0.5, arrivalDistance)));
        this.stallGraceTicks = Math.max(20, stallGraceTicks);
        this.ticks = 0;
        this.lastProgressPos = mc.player.getPos();
        this.lastProgressTick = 0;
        this.elytraPathStarted = false;
        this.elytraPathRequestTick = 0;
        this.takeoffTicks = 0;
        this.takeoffRocketCooldown = 0;
        this.takeoffRocketsFired = 0;
        this.takeoffStartY = mc.player == null ? 0 : (int) Math.floor(mc.player.getY());
        this.takeoffJumpCooldown = 0;
        this.takeoffGlidePacketCooldown = 0;
        this.takeoffJumpHeld = false;
        this.takeoffGlidingLogged = false;
        this.takeoffScreenWaitLogged = false;

        // Baritone's GoalNear is evaluated on integer block positions, not on the exact player
        // position. Choose the same metric here; otherwise a target one block away can report
        // STARTED (exact distance > tolerance) while Baritone immediately considers the goal
        // reached, producing an endless "travel stalled" loop with no player movement.
        double exactDistance = mc.player.getPos().distanceTo(Vec3d.of(target));
        boolean wantElytra = switch (mode) {
            case ELYTRA -> true;
            case WALK -> false;
            case AUTO -> exactDistance >= Math.max(1.0, elytraMinDistance);
        };
        this.elytra = wantElytra;

        if (!wantElytra && SevenBuilderAddon.LOG.isInfoEnabled()) {
            SevenBuilderAddon.LOG.info("[move] start target={} player={} block={} blockDistance={} exactDistance={} arriveAt={}",
                    this.target.toShortString(), mc.player.getPos(),
                    mc.player.getBlockPos().toShortString(), distance(), exactDistance,
                    this.arrivalDistance);
        }

        double distance = distance();
        if (arrivalMetric() <= this.arrivalDistance) {
            this.elytra = false;
            return StartResult.ALREADY_THERE;
        }

        Bridge api = bridge();
        if (api == null) {
            error = lastBridgeError.isBlank()
                    ? "Baritone is not installed (baritone.api.BaritoneAPI was not found)"
                    : "Baritone is installed but its API is not available: " + lastBridgeError;
            return StartResult.FAILED;
        }
        this.bridge = api;

        if (wantElytra) {
            String unavailable = elytraUnavailableReason(api, acceptElytraTerms);
            if (unavailable != null) {
                error = unavailable;
                return StartResult.FAILED;
            }
            // A rocket fired with the normal slightly-upward look is mostly a horizontal dive.
            // Taking off under a roof or next to a wall slammed the player into the structure at
            // rocket speed hard enough to die (kinetic energy). Require a genuinely clear column
            // first; when the current spot has no sky, walk to one before igniting anything.
            if (mc.player != null && !mc.player.isFallFlying()
                    && !hasElytraTakeoffClearance(mc.player.getBlockPos())) {
                BlockPos safe = findElytraTakeoffSpot(mc.player.getBlockPos(), 40);
                if (safe == null) {
                    error = "no clear Elytra takeoff spot within 40 blocks of "
                            + mc.player.getBlockPos().toShortString()
                            + " (ceiling too low; walking there first instead would be unsafe to fake)";
                    return StartResult.FAILED;
                }
                if (!startWalk(api, safe)) return StartResult.FAILED;
                takeoffWalkTarget = safe.toImmutable();
                takeoffWalkStartTick = 0;
                elytra = true;
                if (SevenBuilderAddon.LOG.isInfoEnabled()) {
                    SevenBuilderAddon.LOG.info("[elytra] takeoff blocked at {} (clearance {}); walking to clear spot {}",
                            mc.player.getBlockPos().toShortString(),
                            takeoffClearanceHeight(mc.player.getBlockPos()), safe.toShortString());
                }
            } else {
                if (!startElytra(api)) return StartResult.FAILED;
                // A restock/travel chain can begin while the player is already gliding from the
                // previous leg. Do not repeat the manual jump/rocket takeoff; hand the current
                // airborne position straight to Baritone's elytra process.
                if (mc.player != null && mc.player.isFallFlying() && !startElytraPath()) {
                    return StartResult.FAILED;
                }
                elytra = true;
            }
        } else {
            // A previous flight can leave Baritone's elytra process in control even after the
            // player has landed. Clear it before installing the custom walking goal. If it is
            // genuinely still flying, do not install a walk that can never run: report a retryable
            // failure so the caller defers instead of stalling for the whole travel timeout.
            if (!api.releaseElytraControl()) {
                error = "Baritone is still finishing the Elytra landing; retrying the walk later";
                return StartResult.FAILED;
            }
            if (!startWalk(api)) return StartResult.FAILED;
            elytra = false;
        }

        supervisor = new TravelSupervisor(timeoutTicks, retries, this.arrivalDistance, this.stallGraceTicks);
        supervisor.begin(0);
        lastStatus = supervisor.status(0);
        active = true;
        return StartResult.STARTED;
    }

    public Status tick() {
        if (!active) {
            if (lastStatus != null && lastStatus.phase() == TravelSupervisor.Phase.FAILED) {
                return new Status(TickResult.FAILED, lastStatus.phase(), 0, lastStatus.attempt(),
                        lastStatus.maxAttempts(), lastStatus.message());
            }
            return new Status(TickResult.IDLE, TravelSupervisor.Phase.IDLE, 0, 0, 0, "");
        }

        ticks++;
        if (mc.player == null || mc.world == null) {
            return failNow("left the world");
        }

        double distance = distance();
        double arrivalMetric = arrivalMetric();
        boolean moved = updateProgress();

        // Repositioning for a safe takeoff is a short Baritone walk, not a flight. Do not run any
        // takeoff logic until the player is standing in the clear spot.
        if (elytra && takeoffWalkTarget != null) {
            return tickTakeoffWalk(distance);
        }

        // Manual elytra takeoff. Baritone's own elytraAutoJump walks to a ledge to jump from and
        // fails on flat ground; instead we jump, hold jump while airborne so the vanilla client
        // sends START_FALL_FLYING, fire one rocket, and only then hand the flight to Baritone.
        if (elytra && !elytraPathStarted) {
            if (!tickElytraTakeoff()) {
                return failNow(error.isBlank() ? "elytra takeoff failed" : error);
            }
        }
        if (elytra && elytraPathStarted && ticks % 40 == 0) ensureHotbarFireworks();
        boolean takingOff = elytra && !elytraPathStarted;

        boolean processActive;
        try {
            processActive = elytra ? elytraActive() : pathingActive();
        } catch (Throwable throwable) {
            return failNow("Baritone status check failed: " + rootMessage(throwable));
        }
        if (elytra && processActive) elytraSawProcessActive = true;

        // pathTo() can return before Baritone publishes currentDestination(). Treating that short
        // window as a failure made a restock run cancel a perfectly good flight and start a new
        // takeoff for every remaining stash. Only fail when the request never becomes active;
        // once it has been active, a landing/interruption is judged by progress and arrival below.
        if (elytra && elytraPathStarted && !processActive && !moved && !elytraSawProcessActive
                && ticks - elytraPathRequestTick > 20) {
            return failNow("Baritone accepted the elytra path but it never became active");
        }

        boolean calculating = false;
        if (!elytra) {
            try {
                calculating = bridge != null && (bridge.hasGoal() || bridge.customGoalActive());
            } catch (Throwable ignored) {
                calculating = false;
            }
        }

        // The elytra process needs time to load chunks and the native pathfinder before isActive()
        // becomes true. Walking can spend several seconds calculating a long path without reporting
        // isPathing(). Movement, an active goal/path, or this bounded grace keeps the trip alive.
        int graceTicks = elytra ? Math.max(stallGraceTicks, 100) : stallGraceTicks;
        boolean withinGrace = ticks <= graceTicks;
        boolean stillCalculating = calculating && (ticks - lastProgressTick) <= graceTicks;
        boolean travelActive = takingOff || processActive || moved || withinGrace || stillCalculating;

        // Never treat an airborne elytra flight as "arrived": cancelling Baritone while the player
        // is still gliding would drop them out of the sky. Baritone clears its process after it has
        // landed, so the real distance is used again once the player is back on the ground.
        boolean airborne = elytra && mc.player.isFallFlying();
        if (airborne) travelActive = true;
        if (!elytra && ticks % 20 == 0 && SevenBuilderAddon.LOG.isInfoEnabled()) {
            SevenBuilderAddon.LOG.info("[move] tick target={} player={} block={} distance={} active={} moved={} calculating={} ticks={}",
                    target == null ? "null" : target.toShortString(), mc.player.getPos(),
                    mc.player.getBlockPos().toShortString(), distance, travelActive, moved, calculating, ticks);
        }
        lastStatus = supervisor.tick(ticks, airborne ? Double.MAX_VALUE : arrivalMetric, travelActive, false);

        switch (lastStatus.phase()) {
            case ARRIVED -> {
                stopProcess(false);
                active = false;
                return new Status(TickResult.ARRIVED, lastStatus.phase(), distance, lastStatus.attempt(),
                        lastStatus.maxAttempts(), lastStatus.message());
            }
            case RETRY -> {
                supervisor.retry(ticks);
                if (!elytra) stopProcess(true);
                boolean restarted = elytra ? startElytra(bridge) : startWalk(bridge);
                if (!restarted) {
                    supervisor.fail(error);
                    lastStatus = supervisor.status(ticks);
                    active = false;
                    stopProcess(true);
                    return new Status(TickResult.FAILED, lastStatus.phase(), distance, lastStatus.attempt(),
                            lastStatus.maxAttempts(), lastStatus.message());
                }
                return new Status(TickResult.RETRYING, TravelSupervisor.Phase.TRAVELING, distance,
                        supervisor.status(ticks).attempt(), supervisor.status(ticks).maxAttempts(),
                        "retrying travel (" + supervisor.status(ticks).attempt() + "/"
                                + supervisor.status(ticks).maxAttempts() + ")");
            }
            case FAILED -> {
                if (!elytra && SevenBuilderAddon.LOG.isInfoEnabled()) {
                    SevenBuilderAddon.LOG.info("[move] failed target={} player={} block={} blockDistance={} reason={}",
                            target == null ? "null" : target.toShortString(), mc.player.getPos(),
                            mc.player.getBlockPos().toShortString(), distance, lastStatus.message());
                }
                active = false;
                stopProcess(true);
                return new Status(TickResult.FAILED, lastStatus.phase(), distance, lastStatus.attempt(),
                        lastStatus.maxAttempts(), lastStatus.message());
            }
            default -> {
                return new Status(TickResult.TRAVELING, lastStatus.phase(), distance, lastStatus.attempt(),
                        lastStatus.maxAttempts(), lastStatus.message());
            }
        }
    }

    /**
     * Walks the short distance to a spot with real sky above, then starts the manual takeoff from
     * there. Baritone's walking goal is cancelled on arrival, but no elytra process exists yet, so
     * this cannot disturb a flight.
     */
    private Status tickTakeoffWalk(double distance) {
        if (mc.player == null || mc.world == null) {
            return failNow("left the world while walking to a takeoff spot");
        }
        if (takeoffWalkStartTick == 0) takeoffWalkStartTick = ticks;
        if (mc.player.getBlockPos().equals(takeoffWalkTarget)) {
            BlockPos arrived = takeoffWalkTarget;
            takeoffWalkTarget = null;
            try {
                if (bridge != null) bridge.cancelEverything();
            } catch (Throwable ignored) {
            }
            // The walk consumed part of the trip's wall-clock budget; give the flight a full one.
            supervisor.begin(ticks);
            lastProgressPos = mc.player.getPos();
            lastProgressTick = ticks;
            takeoffStartY = (int) Math.floor(mc.player.getY());
            if (!startElytra(bridge)) return failNow(error);
            if (SevenBuilderAddon.LOG.isInfoEnabled()) {
                SevenBuilderAddon.LOG.info("[elytra] reached clear takeoff spot {} after {} ticks",
                        arrived.toShortString(), ticks - takeoffWalkStartTick);
            }
            return new Status(TickResult.TRAVELING, TravelSupervisor.Phase.TRAVELING, distance, 1, 1,
                    "starting elytra takeoff from a clear spot");
        }
        if (ticks - takeoffWalkStartTick > 600) {
            return failNow("could not reach a clear Elytra takeoff spot at "
                    + takeoffWalkTarget.toShortString() + " within 30 seconds");
        }
        boolean active;
        try {
            active = bridge != null && pathingActive();
        } catch (Throwable throwable) {
            return failNow("Baritone status check failed: " + rootMessage(throwable));
        }
        // Baritone can spend a few ticks calculating; only a walk that has visibly stopped before
        // the destination is a real failure.
        if (!active && ticks - takeoffWalkStartTick > 40) {
            return failNow("walk to the Elytra takeoff spot stopped early at "
                    + mc.player.getBlockPos().toShortString());
        }
        return new Status(TickResult.TRAVELING, TravelSupervisor.Phase.TRAVELING, distance, 1, 1,
                "walking to a clear Elytra takeoff spot at " + takeoffWalkTarget.toShortString());
    }

    private Status failNow(String message) {
        error = message;
        if (supervisor != null) supervisor.fail(message);
        lastStatus = supervisor == null
                ? new TravelSupervisor.Status(TravelSupervisor.Phase.FAILED, 0, 0, ticks, message)
                : supervisor.status(ticks);
        active = false;
        stopProcess(true);
        return new Status(TickResult.FAILED, TravelSupervisor.Phase.FAILED, distance(), lastStatus.attempt(),
                lastStatus.maxAttempts(), message);
    }

    public void cancel() {
        if (active) stopProcess(true);
        releaseJumpKey();
        active = false;
        supervisor = null;
        lastStatus = null;
        ticks = 0;
        elytra = false;
        elytraProcess = null;
        elytraPathStarted = false;
        elytraPathRequestTick = 0;
        takeoffJumpHeld = false;
        takeoffGlidingLogged = false;
        takeoffScreenWaitLogged = false;
        takeoffWalkTarget = null;
        takeoffWalkStartTick = 0;
        lastProgressPos = null;
        lastProgressTick = 0;
    }

    /** Tracks real player movement so a path calculation pause is not mistaken for a stall. */
    private boolean updateProgress() {
        if (mc.player == null) return false;
        Vec3d now = mc.player.getPos();
        if (lastProgressPos == null || now.squaredDistanceTo(lastProgressPos) >= 0.04) {
            lastProgressPos = now;
            lastProgressTick = ticks;
            return true;
        }
        return false;
    }

    public boolean isActive() {
        return active;
    }

    /** True when this trip chose (or is preparing) an Elytra flight rather than a walk. */
    public boolean usedElytra() {
        return elytra;
    }

    /**
     * True while Baritone's elytra process still owns movement, including its final "landed, but
     * still moving" phase. Callers must not reset that native process until this is false.
     */
    public boolean elytraProcessActive() {
        if (!elytra) return false;
        try {
            return elytraActive();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public BlockPos target() {
        return target;
    }

    public String error() {
        return error;
    }

    public double distance() {
        if (target == null || mc.player == null) return 0;
        if (elytra) {
            return mc.player.getPos().distanceTo(Vec3d.of(target));
        }
        // Block-distance diagnostic for logs. Arrival itself uses arrivalMetric(): Baritone is
        // given an exact GoalBlock, so standing in a neighbouring cell must not count as arrival.
        BlockPos feet = mc.player.getBlockPos();
        int dx = feet.getX() - target.getX();
        int dy = feet.getY() - target.getY();
        int dz = feet.getZ() - target.getZ();
        return Math.sqrt((double) dx * dx + (double) dy * dy + (double) dz * dz);
    }

    /**
     * Distance used for the start/arrival test. Walking uses Baritone's GoalBlock semantics: only
     * the exact goal block counts, even when the caller passed a wider tolerance. Returning the
     * raw block distance made a pocket one block away look "already reached" (distance 1.0 <= 1.0),
     * so the player never stepped out of a door cell and the target stayed out of reach forever.
     */
    private double arrivalMetric() {
        if (target == null || mc.player == null) return 0;
        if (elytra) return mc.player.getPos().distanceTo(Vec3d.of(target));
        if (mc.player.getBlockPos().equals(target)) return 0;
        // A low support (chest, farmland, slab) floors the player's block position into the
        // support block even while the player's body is genuinely inside the requested cell.
        // Storage chests sit flush in the floor at y=-59, so standing on one reported block
        // 505,-59,-798 while the approach goal was 505,-58,-798; the exact-block test then
        // stalled the restock for 20 s and declared the chest unreachable. Only accept that
        // case when the player is in the same column, standing on the support directly under
        // the goal. A mere bounding-box touch at the *edge* of the goal cell (block position
        // one cell away) is not arrival: it stopped pocket walks ~0.9 blocks short, which put
        // the target block just outside placement reach and produced the endless
        // "pocket already reached but target out of reach" loop.
        BlockPos feet = mc.player.getBlockPos();
        if (feet.getX() == target.getX() && feet.getZ() == target.getZ()
                && feet.getY() == target.getY() - 1
                && mc.player.getBoundingBox().intersects(new net.minecraft.util.math.Box(target))) {
            return 0;
        }
        return distance() + arrivalDistance;
    }

    public boolean usingElytra() {
        return elytra;
    }

    public static boolean isBaritonePresent() {
        try {
            Class.forName("baritone.api.BaritoneAPI");
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /* ── Capability diagnostics ───────────────────────────────────────────── */

    public static Capabilities capabilities() {
        Bridge api = bridge();
        String modId = "";
        String modVersion = "";
        Optional<ModContainer> official = FabricLoader.getInstance().getModContainer("baritone");
        Optional<ModContainer> meteor = FabricLoader.getInstance().getModContainer("baritone-meteor");
        Optional<ModContainer> found = official.isPresent() ? official : meteor;
        if (found.isPresent()) {
            modId = found.get().getMetadata().getId();
            modVersion = found.get().getMetadata().getVersion().getFriendlyString();
        }

        boolean elytraApi = classExists("baritone.api.process.IElytraProcess");
        // The legacy baritone-meteor fork exposes the same elytra interface but only flies in the
        // Nether. Distinguish it by its Fabric mod id instead of guessing from interface methods.
        boolean legacyBuild = "baritone-meteor".equalsIgnoreCase(modId);
        boolean overworld = elytraApi && !legacyBuild;
        boolean loaded = false;
        try {
            if (api != null && api.hasElytra()) loaded = api.elytraLoaded();
        } catch (Throwable ignored) {
        }

        boolean terms = false;
        try {
            terms = readBooleanSetting("elytraTermsAccepted");
        } catch (Throwable ignored) {
        }

        boolean equipped = mc.player != null
                && mc.player.getEquippedStack(EquipmentSlot.CHEST).isOf(Items.ELYTRA);
        int fireworks = mc.player == null ? 0 : InvUtils.find(Items.FIREWORK_ROCKET).count();
        String dimension = mc.world == null ? "none" : mc.world.getRegistryKey().getValue().toString();

        String detail;
        if (api == null) {
            detail = lastBridgeError.isBlank()
                    ? "Baritone is not installed. Travel and restocking require Baritone."
                    : "Baritone API is not ready: " + lastBridgeError;
        } else if (!elytraApi) {
            detail = "Baritone is installed but this build has no elytra process.";
        } else if (!overworld) {
            detail = legacyElytraMessage(modId, modVersion);
        } else {
            detail = "Overworld/End elytra API present. Native elytra loaded: " + loaded + ".";
        }

        return new Capabilities(api != null, modId, modVersion, elytraApi, overworld, loaded, terms,
                equipped, fireworks, dimension, detail);
    }

    public static String capabilityReport() {
        Capabilities c = capabilities();
        StringBuilder out = new StringBuilder();
        out.append("Baritone: ").append(c.baritonePresent() ? "installed" : "not installed").append('\n');
        out.append("Mod id/version: ")
                .append(c.modId().isBlank() ? "unknown" : c.modId())
                .append(c.modVersion().isBlank() ? "" : " " + c.modVersion()).append('\n');
        out.append("Elytra API: ").append(c.elytraApiPresent() ? "present" : "missing")
                .append("; Overworld/End capable: ").append(c.overworldElytra() ? "yes" : "no").append('\n');
        out.append("Elytra loaded: ").append(c.elytraLoaded() ? "yes" : "no")
                .append("; terms accepted: ").append(c.termsAccepted() ? "yes" : "no").append('\n');
        out.append("Elytra equipped: ").append(c.elytraEquipped() ? "yes" : "no")
                .append("; fireworks: ").append(c.fireworks()).append('\n');
        out.append("Dimension: ").append(c.dimension()).append('\n');
        out.append("Detail: ").append(c.detail());
        return out.toString();
    }

    private static String legacyElytraMessage(String modId, String modVersion) {
        String build = (modId.isBlank() ? "unknown Baritone build" : modId)
                + (modVersion.isBlank() ? "" : " " + modVersion);
        return "This is a legacy Nether-only Baritone elytra build (" + build
                + "). It cannot fly in the Overworld or End. Install the official Baritone 1.21.1 build"
                + " from the upstream 1.21.1 branch (contains Overworld/End elytra support, PR #5015).";
    }

    /* ── Start helpers ────────────────────────────────────────────────────── */

    private String elytraUnavailableReason(Bridge api, boolean acceptTerms) {
        if (!api.hasElytra()) {
            return "This Baritone build has no getElytraProcess() API. Install the official Baritone"
                    + " 1.21.1 build with Overworld/End elytra support.";
        }
        Capabilities caps = capabilities();
        if (caps.legacyNetherOnly() && !isNether()) {
            return legacyElytraMessage(caps.modId(), caps.modVersion());
        }
        if (mc.player == null) return "not in a world";
        ItemStack chest = mc.player.getEquippedStack(EquipmentSlot.CHEST);
        if (!chest.isOf(Items.ELYTRA)) {
            return "no elytra equipped in the chest slot";
        }
        // Baritone aborts a flight with "Emergency landing - almost out of elytra durability or
        // fireworks" when the elytra is nearly used up. Refuse before takeoff instead: a flight
        // that dies mid-air strands the builder away from both the site and the storage, and the
        // failure is not recoverable by retrying with the same equipment.
        int elytraRemaining = chest.getMaxDamage() - chest.getDamage();
        if (elytraRemaining < 32) {
            return "the equipped elytra has only " + elytraRemaining + "/" + chest.getMaxDamage()
                    + " durability left; replace it with a fresh elytra";
        }
        if (!InvUtils.find(Items.FIREWORK_ROCKET).found()) {
            return "no firework rockets in the inventory";
        }

        boolean terms;
        try {
            terms = readBooleanSetting("elytraTermsAccepted");
        } catch (Throwable throwable) {
            return "could not read Baritone's elytraTermsAccepted setting: " + rootMessage(throwable);
        }
        if (!terms) {
            if (!acceptTerms) {
                return "Baritone elytra terms are not accepted (enable 'accept-baritone-elytra-terms'"
                        + " or accept them in Baritone)";
            }
            try {
                writeSetting("elytraTermsAccepted", true);
            } catch (Throwable throwable) {
                return "could not set Baritone's elytraTermsAccepted setting: " + rootMessage(throwable);
            }
        }

        boolean loaded;
        try {
            loaded = api.elytraLoaded();
        } catch (Throwable throwable) {
            return "could not query Baritone's elytra process: " + rootMessage(throwable);
        }
        if (!loaded) {
            return "Baritone's elytra process is not loaded/ready (native NetherPathfinder unavailable)";
        }
        return null;
    }

    private boolean startElytra(Bridge api) {
        try {
            elytraProcess = api.elytraProcess();
            if (elytraProcess == null) {
                error = "Baritone returned no elytra process";
                return false;
            }
            elytraPathStarted = false;
            elytraSawProcessActive = false;
            elytraPathRequestTick = 0;
            takeoffTicks = 0;
            takeoffRocketCooldown = 0;
            takeoffRocketsFired = 0;
            takeoffStartY = mc.player == null ? 0 : (int) Math.floor(mc.player.getY());
            takeoffJumpCooldown = 0;
            takeoffGlidePacketCooldown = 0;
            takeoffGlidingLogged = false;
            releaseJumpKey();
            if (mc.player != null && SevenBuilderAddon.LOG.isInfoEnabled()) {
                ItemStack chest = mc.player.getEquippedStack(EquipmentSlot.CHEST);
                SevenBuilderAddon.LOG.info("[elytra] takeoff start at {} (onGround={}, fallFlying={}, fireworks={}, elytraDurability={}/{})",
                        mc.player.getBlockPos().toShortString(), mc.player.isOnGround(),
                        mc.player.isFallFlying(), InvUtils.find(Items.FIREWORK_ROCKET).count(),
                        chest.getMaxDamage() - chest.getDamage(), chest.getMaxDamage());
            }
            // Force Baritone's elytraAutoJump off: its ledge search cannot start from flat ground
            // (the build site platform). Our own takeoff brings the player to a real glide first.
            if (!autoJumpChanged) {
                previousAutoJump = readBooleanSetting("elytraAutoJump");
                if (previousAutoJump) {
                    writeSetting("elytraAutoJump", false);
                    autoJumpChanged = true;
                }
            }
            // pathTo() is deliberately called only after isFallFlying() is true; Baritone's elytra
            // process plans from the current airborne position.
            ensureHotbarFireworks();
            return true;
        } catch (Throwable throwable) {
            error = "Baritone elytra start failed: " + rootMessage(throwable);
            stopProcess(true);
            return false;
        }
    }

    /**
     * Drives the manual takeoff. Returns false only on a real failure (error set); while still
     * preparing the player for flight it returns true so the travel supervisor keeps the trip alive.
     */
    private boolean tickElytraTakeoff() {
        if (mc.player == null || mc.world == null) {
            error = "left the world during elytra takeoff";
            return false;
        }
        // Right after joining a world the client can still show DownloadingTerrainScreen for
        // several ticks. Jumping then leaves the player frozen, and firework use is rejected
        // because a screen is open, so the whole takeoff burns its timeout on the ground.
        if (mc.currentScreen != null) {
            if (!takeoffScreenWaitLogged && SevenBuilderAddon.LOG.isInfoEnabled()) {
                takeoffScreenWaitLogged = true;
                SevenBuilderAddon.LOG.info("[elytra] takeoff waiting for {} to close",
                        mc.currentScreen.getClass().getSimpleName());
            }
            return true;
        }
        takeoffScreenWaitLogged = false;
        takeoffTicks++;
        if (takeoffRocketCooldown > 0) takeoffRocketCooldown--;
        if (takeoffJumpCooldown > 0) takeoffJumpCooldown--;
        if (takeoffGlidePacketCooldown > 0) takeoffGlidePacketCooldown--;

        if (SevenBuilderAddon.LOG.isInfoEnabled() && takeoffTicks % 10 == 0) {
            SevenBuilderAddon.LOG.info(
                    "[elytra] takeoff t={} pos={} vel={} onGround={} jumpKey={} fallFlying={} jumpCd={}",
                    takeoffTicks, mc.player.getPos(), mc.player.getVelocity(),
                    mc.player.isOnGround(), mc.options.jumpKey.isPressed(),
                    mc.player.isFallFlying(), takeoffJumpCooldown);
        }

        if (takeoffTicks > 300) {
            releaseJumpKey();
            error = "elytra takeoff timed out before gliding started (player at "
                    + mc.player.getBlockPos().toShortString() + ", onGround=" + mc.player.isOnGround()
                    + ", fallFlying=" + mc.player.isFallFlying() + ")";
            if (SevenBuilderAddon.LOG.isInfoEnabled()) {
                SevenBuilderAddon.LOG.info("[elytra] takeoff timed out at {} (onGround={}, fallFlying={})",
                        mc.player.getBlockPos().toShortString(), mc.player.isOnGround(),
                        mc.player.isFallFlying());
            }
            return false;
        }

        if (!mc.player.isFallFlying()) {
            // Jump with an explicit upward impulse instead of relying on the jump keybinding:
            // the key can be swallowed while a screen just closed or the window lost focus.
            if (mc.player.isOnGround() && takeoffJumpCooldown <= 0) {
                Vec3d velocity = mc.player.getVelocity();
                mc.player.setVelocity(velocity.x, 0.42, velocity.z);
                takeoffJumpCooldown = 8;
                mc.options.jumpKey.setPressed(true);
                takeoffJumpHeld = true;
            }
            // The server needs the vanilla START_FALL_FLYING command packet, but the local flag
            // must be set first: checkFallFlying() calls startFallFlying() on this client, which
            // is what actually enters the glide. Sending only the packet leaves fallFlying false
            // forever because the server-side flag is not echoed back to the flying player.
            if (!mc.player.isOnGround() && takeoffGlidePacketCooldown <= 0 && mc.getNetworkHandler() != null) {
                if (mc.player.checkFallFlying()) {
                    mc.getNetworkHandler().sendPacket(new ClientCommandC2SPacket(
                            mc.player, ClientCommandC2SPacket.Mode.START_FALL_FLYING));
                }
                takeoffGlidePacketCooldown = 2;
            }
            return true;
        }

        if (mc.player.isOnGround()) {
            // The gliding flag can outlive the airborne phase (a frozen terrain screen, a server
            // stop that has not arrived yet, or a landing on the same tick). The jump branch above
            // only runs while !isFallFlying(), so clear the stale flag and retry instead of
            // standing on the ground until the takeoff timeout.
            mc.player.stopFallFlying();
            releaseJumpKey();
            takeoffGlidingLogged = false;
            takeoffJumpCooldown = 0;
            return true;
        }

        releaseJumpKey();

        if (!takeoffGlidingLogged) {
            takeoffGlidingLogged = true;
            if (SevenBuilderAddon.LOG.isInfoEnabled()) {
                SevenBuilderAddon.LOG.info("[elytra] gliding started at {} after {} ticks (jump attempts so far)",
                        mc.player.getBlockPos().toShortString(), takeoffTicks);
            }
        }

        // Point the glide at the destination while climbing, so the firework boosts are not spent
        // drifting in whatever direction the player happened to face. Use a near-vertical pitch
        // until there is real altitude: the normal -15 degree look turns the first rocket into a
        // horizontal dive that can hit a wall at lethal speed when taking off near a building.
        boolean stillClimbing = mc.player.getY() < takeoffStartY + 10.0;
        aimAtTarget(stillClimbing ? -85.0f : -15.0f);

        // Climb to real takeoff clearance with our own rockets before handing over. Baritone
        // manages fireworks itself after pathTo().
        boolean clearance = mc.player.getY() >= takeoffStartY + 10.0;
        if (!clearance && takeoffRocketsFired < 3 && takeoffRocketCooldown <= 0) {
            boolean fired = useFirework();
            if (fired) {
                takeoffRocketsFired++;
                takeoffRocketCooldown = 12;
                return true;
            }
            // A rejected use is normally the vanilla item cooldown after the previous boost, or a
            // screen that has not fully closed. Only fail when the inventory really has no rocket;
            // otherwise keep climbing/retrying within the takeoff timeout.
            if (!InvUtils.find(Items.FIREWORK_ROCKET).found()) {
                error = "elytra takeoff has no firework rockets in the inventory";
                if (SevenBuilderAddon.LOG.isInfoEnabled()) {
                    SevenBuilderAddon.LOG.info("[elytra] takeoff failed: {}", error);
                }
                return false;
            }
            takeoffRocketCooldown = Math.max(takeoffRocketCooldown, 10);
            if (SevenBuilderAddon.LOG.isInfoEnabled()) {
                SevenBuilderAddon.LOG.info("[elytra] rocket not fired at {}: {}",
                        mc.player.getBlockPos().toShortString(), fireworkFailure);
            }
            return true;
        }

        if (takeoffTicks < 8) return true;
        if (mc.player.isOnGround()) {
            // The boost/glide ended on the ground; retry the jump within the same timeout.
            return true;
        }
        if (!clearance && takeoffRocketCooldown > 0 && takeoffTicks < 260) return true;
        return startElytraPath();
    }

    private boolean startElytraPath() {
        try {
            disableBaritoneWorldEditing();
            bridge.elytraPathTo(target);
            Object destination = bridge.elytraCurrentDestination();
            // Do not require the destination to be visible in the same tick. Baritone's elytra
            // process may publish currentDestination on its next tick; a null here previously
            // aborted the trip and made a multi-stash restock start a fresh takeoff for every
            // chest while the player was still gliding.
            elytraPathStarted = true;
            elytraPathRequestTick = ticks;
            if (SevenBuilderAddon.LOG.isInfoEnabled()) {
                SevenBuilderAddon.LOG.info("[elytra] Baritone path requested at {} (rockets used={}, target={}, destination={})",
                        mc.player == null ? "?" : mc.player.getBlockPos().toShortString(),
                        takeoffRocketsFired, target == null ? "?" : target.toShortString(),
                        destination == null ? "pending" : "published");
            }
            return true;
        } catch (Throwable throwable) {
            error = "Baritone elytra path failed after takeoff: " + rootMessage(throwable);
            return false;
        }
    }

    /**
     * Baritone's elytra process looks for fireworks in the hotbar and only checks the main
     * inventory when its {@code allowInventory} setting is enabled. A flight that starts with a
     * nearly empty hotbar stack therefore begins gliding and then stops boosting with a repeated
     * "no fireworks" message. Keep a real stack in the hotbar for both takeoff and Baritone.
     */
    private void ensureHotbarFireworks() {
        if (mc.player == null || mc.currentScreen != null) return;
        int hotbarCount = 0;
        int weakestSlot = -1;
        int weakestCount = Integer.MAX_VALUE;
        int bestSourceSlot = -1;
        int bestSourceCount = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack stack = mc.player.getInventory().getStack(i);
            if (!stack.isOf(Items.FIREWORK_ROCKET)) continue;
            if (i < 9) {
                hotbarCount += stack.getCount();
                if (stack.getCount() < weakestCount) {
                    weakestCount = stack.getCount();
                    weakestSlot = i;
                }
            } else if (stack.getCount() > bestSourceCount) {
                bestSourceCount = stack.getCount();
                bestSourceSlot = i;
            }
        }
        if (bestSourceSlot < 0 || hotbarCount >= 16) return;
        int target = weakestSlot >= 0 ? weakestSlot : mc.player.getInventory().selectedSlot;
        InvUtils.move().from(bestSourceSlot).toHotbar(target);
        if (SevenBuilderAddon.LOG.isInfoEnabled()) {
            ItemStack moved = mc.player.getInventory().getStack(target);
            SevenBuilderAddon.LOG.info("[elytra] firework hotbar top-up: slot {} now holds {} rocket(s)",
                    target, moved.isOf(Items.FIREWORK_ROCKET) ? moved.getCount() : 0);
        }
    }

    /** Fires one firework rocket from a real hotbar slot. */
    private boolean useFirework() {
        fireworkFailure = "";
        if (mc.player == null) {
            fireworkFailure = "no player";
            return false;
        }
        if (mc.interactionManager == null) {
            fireworkFailure = "no interaction manager";
            return false;
        }
        if (mc.currentScreen != null) {
            fireworkFailure = "a screen is open (" + mc.currentScreen.getClass().getSimpleName() + ")";
            return false;
        }
        if (mc.player.getItemCooldownManager().isCoolingDown(Items.FIREWORK_ROCKET)) {
            fireworkFailure = "firework item cooldown";
            return false;
        }
        int slot = directHotbarRocketSlot();
        if (slot < 0) slot = InventoryService.ensureHotbar(Items.FIREWORK_ROCKET);
        if (slot < 0 || slot > 8) {
            fireworkFailure = "no firework rocket in the hotbar (inventory rockets="
                    + InvUtils.find(Items.FIREWORK_ROCKET).count() + ")";
            return false;
        }
        if (mc.player.getInventory().selectedSlot != slot) {
            mc.player.getInventory().selectedSlot = slot;
            if (mc.getNetworkHandler() != null) {
                mc.getNetworkHandler().sendPacket(new UpdateSelectedSlotC2SPacket(slot));
            }
        }
        ItemStack hand = mc.player.getMainHandStack();
        if (!hand.isOf(Items.FIREWORK_ROCKET)) {
            fireworkFailure = "main hand holds " + hand.getItem() + " x" + hand.getCount()
                    + " instead of a firework rocket (slot " + slot + ")";
            return false;
        }
        ActionResult result = mc.interactionManager.interactItem(mc.player, Hand.MAIN_HAND);
        if (result.isAccepted()) {
            mc.player.swingHand(Hand.MAIN_HAND);
            return true;
        }
        fireworkFailure = "interactItem returned " + result + " with "
                + hand.getCount() + " rocket(s) in hand";
        return false;
    }

    /** Direct scan avoids Meteor's FindItemResult rejecting stacks while a screen is closing. */
    private int directHotbarRocketSlot() {
        if (mc.player == null) return -1;
        for (int i = 0; i < 9; i++) {
            if (mc.player.getInventory().getStack(i).isOf(Items.FIREWORK_ROCKET)) return i;
        }
        return -1;
    }

    /** Yaw/pitch toward the travel target while climbing. */
    private void aimAtTarget() {
        aimAtTarget(-15.0f);
    }

    private void aimAtTarget(float pitch) {
        if (mc.player == null || target == null) return;
        Vec3d delta = Vec3d.ofCenter(target).subtract(mc.player.getPos());
        if (delta.horizontalLengthSquared() < 1.0E-4) return;
        float yaw = (float) Math.toDegrees(Math.atan2(-delta.x, delta.z));
        mc.player.setYaw(yaw);
        mc.player.setPitch(pitch);
    }

    private void releaseJumpKey() {
        if (!takeoffJumpHeld) return;
        takeoffJumpHeld = false;
        mc.options.jumpKey.setPressed(false);
    }

    private boolean startWalk(Bridge api) {
        return startWalk(api, target);
    }

    private boolean startWalk(Bridge api, BlockPos goal) {
        try {
            // Baritone's allowBreak defaults to true, so its pathfinder happily mines any block
            // that blocks the route. In a builder that is never acceptable: it destroyed freshly
            // placed wall signs by breaking their grass-block supports. The builder has its own
            // break service for explicit corrections; pathfinding must never edit the world.
            disableBaritoneWorldEditing();
            Object goalObject = api.goalBlock(goal);
            api.setGoalAndPath(goalObject);
            return true;
        } catch (Throwable throwable) {
            error = "Baritone walking start failed: " + rootMessage(throwable);
            return false;
        }
    }

    /**
     * Turns off Baritone's autonomous block breaking and placing. {@code allowBreak} defaults to
     * {@code true} and {@code allowPlace} also defaults to {@code true}; both let the pathfinder
     * modify the world behind the builder's back. The addon does all edits itself through
     * {@link BreakService} and {@link PlacementService}, so pathing must be read-only.
     */
    public static void disableBaritoneWorldEditing() {
        try {
            if (readBooleanSetting("allowBreak")) writeSetting("allowBreak", false);
        } catch (Throwable ignored) {
        }
        try {
            if (readBooleanSetting("allowPlace")) writeSetting("allowPlace", false);
        } catch (Throwable ignored) {
        }
    }

    private boolean elytraActive() throws Exception {
        if (elytraProcess == null) return false;
        if (bridge.elytraIsActive()) return true;
        return bridge.elytraCurrentDestination() != null;
    }

    private boolean pathingActive() throws Exception {
        // A goal merely being set is not evidence of progress. Baritone's custom-goal process
        // reports active for as long as a goal exists, even when its pathfinder found no path and
        // the player never moves. Counting that as travel activity kept dead local walks alive for
        // the full multi-minute timeout. Only a live path (or an actual pathing process) counts;
        // the supervisor's calculating grace covers the initial search.
        return bridge.isPathing() || bridge.hasCurrentPath();
    }

    /**
     * Finds a standable block near a target, used for short local walks to a build position or a
     * container. Never returns the target block itself, so Baritone does not try to stand inside the
     * block the builder is about to place.
     */
    public static BlockPos standableNear(BlockPos target, int radius) {
        return standableNear(target, radius, null, 0.0);
    }

    /**
     * Same as {@link #standableNear(BlockPos, int)} but never returns {@code avoid} itself and, when
     * {@code minAvoidDistance} is positive, keeps candidates at least that far (horizontally) from
     * it. This is used when the player is standing inside a block that must be placed: walking to a
     * spot one block away is often considered "already there" by Baritone, so the builder must pick
     * a genuinely different pocket.
     */
    public static BlockPos standableNear(BlockPos target, int radius, BlockPos avoid,
                                         double minAvoidDistance) {
        if (mc.world == null || target == null) return null;
        int r = Math.max(1, Math.min(6, radius));
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (int dy = -2; dy <= 2; dy++) {
            for (int dz = -r; dz <= r; dz++) {
                for (int dx = -r; dx <= r; dx++) {
                    if (dx == 0 && dy == 0 && dz == 0) continue;
                    BlockPos candidate = target.add(dx, dy, dz);
                    if (avoid != null) {
                        if (candidate.equals(avoid)) continue;
                        if (minAvoidDistance > 0.0) {
                            int adx = candidate.getX() - avoid.getX();
                            int adz = candidate.getZ() - avoid.getZ();
                            if (Math.sqrt((double) adx * adx + (double) adz * adz) < minAvoidDistance) {
                                continue;
                            }
                        }
                    }
                    if (!isStandable(candidate)) continue;
                    double horizontal = Math.sqrt((double) dx * dx + (double) dz * dz);
                    double score = horizontal + Math.abs(dy) * 0.75
                            + candidate.getSquaredDistance(target) * 0.01;
                    if (score < bestScore) {
                        bestScore = score;
                        best = candidate;
                    }
                }
            }
        }
        return best;
    }

    /**
     * Nearest standable cell <em>beside</em> a container rather than on top of it. Storage chests
     * are often set flush into a floor; their 0.875-high collision top makes the cell above the
     * chest look standable to {@link #isStandable(BlockPos)}, and it wins {@link #standableNear}
     * because it is horizontally adjacent, but Baritone cannot path onto the chest lid. Every
     * storage approach then timed out one block away. Reject any candidate supported by a
     * container and require the container to be within interaction reach from the chosen tile.
     */
    public static BlockPos standableBeside(BlockPos container, int radius) {
        if (mc.world == null || mc.player == null || container == null) return null;
        int r = Math.max(1, Math.min(5, radius));
        BlockPos player = mc.player.getBlockPos();
        Vec3d containerCenter = Vec3d.ofCenter(container);
        double reach = 4.4 * 4.4;
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (int dy = -2; dy <= 2; dy++) {
            for (int dz = -r; dz <= r; dz++) {
                for (int dx = -r; dx <= r; dx++) {
                    if (dx == 0 && dy == 0 && dz == 0) continue;
                    BlockPos candidate = container.add(dx, dy, dz);
                    if (candidate.equals(player)) continue;
                    BlockPos support = candidate.down();
                    if (support.equals(container)) continue;
                    if (isContainerBlockState(mc.world.getBlockState(support))) continue;
                    if (!isStandable(candidate) || !isBaritoneGoalCell(candidate)) continue;
                    Vec3d eye = Vec3d.ofCenter(candidate).add(0, 1.62, 0);
                    if (eye.squaredDistanceTo(containerCenter) > reach) continue;
                    double horizontal = Math.sqrt((double) dx * dx + (double) dz * dz);
                    double score = horizontal + Math.abs(dy) * 0.75;
                    if (score < bestScore) {
                        bestScore = score;
                        best = candidate;
                    }
                }
            }
        }
        return best;
    }

    private static boolean isContainerBlockState(BlockState state) {
        return state.getBlock() instanceof net.minecraft.block.ChestBlock
                || state.getBlock() instanceof net.minecraft.block.BarrelBlock
                || state.getBlock() instanceof net.minecraft.block.ShulkerBoxBlock;
    }

    /**
     * Picks a standable pocket from which {@code target} is genuinely within vanilla reach, while
     * preferring pockets on the player's current floor. A pocket two blocks away but one floor up
     * can be perfect for placing the block yet unreachable on foot while the upper floor is still
     * being built; Baritone then searches the whole region, times out, and the same target is
     * retried forever. Preferring a same-level pocket keeps the local walk genuinely local.
     */
    public static BlockPos standableWithinReach(BlockPos target, int radius, BlockPos avoid,
                                                double minAvoidDistance) {
        return standableWithinReach(target, radius, avoid, minAvoidDistance, null);
    }

    /**
     * Variant used for state-planned placements. When {@code clickSide} is horizontal, the
     * clicked face must actually be visible: the pocket's eye has to lie on the outward side of
     * the face plane shared with the support block. Without this the flood fill happily returned
     * pockets behind the support wall (the wall-sign ping-pong at -24,-51,-835), the placement
     * ray hit the opposite face, and the server produced a standing sign instead of a wall sign.
     */
    public static BlockPos standableWithinReach(BlockPos target, int radius, BlockPos avoid,
                                                double minAvoidDistance, Direction clickSide) {
        if (mc.world == null || target == null || mc.player == null) return null;
        int r = Math.max(1, Math.min(6, radius));
        BlockPos player = mc.player.getBlockPos();
        // Only goals Baritone can genuinely stand at: a bottom slab or trapdoor cell looks
        // standable to a player but is an impassable node in Baritone's movement model.
        Set<Long> walkable = strictReachablePocketsCached();
        Vec3d targetCenter = Vec3d.ofCenter(target);
        // Vanilla reach is 4.5 blocks from the eye to the clicked face. Use 4.4 so the chosen
        // pocket is comfortable but still allows placing a block one or two floors below from a
        // real floor tile. The old 4.0 limit rejected valid ground pockets such as the wall sign
        // at -29,-52,-825 that is 4.01 blocks from the grass at -29,-57,-824.
        double reach = 4.4 * 4.4;
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        boolean enforceSide = clickSide != null && clickSide.getAxis().isHorizontal();
        Vec3d facePlane = enforceSide
                ? Vec3d.ofCenter(target.offset(clickSide.getOpposite()))
                        .add(Vec3d.of(clickSide.getVector()).multiply(0.5))
                : Vec3d.ZERO;
        Vec3d outward = enforceSide ? Vec3d.of(clickSide.getVector()) : Vec3d.ZERO;
        // Search below the target as well as above it. Many exterior decorations (wall signs,
        // lanterns, roof trim) are five blocks above the ground but perfectly placeable from a
        // ground tile; restricting the search to +/-2 forced a working-level walk that Baritone
        // could not complete and stalled the whole layer.
        for (int dy = -5; dy <= 2; dy++) {
            for (int dz = -r; dz <= r; dz++) {
                for (int dx = -r; dx <= r; dx++) {
                    BlockPos candidate = target.add(dx, dy, dz);
                    if (candidate.equals(player)) continue;
                    // Never stand in the block that is about to be placed. The target cell is
                    // usually air and therefore "standable", and with distance zero it wins every
                    // scoring pass. The builder then walked to the target itself (even five floors
                    // up), timed out, and never placed it. Place from a real neighbouring pocket.
                    if (candidate.equals(target)) continue;
                    if (isUnbuiltSolidSchematicCell(candidate)) continue;
                    if (isPocketBlocked(candidate.asLong())) continue;
                    // Do not walk down into a sealed interior cavity. The flood fill models
                    // one-block drops, so an under-stair void looks reachable from the working
                    // floor, but Baritone cannot climb back out of the 1.5-block stair well and
                    // the whole layer stalls. Exterior ground pockets (needed for lanterns and
                    // wall signs five blocks up) still pass because they see the sky.
                    if (candidate.getY() < player.getY() - 1 && !mc.world.isSkyVisible(candidate)) {
                        continue;
                    }
                    if (avoid != null) {
                        if (candidate.equals(avoid)) continue;
                        if (minAvoidDistance > 0.0) {
                            int adx = candidate.getX() - avoid.getX();
                            int adz = candidate.getZ() - avoid.getZ();
                            if (Math.sqrt((double) adx * adx + (double) adz * adz) < minAvoidDistance) {
                                continue;
                            }
                        }
                    }
                    if (!isStandable(candidate)) continue;
                    if (!isBaritoneGoalCell(candidate)) continue;
                    Vec3d eye = Vec3d.ofCenter(candidate).add(0, 1.62, 0);
                    if (eye.squaredDistanceTo(targetCenter) > reach) continue;
                    if (enforceSide && eye.subtract(facePlane).dotProduct(outward) < 0.2) continue;
                    // Being within four blocks is not enough: the placing ray must not be blocked by
                    // a wall. The old code happily picked a pocket on the far side of a floor or
                    // wall, sent placements the server silently rejected, and burned all attempts on
                    // each position. Reject anything without a clear line to the target cell.
                    if (!hasLineOfSight(candidate, targetCenter)) continue;
                    // Distance from the player's feet dominates: every extra block of walking is a
                    // block Baritone has to path through the half-built house. Vertical distance is
                    // weighted heavily because a floor change usually means stairs that do not exist
                    // yet.
                    int px = candidate.getX() - player.getX();
                    int py = candidate.getY() - player.getY();
                    int pz = candidate.getZ() - player.getZ();
                    double playerDistance = Math.sqrt((double) (px * px + pz * pz))
                            + Math.abs(py) * 4.0;
                    // Walking up onto another floor is far riskier than walking a few blocks on the
                    // current floor: upper rooms are usually sealed until their floor and doors are
                    // built, and Baritone can spend minutes exploring a staircase that does not
                    // exist yet. Prefer a reachable tile below the target whenever one exists; the
                    // placement reach check above still guarantees the block can be clicked.
                    if (py > 0) playerDistance += py * 6.0;
                    // Only consider pockets the flood fill can actually reach from the player.
                    // Merely penalising disconnected pockets still let a close but sealed cell win
                    // over a slightly farther walkable one, and Baritone then stalled for the whole
                    // travel timeout trying to reach it.
                    if (!walkable.contains(candidate.asLong())) continue;
                    double score = playerDistance + candidate.getSquaredDistance(target) * 0.05;
                    if (score < bestScore) {
                        bestScore = score;
                        best = candidate;
                    }
                }
            }
        }
        return best;
    }

    private static long reachCachePos = Long.MIN_VALUE;
    private static long reachCacheAtMs;
    private static Set<Long> reachCache = Set.of();

    /**
     * Pockets Baritone genuinely failed to path to. The flood fill and Baritone disagree about
     * some cells (notably one-block jumps at half-built floors); retrying the same goal costs
     * minutes of pathfinding and moves the bot nowhere. Blacklisted pockets are skipped when
     * choosing a local walk goal until their wall-clock expiry passes.
     */
    private static final Map<Long, Long> blockedPockets = new HashMap<>();

    public static void blockPocket(BlockPos pos, int ticks) {
        if (pos == null) return;
        long now = System.currentTimeMillis();
        blockedPockets.entrySet().removeIf(entry -> entry.getValue() <= now);
        blockedPockets.put(pos.asLong(), now + Math.max(20, ticks) * 50L);
    }

    private static boolean isPocketBlocked(long packed) {
        Long expireAt = blockedPockets.get(packed);
        if (expireAt == null) return false;
        if (expireAt <= System.currentTimeMillis()) {
            blockedPockets.remove(packed);
            return false;
        }
        return true;
    }

    /** Clears temporary pocket blacklisting (new build session / manual restart). */
    public static void clearBlockedPockets() {
        blockedPockets.clear();
    }

    /**
     * Drops the cached flood fill. Called after a real door interaction: the player has not moved,
     * so the position-based cache alone would keep reporting the newly opened doorway as sealed.
     */
    public static void invalidateReachCache() {
        reachCachePos = Long.MIN_VALUE;
        reachCacheAtMs = 0L;
    }

    /** True when a local walk from the player to {@code pos} exists without breaking or placing. */
    public static boolean isWalkReachable(BlockPos pos) {
        if (pos == null) return false;
        return reachablePocketsCached().contains(pos.asLong());
    }

    /** Vertical distance (in blocks) of unobstructed, fluid-free space at and above the feet. */
    public static int takeoffClearanceHeight(BlockPos feet) {
        if (mc.world == null || feet == null) return 0;
        // Start at the feet cell itself. A shallow puddle at the feet (common at shorelines and
        // world spawn) does not block the jump but makes the server reject START_FALL_FLYING
        // because the player is touching water, so it must count as zero clearance.
        int dy = 0;
        while (dy <= 24) {
            int spread = dy <= 1 ? 0 : 1;
            for (int dx = -spread; dx <= spread; dx++) {
                for (int dz = -spread; dz <= spread; dz++) {
                    BlockPos p = feet.add(dx, dy, dz);
                    if (!mc.world.isInBuildLimit(p)) return dy - 1;
                    if (!mc.world.isChunkLoaded(p.getX() >> 4, p.getZ() >> 4)) return dy - 1;
                    BlockState state = mc.world.getBlockState(p);
                    if (!state.getCollisionShape(mc.world, p).isEmpty()) return dy - 1;
                    if (!state.getFluidState().isEmpty()) return dy - 1;
                }
            }
            dy++;
        }
        return 24;
    }

    /**
     * True when a manual elytra takeoff can climb vertically without hitting a roof or wall. The
     * first rocket boost with a normal look direction is mostly horizontal, and hitting a wall at
     * rocket speed is fatal; a large clear column is required before any jump is attempted.
     */
    public static boolean hasElytraTakeoffClearance(BlockPos feet) {
        if (mc.world == null || mc.player == null || feet == null) return false;
        if (!isStandable(feet)) return false;
        return takeoffClearanceHeight(feet) >= 16;
    }

    /**
     * Nearest walkable standable cell (from the player's own flood fill) with a real takeoff
     * column. The player must be able to walk there; airborne pockets are rejected.
     *
     * <p>When the player is inside a finished room the local flood fill often cannot reach the
     * outdoors even though a real staircase/door route exists: the fill refuses drops, closed
     * doors and cells whose support is not yet placed. Returning null there used to abort every
     * restock trip with "no clear Elytra takeoff spot", trapping the builder inside the house.
     * Fall back to a geometric search over genuinely standable, sky-clear cells; Baritone then
     * owns the walk and can open doors and use stairs. If that route is truly impossible the
     * normal walk timeout reports it instead of faking a flight.
     */
    public static BlockPos findElytraTakeoffSpot(BlockPos from, int radius) {
        if (mc.world == null || mc.player == null || from == null) return null;
        int r = Math.max(4, Math.min(64, radius));
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (long packed : reachablePocketsCached()) {
            BlockPos candidate = BlockPos.fromLong(packed);
            int dx = candidate.getX() - from.getX();
            int dz = candidate.getZ() - from.getZ();
            int dy = candidate.getY() - from.getY();
            if (Math.abs(dx) > r || Math.abs(dz) > r || Math.abs(dy) > 6) continue;
            if (isPocketBlocked(packed)) continue;
            if (!hasElytraTakeoffClearance(candidate)) continue;
            double score = Math.sqrt((double) (dx * dx + dz * dz)) + Math.abs(dy) * 3.0;
            if (score < bestScore) {
                bestScore = score;
                best = candidate;
            }
        }
        if (best != null) return best;

        // Geometric fallback. Scan real world columns near the working level. Cells above the
        // player are heavily penalised: a rooftop is sky-clear but normally unreachable from the
        // room below, while the ground outside the house is both clear and walkable.
        int minY = Math.max(mc.world.getBottomY() + 1, from.getY() - 12);
        int maxY = Math.min(mc.world.getTopY() - 1, from.getY() + 12);
        double maxScore = Double.MAX_VALUE;
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                if (dx * dx + dz * dz > r * r) continue;
                int x = from.getX() + dx;
                int z = from.getZ() + dz;
                if (!mc.world.isChunkLoaded(x >> 4, z >> 4)) continue;
                for (int y = minY; y <= maxY; y++) {
                    BlockPos candidate = new BlockPos(x, y, z);
                    if (!mc.world.isAir(candidate) || !mc.world.isAir(candidate.up())) continue;
                    if (!isStandable(candidate)) continue;
                    if (!hasElytraTakeoffClearance(candidate)) continue;
                    double score = Math.sqrt((double) (dx * dx + dz * dz))
                            + Math.abs(y - from.getY()) * 3.0;
                    if (y > from.getY() + 2) score += 25.0;
                    if (score < maxScore) {
                        maxScore = score;
                        best = candidate;
                    }
                }
            }
        }
        return best;
    }

    /**
     * Flood fill over standable pockets from the player. This mirrors the part of Baritone's search
     * that matters for a short trip inside the house (walk, jump one block up, drop up to two) and
     * deliberately ignores mining/placing. Cached briefly because the layer scheduler asks for
     * several candidate pockets per tick.
     */
    private static Set<Long> reachablePocketsCached() {
        if (mc.player == null || mc.world == null) return Set.of();
        long now = System.currentTimeMillis();
        long start = mc.player.getBlockPos().asLong();
        if (reachCachePos != start || now - reachCacheAtMs > 750L) {
            reachCache = computeReachablePockets();
            reachCachePos = start;
            reachCacheAtMs = now;
        }
        return reachCache;
    }

    private static Set<Long> computeReachablePockets() {
        Set<Long> seen = new HashSet<>();
        if (mc.player == null || mc.world == null) return seen;
        BlockPos start = mc.player.getBlockPos();
        seen.add(start.asLong());
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        queue.add(start);
        int minY = start.getY() - 8;
        int maxY = start.getY() + 8;
        int[][] offsets = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
        while (!queue.isEmpty() && seen.size() < 8000) {
            BlockPos p = queue.poll();
            for (int dy = -2; dy <= 1; dy++) {
                for (int[] offset : offsets) {
                    BlockPos candidate = p.add(offset[0], dy, offset[1]);
                    if (candidate.getY() < minY || candidate.getY() > maxY) continue;
                    // Baritone will not cut a diagonal through a solid corner even though both
                    // destination cells are standable. Allowing it made the flood fill advertise
                    // pockets on the far side of a wall joint; the elytra takeoff walk then sent
                    // Baritone at an unreachable goal and it searched millions of nodes. Only take
                    // a diagonal when the two side cells are genuinely passable too.
                    if (offset[0] != 0 && offset[1] != 0) {
                        if (!isFootSpaceClear(p.add(offset[0], dy, 0))
                                || !isFootSpaceClear(p.add(0, dy, offset[1]))) continue;
                    }
                    if (!isStandable(candidate)) continue;
                    if (seen.add(candidate.asLong())) queue.add(candidate);
                }
            }
        }
        return seen;
    }

    /**
     * Baritone-consistent standability. Baritone's pathfinder does not treat a cell containing a
     * bottom slab, any trapdoor, or any other partial block as enterable: it can only walk on top
     * of such a block, one cell higher. The addon's physical flood fill is deliberately more
     * permissive (a player can stand on a slab top), but using such a cell as a Baritone
     * {@code GoalBlock} makes the pathfinder search forever and then stop without moving.
     *
     * <p>This stricter test is used for every walk goal: feet and head must be genuine air (or an
     * open wooden door, which Baritone knows how to open/pass), and the floor must be a block
     * Baritone can stand on with a full top at this node's Y. Slabs and trapdoors are excluded;
     * top slabs, stairs and farmland are accepted because their top surface is at the node floor.
     */
    public static boolean isBaritoneGoalCell(BlockPos pos) {
        if (mc.world == null || pos == null || !mc.world.isInBuildLimit(pos)) return false;
        if (!mc.world.isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) return false;
        BlockState feet = mc.world.getBlockState(pos);
        if (!isBaritonePassable(feet)) return false;
        BlockState head = mc.world.getBlockState(pos.up());
        if (!isBaritonePassable(head)) return false;
        BlockState below = mc.world.getBlockState(pos.down());
        if (below.isAir() || below.isReplaceable()) return false;
        if (!below.getFluidState().isEmpty()) return false;
        if (below.getBlock() instanceof TrapdoorBlock) return false;
        // A bottom stair is not a safe final goal. Its collision box has a full 1.0 top and a
        // full-width bounding box, so the old check accepted it, but the player standing at the
        // centre straddles the low tread and the upper step. Live: the builder repeatedly chose
        // -27,-55,-837 (bottom deepslate stair, facing south) and then could not jump out of the
        // 1.5-block stair well; it oscillated between y=-54.5 and -53.8 until a restock flight
        // rescued it. Stairs remain flood-fill traversal nodes so the staircase still connects
        // floors, but they may not be selected as a working-level or local-walk destination.
        if (below.getBlock() instanceof net.minecraft.block.StairsBlock
                && below.get(Properties.BLOCK_HALF)
                        == net.minecraft.block.enums.BlockHalf.BOTTOM) {
            return false;
        }
        VoxelShape support = below.getCollisionShape(mc.world, pos.down());
        if (support.isEmpty()) return false;
        double top = support.getMax(Direction.Axis.Y);
        // Full floors (stairs, top slabs, farmland, normal blocks) are 0.8..1.0. Low plates
        // (bottom slabs, trapdoors, carpets) are not full standing surfaces for a Baritone node,
        // and walls/fences (1.5) or closed doors (2.0) intrude into this cell. The addon used to
        // advertise cells above walls as standable, and Baritone then searched forever for a goal
        // no path can reach.
        if (!StandingSupport.isValidSupportTop(top)) return false;
        net.minecraft.util.math.Box box = support.getBoundingBox();
        return box.minX <= 0.5 && box.maxX >= 0.5
                && box.minZ <= 0.5 && box.maxZ >= 0.5;
    }

    private static boolean isBaritonePassable(BlockState state) {
        return state.isAir() || state.isReplaceable() || isOpenWoodenDoor(state);
    }

    /**
     * True when this cell is a schematic block that has not been built yet and whose collision
     * would fill most of the feet space. Walking there is self-defeating: the builder stands in
     * the very wall/floor cell it is about to place, then has to walk away before it can place and
     * often ends up inside the next course of the same wall. Partial expected blocks (carpets,
     * slabs, closed bottom trapdoors) are deliberately allowed because the player stands on them
     * and they are legitimate floor tiles.
     */
    private static boolean isUnbuiltSolidSchematicCell(BlockPos pos) {
        if (mc.world == null || pos == null) return false;
        BlockState expected = LitematicaBridge.expectedState(pos);
        if (expected == null || expected.isAir()) return false;
        BlockState actual = mc.world.getBlockState(pos);
        if (!actual.isAir() && !actual.isReplaceable()) return false;
        VoxelShape shape = expected.getCollisionShape(mc.world, pos);
        if (shape.isEmpty()) return false;
        return shape.getMax(Direction.Axis.Y) > 0.6;
    }

    private static long strictReachCachePos = Long.MIN_VALUE;
    private static long strictReachCacheAtMs;
    private static Set<Long> strictReachCache = Set.of();

    /**
     * Flood fill restricted to cells Baritone can actually use as goal nodes. Starting from the
     * player's own cell (which may be on a slab), it only expands into full-top floors. This is
     * the set used to choose working-level and local-walk destinations.
     */
    private static Set<Long> strictReachablePocketsCached() {
        if (mc.player == null || mc.world == null) return Set.of();
        long now = System.currentTimeMillis();
        long start = mc.player.getBlockPos().asLong();
        if (strictReachCachePos != start || now - strictReachCacheAtMs > 750L) {
            strictReachCache = computeStrictReachablePockets();
            strictReachCachePos = start;
            strictReachCacheAtMs = now;
        }
        return strictReachCache;
    }

    private static Set<Long> computeStrictReachablePockets() {
        Set<Long> seen = new HashSet<>();
        if (mc.player == null || mc.world == null) return seen;
        BlockPos start = mc.player.getBlockPos();
        seen.add(start.asLong());
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        queue.add(start);
        int minY = start.getY() - 8;
        int maxY = start.getY() + 8;
        int[][] offsets = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
        while (!queue.isEmpty() && seen.size() < 8000) {
            BlockPos p = queue.poll();
            for (int dy = -2; dy <= 1; dy++) {
                for (int[] offset : offsets) {
                    BlockPos candidate = p.add(offset[0], dy, offset[1]);
                    if (candidate.getY() < minY || candidate.getY() > maxY) continue;
                    if (offset[0] != 0 && offset[1] != 0) {
                        if (!isFootSpaceClear(p.add(offset[0], dy, 0))
                                || !isFootSpaceClear(p.add(0, dy, offset[1]))) continue;
                    }
                    // Traverse stair treads, bottom slabs and low plates as intermediate nodes.
                    // They are not valid final Baritone goals, but the pathfinder climbs a
                    // staircase through exactly these cells. Requiring a full floor here made the
                    // flood fill stop at the bottom of the main staircase, so the engine believed
                    // the next floor was unreachable and picked a geometric cell on the far side
                    // of a wall; Baritone then timed out for minutes while the player bounced
                    // against the stair fence. Goals are still filtered by isBaritoneGoalCell in
                    // findReachableAtLevel/standableWithinReach, so only traversal is loosened.
                    if (!isStandableLevelGoal(candidate)) continue;
                    if (seen.add(candidate.asLong())) queue.add(candidate);
                }
            }
        }
        return seen;
    }

    /**
     * Picks a reachable goal cell from which the largest number of pending build positions is
     * inside vanilla placement reach. The old scheduler walked toward the single nearest block,
     * arrived at the edge of a dense room, placed one block, then walked again. Choosing the
     * centre of the pending cluster lets the batch path place several blocks per trip.
     *
     * @param around   trigger position; the walk should stay near it
     * @param targets  pending positions in the current layer
     * @param radius   horizontal search radius around {@code around}
     */
    public static BlockPos clusterPocket(BlockPos around, List<BlockPos> targets, int radius,
                                         BlockPos avoid, double minAvoidDistance) {
        return clusterPocket(around, targets, radius, avoid, minAvoidDistance, null);
    }

    /**
     * State-aware cluster variant. {@code triggerSide} is the face the triggering block must be
     * clicked on. When it is horizontal, the candidate pocket must see that face from its outward
     * side; otherwise the walk can stop behind the support wall and the server builds the wrong
     * variant (a standing sign instead of a wall sign). The other targets are not side-filtered:
     * the scheduler still plans each one from the player's real position and defers the ones it
     * cannot reproduce, and the extra reach is what turns one walk into a batch of placements.
     */
    public static BlockPos clusterPocket(BlockPos around, List<BlockPos> targets, int radius,
                                         BlockPos avoid, double minAvoidDistance,
                                         Direction triggerSide) {
        if (mc.world == null || mc.player == null || around == null || targets == null
                || targets.isEmpty()) return null;
        int r = Math.max(3, Math.min(16, radius));
        BlockPos player = mc.player.getBlockPos();
        Set<Long> walkable = strictReachablePocketsCached();
        Vec3d aroundCenter = Vec3d.ofCenter(around);
        double reachSq = 4.4 * 4.4;
        boolean enforceSide = triggerSide != null && triggerSide.getAxis().isHorizontal();
        Vec3d facePlane = enforceSide
                ? Vec3d.ofCenter(around.offset(triggerSide.getOpposite()))
                        .add(Vec3d.of(triggerSide.getVector()).multiply(0.5))
                : Vec3d.ZERO;
        Vec3d outward = enforceSide ? Vec3d.of(triggerSide.getVector()) : Vec3d.ZERO;
        BlockPos best = null;
        double bestScore = -Double.MAX_VALUE;
        for (long packed : walkable) {
            BlockPos candidate = BlockPos.fromLong(packed);
            int dx = candidate.getX() - around.getX();
            int dz = candidate.getZ() - around.getZ();
            if (Math.abs(dx) > r || Math.abs(dz) > r) continue;
            if (Math.abs(candidate.getY() - around.getY()) > 5) continue;
            if (candidate.equals(player) || candidate.equals(around)) continue;
            if (isPocketBlocked(packed)) continue;
            if (isUnbuiltSolidSchematicCell(candidate)) continue;
            if (!isBaritoneGoalCell(candidate)) continue;
            // Same sealed-cavity rule as standableWithinReach: a cluster pocket below the player
            // that cannot see the sky is inside a crawlspace, not a legitimate overview of the
            // layer. Exterior ground pockets remain eligible.
            if (candidate.getY() < player.getY() - 1 && !mc.world.isSkyVisible(candidate)) {
                continue;
            }
            if (avoid != null) {
                if (candidate.equals(avoid)) continue;
                if (minAvoidDistance > 0.0) {
                    int adx = candidate.getX() - avoid.getX();
                    int adz = candidate.getZ() - avoid.getZ();
                    if (Math.sqrt((double) adx * adx + (double) adz * adz) < minAvoidDistance) continue;
                }
            }
            Vec3d eye = Vec3d.ofCenter(candidate).add(0, 1.62, 0);
            if (eye.squaredDistanceTo(aroundCenter) > reachSq) continue;
            if (enforceSide && eye.subtract(facePlane).dotProduct(outward) < 0.2) continue;
            if (!hasLineOfSight(candidate, aroundCenter)) continue;
            int covered = 0;
            for (BlockPos target : targets) {
                if (eye.squaredDistanceTo(Vec3d.ofCenter(target)) <= reachSq) covered++;
            }
            if (covered < 2) continue;
            double distance = Math.sqrt(candidate.getSquaredDistance(player));
            double aroundDistance = Math.sqrt(candidate.getSquaredDistance(around));
            // Prefer a pocket on the working floor. Pockets several floors below the target are
            // reachable in the flood fill and geometrically inside placement range, but walking
            // down to them and back up is what made a single layer take minutes per block.
            int py = candidate.getY() - around.getY();
            double verticalPenalty = Math.abs(py) * 2.0 + Math.max(0, -py - 1) * 10.0;
            double score = covered * 10.0 - distance - aroundDistance * 0.5 - verticalPenalty;
            if (score > bestScore) {
                bestScore = score;
                best = candidate.toImmutable();
            }
        }
        return best;
    }

    /** Feet and head are open air (or an open wooden door/trapdoor), regardless of the floor below. */
    private static boolean isFootSpaceClear(BlockPos pos) {
        if (mc.world == null) return false;
        BlockState feet = mc.world.getBlockState(pos);
        boolean plate = isLowFloorPlate(feet, pos);
        if (!(feet.isAir() || feet.isReplaceable() || isOpenWoodenDoor(feet)
                || isOpenWoodenTrapdoor(feet) || plate)) return false;
        BlockState head = mc.world.getBlockState(pos.up());
        if (!(head.isAir() || head.isReplaceable() || isOpenWoodenDoor(head)
                || isOpenWoodenTrapdoor(head))) return false;
        // A low floor plate raises the feet by up to half a block, so the body also needs the
        // cell above the head to be open. Plain air cells only need their own two cells.
        return !plate || isPassableCell(pos.up(2));
    }

    /** A single cell the player's body can occupy (air, replaceable, open door or open trapdoor). */
    private static boolean isPassableCell(BlockPos pos) {
        if (mc.world == null || !mc.world.isInBuildLimit(pos)) return false;
        if (!mc.world.isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) return false;
        BlockState state = mc.world.getBlockState(pos);
        return state.isAir() || state.isReplaceable() || isOpenWoodenDoor(state)
                || isOpenWoodenTrapdoor(state);
    }

    /**
     * True when this cell holds a thin floor plate at its bottom (bottom slab, closed bottom
     * trapdoor, carpet, snow layer). A player standing on such a plate has their feet cell exactly
     * at this block, not at the cell above it. Treating the cell above as standable created phantom
     * goals that Baritone could never reach: the player's feet stay 0.1-0.5 blocks below the
     * integer cell, so its pathfinder searched hundreds of thousands of nodes and stalled.
     */
    private static boolean isLowFloorPlate(BlockState state, BlockPos pos) {
        if (mc.world == null || state == null || state.isAir()) return false;
        if (!state.getFluidState().isEmpty()) return false;
        VoxelShape shape = state.getCollisionShape(mc.world, pos);
        if (shape.isEmpty()) return false;
        double top = shape.getMax(Direction.Axis.Y);
        if (top <= 0.02 || top > 0.6) return false;
        net.minecraft.util.math.Box box = shape.getBoundingBox();
        return box.minX <= 0.5 && box.maxX >= 0.5
                && box.minZ <= 0.5 && box.maxZ >= 0.5;
    }

    /**
     * True when the ray from the pocket's eye to the target cell centre reaches the target or one
     * of its direct neighbours. A hit further away is opaque wall/floor between the two.
     */
    private static boolean hasLineOfSight(BlockPos pocket, Vec3d targetCenter) {
        if (mc.world == null || mc.player == null) return false;
        Vec3d eye = new Vec3d(pocket.getX() + 0.5, pocket.getY() + 1.62, pocket.getZ() + 0.5);
        if (eye.squaredDistanceTo(targetCenter) < 0.01) return true;
        net.minecraft.util.hit.BlockHitResult hit = mc.world.raycast(
                new net.minecraft.world.RaycastContext(eye, targetCenter,
                        net.minecraft.world.RaycastContext.ShapeType.COLLIDER,
                        net.minecraft.world.RaycastContext.FluidHandling.NONE, mc.player));
        if (hit.getType() == net.minecraft.util.hit.HitResult.Type.MISS) return true;
        BlockPos hitPos = hit.getBlockPos();
        return Math.abs(hitPos.getX() - ((int) Math.floor(targetCenter.x))) <= 1
                && Math.abs(hitPos.getY() - ((int) Math.floor(targetCenter.y))) <= 1
                && Math.abs(hitPos.getZ() - ((int) Math.floor(targetCenter.z))) <= 1;
    }

    private static boolean isStandable(BlockPos pos) {
        if (mc.world == null || !mc.world.isInBuildLimit(pos)) return false;
        if (!mc.world.isChunkLoaded(pos.getX() >> 4, pos.getZ() >> 4)) return false;
        BlockState feet = mc.world.getBlockState(pos);
        BlockState head = mc.world.getBlockState(pos.up());
        boolean plate = isLowFloorPlate(feet, pos);
        if (!(feet.isAir() || feet.isReplaceable() || isOpenWoodenDoor(feet)
                || isOpenWoodenTrapdoor(feet) || plate)) return false;
        if (!(head.isAir() || head.isReplaceable() || isOpenWoodenDoor(head)
                || isOpenWoodenTrapdoor(head))) return false;
        if (plate) {
            // A low plate is its own floor: the player stands inside this cell, on top of the
            // plate. The block below is irrelevant (some decorative trapdoors are suspended).
            return isPassableCell(pos.up(2));
        }
        BlockState below = mc.world.getBlockState(pos.down());
        if (below.isAir() || below.isReplaceable()) return false;
        if (!below.getFluidState().isEmpty()) return false;
        // "Non-air below" is not enough. Open trapdoors and doors are thin vertical plates with no
        // collision under the centre of the block, and fences/walls only have a post. Treating such
        // a cell as standable made the flood fill and Baritone walk to a hole in the floor; the
        // player then stalled at the edge for the whole travel timeout. Require real collision at
        // the top centre of the block below.
        VoxelShape support = below.getCollisionShape(mc.world, pos.down());
        if (support.isEmpty()) return false;
        double top = support.getMax(Direction.Axis.Y);
        // Same rule as isBaritoneGoalCell: a wall/fence support is 1.5 blocks tall and occupies
        // the lower half of this cell. The player can balance on the post in vanilla, but it is
        // not a floor tile and must not become a flood-fill node or walk goal.
        if (!StandingSupport.isValidSupportTop(top)) return false;
        net.minecraft.util.math.Box box = support.getBoundingBox();
        return box.minX <= 0.5 && box.maxX >= 0.5
                && box.minZ <= 0.5 && box.maxZ >= 0.5;
    }

    /** Public wrapper used when the engine needs to choose a working-level destination. */
    public static boolean isStandableCell(BlockPos pos) {
        return isStandable(pos);
    }

    /**
     * Same as {@link #isStandable(BlockPos)} but rejects a low floor plate that floats in the air
     * (a bottom slab or trapdoor with nothing underneath). Such a cell is physically standable,
     * but Baritone cannot path onto a half-block shelf suspended in mid-air; using it as a
     * working-level goal made the pathfinder explore millions of nodes and then time out. Roof
     * trim cells like -34,-52,-826 are exactly this shape.
     */
    private static boolean isStandableLevelGoal(BlockPos pos) {
        if (!isStandable(pos)) return false;
        BlockState feet = mc.world.getBlockState(pos);
        if (!isLowFloorPlate(feet, pos)) return true;
        BlockState below = mc.world.getBlockState(pos.down());
        return !below.isAir() && !below.isReplaceable();
    }

    /**
     * Nearest walk-reachable standable cell at exactly {@code y} within {@code radius} of
     * {@code around}. Unlike {@link #findStandableAtLevel} this only returns cells the player's
     * own flood fill can already reach, so a working-level walk never starts toward a shelf that
     * has no staircase or doorway. This is the preferred source for a level goal.
     */
    public static BlockPos findReachableAtLevel(BlockPos around, int y, int radius) {
        if (mc.world == null || mc.player == null || around == null) return null;
        int r = Math.max(2, Math.min(32, radius));
        BlockPos player = mc.player.getBlockPos();
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (long packed : strictReachablePocketsCached()) {
            BlockPos p = BlockPos.fromLong(packed);
            if (p.getY() != y) continue;
            if (Math.abs(p.getX() - around.getX()) > r
                    || Math.abs(p.getZ() - around.getZ()) > r) continue;
            if (p.equals(player) || p.equals(around)) continue;
            if (isPocketBlocked(packed)) continue;
            if (isUnbuiltSolidSchematicCell(p)) continue;
            if (!isStandableLevelGoal(p) || !isBaritoneGoalCell(p)) continue;
            // Walk to the closest reachable cell to the player, not the one closest to the work
            // position. Scoring by target distance repeatedly chose a bookshelf top or wall shelf
            // on the far side of a sealed room at the same Y, so the bot "walked to the working
            // level" by standing still while Baritone searched millions of nodes for the target.
            // The radius filter already keeps the goal near the work; player distance is the
            // reliable predictor of a route that actually exists.
            double score = p.getSquaredDistance(player)
                    + p.getSquaredDistance(around) * 0.15;
            if (score < bestScore) {
                bestScore = score;
                best = p.toImmutable();
            }
        }
        return best;
    }

    /**
     * Highest walk-reachable standable cell at or below {@code maxY} within {@code radius} of
     * {@code around}. When the floor of the next working layer has not been built yet, there are
     * no cells at that exact Y, but the staircase may already have carried the player up to a
     * lower landing. Walking there puts the next layer within placement reach and lets the
     * builder extend the staircase one course at a time instead of parking the whole floor.
     */
    public static BlockPos findHighestReachableNear(BlockPos around, int maxY, int radius) {
        if (mc.world == null || mc.player == null || around == null) return null;
        int r = Math.max(2, Math.min(32, radius));
        BlockPos player = mc.player.getBlockPos();
        BlockPos best = null;
        int bestY = Integer.MIN_VALUE;
        double bestScore = Double.MAX_VALUE;
        for (long packed : strictReachablePocketsCached()) {
            BlockPos p = BlockPos.fromLong(packed);
            if (p.getY() > maxY) continue;
            if (Math.abs(p.getX() - around.getX()) > r
                    || Math.abs(p.getZ() - around.getZ()) > r) continue;
            if (p.equals(player) || p.equals(around)) continue;
            if (isPocketBlocked(packed)) continue;
            if (isUnbuiltSolidSchematicCell(p)) continue;
            if (!isStandableLevelGoal(p) || !isBaritoneGoalCell(p)) continue;
            double score = p.getSquaredDistance(player)
                    + p.getSquaredDistance(around) * 0.15;
            if (p.getY() > bestY || (p.getY() == bestY && score < bestScore)) {
                bestY = p.getY();
                bestScore = score;
                best = p.toImmutable();
            }
        }
        return best;
    }

    /**
     * Nearest standable cell at exactly {@code y} within {@code radius} of {@code around}. The
     * builder uses this to move to the level it is currently constructing: the house is built
     * floor by floor and standing one or two floors below leaves every target out of reach, while
     * the player's own flood fill cannot leave the current floor.
     */
    public static BlockPos findStandableAtLevel(BlockPos around, int y, int radius) {
        if (mc.world == null || mc.player == null || around == null) return null;
        int r = Math.max(2, Math.min(32, radius));
        BlockPos player = mc.player.getBlockPos();
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (BlockPos p : BlockPos.iterate(new BlockPos(around.getX() - r, y, around.getZ() - r),
                new BlockPos(around.getX() + r, y, around.getZ() + r))) {
            if (p.equals(player)) continue;
            // The target cell itself is air until it is built, so it always looks like the nearest
            // standable cell. Walking there is useless: the player then occupies the block to be
            // placed. Choose a genuine neighbour on the same floor instead.
            if (p.equals(around)) continue;
            if (!isStandableLevelGoal(p) || !isBaritoneGoalCell(p)) continue;
            if (isUnbuiltSolidSchematicCell(p)) continue;
            // A stairwell or doorway cell whose headroom is only two blocks is legal but tight:
            // Baritone often cannot thread the last jump and stalls there. Requiring a third open
            // cell makes the working-level destination an ordinary floor tile.
            if (!isPassableCell(p.up(2))) continue;
            if (isPocketBlocked(p.asLong())) continue;
            double score = p.getSquaredDistance(around)
                    + Math.max(0.0, Math.abs(p.getY() - player.getY()) - 1) * 8.0;
            if (score < bestScore) {
                bestScore = score;
                best = p.toImmutable();
            }
        }
        return best;
    }

    /**
     * Nearest full-floor goal cell at exactly {@code y}, without requiring our flood fill to
     * already reach it. Used only for the deliberate "walk back down to the ground floor" recovery
     * when the working floor is sealed off: the route may cross open trapdoors or slab floors that
     * our strict flood fill rejects, but Baritone can still descend it. The goal itself is still
     * Baritone-consistent so the walk can actually finish.
     */
    public static BlockPos findRecoveryGoalAtLevel(BlockPos around, int y, int radius) {
        if (mc.world == null || mc.player == null || around == null) return null;
        int r = Math.max(4, Math.min(48, radius));
        BlockPos player = mc.player.getBlockPos();
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (BlockPos p : BlockPos.iterate(new BlockPos(around.getX() - r, y, around.getZ() - r),
                new BlockPos(around.getX() + r, y, around.getZ() + r))) {
            if (p.equals(player) || p.equals(around)) continue;
            if (!isBaritoneGoalCell(p)) continue;
            if (!isPassableCell(p.up(2))) continue;
            if (isPocketBlocked(p.asLong())) continue;
            double score = p.getSquaredDistance(player)
                    + Math.max(0, Math.abs(p.getY() - player.getY()) - 1) * 8.0;
            if (score < bestScore) {
                bestScore = score;
                best = p.toImmutable();
            }
        }
        return best;
    }

    /**
     * An open wooden door still occupies its cell with a door block, but its collision plate sits
     * along the wall, so the doorway itself is genuinely walkable. Closed doors stay impassable so
     * the flood fill crosses a doorway only after the real right-click that opened it.
     */
    private static boolean isOpenWoodenDoor(BlockState state) {
        return state.getBlock() instanceof DoorBlock
                && !state.isOf(net.minecraft.block.Blocks.IRON_DOOR)
                && state.contains(Properties.OPEN)
                && state.get(Properties.OPEN);
    }

    /**
     * An open wooden trapdoor is a thin vertical plate at one edge of its cell, exactly like an
     * open door. The player can stand inside the cell (the plate is not under the centre), so it
     * must not make the whole cell impassable. The last run stalled here: the player was standing
     * in the cell of an open top trapdoor at -36,-52,-842, so isStandable() rejected the only
     * takeoff spot with real sky clearance and every restock trip failed without moving.
     */
    private static boolean isOpenWoodenTrapdoor(BlockState state) {
        return state.getBlock() instanceof TrapdoorBlock
                && !state.isOf(net.minecraft.block.Blocks.IRON_TRAPDOOR)
                && state.contains(Properties.OPEN)
                && state.get(Properties.OPEN);
    }

    private void stopProcess(boolean abort) {
        releaseJumpKey();
        elytraPathStarted = false;
        // Baritone's elytra process is backed by nether-pathfinder, a native library. Calling
        // onLostControl()/resetState()/cancelEverything() while it is still flying or in the
        // final landing phase can access-violate inside that DLL and kill the game. Leave the
        // process in control and let it finish its landing; the next travel start releases it
        // from the ground.
        boolean elytraProcessActive = false;
        if (bridge != null) {
            try {
                elytraProcessActive = bridge.elytraIsActive();
            } catch (Throwable ignored) {
            }
        }
        boolean airborneElytra = elytra && mc.player != null
                && (mc.player.isFallFlying()
                    || (elytraProcessActive && !mc.player.isOnGround()));
        if (bridge != null && !airborneElytra) {
            try {
                bridge.cancelEverything();
            } catch (Throwable ignored) {
            }
            // Always release the elytra process as well. It is a separate Baritone process and
            // cancelEverything() alone can leave it in control after a landing, silently blocking
            // every later walking goal.
            try {
                bridge.elytraOnLostControl();
                bridge.elytraResetState();
            } catch (Throwable ignored) {
            }
        } else if (bridge != null) {
            SevenBuilderAddon.LOG.info(
                    "[elytra] left Baritone in control to finish the landing before releasing it");
        }
        if (autoJumpChanged) {
            try {
                writeSetting("elytraAutoJump", previousAutoJump);
            } catch (Throwable ignored) {
            }
            autoJumpChanged = false;
        }
        elytraProcess = null;
    }

    private boolean isNether() {
        return mc.world != null
                && mc.world.getRegistryKey().getValue().getPath().equals("the_nether");
    }

    /* ── Baritone reflection bridge ───────────────────────────────────────── */

    private static Bridge bridge() {
        Bridge cached = cachedBridge;
        if (cached != null) return cached;
        synchronized (TravelService.class) {
            if (cachedBridge != null) return cachedBridge;
            try {
                cachedBridge = Bridge.open();
                lastBridgeError = "";
                return cachedBridge;
            } catch (Throwable throwable) {
                lastBridgeError = rootMessage(throwable);
                return null;
            }
        }
    }

    private static boolean classExists(String name) {
        try {
            Class.forName(name, false, TravelService.class.getClassLoader());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean hasMethod(String className, String methodName) {
        try {
            Class.forName(className, false, TravelService.class.getClassLoader()).getMethod(methodName);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean readBooleanSetting(String name) throws Exception {
        Object settings = Class.forName("baritone.api.BaritoneAPI").getMethod("getSettings").invoke(null);
        Object setting = settings.getClass().getField(name).get(settings);
        Object value = setting.getClass().getField("value").get(setting);
        return Boolean.TRUE.equals(value);
    }

    private static void writeSetting(String name, Object value) throws Exception {
        Object settings = Class.forName("baritone.api.BaritoneAPI").getMethod("getSettings").invoke(null);
        Object setting = settings.getClass().getField(name).get(settings);
        setting.getClass().getField("value").set(setting, value);
    }

    private static String rootMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null && current.getCause() != current) current = current.getCause();
        String message = current.getMessage();
        return message == null || message.isBlank() ? current.getClass().getSimpleName() : message;
    }

    private static final class Bridge {
        private final Object baritone;
        private final Method getCustomGoalProcess;
        private final Method getPathingBehavior;
        private final Method getElytraProcess;
        private final Method setGoalAndPath;
        private final Method isPathing;
        private final Method getGoal;
        private final Method getCurrentPath;
        private final Method customGoalIsActive;
        private final Method cancelEverything;
        private final Method elytraPathTo;
        private final Method elytraIsActive;
        private final Method elytraIsLoaded;
        private final Method elytraCurrentDestination;
        private final Method elytraOnLostControl;
        private final Method elytraResetState;
        private final Constructor<?> goalBlockConstructor;

        private Bridge(Object baritone, Method getCustomGoalProcess, Method getPathingBehavior,
                       Method getElytraProcess, Method setGoalAndPath, Method isPathing,
                       Method getGoal, Method getCurrentPath, Method customGoalIsActive,
                       Method cancelEverything, Method elytraPathTo, Method elytraIsActive,
                       Method elytraIsLoaded, Method elytraCurrentDestination,
                       Method elytraOnLostControl, Method elytraResetState,
                       Constructor<?> goalBlockConstructor) {
            this.baritone = baritone;
            this.getCustomGoalProcess = getCustomGoalProcess;
            this.getPathingBehavior = getPathingBehavior;
            this.getElytraProcess = getElytraProcess;
            this.setGoalAndPath = setGoalAndPath;
            this.isPathing = isPathing;
            this.getGoal = getGoal;
            this.getCurrentPath = getCurrentPath;
            this.customGoalIsActive = customGoalIsActive;
            this.cancelEverything = cancelEverything;
            this.elytraPathTo = elytraPathTo;
            this.elytraIsActive = elytraIsActive;
            this.elytraIsLoaded = elytraIsLoaded;
            this.elytraCurrentDestination = elytraCurrentDestination;
            this.elytraOnLostControl = elytraOnLostControl;
            this.elytraResetState = elytraResetState;
            this.goalBlockConstructor = goalBlockConstructor;
        }

        static Bridge open() throws Exception {
            Class<?> apiClass = Class.forName("baritone.api.BaritoneAPI");
            Object provider = apiClass.getMethod("getProvider").invoke(null);
            Class<?> providerClass = Class.forName("baritone.api.IBaritoneProvider");
            Object baritone = providerClass.getMethod("getPrimaryBaritone").invoke(provider);
            if (baritone == null) throw new IllegalStateException("Baritone provider returned no primary instance");

            Class<?> baritoneClass = Class.forName("baritone.api.IBaritone");
            Class<?> goalClass = Class.forName("baritone.api.pathing.goals.Goal");
            Class<?> customGoalClass = Class.forName("baritone.api.process.ICustomGoalProcess");
            Class<?> pathingClass = Class.forName("baritone.api.behavior.IPathingBehavior");
            Class<?> processClass = Class.forName("baritone.api.process.IBaritoneProcess");

            // Walking must remain usable even when the installed Baritone build has no elytra API.
            Class<?> elytraClass = optionalClass("baritone.api.process.IElytraProcess");
            Method getElytra = optionalMethod(baritoneClass, "getElytraProcess");
            Method elytraPathTo = elytraClass == null ? null : optionalMethod(elytraClass, "pathTo", BlockPos.class);
            Method elytraCurrent = elytraClass == null ? null : optionalMethod(elytraClass, "currentDestination");
            Method elytraActive = elytraClass == null ? null : optionalMethod(elytraClass, "isActive");
            Method elytraLoaded = elytraClass == null ? null : optionalMethod(elytraClass, "isLoaded");
            Method elytraLost = optionalMethod(processClass, "onLostControl");
            Method elytraReset = elytraClass == null ? null : optionalMethod(elytraClass, "resetState");

            // GoalBlock, not GoalNear: Baritone's GoalNear with a one-block radius can consider a
            // near goal satisfied without executing the last block of movement, leaving the
            // custom-goal process active but the player standing still. GoalBlock matches the
            // manual #goto path exactly and reliably moves the last block.
            Class<?> goalBlockClass = Class.forName("baritone.api.pathing.goals.GoalBlock");
            Constructor<?> goalBlock = goalBlockClass.getConstructor(BlockPos.class);

            return new Bridge(baritone,
                    baritoneClass.getMethod("getCustomGoalProcess"),
                    baritoneClass.getMethod("getPathingBehavior"),
                    getElytra,
                    customGoalClass.getMethod("setGoalAndPath", goalClass),
                    pathingClass.getMethod("isPathing"),
                    optionalMethod(pathingClass, "getGoal"),
                    optionalMethod(pathingClass, "getCurrentPath"),
                    optionalMethod(customGoalClass, "isActive"),
                    pathingClass.getMethod("cancelEverything"),
                    elytraPathTo,
                    elytraActive,
                    elytraLoaded,
                    elytraCurrent,
                    elytraLost,
                    elytraReset,
                    goalBlock);
        }

        private static Class<?> optionalClass(String name) {
            try {
                return Class.forName(name, false, TravelService.class.getClassLoader());
            } catch (Throwable ignored) {
                return null;
            }
        }

        private static Method optionalMethod(Class<?> owner, String name, Class<?>... parameters) {
            try {
                return owner.getMethod(name, parameters);
            } catch (Throwable ignored) {
                return null;
            }
        }

        boolean hasElytra() {
            return getElytraProcess != null && elytraPathTo != null
                    && elytraCurrentDestination != null && elytraIsActive != null
                    && elytraIsLoaded != null && elytraOnLostControl != null;
        }

        Object elytraProcess() throws Exception {
            if (getElytraProcess == null) throw new IllegalStateException("no elytra process API");
            return invoke(getElytraProcess, baritone);
        }

        void elytraPathTo(BlockPos destination) throws Exception {
            if (elytraPathTo == null) throw new IllegalStateException("no elytra pathTo API");
            invoke(elytraPathTo, elytraProcess(), destination);
        }

        boolean elytraIsActive() throws Exception {
            if (elytraIsActive == null) return false;
            return Boolean.TRUE.equals(invoke(elytraIsActive, elytraProcess()));
        }

        boolean elytraLoaded() throws Exception {
            if (elytraIsLoaded == null) return false;
            return Boolean.TRUE.equals(invoke(elytraIsLoaded, elytraProcess()));
        }

        Object elytraCurrentDestination() throws Exception {
            if (elytraCurrentDestination == null) return null;
            return invoke(elytraCurrentDestination, elytraProcess());
        }

        void elytraOnLostControl() throws Exception {
            if (elytraOnLostControl == null) return;
            invoke(elytraOnLostControl, elytraProcess());
        }

        void elytraResetState() throws Exception {
            if (elytraResetState == null) return;
            invoke(elytraResetState, elytraProcess());
        }

        /**
         * Releases any elytra process that may still hold Baritone's process control. Baritone's
         * pathing cancel does not necessarily reset the elytra state machine, and a landed elytra
         * process can keep refusing custom-goal walks. Called before every walk.
         *
         * @return false when the process is genuinely still flying and must not be touched; the
         *         caller then has to retry later instead of installing a walk goal that can never
         *         run
         */
        boolean releaseElytraControl() {
            if (getElytraProcess == null) return true;
            boolean processActive = false;
            try {
                processActive = elytraIsActive();
            } catch (Throwable ignored) {
            }
            boolean flying = mc.player != null && mc.player.isFallFlying();
            // A landed player often hovers a few centimetres above the floor for a moment while
            // Baritone finishes ("Landed, but still moving"). The old guard used !isOnGround()
            // alone, so every local walk after a flight was refused, no walking goal was ever
            // installed, and the engine stalled for twenty seconds at a time. Only a live glide
            // (or an active process that is still off the ground) is unsafe to reset.
            boolean airborne = flying
                    || (processActive && mc.player != null && !mc.player.isOnGround());
            if (airborne) {
                // Same native-library hazard as stopProcess: do not reset the elytra process
                // while it is still flying or landing. A walk started now would never run.
                SevenBuilderAddon.LOG.info(
                        "[elytra] not resetting Baritone's elytra process while airborne");
                return false;
            }
            try {
                elytraOnLostControl();
            } catch (Throwable ignored) {
            }
            try {
                elytraResetState();
            } catch (Throwable ignored) {
            }
            try {
                cancelEverything();
            } catch (Throwable ignored) {
            }
            return true;
        }

        Object goalBlock(BlockPos destination) throws Exception {
            return goalBlockConstructor.newInstance(destination);
        }

        void setGoalAndPath(Object goal) throws Exception {
            Object process = invoke(getCustomGoalProcess, baritone);
            invoke(setGoalAndPath, process, goal);
        }

        boolean isPathing() throws Exception {
            Object behavior = invoke(getPathingBehavior, baritone);
            return Boolean.TRUE.equals(invoke(isPathing, behavior));
        }

        boolean hasGoal() throws Exception {
            if (getGoal == null) return false;
            Object behavior = invoke(getPathingBehavior, baritone);
            Object value = invoke(getGoal, behavior);
            return value instanceof Optional<?> optional && optional.isPresent();
        }

        boolean hasCurrentPath() throws Exception {
            if (getCurrentPath == null) return false;
            Object behavior = invoke(getPathingBehavior, baritone);
            Object value = invoke(getCurrentPath, behavior);
            return value instanceof Optional<?> optional && optional.isPresent();
        }

        boolean customGoalActive() throws Exception {
            if (customGoalIsActive == null) return false;
            Object process = invoke(getCustomGoalProcess, baritone);
            return Boolean.TRUE.equals(invoke(customGoalIsActive, process));
        }

        void cancelEverything() throws Exception {
            Object behavior = invoke(getPathingBehavior, baritone);
            invoke(cancelEverything, behavior);
        }

        private static Object invoke(Method method, Object target, Object... args) throws Exception {
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException exception) {
                Throwable cause = exception.getCause();
                if (cause instanceof Exception checked) throw checked;
                if (cause instanceof Error fatal) throw fatal;
                throw exception;
            }
        }
    }
}
