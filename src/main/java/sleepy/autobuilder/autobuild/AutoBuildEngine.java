package sleepy.autobuilder.autobuild;

import meteordevelopment.meteorclient.MeteorClient;
import meteordevelopment.meteorclient.utils.Utils;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.FluidBlock;
import net.minecraft.block.ShulkerBoxBlock;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.HangingSignEditScreen;
import net.minecraft.client.gui.screen.ingame.SignEditScreen;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.state.property.Properties;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.Heightmap;
import sleepy.autobuilder.SevenBuilderAddon;
import sleepy.autobuilder.autobuild.TravelMode;
import sleepy.autobuilder.autobuild.core.BlockCategory;
import sleepy.autobuilder.autobuild.core.BlockKey;
import sleepy.autobuilder.autobuild.core.Box3i;
import sleepy.autobuilder.autobuild.core.BuildMode;
import sleepy.autobuilder.autobuild.core.CorrectionRules;
import sleepy.autobuilder.autobuild.core.LayerAxis;
import sleepy.autobuilder.autobuild.core.LayerOrder;
import sleepy.autobuilder.autobuild.core.LayerPlanner;
import sleepy.autobuilder.autobuild.core.MaterialPlanner;
import sleepy.autobuilder.autobuild.core.MismatchAction;
import sleepy.autobuilder.autobuild.core.MismatchDecision;
import sleepy.autobuilder.autobuild.core.MismatchKind;
import sleepy.autobuilder.autobuild.core.PositionCodec;
import sleepy.autobuilder.autobuild.core.ProgressReconciler;
import sleepy.autobuilder.autobuild.core.ProgressStore;
import sleepy.autobuilder.autobuild.core.PlacementScheduler;
import sleepy.autobuilder.autobuild.core.RuleContext;
import sleepy.autobuilder.autobuild.core.ScanStats;
import sleepy.autobuilder.autobuild.core.ScopeRules;
import sleepy.autobuilder.autobuild.core.StateSignature;
import sleepy.autobuilder.autobuild.mc.BreakService;
import sleepy.autobuilder.autobuild.mc.ContainerService;
import sleepy.autobuilder.autobuild.mc.InventoryService;
import sleepy.autobuilder.autobuild.mc.LitematicaBridge;
import sleepy.autobuilder.autobuild.mc.McInteract;
import sleepy.autobuilder.autobuild.mc.McStates;
import sleepy.autobuilder.autobuild.mc.PlacementService;
import sleepy.autobuilder.autobuild.mc.RestockService;
import sleepy.autobuilder.autobuild.mc.StatePlacementAdvisor;
import sleepy.autobuilder.autobuild.mc.SchematicAccess;
import sleepy.autobuilder.autobuild.mc.ShulkerService;
import sleepy.autobuilder.autobuild.mc.TravelService;
import sleepy.autobuilder.manager.PlacementManager;
import sleepy.autobuilder.autobuild.rules.CorrectionRuleParser;
import sleepy.autobuilder.autobuild.rules.PlacementRules;
import sleepy.autobuilder.autobuild.storage.StorageEntry;
import sleepy.autobuilder.autobuild.storage.StorageManager;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Runtime state machine for the fully automatic builder.
 *
 * <p>The engine is deliberately conservative: every placement is re-read from the world, every
 * break runs through {@link BreakService}, and every recovery action is bounded. Death, low health,
 * nearby players, screens and disconnects pause instead of continuing blindly.</p>
 */
public final class AutoBuildEngine {
    public enum State {
        IDLE("Ready"),
        SUSPENDED("Disconnected"),
        SCANNING("Scanning"),
        BUILDING("Building"),
        RESTOCKING("Restocking"),
        SHULKER("Shulker unloading"),
        FINAL_VERIFY("Final verification"),
        COMPLETE("Complete"),
        FAILED("Failed"),
        STOPPED("Stopped");

        private final String title;

        State(String title) {
            this.title = title;
        }

        public String title() {
            return title;
        }
    }

    private enum Phase {BREAK, PLACE, VERIFY, TRAVEL, FOLLOW_UP, SUPPORT}

    private static final AutoBuildEngine INSTANCE = new AutoBuildEngine();
    private static final int MAX_REPORT_MESSAGES = 80;
    /** Ticks to wait after the client predicts air before trusting that the server removed the block. */
    private static final int BREAK_CONFIRM_TICKS = 8;
    /**
     * Beyond this distance the client no longer has the build-area chunks loaded, so every scan
     * read fails as unavailable. The engine travels back before scanning.
     */
    private static final double SCAN_TRAVEL_DISTANCE = 64.0;

    private final MinecraftClient mc = MinecraftClient.getInstance();
    private final Path progressFile = MeteorClient.FOLDER.toPath()
            .resolve("seven-builder").resolve("progress.json");
    private final BreakService breaker = BreakService.get();
    private final Set<Long> reported = new HashSet<>();
    private final Map<Long, Work> work = new HashMap<>();
    private final Map<Long, Integer> unavailableChecks = new HashMap<>();
    private final Map<Long, Long> unavailableDue = new HashMap<>();
    private final Map<String, Integer> ignoredNoItem = new LinkedHashMap<>();
    private final Map<String, Integer> required = new LinkedHashMap<>();
    private final Map<String, Integer> requiredRemaining = new LinkedHashMap<>();
    /**
     * Positions whose placement items are currently part of {@link #requiredRemaining}. A position
     * that is completed and later reopened for a state correction (for example a door broken
     * because its hinge was wrong) must add its item back, or restocking never fetches it again.
     */
    private final Set<Long> requiredAccounted = new HashSet<>();
    private final List<BlockPos> extraBlocks = new ArrayList<>();

    private AutoBuilder module;
    private State state = State.IDLE;
    private String statusDetail = "";
    private String lastError = "";
    private String pauseReason = "";
    private boolean userPaused;
    private boolean deathPaused;
    private boolean suspended;
    private boolean resumeOnJoin;
    private boolean autoStartAfterLoad;
    private int joinResumeTicks;
    private boolean restartRequested;
    private String restartReason = "";
    private boolean rulesDirty = true;
    private long tickCounter;
    private long tpsWindowStartMs = System.currentTimeMillis();
    private long tpsWindowTicks;
    private double measuredTps;
    private long lastRulesBuildMs;
    private long lastSaveMs;
    private long autoSaveDueTick;

    private SchematicAccess.PlacementSnapshot snapshot;
    private Box3i region;
    private List<Integer> layers = List.of();
    private int layerIndex;
    private List<int[]> positions = List.of();
    private int positionIndex;
    private int extraCursor;
    /** Reach-aware work entries for the current layer, built once from the layer positions. */
    private final List<LayerEntry> layerWork = new ArrayList<>();
    private final Map<Long, LayerEntry> layerWorkByPacked = new HashMap<>();
    /**
     * Maps a derived half's base position to the layer entry that owns the derived half. A door
     * upper half is the only pending entry for its base when the base sits in an earlier layer, so
     * a failed walk to the base must defer the owning upper half instead of a missing base entry.
     */
    private final Map<Long, LayerEntry> derivedOwnerByBase = new HashMap<>();
    private boolean layerWorkReady;
    /**
     * True when Litematica's schematic world could not supply every expected state in the current
     * layer. A missing chunk is not schematic air: skipping those positions would mark a layer
     * complete while real blocks are still pending, and the job could finalize with thousands of
     * positions unbuilt. The layer is kept and re-read until every position is available.
     */
    private boolean layerDataIncomplete;
    private int layerDataUnavailable;
    private long layerDataRetryAt;
    private boolean layerMoving;
    private LayerEntry layerMoveEntry;
    private BlockPos layerMovePocket;
    private int layerMoveStalls;
    private long forcedLevelWalkAt;
    /** Consecutive working-level walk failures without a successful arrival. */
    private int levelWalkFailures;
    private long levelRecoveryUntil;
    private boolean levelRecoveryWalk;
    /** Pending layer positions with a real item, refreshed when a cluster walk is needed. */
    private final List<BlockPos> pendingMoveTargets = new ArrayList<>();
    private int layerStagnationPending = -1;
    private long layerStagnationSince;
    /**
     * Wall-clock start of the current layer's construction window. Unlike
     * {@link #layerStagnationSince}, this is not reset by walks: a layer that spends minutes
     * cycling through impossible working-level goals has to be parked and let the next floor
     * unblock it.
     */
    private long layerNoPlacementSince;
    private String layerMoveError = "";
    /** Independent from currentTravel: a serial target must never cancel a layer walk and vice versa. */
    private TravelService layerTravel;
    /** Short walk to a closed door that seals the room the target is in (or the player is in). */
    private TravelService doorTravel;
    private BlockPos doorTravelDoor;
    private long doorTravelRetryAt;
    /** Walk to a standable cell on the layer currently being built (different floor). */
    private TravelService levelTravel;
    private BlockPos levelTravelTarget;
    /** Layer position whose movement triggered the current working-level walk, if any. */
    private LayerEntry levelWalkEntry;
    /** Actual floor cell where the last working-level walk landed; reused as the next stair entry. */
    private BlockPos lastLevelPocket;
    private long levelTravelRetryAt;
    private String sessionKey = "";
    private ProgressStore store;
    private ProgressStore.SessionProgress progress;
    private CorrectionRules rules;
    private PlacementRules placementRules = PlacementRules.parse(List.of());
    private MaterialPlanner.MaterialPlan materialPlan =
            MaterialPlanner.plan(Map.of(), Map.of(), Map.of(), Map.of(), List.of());

    private int scanLayerIndex;
    private List<int[]> scanPositions;
    private long scannedPositions;
    private long scanVolume;
    private final ScanStats scanStats = new ScanStats();
    private final Set<Long> scanUnavailablePacked = new LinkedHashSet<>();
    private List<int[]> scanRetryPositions = List.of();
    private int scanRetryIndex;
    private long scanRetryAtTick;
    private boolean scanRetrying;
    private int scanPass = 1;
    private String scanDimension = "";

    /**
     * Final world verification is the acceptance gate. It re-reads every non-air position from the
     * real world after the progress sets say the build is done, because a completed entry is only a
     * claim: state rules, neighbour updates, protection, restocks and lag can all leave the world
     * different from the saved progress.
     */
    private static final int MAX_FINAL_VERIFY_PASSES = 3;
    private static final int FINAL_VERIFY_POSITIONS_PER_TICK = 500;
    private boolean finalVerifyActive;
    private List<int[]> finalVerifyPositions = List.of();
    private int finalVerifyIndex;
    private int finalVerifyPass;
    private final Map<Long, Integer> finalVerifyAttempts = new HashMap<>();
    private final Set<Long> finalVerifyReopened = new LinkedHashSet<>();
    private int finalVerifyCorrect;
    private int finalVerifyMissing;
    private int finalVerifyWrongType;
    private int finalVerifyWrongState;
    private int finalVerifyIgnored;
    private int finalVerifyProtected;
    private int finalVerifyUnavailable;
    private int finalVerifyUnresolved;
    private final List<String> finalVerifyExamples = new ArrayList<>();

    private Target target;
    private final Map<Long, Target> verifying = new LinkedHashMap<>();
    private int actionsThisTick;
    private long lastPlacementTick;
    private final Map<String, Integer> looseCache = new LinkedHashMap<>();
    private long looseCacheTick = Long.MIN_VALUE;
    private long placedThisSession;
    private long failedThisSession;
    private final java.util.ArrayDeque<Long> verifiedTimestamps = new java.util.ArrayDeque<>();
    private long sessionStartedMs;
    private boolean lastSaveFailed;
    private String startWarning = "";
    private TravelService siteTravel;
    private boolean siteTravelFailed;
    /** Cached open-sky staging goal used as the Elytra target when returning to the build. */
    private BlockPos siteStagingTarget;
    /**
     * True while the current site travel is the final walk from an Elytra landing spot down to the
     * saved interior anchor. A landing on the surface above an open-roofed house ends the flight,
     * but it is not arrival at the working level.
     */
    private boolean siteDescentWalk;
    /**
     * True while the current descent walk is only the first leg, from an Elytra landing spot to the
     * outdoor door staging cell. Asking Baritone for the whole route from an arbitrary landing spot
     * on the far side of the house made it explore millions of movements without taking a step;
     * the staging cell has a short, known-good surface approach and a short door/stair route in.
     */
    private boolean siteDescentViaStaging;
    /** Consecutive grounded ticks after an Elytra landing, so a still-moving landing is not grabbed. */
    private int siteGroundTicks;
    /**
     * True while the player is still away from the build site at the start of a run. Chunks around
     * the house are unloaded at a distant stash, so the scan would read every position as
     * unavailable; travel back first instead of failing the scan.
     */
    private boolean scanAwaitingTravel;

    private RestockService restockService;
    private int restockRuns;
    private boolean restockDisabled;
    /**
     * Absolute tick at which the next automatic stash trip may start. This used to be a counter
     * decremented only inside {@link #triggerRecovery(boolean)}, which deadlocked the build after a
     * failed trip: every missing position was in recheck backoff, so nothing called recovery again
     * and the engine idled forever with "arrived at build pocket".
     */
    private long restockRetryAtTick;
    /** Earliest tick at which an idle build may start another stash trip after arriving home. */
    private long buildResumeAtTick;
    /** Round-robin start index so every configured chest is visited across restock trips. */
    private int restockStashCursor;
    private String recoveryReason = "";
    /** Screen used by the brewing-stand bottle follow-up. Only ever owns screens it opened. */
    private ContainerService followUpContainer;

    private ShulkerService shulkerService;
    private String shulkerWanted;
    /**
     * Earliest retry tick per item whose carried shulker could not be unloaded. A failed attempt is
     * usually transient (no inventory room yet, an obstructed spot above the player), so it must
     * expire instead of permanently disabling that item for the session.
     */
    private final Map<String, Long> shulkerRetryAt = new HashMap<>();
    /**
     * Materials a completed trip could not collect at all. The chests are authoritative: when a
     * wanted type is absent from every container the next trip for the same type is another full
     * Elytra round trip for nothing. The type stays in the layer needs (its positions remain
     * pending and are reported honestly), but it is not requested again until the deadline or a
     * manual {@code .autob restock}.
     */
    private final Map<String, Long> materialExhaustedUntil = new HashMap<>();
    private String pendingWarning = "";

    private AutoBuildEngine() {
    }

    public static AutoBuildEngine get() {
        return INSTANCE;
    }

    // ---------------------------------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------------------------------

    public void onModuleActivated(AutoBuilder module) {
        this.module = module;
        if (state == State.SUSPENDED) {
            resumeOnJoin = true;
            return;
        }
        if (state == State.BUILDING || state == State.SCANNING || state == State.RESTOCKING || state == State.SHULKER) {
            // Already running; a screen close or a reconnect should not start a second job.
            if (userPaused && pauseReason.startsWith("module disabled")) {
                userPaused = false;
                pauseReason = "";
            }
            return;
        }
        if (module.resumeProgress.get() && module.autoResumeSaved.get() && Utils.canUpdate()
                && hasSavedPendingSession()) {
            resumeOnJoin = true;
            joinResumeTicks = 0;
            message("Incomplete saved progress found; resuming when the Litematica schematic is ready.");
            return;
        }
        if (module.startOnActivate.get()) {
            // Litematica loads the saved placement asynchronously after a world join. Starting in
            // the same tick as onModuleActivated used to fail with "no placement is selected",
            // leaving the module in FAILED until the user started it manually. Wait for the
            // bridge instead, using the same bounded join-resume loop as a reconnect.
            if (LitematicaBridge.snapshot() == null || !LitematicaBridge.isSchematicWorldReady()) {
                resumeOnJoin = true;
                autoStartAfterLoad = true;
                joinResumeTicks = 0;
                message("Waiting for Litematica to finish loading the selected schematic...");
            } else {
                start(module);
            }
        }
    }

    public void onModuleDeactivated(AutoBuilder module) {
        this.module = module;
        if (state == State.IDLE || state == State.COMPLETE || state == State.FAILED || state == State.STOPPED) {
            saveProgress(false);
            return;
        }
        // Meteor reports a disconnect through onDeactivate as well. Preserve the job so the same
        // progress can be resumed when the client joins a world again.
        if (mc.player == null || mc.world == null) {
            onGameLeft();
            return;
        }
        if (shulkerService != null && shulkerService.isActive()) {
            // Ticks stop when the module is disabled, so an in-flight shulker cycle can no longer
            // finish safely. Abort leaves the placed shulker in the world and reports its position.
            shulkerService.abort();
            String abortMessage = shulkerService.error();
            shulkerService = null;
            state = State.BUILDING;
            if (abortMessage != null && !abortMessage.isBlank()) {
                lastError = abortMessage;
                message("Module disabled during shulker handling. " + abortMessage);
            }
        }
        pauseInternal("module disabled");
    }

    public void onGameLeft() {
        boolean wasRunning = state == State.BUILDING || state == State.SCANNING
                || state == State.RESTOCKING || state == State.SHULKER;
        if (!wasRunning) {
            saveProgress(false);
            return;
        }
        resumeOnJoin = false;
        if (shulkerService != null && shulkerService.isActive()) {
            shulkerService.abort();
            String note = shulkerService.error();
            shulkerService = null;
            if (note != null && !note.isBlank()) {
                lastError = note;
                pendingWarning = note;
                SevenBuilderAddon.LOG.warn("Auto Builder disconnect during shulker handling: {}", note);
            }
        }
        cancelActiveWork(true);
        saveProgress(true);
        if (lastSaveFailed) {
            pendingWarning = "progress could not be saved before disconnect; check the log";
        }
        suspended = true;
        state = State.SUSPENDED;
        statusDetail = "disconnected; progress saved";
        pauseReason = "disconnected";
    }

    public void onGameJoined() {
        if (module == null || !module.isActive()) return;
        if (suspended) {
            resumeOnJoin = true;
            joinResumeTicks = 0;
            suspended = false;
            return;
        }
        if (state == State.IDLE && module.resumeProgress.get() && module.autoResumeSaved.get()
                && hasSavedPendingSession()) {
            resumeOnJoin = true;
            joinResumeTicks = 0;
        }
    }

    public boolean start(AutoBuilder module) {
        this.module = module;
        module.syncRateSettings();
        if (state == State.BUILDING || state == State.SCANNING || state == State.RESTOCKING
                || state == State.SHULKER || state == State.FINAL_VERIFY) {
            message("A build is already running. Use pause or stop first.");
            return false;
        }
        resetRuntimeForStart();
        if (!Utils.canUpdate()) {
            failStart("join a world before starting");
            return false;
        }
        if (!LitematicaBridge.isAvailable()) {
            failStart("Litematica is not installed or its API could not be loaded");
            return false;
        }
        snapshot = LitematicaBridge.snapshot();
        if (snapshot == null) {
            failStart("no Litematica placement is selected");
            return false;
        }
        if (!LitematicaBridge.isSchematicWorldReady()) {
            failStart("Litematica's schematic world is not ready; wait for it to load and try again");
            return false;
        }
        startWarning = "";
        region = resolveRegion();
        if (region == null) return false;
        long volume = region.volume();
        if (volume > module.maxScanVolume.get()) {
            failStart("selected box has " + volume + " positions, above max-scan-volume "
                    + module.maxScanVolume.get() + "; use a layer range or selected region");
            return false;
        }

        buildRules(true);
        sessionKey = buildSessionKey();
        loadStore();
        if (!module.resumeProgress.get()) store.remove(sessionKey);
        progress = store.find(sessionKey);
        boolean adopted = false;
        if (progress == null && module.resumeProgress.get()) {
            progress = store.findCompatible(schematicName(), snapshot.fileHash(),
                    snapshot.rotation(), snapshot.mirror(), module.layerAxis.get().name(),
                    currentDimension(), snapshot.origin().getX(), snapshot.origin().getY(),
                    snapshot.origin().getZ(), region);
            if (progress != null) {
                progress = store.adopt(progress, sessionKey);
                adopted = true;
            }
        }
        if (progress == null) progress = store.session(sessionKey);
        layers = LayerPlanner.layers(region, module.layerAxis.get(), module.layerOrder.get());
        if (layers.isEmpty()) {
            failStart("the selected build region contains no layers");
            return false;
        }
        ProgressReconciler.Result reconciled = ProgressReconciler.reconcile(progress, region,
                module.layerAxis.get(), layers.getFirst(), layers.getLast(), worldBottom(), worldTop());
        if (reconciled.changed()) {
            store.markDirty();
            message("Progress reconciled: removed " + reconciled.removed()
                    + " stale position(s), layer " + reconciled.layerBefore()
                    + " -> " + reconciled.layerAfter() + ".");
        }
        initialiseProgressMetadata();
        ensureBuildAnchor();
        if (adopted) message("Recovered saved progress from a previous session key.");
        if (!startWarning.isBlank()) message(startWarning);

        required.clear();
        requiredRemaining.clear();
        requiredAccounted.clear();
        extraBlocks.clear();
        work.clear();
        verifying.clear();
        unavailableChecks.clear();
        unavailableDue.clear();
        reported.clear();
        shulkerRetryAt.clear();
        looseCache.clear();
        looseCacheTick = Long.MIN_VALUE;
        lastPlacementTick = tickCounter - Math.max(0, module.placementDelayTicks.get());
        placedThisSession = 0;
        failedThisSession = 0;
        verifiedTimestamps.clear();
        PlacementManager.get().resetDiagnostics();
        sessionStartedMs = System.currentTimeMillis();
        tpsWindowStartMs = sessionStartedMs;
        tpsWindowTicks = tickCounter;
        measuredTps = 0;
        lastSaveFailed = false;
        restockRuns = 0;
        restockDisabled = false;
        shulkerWanted = null;

        state = State.SCANNING;
        scanLayerIndex = 0;
        scannedPositions = 0;
        scanVolume = volume;
        scanPositions = null;
        scanStats.start(volume, snapshot.declaredBlocks(), System.currentTimeMillis());
        scanAwaitingTravel = mc.player != null
                && distanceToRegion(mc.player.getBlockPos()) > SCAN_TRAVEL_DISTANCE;
        if (scanAwaitingTravel) {
            message("Player is " + Math.round(distanceToRegion(mc.player.getBlockPos()))
                    + " blocks from the build site; travelling there before scanning so the"
                    + " build chunks are loaded.");
        }
        scanUnavailablePacked.clear();
        ignoredNoItem.clear();
        scanRetryPositions = List.of();
        scanRetryIndex = 0;
        scanRetryAtTick = 0;
        scanRetrying = false;
        scanPass = 1;
        scanDimension = currentDimension();
        statusDetail = "scanning " + snapshot.schematicName();
        userPaused = false;
        pauseReason = "";
        lastError = "";
        autoSaveDueTick = tickCounter + Math.max(5, module.autoSaveSeconds.get()) * 20L;
        lastSaveMs = System.currentTimeMillis();
        message("Started: " + snapshot.schematicName() + " " + region + " ("
                + volume + " positions, " + layers.size() + " layers, "
                + progress.pending.size() + " pending)");
        if (!pendingWarning.isBlank()) {
            message("Previous shutdown note: " + pendingWarning);
            pendingWarning = "";
        }
        return true;
    }

    public void pause(String reason) {
        pauseInternal(reason == null || reason.isBlank() ? "paused" : reason);
    }

    private void pauseInternal(String reason) {
        if (state == State.IDLE || state == State.COMPLETE || state == State.FAILED || state == State.STOPPED) return;
        userPaused = true;
        pauseReason = reason;
        breaker.stop(true);
        cancelLayerTravel();
        if (currentTravel != null) {
            currentTravel.cancel();
            currentTravel = null;
            if (target != null && target.phase == Phase.TRAVEL) target.phase = Phase.PLACE;
        }
        if (siteTravel != null) {
            siteTravel.cancel();
            siteTravel = null;
        }
        if (restockService != null && restockService.isActive()) {
            restockService.cancel();
            restockService = null;
            state = State.BUILDING;
        }
        if (shulkerService != null && shulkerService.isActive()) {
            // Finishing the shulker prevents leaving a placed box behind. The service is ticked
            // even while paused until it reaches DONE or FAILED.
            message("Pause requested; finishing the current shulker cycle safely first.");
        }
        closeFollowUpScreen();
        saveProgress(true);
        message("Paused (" + reason + "). " + saveNote());
    }

    /**
     * Stops movement/mining/container work when a safety pause starts. The target itself is kept so
     * a retry can continue from the same position after the pause clears.
     */
    private void holdPausedWork() {
        breaker.stop(true);
        cancelLayerTravel();
        if (currentTravel != null) {
            currentTravel.cancel();
            currentTravel = null;
            if (target != null && target.phase == Phase.TRAVEL) target.phase = Phase.PLACE;
        }
        if (siteTravel != null) {
            siteTravel.cancel();
            siteTravel = null;
        }
        if (restockService != null && restockService.isActive()) {
            restockService.cancel();
            restockService = null;
            state = State.BUILDING;
            statusDetail = "paused during restock; the run will restart after resume";
        }
        closeFollowUpScreen();
    }

    public void resume() {
        if (module == null) {
            message("Auto Builder is not available.");
            return;
        }
        userPaused = false;
        pauseReason = "";
        deathPaused = false;
        lastError = "";
        // A manual resume is an explicit request to retry travel once after a failed return trip.
        siteTravelFailed = false;
        if (state == State.SUSPENDED) {
            resumeOnJoin = true;
            joinResumeTicks = 0;
            return;
        }
        if (state == State.IDLE || state == State.STOPPED || state == State.FAILED || state == State.COMPLETE) {
            start(module);
            return;
        }
        if (mc.player == null || mc.world == null) {
            userPaused = true;
            pauseReason = "not in a world";
            message("Cannot resume: join a world first.");
            return;
        }
        if (state == State.SCANNING) {
            message("Resumed.");
            return;
        }

        String blocked = resumeBlockedReason();
        if (blocked != null) {
            userPaused = true;
            pauseReason = "resume blocked";
            message("Cannot resume: " + blocked);
            return;
        }

        SchematicAccess.PlacementSnapshot fresh = LitematicaBridge.snapshot();
        String freshName = fresh == null ? "" : placementName(fresh);
        if (snapshot == null || region == null || progress == null || layers.isEmpty()
                || fresh == null || !freshName.equals(schematicName())
                || !fresh.origin().equals(snapshot.origin())
                || !currentDimension().equals(progress.dimension)) {
            message("Schematic, origin, region or dimension changed; rebuilding the job from saved progress.");
            restartJob();
            return;
        }

        ProgressReconciler.Result reconciled = ProgressReconciler.reconcile(progress, region,
                module.layerAxis.get(), layers.getFirst(), layers.getLast(), worldBottom(), worldTop());
        if (reconciled.changed()) {
            store.markDirty();
            saveProgress(true);
            message("Resume validation removed " + reconciled.removed() + " stale position(s) and clamped layer "
                    + reconciled.layerBefore() + " -> " + reconciled.layerAfter() + ".");
        }
        int bottom = worldBottom();
        int top = worldTop();
        verifying.entrySet().removeIf(entry -> {
            Target current = entry.getValue();
            return current == null || !region.contains(current.pos.getX(), current.pos.getY(),
                    current.pos.getZ()) || current.pos.getY() < bottom || current.pos.getY() > top;
        });
        work.keySet().removeIf(packed -> !progress.pending.contains(packed)
                && !verifying.containsKey(packed));
        unavailableDue.keySet().removeIf(packed -> !work.containsKey(packed));
        unavailableChecks.keySet().removeIf(packed -> !work.containsKey(packed));

        if (progress.pending.isEmpty() && verifying.isEmpty()
                && restockService == null
                && (shulkerService == null || !shulkerService.isActive())) {
            finalizeBuild();
            return;
        }
        if (work.isEmpty() && !progress.pending.isEmpty()) {
            message("Pending work state was lost; rebuilding it from saved progress.");
            restartJob();
            return;
        }
        message("Resumed; " + progress.pending.size() + " pending position(s) validated.");
    }

    /** Returns a reason resume cannot continue, or null when the current job is still valid. */
    private String resumeBlockedReason() {
        if (!LitematicaBridge.isAvailable()) {
            return "Litematica is not installed or its API could not be loaded";
        }
        if (LitematicaBridge.snapshot() == null) {
            return "no Litematica placement is selected";
        }
        if (!LitematicaBridge.isSchematicWorldReady()) {
            return "Litematica's schematic world is not ready";
        }
        if (progress == null || region == null || layers.isEmpty()) {
            return "the job has no saved region/layer state; start it again to rebuild";
        }
        return null;
    }

    /**
     * Clears saved work for the current schematic so a new job starts from a fresh scan. This is
     * intentionally separate from stop(): stopping preserves progress, resetting discards it.
     */
    public void resetProgress() {
        stop("progress reset");
        if (store != null) {
            if (progress != null && !progress.key.isEmpty()) store.remove(progress.key);
            if (snapshot != null) {
                String dimension = mc.world == null ? "" : mc.world.getRegistryKey().getValue().toString();
                for (ProgressStore.SessionProgress session : new ArrayList<>(store.sessions())) {
                    if (session.schematicName.equals(snapshot.schematicName())
                            && (dimension.isEmpty() || session.dimension.isEmpty()
                                || session.dimension.equals(dimension))) {
                        store.remove(session.key);
                    }
                }
            }
            try {
                store.save();
            } catch (IOException e) {
                message("Progress reset, but the progress file could not be saved: " + e.getMessage());
            }
        }
        progress = null;
        work.clear();
        verifying.clear();
        required.clear();
        requiredRemaining.clear();
        requiredAccounted.clear();
        extraBlocks.clear();
        unavailableChecks.clear();
        unavailableDue.clear();
        reported.clear();
        state = State.IDLE;
        statusDetail = "progress cleared";
        message("Progress cleared for the current schematic. Start a new job to scan from scratch.");
    }

    /**
     * Reopens every persisted failure for another attempt. This is the recovery path for positions
     * that failed because a neighbour, a material or a state cause was not ready at the time: the
     * world may have changed since, so the engine must give them a real second chance instead of
     * leaving them permanently failed until the progress file is edited by hand.
     *
     * <p>When the engine is already building, the current layer cursor is rewound to the earliest
     * layer that contains a reopened position. Completed and ignored positions are never reopened.
     * When the engine is stopped, the next resume rescans and retries them through the normal
     * start path.</p>
     *
     * @return number of reopened positions
     */
    public int retryFailed() {
        if (progress == null) {
            message("No build progress is loaded. Start or resume a build first.");
            return 0;
        }
        int reopened = progress.retryFailed();
        if (reopened == 0) {
            message("No failed positions to retry.");
            return 0;
        }
        cancelActiveWork(true);
        TravelService.clearBlockedPockets();
        unavailableDue.clear();
        unavailableChecks.clear();
        reported.clear();
        for (Long packed : progress.pending) {
            work.remove(packed);
        }

        if (module != null && !layers.isEmpty()) {
            LayerAxis axis = module.layerAxis.get();
            int earliest = Integer.MAX_VALUE;
            outer:
            for (int i = 0; i < layers.size(); i++) {
                int coordinate = layers.get(i);
                for (Long packed : progress.pending) {
                    int value = switch (axis) {
                        case X -> PositionCodec.unpackX(packed);
                        case Y -> PositionCodec.unpackY(packed);
                        case Z -> PositionCodec.unpackZ(packed);
                    };
                    if (value == coordinate) {
                        earliest = i;
                        break outer;
                    }
                }
            }
            if (earliest != Integer.MAX_VALUE && earliest < layerIndex) {
                layerIndex = earliest;
                positions = List.of();
                layerWork.clear();
                layerWorkByPacked.clear();
                derivedOwnerByBase.clear();
                layerWorkReady = false;
                statusDetail = "retrying failed positions from layer " + layers.get(layerIndex);
            } else {
                // Same layer: rebuild its work table so reopened entries lose their failed flag.
                layerWorkReady = false;
            }
        }

        saveProgress(true);
        message("Reopened " + reopened + " failed position(s) for retry."
                + (state == State.BUILDING ? " The builder will retry them now." : " Resume the build to retry them."));
        if (state == State.FAILED || state == State.COMPLETE || state == State.STOPPED) {
            state = State.IDLE;
            statusDetail = reopened + " failed position(s) reopened; resume to retry";
        }
        return reopened;
    }

    public void stop(String reason) {
        String shulkerNote = null;
        if (shulkerService != null) {
            shulkerService.abort();
            shulkerNote = shulkerService.error();
        }
        cancelActiveWork(true);
        saveProgress(true);
        state = State.STOPPED;
        statusDetail = "stopped: " + (reason == null ? "user" : reason);
        userPaused = false;
        pauseReason = "";
        message("Stopped safely. " + saveNote());
        if (shulkerNote != null && !shulkerNote.isBlank()) {
            lastError = shulkerNote;
            message("Stopped during shulker handling. " + shulkerNote);
        }
    }

    /** Called by structural settings. The running job is rebuilt on the next safe tick. */
    public void invalidateJob() {
        if (state == State.BUILDING || state == State.SCANNING || state == State.RESTOCKING
                || state == State.SHULKER || state == State.FINAL_VERIFY) {
            restartRequested = true;
            restartReason = "settings changed";
        }
    }

    public void invalidateRules() {
        rulesDirty = true;
    }

    public void reloadJob() {
        if (module == null) return;
        restartRequested = true;
        restartReason = "reload requested";
    }

    public void recalculateMaterials() {
        refreshMaterialPlan();
        if (materialPlan.lines().isEmpty()) {
            message("No materials are required yet. Start a build to scan the schematic.");
            return;
        }
        if (materialPlan.complete()) {
            message("Materials OK: " + materialPlan.totalAvailable() + " available / "
                    + materialPlan.totalRequired() + " required.");
            return;
        }
        StringBuilder line = new StringBuilder("Missing materials: ");
        List<MaterialPlanner.MaterialLine> missing = materialPlan.missingLines();
        for (int i = 0; i < Math.min(8, missing.size()); i++) {
            MaterialPlanner.MaterialLine entry = missing.get(i);
            if (i > 0) line.append(", ");
            line.append(shortId(entry.itemId())).append(" ").append(entry.remaining());
        }
        if (missing.size() > 8) line.append(", +").append(missing.size() - 8).append(" more");
        message(line.toString());
    }

    /** Starts material recovery now (shulker first, then configured storage waypoints). */
    public boolean requestRestock() {
        if (module == null) {
            message("Auto Builder is not available.");
            return false;
        }
        if (userPaused || !pauseReason.isEmpty()) {
            message("Resume the build before requesting a restock.");
            return false;
        }
        if (state != State.BUILDING) {
            message("Restock is only available while building (current state: " + state.title() + ").");
            return false;
        }
        if (progress == null) {
            message("Start a build before requesting a restock.");
            return false;
        }
        // An explicit request is a user override: it ignores the automatic failure backoff and
        // gives a job that hit the automatic retry cap one fresh attempt.
        restockRetryAtTick = 0;
        if (restockDisabled) {
            restockDisabled = false;
            restockRuns = 0;
            message("Retry cap was reached; resetting it for the requested restock.");
        }
        if (!triggerRecovery(true, true)) {
            message("Restock did not start: "
                    + (recoveryReason.isBlank() ? "unknown reason" : recoveryReason) + ".");
            return false;
        }
        return true;
    }

    // ---------------------------------------------------------------------------------------------
    // Tick
    // ---------------------------------------------------------------------------------------------

    private void updateMeasuredTps() {
        long now = System.currentTimeMillis();
        long elapsed = now - tpsWindowStartMs;
        if (elapsed < 1000) return;
        measuredTps = (tickCounter - tpsWindowTicks) * 1000.0 / elapsed;
        tpsWindowStartMs = now;
        tpsWindowTicks = tickCounter;
    }

    public void tick() {
        if (module == null) return;
        if (resumeOnJoin) {
            tickJoinResume();
            return;
        }
        if (mc.player == null || mc.world == null) return;
        tickCounter++;
        updateMeasuredTps();
        actionsThisTick = 0;

        if (state == State.IDLE || state == State.SUSPENDED || state == State.COMPLETE
                || state == State.FAILED || state == State.STOPPED) {
            return;
        }
        // Placing a sign opens SignEditScreen on the client. Nothing in the builder ever types
        // into it or closes it, so in the last run it stayed open for the whole session: every
        // firework launch failed with "a screen is open (SignEditScreen)" and the Elytra trip
        // stalled until the world was closed. The sign block itself is already final; closing the
        // editor cannot change it. Do this before the pause-on-screen check so the builder cannot
        // pause on a screen it opened itself.
        closeBlockingScreen();
        if (!rulesDirty && module.rulesRefreshSeconds.get() > 0
                && System.currentTimeMillis() - lastRulesBuildMs
                >= module.rulesRefreshSeconds.get() * 1000L) {
            rulesDirty = true;
        }
        if (rulesDirty) buildRules(false);

        updateSafetyPause();
        if (userPaused || !pauseReason.isEmpty()) {
            boolean screenBlocked = mc.currentScreen != null && !ownsScreen();
            if (state == State.SHULKER && !screenBlocked) {
                // Finishing the shulker prevents leaving a placed box behind. Never start a new
                // recovery action while paused.
                tickShulker();
            } else if (state == State.SHULKER) {
                statusDetail = "shulker paused while a screen is open";
            } else {
                holdPausedWork();
            }
            return;
        }
        if (module.pauseOnScreen.get() && mc.currentScreen != null && !ownsScreen()) {
            if (!module.autoResumeAfterScreen.get()) {
                userPaused = true;
                saveProgress(true);
            }
            pauseReason = "screen open";
            return;
        }

        if (restartRequested) {
            if (state == State.SHULKER || ownsScreen()) {
                // Finish (or safely leave) the shulker/container cycle before rebuilding.
                return;
            }
            restartRequested = false;
            restartJob();
            return;
        }

        if (tickCounter >= autoSaveDueTick) {
            autoSaveDueTick = tickCounter + Math.max(5, module.autoSaveSeconds.get()) * 20L;
            saveProgress(false);
        }
        if (state == State.BUILDING && tickCounter % 40 == 0) refreshMaterialPlan();

        switch (state) {
            case SCANNING -> tickScan();
            case BUILDING -> tickBuild();
            case RESTOCKING -> tickRestock();
            case SHULKER -> tickShulker();
            case FINAL_VERIFY -> tickFinalVerification();
            default -> {
            }
        }
    }

    private void tickJoinResume() {
        if (mc.player == null || mc.world == null) return;
        joinResumeTicks++;
        if (LitematicaBridge.snapshot() != null && LitematicaBridge.isSchematicWorldReady()) {
            resumeOnJoin = false;
            boolean startingAfterLoad = autoStartAfterLoad;
            autoStartAfterLoad = false;
            if (start(module)) {
                message(startingAfterLoad
                        ? "Started after Litematica finished loading the schematic."
                        : "Resumed after reconnect.");
            }
            return;
        }
        if (joinResumeTicks > 600) {
            resumeOnJoin = false;
            autoStartAfterLoad = false;
            state = State.STOPPED;
            statusDetail = "could not resume: Litematica placement/schematic world was not ready within 30 seconds";
            message(statusDetail);
        }
    }

    private void restartJob() {
        saveProgress(true);
        cancelActiveWork(true);
        message("Rebuilding job: " + restartReason);
        state = State.IDLE;
        start(module);
    }

    private void updateSafetyPause() {
        if (userPaused) return;
        String reason = "";
        if (mc.player.isDead()) {
            if (!module.pauseOnDeath.get()) return;
            if (!deathPaused) saveProgress(true);
            deathPaused = true;
            reason = "player died";
        } else if (deathPaused) {
            if (module.autoResumeAfterDeath.get()) {
                deathPaused = false;
                reason = "";
                if (state == State.BUILDING) travelToBuildSiteIfNeeded();
            } else {
                reason = "death pause - press resume";
            }
        } else if (module.pauseOnLowHealth.get() && mc.player.getHealth() <= module.minHealth.get()) {
            reason = "low health (" + Math.round(mc.player.getHealth()) + ")";
        } else if (module.pauseOnLowAir.get() && mc.player.isSubmergedInWater()
                && mc.player.getAir() < module.minAir.get()) {
            reason = "low air (" + mc.player.getAir() + ")";
        } else if (module.pauseNearPlayers.get()) {
            double radius = module.playerRadius.get();
            for (PlayerEntity player : mc.world.getPlayers()) {
                if (player == mc.player || player.isDead()) continue;
                if (player.squaredDistanceTo(mc.player) <= radius * radius) {
                    reason = "player nearby";
                    break;
                }
            }
        }
        pauseReason = reason;
    }

    private boolean ownsScreen() {
        return restockService != null && restockService.ownsScreen()
                || shulkerService != null && shulkerService.ownsScreen()
                || followUpContainer != null
                && (followUpContainer.isOpen() || followUpContainer.isOpening());
    }

    // ---------------------------------------------------------------------------------------------
    // Schematic scan
    // ---------------------------------------------------------------------------------------------

    /**
     * Ticks the return trip that must happen before the initial scan. The build chunks are not
     * loaded while the player is at a distant stash, so scanning there is guaranteed to fail.
     */
    private void tickScanTravel() {
        if (siteTravel != null && siteTravel.isActive()) {
            tickSiteTravel();
            return;
        }
        if (siteTravelFailed || mc.player == null || region == null || snapshot == null) return;
        double distance = distanceToRegion(mc.player.getBlockPos());
        if (distance > SCAN_TRAVEL_DISTANCE && startScanTravel(distance)) return;
        scanAwaitingTravel = false;
        // Travel time is not scan time. Restart the clock so the reported scan duration and rate
        // describe the actual reads instead of the trip back from storage.
        scanStats.start(scanVolume, snapshot.declaredBlocks(), System.currentTimeMillis());
        statusDetail = "scanning " + snapshot.schematicName();
        message("At the build site; starting the schematic scan.");
    }

    /**
     * Starts travel back to the saved build anchor when the initial scan would run against
     * unloaded chunks. Returns true when the scan must wait for the trip (started or failed).
     */
    private boolean startScanTravel(double distance) {
        if (!module.autoTravelToTargets.get()) {
            return failPreScanTravel("player is " + Math.round(distance)
                    + " blocks from the build site and automatic travel is disabled");
        }
        if (!TravelService.isBaritonePresent()) {
            return failPreScanTravel("player is " + Math.round(distance)
                    + " blocks from the build site but Baritone is not installed");
        }
        ensureBuildAnchor();
        if (progress == null) return failPreScanTravel("build anchor is unavailable");
        BlockPos anchor = new BlockPos(progress.anchorX, progress.anchorY, progress.anchorZ);
        BlockPos travelTarget = buildSiteTravelTarget(anchor);
        siteDescentWalk = false;
        siteDescentViaStaging = false;
        siteGroundTicks = 0;
        siteTravel = new TravelService();
        TravelService.StartResult result = siteTravel.start(travelTarget, module.travelMode.get(),
                Math.max(2.5, module.arrivalDistance.get()),
                module.travelTimeoutTicks.get(), module.travelRetries.get(),
                module.acceptBaritoneElytraTerms.get(), module.elytraMinDistance.get(),
                module.travelStallGraceTicks.get());
        if (result == TravelService.StartResult.FAILED) {
            String travelError = siteTravel.error();
            siteTravel = null;
            siteDescentWalk = false;
            siteDescentViaStaging = false;
            siteGroundTicks = 0;
            return failPreScanTravel("could not travel to the build site before scanning: "
                    + (travelError == null || travelError.isBlank()
                    ? "travel could not start" : travelError));
        }
        if (result == TravelService.StartResult.ALREADY_THERE) {
            siteTravel = null;
            return false;
        }
        message("Travelling back to the build site before scanning ("
                + Math.round(distance) + " blocks).");
        statusDetail = "travelling to build site before scan: " + Math.round(distance) + " blocks";
        return true;
    }

    private boolean failPreScanTravel(String reason) {
        siteTravelFailed = true;
        saveProgress(true);
        message(reason + ". The scan needs loaded build chunks; progress is saved.");
        pauseInternal(reason);
        return true;
    }

    private void tickScan() {
        if (scanAwaitingTravel) {
            tickScanTravel();
            if (scanAwaitingTravel) return;
        }
        if (!validateScanIdentity()) return;
        int budget = Math.max(500, module.scanBudgetPerTick.get());
        int processed = 0;

        if (scanRetrying) {
            if (tickCounter < scanRetryAtTick) {
                statusDetail = "waiting to retry " + scanUnavailablePacked.size()
                        + " unread schematic position(s)";
                return;
            }
            while (scanRetryIndex < scanRetryPositions.size() && processed < budget) {
                int[] xyz = scanRetryPositions.get(scanRetryIndex++);
                if (scanPosition(xyz[0], xyz[1], xyz[2], true)) {
                    scannedPositions++;
                    scanUnavailablePacked.remove(PositionCodec.pack(xyz[0], xyz[1], xyz[2]));
                }
                processed++;
            }
            if (scanRetryIndex >= scanRetryPositions.size()) {
                scanRetrying = false;
                if (!scanUnavailablePacked.isEmpty() && scanPass < 3) {
                    beginScanRetry();
                    return;
                }
                finishScan();
                return;
            }
            statusDetail = "retrying unread schematic positions ("
                    + scanRetryIndex + "/" + scanRetryPositions.size() + ")";
            return;
        }

        while (processed < budget) {
            if (scanLayerIndex >= layers.size()) {
                if (!scanUnavailablePacked.isEmpty() && scanPass < 3) {
                    beginScanRetry();
                    return;
                }
                finishScan();
                return;
            }
            int coordinate = layers.get(scanLayerIndex);
            if (scanPositions == null) {
                scanPositions = scanPositions(coordinate);
                positionIndex = 0;
            }
            while (positionIndex < scanPositions.size() && processed < budget) {
                int[] xyz = scanPositions.get(positionIndex++);
                if (scanPosition(xyz[0], xyz[1], xyz[2], false)) scannedPositions++;
                processed++;
            }
            if (positionIndex >= scanPositions.size()) {
                scanPositions = null;
                scanLayerIndex++;
            }
        }
        statusDetail = "scanning " + percent(scannedPositions, scanVolume) + " ("
                + scannedPositions + "/" + scanVolume + ", unread "
                + scanUnavailablePacked.size() + ")";
    }

    private List<int[]> scanPositions(int coordinate) {
        LayerAxis axis = module.layerAxis.get();
        Box3i layer = LayerPlanner.layerBox(region, axis, coordinate);
        List<int[]> result = new ArrayList<>((int) Math.min(Integer.MAX_VALUE, layer.volume()));
        for (int y = layer.minY(); y <= layer.maxY(); y++) {
            for (int z = layer.minZ(); z <= layer.maxZ(); z++) {
                for (int x = layer.minX(); x <= layer.maxX(); x++) result.add(new int[]{x, y, z});
            }
        }
        return result;
    }

    private void beginScanRetry() {
        scanPass++;
        scanStats.beginPass(scanPass);
        scanRetryPositions = new ArrayList<>(scanUnavailablePacked.size());
        for (Long packed : scanUnavailablePacked) {
            scanRetryPositions.add(new int[]{
                    PositionCodec.unpackX(packed),
                    PositionCodec.unpackY(packed),
                    PositionCodec.unpackZ(packed)
            });
        }
        scanUnavailablePacked.clear();
        scanRetryIndex = 0;
        scanRetrying = true;
        scanRetryAtTick = tickCounter + 10;
        message("Scan pass " + (scanPass - 1) + " could not read "
                + scanRetryPositions.size() + " position(s); retrying them in 10 ticks.");
        statusDetail = "retrying " + scanRetryPositions.size() + " unread schematic position(s)";
    }

    /**
     * Returns true only when Litematica actually supplied an expected state. A null result is
     * recorded as unavailable and is never treated as air.
     */
    private boolean scanPosition(int x, int y, int z, boolean retry) {
        BlockPos pos = new BlockPos(x, y, z);
        long packed = PositionCodec.pack(x, y, z);
        BlockState expected = LitematicaBridge.expectedState(pos);
        if (expected == null) {
            scanStats.markUnavailable();
            scanUnavailablePacked.add(packed);
            reportOnce(packed, "Unavailable schematic state at " + pass(pos)
                    + "; not treating it as air.");
            return false;
        }
        if (retry) scanStats.markRetryRead();
        else scanStats.markRead();

        BlockState actual = mc.world.getBlockState(pos);
        if (expected.isAir()) {
            scanStats.air();
            if (actual.isAir()) {
                if (progress.pending.contains(packed) || progress.failed.contains(packed)) {
                    progress.clearPosition(packed);
                }
                return true;
            }
            scanStats.markExtra();
            progress.clearPosition(packed);
            if (!module.removeExtraBlocks.get()) return true;

            MismatchDecision decision = classifyAir(actual, pos);
            boolean forbidden = isForbiddenBreak(actual, pos);
            if (decision.needsRemoval() && !forbidden) {
                progress.markPending(packed);
                extraBlocks.add(pos.toImmutable());
                scanStats.markPending();
            } else if (decision.action() == MismatchAction.REPORT) {
                progress.markIgnored(packed);
                scanStats.markIgnored();
                reportOnce(packed, "Reported extra block at " + pass(pos) + ": " + decision.reason());
            } else {
                progress.markIgnored(packed);
                scanStats.markIgnored();
                if (forbidden) scanStats.markProtected();
            }
            return true;
        }

        scanStats.nonAir();
        progress.clearPosition(packed);
        boolean derivedHalf = McStates.isDerivedHalf(expected);
        Map<String, Integer> placementItems = McStates.placementItems(expected);
        MismatchDecision decision = classify(expected, actual, packed);
        if (decision.kind() == MismatchKind.NONE) {
            progress.markCompleted(packed);
            scanStats.markCorrect();
            return true;
        }
        if (decision.kind() == MismatchKind.STATE_MISMATCH
                && McStates.isContextDerivedOnly(expected, actual,
                decision.differingProperties())) {
            // The block type is right and only a neighbour/context-driven property differs
            // (farmland moisture next to the pond, a wall connection, a stair shape). Breaking
            // and replacing it reproduces the same state, and if the position belongs to a layer
            // below the current resume point it would otherwise stay pending forever because the
            // engine never loads that layer again. Accept it at scan time exactly as the build
            // loop does; the final world verification re-checks the whole region at the end.
            progress.markCompleted(packed);
            scanStats.markCorrect();
            return true;
        }
        if (placementItems.isEmpty() && !derivedHalf) {
            // A saved state that already matches was counted above. Only a mismatch with no
            // one-step item form is ignored; it is never treated as placed or as air.
            progress.markIgnored(packed);
            scanStats.markIgnored();
            countIgnoredNoItem(expected);
            return true;
        }
        if (decision.isIgnored() || decision.action() == MismatchAction.REPORT) {
            progress.markIgnored(packed);
            scanStats.markIgnored();
            countMismatch(decision);
            if (decision.action() == MismatchAction.REPORT) {
                reportOnce(packed, "Reported " + pass(pos) + ": " + decision.reason());
            }
        } else if (decision.needsBreak() && isForbiddenBreak(actual, pos)) {
            progress.markIgnored(packed);
            scanStats.markIgnored();
            scanStats.markProtected();
            reportOnce(packed, "Protected block left in place at " + pass(pos));
        } else {
            progress.markPending(packed);
            for (Map.Entry<String, Integer> item : placementItems.entrySet()) {
                required.merge(item.getKey(), item.getValue(), Integer::sum);
            }
            scanStats.markPending();
            countMismatch(decision);
        }
        return true;
    }

    private void countMismatch(MismatchDecision decision) {
        if (decision.kind() == MismatchKind.TYPE_MISMATCH) scanStats.markWrongType();
        else if (decision.kind() == MismatchKind.STATE_MISMATCH) scanStats.markWrongState();
    }

    private void countIgnoredNoItem(BlockState expected) {
        String id = expected == null ? null : McStates.blockId(expected.getBlock());
        ignoredNoItem.merge(id == null ? "minecraft:unknown" : id, 1, Integer::sum);
    }

    private void finishScan() {
        scanStats.finish(System.currentTimeMillis());
        long now = System.currentTimeMillis();
        if (!scanStats.complete()) {
            failScan("Scan incomplete: read " + scanStats.read() + "/" + scanStats.total()
                    + ", unavailable " + scanStats.unavailable() + ", errors " + scanStats.errors()
                    + ". No completion was announced.");
            return;
        }
        if (scanStats.allAir()) {
            failScan("Every one of the " + scanStats.read() + " readable positions was air"
                    + (scanStats.declaredBlocks() > 0
                    ? " although Litematica reports " + scanStats.declaredBlocks() + " blocks" : "")
                    + ". The selected placement/schematic world does not match the schematic;"
                    + " refusing to declare success.");
            return;
        }

        requiredRemaining.clear();
        requiredRemaining.putAll(required);
        requiredAccounted.clear();
        requiredAccounted.addAll(progress.pending);
        refreshMaterialPlan();
        scanPositions = null;
        scanRetryPositions = List.of();
        scanRetrying = false;
        layerIndex = 0;
        positions = List.of();
        positionIndex = 0;
        extraCursor = 0;
        invalidateLooseCache();
        store.markDirty();
        saveProgress(false);
        statusDetail = "scan complete: " + scanStats.correct() + " correct, "
                + scanStats.pending() + " pending, " + scanStats.ignored() + " ignored";
        message("Scan complete. " + progress.pending.size() + " positions need work; "
                + materialPlan.totalRemaining() + " items missing.");
        for (String line : scanStats.summaryLines(now)) message(line);
        if (!ignoredNoItem.isEmpty()) {
            StringBuilder detail = new StringBuilder("Ignored positions with no one-step item form:");
            ignoredNoItem.forEach((id, count) ->
                    detail.append(' ').append(shortId(id)).append('=').append(count));
            message(detail.toString());
        }
        if (module.dryRun.get()) {
            state = State.STOPPED;
            statusDetail = "dry run complete; no blocks placed";
            message("Dry run complete. No blocks were placed or broken."
                    + " Use .autob scan to print the counters again.");
            return;
        }
        state = State.BUILDING;
        if (progress.pending.isEmpty() && extraBlocks.isEmpty()) finalizeBuild();
    }

    private void failScan(String reason) {
        scanStats.finish(System.currentTimeMillis());
        scanPositions = null;
        scanRetryPositions = List.of();
        scanRetrying = false;
        state = State.FAILED;
        statusDetail = reason;
        lastError = reason;
        message("Scan failed: " + reason);
        for (String line : scanStats.summaryLines(System.currentTimeMillis())) message(line);
        SevenBuilderAddon.LOG.warn("Auto Builder scan failed: {} | {}", reason,
                scanStats.summary(System.currentTimeMillis()));
        cancelActiveWork(false);
    }

    /**
     * Re-reads the selected placement periodically. If it was replaced, moved, rotated, mirrored or
     * had a sub-region changed, the partial scan is discarded and the job restarts from the new
     * placement instead of mixing coordinates from two schematics.
     */
    private boolean validateScanIdentity() {
        if (tickCounter % 5 != 0) return true;
        String dimension = currentDimension();
        if (!dimension.equals(scanDimension)) {
            failScan("Dimension changed during scanning (" + scanDimension + " -> " + dimension + ").");
            return false;
        }
        SchematicAccess.PlacementSnapshot fresh = LitematicaBridge.snapshot();
        if (fresh == null) {
            failScan("The selected Litematica placement disappeared during scanning.");
            return false;
        }
        if (!snapshot.sameIdentity(fresh)) {
            restartReason = "schematic placement changed during scanning";
            message("Schematic placement changed during scanning; invalidating the old scan"
                    + " and restarting from the current placement.");
            restartJob();
            return false;
        }
        if (!LitematicaBridge.isSchematicWorldReady()) {
            failScan("Litematica's schematic world became unavailable during scanning.");
            return false;
        }
        return true;
    }

    public String scanReport() {
        List<String> lines = new ArrayList<>();
        if (snapshot != null) {
            lines.add("Schematic: " + snapshot.schematicName()
                    + " | hash " + shortHash(snapshot.fileHash())
                    + " | origin " + pass(snapshot.origin())
                    + " | rotation " + snapshot.rotation()
                    + " | mirror " + snapshot.mirror()
                    + " | subregions " + snapshot.subRegionCount());
            lines.add("Region: " + region + " | dimension " + scanDimension
                    + " | layers " + layers.size());
        }
        lines.addAll(scanStats.summaryLines(System.currentTimeMillis()));
        return String.join("\n", lines);
    }

    private static String shortHash(String hash) {
        if (hash == null || hash.isBlank()) return "unavailable";
        return hash.length() <= 16 ? hash : hash.substring(0, 16) + "...";
    }

    /**
     * Dismisses screens this builder itself opens as a side effect of placing blocks. Sign and
     * hanging-sign placement opens an editor on the client; it is never used and would otherwise
     * block every later firework launch and keyboard/mouse action.
     */
    private void closeBlockingScreen() {
        if (mc.currentScreen instanceof SignEditScreen
                || mc.currentScreen instanceof HangingSignEditScreen) {
            mc.setScreen(null);
            if (module.debug.get()) {
                SevenBuilderAddon.LOG.info("closed block editor screen after sign placement");
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Building
    // ---------------------------------------------------------------------------------------------

    private void tickBuild() {
        // Verifications are independent of the serial break/travel target. Check them first so a
        // completed placement is committed even while the next target is being prepared.
        tickVerifications();
        // A layer whose trim is under the next floor can spend many minutes cycling through
        // working-level goals that Baritone cannot path to, placing one block every few minutes
        // and resetting the normal stagnation timer on every placement. Check this before the
        // travel tick so the deadlock is broken even while a level/recovery walk owns the player.
        checkLayerHardStall();
        // A working-level or recovery walk owns the player. Keep ticking it even after it crosses
        // the "far from the working level" threshold on the way down/up; releasing it halfway
        // would strand the player on another floor with no route back.
        if (tickLayerTravels()) return;
        // A restock trip can end at a storage platform hundreds of blocks from the house. A stale
        // serial target or layer walk must never resume from there: Baritone would walk the whole
        // way back, and its local timeout would then mark build positions failed even though they
        // were never reachable from the platform. While far away, only site travel may run.
        if (isFarFromBuildSite()) {
            releaseLocalTarget();
            if (!pauseReason.isEmpty()) return;
            if (siteTravel != null) {
                tickSiteTravel();
                return;
            }
            if (!siteTravelFailed && travelToBuildSiteIfNeeded()) return;
            if (siteTravel != null) {
                tickSiteTravel();
                return;
            }
            if (!module.autoTravelToTargets.get()) {
                statusDetail = "player is far from the build site; enable auto travel or walk back";
                return;
            }
            if (!TravelService.isBaritonePresent()) {
                statusDetail = "player is far from the build site and Baritone is not installed";
                return;
            }
            // A transient start failure must not require a manual restart. Retry every few seconds
            // but stay parked: local work from here can only fail positions.
            statusDetail = "waiting to return to the build site";
            if (tickCounter % 100 == 0) siteTravelFailed = false;
            return;
        }
        if (target != null) {
            tickTarget();
            return;
        }
        if (!pauseReason.isEmpty()) return;
        if (siteTravel != null) {
            tickSiteTravel();
            return;
        }
        if (!siteTravelFailed && travelToBuildSiteIfNeeded()) return;
        if (tryDueUnavailable()) return;
        if (state != State.BUILDING) return;

        PlacementScheduler.Limits limits = placementLimits();
        if (!placementAllowed(limits)) return;

        if (layerMoving) {
            tickLayerMove();
            if (!layerMoving) return;
            // A local walk can take several seconds. Keep placing positions that are already in
            // reach instead of idling the printer for the whole walk; tickLayerWork cannot start
            // a second walk while layerMoving is true, and serial targets are refused so they
            // cannot cancel this walk.
            if (tickLayerWork(limits)) return;
            return;
        }

        if (extraCursor < extraBlocks.size()) {
            BlockPos pos = extraBlocks.get(extraCursor++);
            if (startPosition(pos, null, true)) return;
            if (state != State.BUILDING) return;
            if (actionsThisTick >= limits.actionsPerTick()) return;
        }

        if (!module.continueWithAvailable.get() && waitingForMaterials()) {
            statusDetail = "waiting for materials (continue-with-available is off)";
            return;
        }

        if (!ensureLayerLoaded()) return;
        if (layerWorkPendingCount() == 0) {
            finishLayer();
            return;
        }
        checkLayerStagnation();
        if (tickLayerWork(limits)) return;
        retryIdleRecovery();
    }

    /**
     * Called once the layer loop has no placement it can make. Missing materials stay pending and
     * in recheck backoff, so without this periodic hook the engine idles forever after a failed
     * stash trip: nothing calls {@link #triggerRecovery(boolean)} again until the user intervenes.
     */
    private void retryIdleRecovery() {
        // A walk is real progress, not idleness. Restocking in the middle of a door/level/local
        // walk takes off before the route is opened and then repeats the same trip forever: the
        // haul is spent or the chests are exhausted, the cooldown expires during the flight home,
        // and the builder lands, cannot place within one tick, and leaves again.
        if (layerMoving || levelTravel != null || doorTravel != null
                || siteTravel != null || currentTravel != null) {
            return;
        }
        // Give the builder a real chance to use a fresh haul after landing. Walking from the
        // landing spot to the interior door alone takes ten to fifteen seconds.
        if (tickCounter < buildResumeAtTick) {
            statusDetail = "resuming the build after the trip";
            return;
        }
        if (restockRetryAtTick > tickCounter) {
            statusDetail = "restock retry in "
                    + Math.max(1, (restockRetryAtTick - tickCounter + 19) / 20) + "s";
            return;
        }
        if (tickCounter % 20 != 0) return;
        if (progress.pending.isEmpty() && extraBlocks.isEmpty()) return;
        if (triggerRecovery(false)) return;
        if (!recoveryReason.isBlank() && tickCounter % 200 == 0) statusDetail = recoveryReason;
    }

    /**
     * Loads the next layer and caches every expected state exactly once. This removes the repeated
     * {@code LitematicaBridge.expectedState} calls that previously dominated the build loop and lets
     * the scheduler pick the nearest reachable work instead of walking to a fixed cursor position.
     */
    private void buildLayerWork() {
        layerWork.clear();
        layerWorkByPacked.clear();
        derivedOwnerByBase.clear();
        // Start the hard-stall window with the new work set. It is intentionally not reset by
        // walks, so a layer that cannot place anything for four minutes cannot hide behind a
        // working-level walk that keeps timing out.
        layerNoPlacementSince = tickCounter;
        layerWorkReady = false;
        layerDataIncomplete = false;
        layerDataUnavailable = 0;
        if (positions.isEmpty()) {
            layerWorkReady = true;
            return;
        }
        for (int[] xyz : positions) {
            BlockPos pos = new BlockPos(xyz[0], xyz[1], xyz[2]);
            BlockState expected = LitematicaBridge.expectedState(pos);
            if (expected == null) {
                // The schematic chunk is not loaded yet (or Litematica is temporarily
                // unavailable). This is not an air block. Remember that the layer is incomplete
                // so it can never be skipped or finalized until every position is readable.
                layerDataIncomplete = true;
                layerDataUnavailable++;
                continue;
            }
            if (expected.isAir()) continue;
            long packed = PositionCodec.pack(xyz[0], xyz[1], xyz[2]);
            LayerEntry entry = new LayerEntry(pos.toImmutable(), packed, expected);
            if (progress.isCompleted(packed)) entry.completed = true;
            else if (progress.isIgnored(packed)) entry.ignored = true;
            else if (progress.failed.contains(packed)) entry.failed = true;
            if (!entry.completed && !entry.ignored && !entry.failed
                    && entry.itemId == null && !entry.derivedHalf) {
                // Some saved states (for example a fully grown wheat crop) have no one-step item
                // form. Never walk to them or leave them pending forever; report them as ignored.
                entry.ignored = true;
                progress.markIgnored(packed);
                countIgnoredNoItem(expected);
            }
            layerWork.add(entry);
            layerWorkByPacked.put(packed, entry);
        }
        // Carry pending positions from the layers directly below into this layer's work set.
        // A floor parked while its own layer was active leaves holes that every later layer
        // depends on: trapdoors, panes and stairs above cannot be placed, and the player can fall
        // through the holes while walking to the current layer. Those cells are within vanilla
        // reach from the current working level (reach is 4.4 blocks), so repair them while
        // standing on this layer instead of waiting for the final verification, which cannot
        // place blocks at all.
        int repairCoordinate = layers.get(layerIndex);
        LayerAxis repairAxis = module.layerAxis.get();
        int repairDepth = 4;
        for (Long packed : progress.pending) {
            if (packed == null) continue;
            int x = PositionCodec.unpackX(packed);
            int y = PositionCodec.unpackY(packed);
            int z = PositionCodec.unpackZ(packed);
            int coordinate = switch (repairAxis) {
                case X -> x;
                case Y -> y;
                case Z -> z;
            };
            if (coordinate >= repairCoordinate
                    || coordinate < repairCoordinate - repairDepth) continue;
            if (region == null || !region.contains(x, y, z)) continue;
            if (layerWorkByPacked.containsKey(packed)) continue;
            BlockPos pos = new BlockPos(x, y, z);
            BlockState expected = LitematicaBridge.expectedState(pos);
            if (expected == null || expected.isAir()) continue;
            LayerEntry entry = new LayerEntry(pos.toImmutable(), packed, expected);
            entry.repair = true;
            layerWork.add(entry);
            layerWorkByPacked.put(packed, entry);
        }
        // Doors and beds: locate the base half so the upper half is never placed directly.
        // Doors always span two Y layers, so the base is normally not in the current layer's
        // map. Look it up through LitematicaBridge as well; otherwise a door upper half opened in
        // a later layer had no base, no item and no repair path, and the layer could never finish.
        for (LayerEntry entry : layerWork) {
            if (!entry.derivedHalf) continue;
            BlockPos base = McStates.derivedBase(entry.expected, entry.pos);
            if (base == null) continue;
            long basePacked = PositionCodec.pack(base.getX(), base.getY(), base.getZ());
            LayerEntry baseEntry = layerWorkByPacked.get(basePacked);
            BlockState baseExpected = baseEntry == null
                    ? LitematicaBridge.expectedState(base) : baseEntry.expected;
            if (baseExpected == null || baseExpected.getBlock() != entry.expected.getBlock()
                    || McStates.isDerivedHalf(baseExpected)) {
                continue;
            }
            entry.basePos = base.toImmutable();
            entry.basePacked = basePacked;
            entry.baseExpected = baseExpected;
            derivedOwnerByBase.put(basePacked, entry);
            if (baseEntry != null) baseEntry.hasDerivedChild = true;
        }
        // Precompute local density. Walking to the centre of a dense pending cluster lets one
        // arrival place several blocks instead of one, while the old nearest-block choice kept
        // walking to the outer edge of the same cluster over and over.
        for (LayerEntry entry : layerWork) {
            if (entry.completed || entry.ignored || entry.failed || entry.itemId == null) continue;
            int same = 0;
            int near = 0;
            for (LayerEntry other : layerWork) {
                if (other == entry || other.completed || other.ignored || other.failed) continue;
                if (other.itemId == null) continue;
                double dx = entry.pos.getX() - other.pos.getX();
                double dy = entry.pos.getY() - other.pos.getY();
                double dz = entry.pos.getZ() - other.pos.getZ();
                if (dx * dx + dy * dy + dz * dz > 4.4 * 4.4) continue;
                near++;
                if (other.expected.equals(entry.expected)) same++;
            }
            entry.clusterScore = same * 8 + near;
            // A repair entry is a support cell for work on this layer. When it is within the
            // scheduler's local window, prefer it over a peer decoration: placing the floor first
            // unlocks several current-layer blocks instead of one.
            if (entry.repair) entry.clusterScore += 40;
        }
        layerDataRetryAt = tickCounter + 20;
        layerWorkReady = true;
    }

    private boolean ensureLayerLoaded() {
        if (layerWorkReady && (!layerWork.isEmpty() || layerIndex >= layers.size())) return true;
        if (layerIndex >= layers.size()) {
            if (!verifying.isEmpty()) {
                statusDetail = "waiting for " + verifying.size()
                        + " in-flight placement(s) before finishing";
                return false;
            }
            if (waitForRemainingMaterials()) return false;
            finalizeBuild();
            return false;
        }
        if (positions.isEmpty()) return advanceLayer();
        if (layerDataIncomplete && tickCounter < layerDataRetryAt) {
            statusDetail = "waiting for Litematica schematic chunks ("
                    + layerDataUnavailable + " unreadable position(s))";
            return false;
        }
        buildLayerWork();
        return true;
    }

    private int layerWorkPendingCount() {
        int count = 0;
        for (LayerEntry entry : layerWork) {
            if (!entry.completed && !entry.ignored && !entry.failed) count++;
        }
        return count;
    }

    private int layerWorkMovableCount() {
        int count = 0;
        for (LayerEntry entry : layerWork) {
            if (entry.completed || entry.ignored || entry.failed) continue;
            if (entry.derivedHalf && entry.basePacked != Long.MIN_VALUE) continue;
            count++;
        }
        return count;
    }

    private void syncLayerEntry(long packed, int state) {
        LayerEntry entry = layerWorkByPacked.get(packed);
        if (entry == null) return;
        if (state == 1) entry.completed = true;
        else if (state == 2) entry.ignored = true;
        else if (state == 3) entry.failed = true;
    }

    /**
     * Processes the current layer from the player's actual position:
     * <ol>
     *   <li>derived door/bed halves are resolved through their base block,</li>
     *   <li>reachable default-state blocks of one item are sent as one batch,</li>
     *   <li>directional, state-dependent and breaking work stays on the serial target path,</li>
     *   <li>when nothing is in reach, the player walks to the nearest pending position once and the
     *       whole reachable pocket is then processed.</li>
     * </ol>
     */
    private boolean tickLayerWork(PlacementScheduler.Limits limits) {
        // A door walk or a working-level walk owns movement. Tick it even when the packet budget
        // is empty; otherwise a saturated verification window freezes the walk halfway. Tick it
        // before the far-from-site check too, because a real walk may legitimately cross that
        // vertical threshold while descending to the ground floor or climbing back up.
        if (tickLayerTravels()) return true;
        // Never evaluate reach/failure from a surface ledge or a distant cave. The engine owns a
        // return trip; deferring here keeps every position pending until the player is actually
        // at the working level.
        if (isFarFromBuildSite()) {
            statusDetail = "player is away from the working level; returning to the build interior";
            return false;
        }
        int budget = Math.min(limits.actionsPerTick() - actionsThisTick,
                Math.min(limits.maxPendingVerifications() - verifying.size(),
                        PlacementManager.get().getRemainingQuota()));
        if (budget <= 0) return false;

        BlockPos eye = mc.player == null ? BlockPos.ORIGIN : mc.player.getBlockPos();
        LayerEntry nearestSerial = null;
        LayerEntry nearestUnreachable = null;
        LayerEntry nearestMissing = null;
        double nearestSerialDistance = Double.MAX_VALUE;
        double nearestUnreachableDistance = Double.MAX_VALUE;
        double nearestMissingDistance = Double.MAX_VALUE;
        Map<BlockState, List<LayerEntry>> groups = new LinkedHashMap<>();

        for (LayerEntry entry : layerWork) {
            if (entry.completed || entry.ignored || entry.failed) continue;
            if (verifying.containsKey(entry.packed)) continue;
            if (entry.derivedHalf && entry.basePacked != Long.MIN_VALUE && entry.basePos != null) {
                // A failed walk to the base half defers this upper half. Without this check the
                // derived branch retried the same unreachable base every tick, so the layer never
                // went idle long enough for checkLayerStagnation() to park it and move on.
                if (entry.moveFailedAt > tickCounter) continue;
                BlockState actual = mc.world.getBlockState(entry.pos);
                MismatchDecision decision = classify(entry.expected, actual, entry.packed);
                if (decision.kind() == MismatchKind.NONE) {
                    entry.completed = true;
                    progress.markCompleted(entry.packed);
                    continue;
                }
                BlockState baseExpected = entry.baseExpected != null
                        ? entry.baseExpected : LitematicaBridge.expectedState(entry.basePos);
                if (baseExpected == null) continue;
                BlockState baseActual = mc.world.getBlockState(entry.basePos);
                MismatchDecision baseDecision = classify(baseExpected, baseActual, entry.basePacked);
                if (baseDecision.kind() != MismatchKind.NONE) {
                    // Repair the base half through the ordinary path. An open-only mismatch is a
                    // toggle; a missing/wrong base is broken and placed. Do not mark the derived
                    // upper half failed: its only problem is the base it cannot control directly.
                    if (startPosition(entry.basePos, baseExpected, false)) return true;
                    if (state != State.BUILDING) return false;
                    // startPosition may have discovered that the base is already correct (for
                    // example a stale progress flag) and returned without starting a target.
                    if (classify(baseExpected, mc.world.getBlockState(entry.basePos),
                            entry.basePacked).kind() == MismatchKind.NONE
                            && startForcedBaseRepair(entry, baseExpected)) return true;
                    continue;
                }
                if (McStates.isOpenOnlyMismatch(entry.expected, actual)) {
                    // The base claims the right open state but the upper half is out of sync;
                    // toggle the base anyway so vanilla propagates the state to both halves.
                    if (startPosition(entry.basePos, baseExpected, false)) return true;
                    if (state != State.BUILDING) return false;
                    if (classify(baseExpected, mc.world.getBlockState(entry.basePos),
                            entry.basePacked).kind() == MismatchKind.NONE
                            && startForcedBaseRepair(entry, baseExpected)) return true;
                    continue;
                }
                // Base is correct but the derived half is missing or wrong. Break the base and
                // place it again so vanilla recreates the derived half with the saved state.
                if (startForcedBaseRepair(entry, baseExpected)) return true;
                continue;
            }

            BlockState actual = mc.world.getBlockState(entry.pos);
            MismatchDecision decision = classify(entry.expected, actual, entry.packed);
            if (decision.kind() == MismatchKind.NONE) {
                entry.completed = true;
                progress.markCompleted(entry.packed);
                decrementRequired(entry.expected);
                continue;
            }
            if (decision.isIgnored() || decision.action() == MismatchAction.REPORT) {
                entry.ignored = true;
                progress.markIgnored(entry.packed);
                decrementRequired(entry.expected);
                if (decision.action() == MismatchAction.REPORT) {
                    reportOnce(entry.packed, "Reported " + pass(entry.pos) + ": " + decision.reason());
                }
                continue;
            }
            if (decision.kind() == MismatchKind.STATE_MISMATCH
                    && McStates.isContextDerivedOnly(entry.expected, actual,
                    decision.differingProperties())) {
                // The block type is right and only neighbour-derived properties differ. Vanilla
                // recalculates wall/fence/pane connections, stair shapes and fence-gate in_wall
                // when the surrounding blocks arrive, so breaking it now would just recreate the
                // same state. Accept it and let the final world verification reopen it if the
                // state is still wrong once the whole region exists.
                entry.completed = true;
                progress.markCompleted(entry.packed);
                decrementRequired(entry.expected);
                continue;
            }

            // A cell with no real neighbour cannot be placed: the server rejects a placement
            // against empty space. Do not walk to it or burn placement attempts; wait until the
            // surrounding blocks of the layer exist. Vertical pillars are exempt because they use
            // the temporary-support scaffold.
            if (placementCellEmpty(actual) && !usesTemporarySupport(entry.expected)
                    && !placementCellSupported(entry.pos)) {
                if (unavailableDue.getOrDefault(entry.packed, 0L) <= tickCounter) {
                    deferUnsupported(entry.packed, entry.pos, "no solid neighbour");
                }
                continue;
            }

            double distance = eye.getSquaredDistance(entry.pos);
            boolean inReach = McInteract.withinReach(entry.pos, 4.4);
            // A wooden door/trapdoor/fence gate whose only mismatch is `open` is fixed by a real
            // right-click and consumes no item. The scheduler must treat it as actionable even
            // when no door item is loose; otherwise it requests a door from storage and then never
            // walks to the door it already has.
            boolean openOnly = McStates.isOpenOnlyMismatch(entry.expected, actual);
            // A position inside reach that is waiting out its placement cooldown is not unreachable.
            // Treating it as a walk target used to make the engine start a Baritone walk to a block
            // it was already standing next to; the walk then reported ALREADY_THERE and restarted
            // every tick, which stalled the whole layer and eventually failed the position.
            if (inReach && !playerOccupies(entry.pos)
                    && PlacementManager.get().isOnCooldown(entry.pos)) {
                continue;
            }
            boolean reachable = inReach && !playerOccupies(entry.pos);
            if (!reachable) {
                // A local walk that just failed or reported ALREADY_THERE must stay parked for its
                // backoff window. The fallback scan below always honoured this, but the primary
                // scan did not, so the same entry was reselected every tick and the engine spun on
                // beginLayerMove without ever building anything.
                if (tickCounter < entry.moveFailedAt) continue;
                if (!openOnly && unavailableDue.getOrDefault(entry.packed, 0L) > tickCounter) continue;
                // Do not walk to a stateful block whose required support (ceiling, wall, ladder
                // backing) has not been built yet: the placement would defer on arrival, so the
                // whole walk is wasted. Final verification reopens these once the support layer
                // exists.
                if (!openOnly && !stateSupportReady(entry, actual)) continue;
                boolean hasItem = openOnly || (entry.itemId != null && looseCount(entry.itemId) > 0);
                if (hasItem) {
                    // Prefer a dense pending cluster, but never cross the house for it. Only
                    // entries within six blocks of the nearest candidate compete; without this
                    // window a 30-block cluster outscored the block next to the player and the
                    // 200-tick local walk timed out before Baritone could finish the trip.
                    if (nearestUnreachable == null
                            || distance < nearestUnreachableDistance - 36.0) {
                        nearestUnreachableDistance = distance;
                        nearestUnreachable = entry;
                    } else if (distance <= nearestUnreachableDistance + 36.0) {
                        double score = entry.clusterScore * 6.0 - distance;
                        double bestScore = nearestUnreachable.clusterScore * 6.0
                                - nearestUnreachableDistance;
                        if (score > bestScore) {
                            nearestUnreachableDistance = distance;
                            nearestUnreachable = entry;
                        }
                    }
                } else if (distance < nearestMissingDistance) {
                    nearestMissingDistance = distance;
                    nearestMissing = entry;
                }
                continue;
            }

            // A reachable position with no item left must not outrank a reachable position that can
            // actually be placed now. Restock only when every available pocket is exhausted, not as
            // soon as the largest (possibly empty) group is encountered. Keep it as the nearest
            // missing target so the position is handed to the restock plan (rather than silently
            // skipped forever when it happens to be within reach).
            if (!openOnly && (entry.itemId == null || looseCount(entry.itemId) <= 0)) {
                if (entry.itemId != null && distance < nearestMissingDistance) {
                    nearestMissingDistance = distance;
                    nearestMissing = entry;
                }
                continue;
            }

            // A deferred position (missing material, missing structural support, no solid
            // neighbour) must not be re-batched every tick. The batch path filters it out, falls
            // through to startPosition, and startPosition defers it again; that loop produced
            // thousands of identical "No placeable neighbour" messages per minute and blocked the
            // layer from ever reaching the next position in the group.
            if (!openOnly && unavailableDue.getOrDefault(entry.packed, 0L) > tickCounter) {
                continue;
            }

            // A batch may contain any state the placement advisor can reproduce in one interaction.
            // Directional blocks share the same expected state, so they share the same plan; blocks
            // that need a follow-up (candles, lectern book, brewing bottles, double slabs,
            // waterlogging) stay on the serial path.
            boolean batchable = !decision.needsBreak()
                    && !entry.derivedHalf
                    && entry.itemId != null
                    && entry.pottedPlantItemId == null
                    && !StatePlacementAdvisor.needsFollowUp(entry.expected)
                    && (actual.isAir() || actual.isReplaceable())
                    && (!module.stateAwarePlacement.get()
                        || StatePlacementAdvisor.isSupported(entry.expected, true))
                    && batchPlacementSupported(entry)
                    && PlacementManager.get().checkPlacement(entry.pos, entry.placementState).placeable();
            if (!batchable) {
                if (distance < nearestSerialDistance) {
                    nearestSerialDistance = distance;
                    nearestSerial = entry;
                }
                continue;
            }
            groups.computeIfAbsent(entry.expected, key -> new ArrayList<>()).add(entry);
        }

        // Prefer the largest reachable group so one tick fills several actions; a single reachable
        // block still goes through the batch path because it uses the exact same packet route.
        List<LayerEntry> bestGroup = null;
        for (List<LayerEntry> group : groups.values()) {
            if (bestGroup == null || group.size() > bestGroup.size()) bestGroup = group;
        }
        if (bestGroup != null && !bestGroup.isEmpty()) {
            if (sendLayerBatch(bestGroup, budget)) return true;
        }

        if (nearestSerial != null) {
            if (startPosition(nearestSerial.pos, nearestSerial.expected, false)) return true;
            if (state != State.BUILDING) return false;
        }

        // Nothing in reach. Wait for materials, restock, or walk to the nearest pending position.
        if (nearestUnreachable == null) {
            for (LayerEntry entry : layerWork) {
                if (entry.completed || entry.ignored || entry.failed) continue;
                if (entry.derivedHalf && entry.basePacked != Long.MIN_VALUE) continue;
                if (tickCounter < entry.moveFailedAt) continue;
                BlockState fallbackActual = mc.world.getBlockState(entry.pos);
                boolean openOnly = McStates.isOpenOnlyMismatch(entry.expected, fallbackActual);
                if (!openOnly && unavailableDue.getOrDefault(entry.packed, 0L) > tickCounter) continue;
                if (!openOnly && !stateSupportReady(entry, fallbackActual)) continue;
                // Do not turn a placement cooldown into a walk. The position is already in reach;
                // it simply has to wait for its own cooldown to expire.
                if (McInteract.withinReach(entry.pos, 4.4)
                        && !playerOccupies(entry.pos)
                        && PlacementManager.get().isOnCooldown(entry.pos)) continue;
                double distance = eye.getSquaredDistance(entry.pos);
                boolean hasItem = openOnly || (entry.itemId != null && looseCount(entry.itemId) > 0);
                if (hasItem) {
                    // Same local window as the primary scan: density only breaks ties between
                    // candidates that are already near the player.
                    if (nearestUnreachable == null
                            || distance < nearestUnreachableDistance - 36.0) {
                        nearestUnreachableDistance = distance;
                        nearestUnreachable = entry;
                    } else if (distance <= nearestUnreachableDistance + 36.0) {
                        double score = entry.clusterScore * 6.0 - distance;
                        double bestScore = nearestUnreachable.clusterScore * 6.0
                                - nearestUnreachableDistance;
                        if (score > bestScore) {
                            nearestUnreachableDistance = distance;
                            nearestUnreachable = entry;
                        }
                    }
                } else if (distance < nearestMissingDistance) {
                    nearestMissingDistance = distance;
                    nearestMissing = entry;
                }
            }
        }
        // Prefer walking to a block that can still be placed. A missing material should only
        // trigger a stash trip when no walk-and-place work remains in this layer; otherwise every
        // single absent item sends the player on a multi-minute elytra round trip.
        LayerEntry moveTarget = nearestUnreachable != null ? nearestUnreachable : nearestMissing;
        if (moveTarget == null) {
            logIdleSkipReasons();
            return false;
        }

        if (moveTarget.itemId != null && looseCount(moveTarget.itemId) <= 0
                && !McStates.isOpenOnlyMismatch(moveTarget.expected,
                        mc.world.getBlockState(moveTarget.pos))) {
            long due = unavailableDue.getOrDefault(moveTarget.packed, 0L);
            if (due > tickCounter) {
                // Already waiting for a restock. Do not walk in circles around the same block;
                // another pending position may still be placeable on the next tick.
                statusDetail = "waiting for " + shortId(moveTarget.itemId)
                        + " at " + pass(moveTarget.pos);
                return false;
            }
            // The material is already known to be missing. Walking to the position cannot make it
            // placeable; the old code did that "to route through the serial bookkeeping", which
            // stranded Baritone on a distant, often unreachable goal for the full travel timeout
            // and then failed the target. Do the bookkeeping here instead.
            Target missing = new Target(moveTarget.packed, moveTarget.pos,
                    moveTarget.expected, false);
            markUnavailable(missing, "no loose " + shortId(moveTarget.itemId));
            return true;
        }
        if (layerWorkMovableCount() > 0 && !layerMoving) {
            pendingMoveTargets.clear();
            for (LayerEntry entry : layerWork) {
                if (entry.completed || entry.ignored || entry.failed) continue;
                if (entry.derivedHalf && entry.basePacked != Long.MIN_VALUE) continue;
                if (entry.itemId == null || looseCount(entry.itemId) <= 0) continue;
                pendingMoveTargets.add(entry.pos);
            }
            beginLayerMove(moveTarget);
            return true;
        }
        return false;
    }

    /**
     * Debug-only snapshot of why the scheduler refused to walk any remaining layer position.
     * "Restock not needed" every tick otherwise hides whether the blocker is a future walk
     * deferral, an unavailable backoff, missing support, or a correction-rule verdict. Emitted at
     * most once every five seconds and only with debug-messages enabled.
     */
    private void logIdleSkipReasons() {
        if (!module.debug.get() || tickCounter % 100 != 0) return;
        int logged = 0;
        for (LayerEntry entry : layerWork) {
            if (entry.completed || entry.ignored || entry.failed) continue;
            BlockState actual = mc.world.getBlockState(entry.pos);
            boolean openOnly = McStates.isOpenOnlyMismatch(entry.expected, actual);
            boolean empty = placementCellEmpty(actual);
            boolean supported = !empty || usesTemporarySupport(entry.expected)
                    || placementCellSupported(entry.pos);
            boolean supportReady = openOnly || stateSupportReady(entry, actual);
            SevenBuilderAddon.LOG.info("[idle] {} item={} loose={} moveDefer={} unavailableDue={} "
                            + "supportReady={} supported={} reach={} cooldown={} verifying={} derived={}",
                    pass(entry.pos), shortId(entry.itemId),
                    entry.itemId == null ? -1 : looseCount(entry.itemId),
                    entry.moveFailedAt == Long.MIN_VALUE ? "none" : entry.moveFailedAt - tickCounter,
                    unavailableDue.getOrDefault(entry.packed, 0L) - tickCounter,
                    supportReady, supported, McInteract.withinReach(entry.pos, 4.4),
                    PlacementManager.get().isOnCooldown(entry.pos),
                    verifying.containsKey(entry.packed), entry.derivedHalf);
            if (++logged >= 3) break;
        }
    }

    /**
     * True when a state-dependent block's required support face already exists. A hanging lantern
     * needs the ceiling above it, a wall sign the wall behind it, a ladder the wall it is mounted
     * on. Walking to such a position before that support is built is wasted: the serial path
     * defers it when it tries to place, and the walk has already cost tens of seconds. The layer
     * scheduler now uses the same rule so it never starts a walk that will only end in a deferral.
     *
     * <p>Default-state blocks have no plan side and are always ready. Vertical pillars are exempt
     * because they use the temporary-support scaffold. A cell that already holds a real block is
     * not checked here: that is a break/correction path with its own rules.
     */
    private boolean stateSupportReady(LayerEntry entry, BlockState actual) {
        if (!module.stateAwarePlacement.get() || entry == null || entry.expected == null) return true;
        if (entry.expected.contains(Properties.AXIS)) return true;
        if (!placementCellEmpty(actual)) return true;
        StatePlacementAdvisor.Plan plan = PlacementService.planForWorld(
                entry.pos, entry.expected, 0);
        return plan.side() == null || PlacementService.planSupported(entry.pos, plan);
    }

    private boolean sendLayerBatch(List<LayerEntry> group, int budget) {
        BlockState expected = group.getFirst().expected;
        int slot = InventoryService.ensureHotbar(expected.getBlock().asItem());
        if (slot < 0) {
            // No item in the inventory: hand the first position to the serial path so the engine can
            // trigger a restock instead of silently spinning.
            LayerEntry first = group.getFirst();
            if (startPosition(first.pos, first.expected, false)) return true;
            return false;
        }
        List<BlockPos> batch = new ArrayList<>(Math.min(group.size(), budget));
        List<LayerEntry> entries = new ArrayList<>(Math.min(group.size(), budget));

        // Default-state blocks use the per-position best support face (Plan.NONE). Non-default
        // states need the advisor's clicked side and look rotation so the server derives the saved
        // orientation. Pillar blocks are special: even their default state (`axis=y`) must use the
        // vertical face, otherwise the batch clicks a horizontal neighbour and produces axis=x/z.
        // Every entry in the group has the same expected state, so one plan is valid for the whole
        // batch; unsupported entries are filtered out below and go through the serial path.
        boolean pillar = expected.contains(Properties.AXIS);
        StatePlacementAdvisor.Plan plan = module.stateAwarePlacement.get()
                && (pillar || !StatePlacementAdvisor.isDefaultState(expected))
                ? PlacementService.planForWorld(group.getFirst().pos, expected, 0)
                : StatePlacementAdvisor.Plan.NONE;
        // A top-half stair/slab/trapdoor may have to be placed from a horizontal neighbour. The
        // first position's nearest side is not necessarily available for the whole row, so pick
        // the side that supports the most entries instead of dropping nine tenths of the batch.
        if (plan.side() != null && plan.side().getAxis().isHorizontal()) {
            Direction bestSide = plan.side();
            int bestCount = -1;
            for (Direction side : new Direction[]{Direction.EAST, Direction.WEST,
                    Direction.NORTH, Direction.SOUTH}) {
                StatePlacementAdvisor.Plan candidate = new StatePlacementAdvisor.Plan(
                        side, plan.yaw(), plan.pitch(), plan.hitY());
                int count = 0;
                for (LayerEntry entry : group) {
                    if (PlacementService.planSupported(entry.pos, candidate)) count++;
                }
                if (count > bestCount) {
                    bestCount = count;
                    bestSide = side;
                }
            }
            plan = new StatePlacementAdvisor.Plan(bestSide, plan.yaw(), plan.pitch(), plan.hitY());
        }
        for (LayerEntry entry : group) {
            if (batch.size() >= budget) break;
            if (verifying.containsKey(entry.packed)) continue;
            if (playerOccupies(entry.pos)) continue;
            if (!batchPlacementSupported(entry)) continue;
            if (!PlacementService.planSupported(entry.pos, plan)) continue;
            batch.add(entry.pos);
            entries.add(entry);
        }
        if (batch.isEmpty()) {
            // No entry in this group has a real block on the batch plan's clicked face. Let the
            // serial path pick a per-position face (or defer the position) instead of dropping
            // the group and idling the layer.
            LayerEntry first = group.getFirst();
            return startPosition(first.pos, first.expected, false);
        }

        List<BlockPos> sent = PlacementManager.get().placeManyFromHotbarSlotState(
                batch, expected, slot, plan.side(), plan.yaw(), plan.pitch(), plan.hitY());
        if (sent.isEmpty()) {
            // The batch path could not send a single packet: the clicked face is hidden, every
            // position is on cooldown, or the world check rejected them. Falling through to the
            // serial path lets the engine re-plan the first position (its own support face, its
            // own rotation) or defer it explicitly instead of silently dropping the whole group
            // and walking to the opposite side of the target on the next tick.
            LayerEntry first = group.getFirst();
            return startPosition(first.pos, first.expected, false);
        }
        Set<BlockPos> sentSet = new HashSet<>(sent);
        String itemId = McStates.placementItemId(expected);
        int consumed = 0;
        for (LayerEntry entry : entries) {
            if (!sentSet.contains(entry.pos)) continue;
            Target current = new Target(entry.packed, entry.pos, entry.expected, false);
            current.requiresItem = itemId != null;
            current.method = PlacementMethod.AUTO;
            current.placed = true;
            current.placedAtTick = tickCounter;
            work.put(entry.packed, new Work(entry.packed, entry.pos, entry.expected, itemId));
            if (itemId != null) consumeCachedItem(itemId);
            enqueueVerification(current);
            actionsThisTick++;
            consumed++;
        }
        if (consumed > 0) {
            lastPlacementTick = tickCounter;
            statusDetail = "placed " + consumed + " block(s) in one batch";
            if (module.debug.get()) {
                SevenBuilderAddon.LOG.info("Batch placed {} block(s) at tick {} (quota left {}, pending {})",
                        consumed, tickCounter, PlacementManager.get().getRemainingQuota(), verifying.size());
            }
            return true;
        }
        return false;
    }

    /**
     * Counts a real local-walk failure for one layer entry. The first attempts only defer the
     * position, but once the same pocket has failed repeatedly the entry is parked as failed so the
     * layer can finish and the next layers can make the area reachable. Failed positions stay in the
     * progress store and are reopened by `.autob retryfailed` or the final correction passes.
     */
    /**
     * True when a batch may use the group's single placement plan for this position. Pillar blocks
     * derive their axis from the clicked face, so the batch's first plan side must have a real
     * support block; otherwise the position goes through the serial path, which picks the opposite
     * vertical face or places a temporary support.
     */
    private boolean batchPlacementSupported(LayerEntry entry) {
        if (entry == null || entry.expected == null) return false;
        if (!module.stateAwarePlacement.get()) return true;
        if (!entry.expected.contains(Properties.AXIS)) return true;
        Direction side = StatePlacementAdvisor.planFor(entry.expected, 0).side();
        return side == null || placementFaceSupported(entry.pos, side);
    }

    /**
     * A placement packet has to be aimed at a real face of a real block. The vanilla server rejects
     * an "airplace" against empty space, so a cell whose six neighbours are all air, replaceable or
     * fluid cannot be built yet: it has to wait for the surrounding structure. Unloaded neighbours
     * are treated as possible support; a cold chunk must never turn a valid position into a
     * deferred one.
     */
    private boolean placementCellSupported(BlockPos pos) {
        if (mc.world == null || pos == null) return true;
        for (Direction side : Direction.values()) {
            BlockPos neighbour = pos.offset(side);
            if (!mc.world.getChunkManager().isChunkLoaded(
                    neighbour.getX() >> 4, neighbour.getZ() >> 4)) {
                return true;
            }
            BlockState state = mc.world.getBlockState(neighbour);
            if (state.isAir()) continue;
            if (state.getBlock() instanceof FluidBlock) continue;
            if (state.isReplaceable()) continue;
            return true;
        }
        return false;
    }

    /** True while the cell still has to receive a block (air, replaceable or a fluid). */
    private boolean placementCellEmpty(BlockState actual) {
        return actual.isAir() || actual.isReplaceable()
                || actual.getBlock() instanceof FluidBlock;
    }

    /**
     * Floating vertical pillars use the temporary-support scaffold, so the generic "needs a solid
     * neighbour" rule must not defer them. Horizontal pillars still need a real face.
     */
    private boolean usesTemporarySupport(BlockState expected) {
        return expected != null && expected.contains(Properties.AXIS)
                && expected.get(Properties.AXIS) == Direction.Axis.Y;
    }

    /**
     * Defers a position whose cell has no solid neighbour to click. Unlike {@link #markUnavailable}
     * this must not trigger a restock trip: the material is not the problem, the missing surrounding
     * structure is. The position stays pending and is rechecked after the normal backoff.
     */
    private void deferUnsupported(long packed, BlockPos pos, String reason) {
        int checks = unavailableChecks.merge(packed, 1, Integer::sum);
        long backoffTicks = Math.max(5, module.unavailableRecheckSeconds.get()) * 20L;
        long due = tickCounter + Math.min(backoffTicks * Math.max(1, checks), 20L * 60L);
        unavailableDue.put(packed, due);
        LayerEntry entry = layerWorkByPacked.get(packed);
        if (entry != null) entry.moveFailedAt = tickCounter + 100;
        if (checks == 1 || (checks % 10 == 0 && module.debug.get())) {
            message("No placeable neighbour at " + pass(pos) + " (" + reason + ", check "
                    + checks + ")");
        }
    }

    /** A face can be clicked only when the neighbouring cell holds a real, non-replaceable block. */
    private boolean placementFaceSupported(BlockPos pos, Direction side) {
        if (mc.world == null || pos == null || side == null) return false;
        BlockState support = mc.world.getBlockState(pos.offset(side.getOpposite()));
        return !support.isAir() && !support.isReplaceable();
    }

    /** First advisor face (in preference order) that has a real support block. */
    private Direction firstSupportedPillarSide(BlockPos pos, BlockState state) {
        for (Direction side : StatePlacementAdvisor.candidateSides(state)) {
            if (placementFaceSupported(pos, side)) return side;
        }
        return null;
    }

    /**
     * Exponential movement backoff for one position. The first retry is 10 s away, then 20, 40,
     * 80 and finally 160 s. This keeps a genuinely unreachable room from costing a full
     * walk/timeout cycle every time the scheduler scans the layer, while still letting the
     * position retry once the structure around it changes. The 90-second layer stagnation guard
     * still parks entries that never make progress, and final verification reopens them.
     */
    private long nextWalkDefer(LayerEntry entry) {
        if (entry == null) return tickCounter + 200;
        entry.walkDefers = Math.min(entry.walkDefers + 1, 6);
        long delay = 200L << Math.min(entry.walkDefers - 1, 5);
        return tickCounter + Math.min(6400L, delay);
    }

    private void deferOrFailWalk(LayerEntry entry, String reason) {
        if (entry == null) return;
        // A walk failure while the player is not on the working level says nothing about the
        // block: it is a movement/return problem. Recording it used to mark hundreds of positions
        // failed in one scan after a surface landing above the open-roofed house.
        if (isFarFromBuildSite()) {
            entry.moveFailedAt = tickCounter + 100;
            statusDetail = "player is away from the working level; deferring " + pass(entry.pos);
            return;
        }
        // "No pocket" is never evidence that the block is wrong: it means the room, floor or door
        // in front of it is not walkable yet. Counting those as three-strikes failures parked 134
        // positions at Y=-53 and then 400 more at Y=-52 in about a minute while the player stood on
        // the grass outside a closed door. Keep them pending and let the door/level walks above
        // open the route; the final world verification will still catch a genuinely wrong block.
        if (reason.startsWith("no reachable pocket") || reason.startsWith("no walkable pocket")) {
            entry.moveFailedAt = nextWalkDefer(entry);
            statusDetail = "unreachable for now: " + pass(entry.pos);
            return;
        }
        entry.walkFailures++;
        if (entry.walkFailures >= 3) {
            entry.failed = true;
            progress.markFailed(entry.packed);
            failedThisSession++;
            reportOnce(entry.packed, "Failed " + pass(entry.pos) + ": " + reason
                    + " (" + entry.walkFailures + " walk attempts)");
            saveProgress(false);
        } else {
            entry.moveFailedAt = nextWalkDefer(entry);
            message("Local walk failed: " + reason + " (retrying later)");
        }
    }

    /**
     * A stalled local walk is evidence about the chosen pocket and the path, not about the block.
     * The pocket has just been blacklisted, so keep the position pending (the scheduler will pick
     * another approach) and never let it consume the three-strike walk-failure budget. Those
     * strikes used to park hundreds of floor tiles whose real problem was a phantom goal one cell
     * above a decorative trapdoor.
     */
    private void deferWalkStall(LayerEntry entry, String reason) {
        if (entry == null) return;
        entry.moveFailedAt = nextWalkDefer(entry);
        if (SevenBuilderAddon.LOG.isInfoEnabled()) {
            SevenBuilderAddon.LOG.info("[move] stalled pocket blacklisted; deferring {}: {}",
                    pass(entry.pos), reason);
        }
        statusDetail = "walk stalled; deferring " + pass(entry.pos);
    }

    private void beginLayerMove(LayerEntry entry) {
        if (entry == null || entry.pos == null) return;
        // Safety net: a layer walk is always a short walk around the house. If the player is still
        // at a distant storage platform, the return-to-site flight owns movement; defer instead of
        // starting a 500-block Baritone walk that will be failed by the local timeout.
        if (isFarFromBuildSite()) {
            entry.moveFailedAt = tickCounter + 40;
            siteTravelFailed = false;
            statusDetail = "waiting to return to the build site";
            return;
        }
        // Never walk to a block that is already inside placement reach. Such an entry is normally
        // waiting for its placement cooldown; walking would only trigger ALREADY_THERE and restart
        // the attempt every tick.
        if (McInteract.withinReach(entry.pos, 4.4) && !playerOccupies(entry.pos)) {
            entry.moveFailedAt = tickCounter + 20;
            return;
        }
        BlockPos playerPos = mc.player == null ? null : mc.player.getBlockPos();
        // A working-level walk owns Baritone until it finishes. Starting a local walk now would
        // overwrite its goal with a pocket goal, and the level walk would then "arrive" at the wrong
        // place or time out. Blocks that are already within reach are still placed by the normal
        // placement scheduler while the walk runs.
        if (levelTravel != null) {
            entry.moveFailedAt = tickCounter + 20;
            statusDetail = "walking to the working level";
            return;
        }
        // Try a local pocket first, even when the target is several blocks above. A wall sign at
        // y=-52 is only 4.0-4.4 blocks from a grass tile at y=-57 and can be placed from below;
        // forcing a working-level walk in that case sent Baritone to a half-block roof shelf it
        // could not reach and stalled the entire layer. The expanded vertical pocket search in
        // TravelService now covers this case. Only when no such pocket exists do we move floors.
        boolean mustClear = playerOccupies(entry.pos);
        // A state-planned block (wall sign, ladder, wall torch, top-half stair, ...) only derives
        // its expected state when the correct face is clicked. Pick a pocket from which that face
        // is actually visible; otherwise the builder walks behind the support wall and the server
        // places the default/standing variant instead.
        Direction clickSide = null;
        if (module.stateAwarePlacement.get() && entry.expected != null) {
            StatePlacementAdvisor.Plan sidePlan = PlacementService.planForWorld(
                    entry.pos, entry.expected, 0);
            if (sidePlan != null && sidePlan.side() != null
                    && sidePlan.side().getAxis().isHorizontal()
                    && PlacementService.planSupported(entry.pos, sidePlan)) {
                clickSide = sidePlan.side();
            }
        }
        // Baritone's GoalNear is evaluated on integer block positions: a pocket one block away
        // (often the cell right next to the player) already counts as reached, so start() returns
        // ALREADY_THERE and no step is ever taken even though the target is still outside placement
        // reach. Always prefer a genuinely different pocket at least two blocks away; only fall
        // back to an adjacent pocket when no other reachable cell exists at all.
        // Default-state blocks can be placed from any supported face, so walk to the densest
        // pending pocket near this trigger instead of the single nearest valid cell. The trigger
        // itself must be covered, otherwise the walk would not make this entry placeable.
        BlockPos standable = null;
        // Use the cluster walk for stateful blocks too. The old code restricted clustering to
        // default-state blocks, so every stair, fence, log and lantern got its own dedicated walk
        // that brought exactly one block into reach. A wall/ceiling click side is enforced for the
        // triggering entry inside clusterPocket, and the position scheduler re-plans every other
        // target from the player's real position.
        if (!pendingMoveTargets.isEmpty()) {
            BlockPos cluster = TravelService.clusterPocket(entry.pos, pendingMoveTargets,
                    8, playerPos, 2.0, clickSide);
            if (cluster != null && TravelService.isWalkReachable(cluster)) standable = cluster;
        }
        if (standable == null) standable = TravelService.standableWithinReach(entry.pos, 2, playerPos, 2.0, clickSide);
        if (standable == null) standable = TravelService.standableWithinReach(entry.pos, 3, playerPos, 2.0, clickSide);
        if (standable == null) standable = TravelService.standableWithinReach(entry.pos, 4, playerPos, 2.0, clickSide);
        if (standable == null) standable = TravelService.standableWithinReach(entry.pos, 3, null, 0.0, clickSide);
        if (standable == null) standable = TravelService.standableWithinReach(entry.pos, 4, null, 0.0, clickSide);
        if (standable == null) {
            // Interior rooms are sealed by ordinary closed doors. Open the door closest to this
            // target that is already within reach, drop the flood-fill cache and retry on a later
            // tick; the freshly connected room usually contains a pocket for this block. The
            // interaction is real and the schematic correction pass can close the door again.
            if (McInteract.openDoorToward(entry.pos, 4, 4.2)
                    || McInteract.openNearestClosedDoor(3, 4.2)) {
                TravelService.invalidateReachCache();
                // Give the newly opened room a chance before walking to another door: the next
                // no-pocket attempt should try the working-level walk first.
                doorTravelRetryAt = Math.max(doorTravelRetryAt, tickCounter + 300);
                entry.moveFailedAt = tickCounter + 6;
                statusDetail = "opened a door toward " + pass(entry.pos);
                return;
            }
            // The sealing door is usually not within arm's length. Walk to the nearest closed
            // wooden door and open it for real, then let the flood fill spread through the newly
            // connected rooms. Without this the builder sat outside the east wall while every
            // target inside the house reported "no reachable pocket".
            if (startDoorWalk(playerPos)) {
                entry.moveFailedAt = tickCounter + 80;
                statusDetail = "walking to a closed door to unseal the build area";
                return;
            }
            // The target is on another floor and the player cannot walk there through the current
            // opening. Move to a standable cell on the layer being built; Baritone handles the
            // interior staircase. This is a movement problem, not a bad block, so never record it
            // as a placement failure.
            if (playerPos != null && Math.abs(playerPos.getY() - entry.pos.getY()) > 2
                    && startLevelWalk(entry.pos)) {
                levelWalkEntry = entry;
                entry.moveFailedAt = tickCounter + 80;
                statusDetail = "walking to the working level for " + pass(entry.pos);
                return;
            }
            // There is no genuinely reachable pocket from which this block can be placed. Walking
            // to a mere "nearby" cell (the old fallback) produced a 10-second Baritone stall at a
            // floor hole and then a failed position. Defer instead; the layer scheduler will pick
            // another pending block and this one may become reachable as the structure fills in.
            deferOrFailWalk(entry, "no reachable pocket near " + pass(entry.pos));
            statusDetail = "no reachable pocket near " + pass(entry.pos);
            return;
        }
        if (!TravelService.isWalkReachable(standable)) {
            // Baritone's pathfinder treats an enclosed pocket as "maybe breakable" and can spend
            // the whole travel timeout searching millions of nodes. Defer this position instead;
            // once the layer around it is more complete it may become walkable, or another pending
            // block is closer and reachable right now.
            deferOrFailWalk(entry, "no walkable pocket near " + pass(entry.pos));
            statusDetail = "no walkable pocket near " + pass(entry.pos);
            return;
        }
        if (SevenBuilderAddon.LOG.isInfoEnabled()) {
            SevenBuilderAddon.LOG.info("[move] begin entry={} expected={} standable={} player={} block={} mustClear={}",
                    pass(entry.pos), shortBlock(entry.expected), pass(standable),
                    mc.player == null ? "null" : mc.player.getPos(),
                    playerPos == null ? "null" : playerPos.toShortString(), mustClear);
        }
        TravelService walk = new TravelService();
        // A cluster pocket can be a dozen blocks away. The old fixed 200-tick timeout expired
        // while the player was still sprinting to the pocket, failing a perfectly valid walk.
        // Scale with distance, but keep a hard cap so a genuinely blocked route still gives up.
        double walkDistance = playerPos == null ? 0.0
                : Math.sqrt(playerPos.getSquaredDistance(standable));
        int walkTimeout = Math.max(module.targetTravelTimeoutTicks.get(),
                Math.min(600, 160 + (int) Math.round(walkDistance * 12.0)));
        TravelService.StartResult result = walk.start(standable, TravelMode.WALK, 1.0,
                walkTimeout, module.targetTravelRetries.get(),
                module.acceptBaritoneElytraTerms.get(), module.elytraMinDistance.get(),
                module.travelStallGraceTicks.get());
        if (result == TravelService.StartResult.STARTED) {
            if (layerTravel != null) layerTravel.cancel();
            layerTravel = walk;
            layerMoving = true;
            layerMoveEntry = entry;
            layerMovePocket = standable;
            layerMoveError = "";
            statusDetail = "walking to " + pass(entry.pos);
            return;
        }
        if (result == TravelService.StartResult.ALREADY_THERE) {
            // The chosen pocket is effectively the player's current position, yet the target block
            // is still out of reach (otherwise the guard above would have caught it). Blacklist the
            // pocket briefly so the selector is forced to propose a genuinely different cell, and
            // count this as a walk failure so the entry is parked after a few attempts and retried
            // by the final correction pass.
            TravelService.blockPocket(standable, 200);
            deferOrFailWalk(entry, "Baritone reported the only pocket at " + pass(standable)
                    + " already reached, but " + pass(entry.pos) + " is out of reach");
            if (SevenBuilderAddon.LOG.isInfoEnabled()) {
                SevenBuilderAddon.LOG.info("[move] already-there entry={} standable={} player={}",
                        pass(entry.pos), pass(standable),
                        mc.player == null ? "null" : mc.player.getPos());
            }
            return;
        }
        layerMoveError = walk.error();
        deferOrFailWalk(entry, "local walk to " + pass(entry.pos) + " could not start: " + layerMoveError);
    }

    private void tickLayerMove() {
        if (layerTravel == null) {
            layerMoving = false;
            layerMoveEntry = null;
            layerMovePocket = null;
            return;
        }
        // The layer walk exists to bring a whole cluster of pending blocks into reach, and the
        // placement scheduler keeps placing every in-reach block while it runs (see tick()).
        // Stopping the walk the moment the single entry that triggered it entered reach restarted
        // a fresh two- or three-block Baritone path every couple of seconds: most of the build
        // time was spent inside the pathfinder, at roughly one placement per second of walking.
        // Let the walk finish at its chosen pocket instead. The only early exits left are the
        // cases where the walk has genuinely become pointless.
        if (layerMoveEntry != null && (layerMoveEntry.completed
                || layerMoveEntry.ignored || layerMoveEntry.failed)) {
            BlockPos reached = layerMoveEntry.pos;
            layerTravel.cancel();
            layerTravel = null;
            layerMoving = false;
            layerMoveEntry = null;
            layerMovePocket = null;
            layerMoveStalls = 0;
            statusDetail = "walk target " + pass(reached) + " is already handled; stopping the walk";
            return;
        }
        TravelService.Status status = layerTravel.tick();
        switch (status.result()) {
            case ARRIVED -> {
                // Park the entry that requested the walk so it cannot immediately start a walk
                // back to the opposite side of the same target (the wall-sign ping-pong: the
                // planner alternates between the two pockets on either side of a support block
                // and the player spends the whole session walking). In-reach placements still
                // happen from the arrival pocket; a genuinely unreachable block is retried after
                // five seconds or by the final correction pass.
                if (layerMoveEntry != null) {
                    layerMoveEntry.walkFailures = 0;
                    layerMoveEntry.moveFailedAt = Math.max(layerMoveEntry.moveFailedAt,
                            nextWalkDefer(layerMoveEntry));
                }
                layerTravel.cancel();
                layerTravel = null;
                layerMoving = false;
                layerMoveEntry = null;
                layerMovePocket = null;
                layerMoveStalls = 0;
                statusDetail = "arrived at build pocket";
            }
            case FAILED, IDLE -> {
                String message = status.message();
                layerTravel.cancel();
                layerTravel = null;
                layerMoving = false;
                LayerEntry failedWalk = layerMoveEntry;
                BlockPos stalledPocket = layerMovePocket;
                layerMoveEntry = null;
                layerMovePocket = null;
                // Do not offer the same goal to Baritone again: its pathfinder already explored
                // hundreds of thousands of nodes there. The flood fill and Baritone disagree about
                // some pockets, so blacklist this one for a minute and select a different cell.
                if (stalledPocket != null) TravelService.blockPocket(stalledPocket, 1200);
                layerMoveStalls++;
                if (failedWalk != null) {
                    // After several consecutive stalls the bot is probably boxed in on a half-built
                    // floor. Reposition to the working level instead of hammering nearby pockets;
                    // this needs a fresh Baritone path that starts from open floor.
                    if (layerMoveStalls >= 3 && startLevelWalkForced(failedWalk.pos)) {
                        layerMoveStalls = 0;
                        failedWalk.moveFailedAt = tickCounter + 100;
                        message("Several local walks stalled near " + pass(failedWalk.pos)
                                + "; moving to the working level for a fresh route.");
                        statusDetail = "local walks stalled; repositioning on the working level";
                    } else {
                        deferWalkStall(failedWalk, "local walk failed: " + message);
                    }
                }
                layerMoveError = message;
            }
            default -> {
                statusDetail = "walking to build pocket (" + Math.round(status.distance()) + " blocks)";
            }
        }
    }

    /**
     * Real movement errands used by the layer scheduler: walking to a closed door so the flood
     * fill can spread into the next room, and walking to the floor currently being built. Both
     * return true while they own movement.
     */
    private boolean tickLayerTravels() {
        if (doorTravel != null) {
            tickDoorTravel();
            return true;
        }
        if (levelTravel != null) {
            tickLevelTravel();
            return true;
        }
        return false;
    }

    private void tickDoorTravel() {
        TravelService.Status status = doorTravel.tick();
        switch (status.result()) {
            case ARRIVED -> {
                BlockPos door = doorTravelDoor;
                doorTravel.cancel();
                doorTravel = null;
                doorTravelDoor = null;
                boolean opened = door != null && McInteract.toggleOpen(door);
                if (!opened) opened = McInteract.openNearestClosedDoor(3, 4.2);
                TravelService.invalidateReachCache();
                // Pause door touring after a successful open. The working-level walk runs next and
                // gets a real chance to use the room that just became reachable.
                doorTravelRetryAt = tickCounter + (opened ? 300 : 40);
                message(opened
                        ? "Opened a closed door so the build floor is reachable."
                        : "Reached a closed door but could not open it; another route will be tried.");
                statusDetail = opened ? "opened a door toward the build interior"
                        : "could not open the door at " + (door == null ? "?" : pass(door));
            }
            case FAILED -> {
                String error = doorTravel.error();
                doorTravel.cancel();
                doorTravel = null;
                doorTravelDoor = null;
                doorTravelRetryAt = tickCounter + 200;
                message("Could not walk to a closed door"
                        + (error == null || error.isBlank() ? "" : ": " + error)
                        + " (retrying in 10s).");
                statusDetail = "door walk failed (retrying later)";
            }
            default -> statusDetail = "walking to a closed door ("
                    + Math.round(status.distance()) + " blocks)";
        }
    }

    /**
     * Walks to a closed wooden door near the player and opens it. The door itself is the goal,
     * so this works even when the current target is behind that door and has no reachable pocket.
     */
    private boolean startDoorWalk(BlockPos around) {
        if (mc.player == null || mc.world == null || around == null) return false;
        if (doorTravel != null || tickCounter < doorTravelRetryAt) return false;
        BlockPos player = mc.player.getBlockPos();
        for (BlockPos door : McInteract.closedDoorsNear(player, 14)) {
            if (door.getSquaredDistance(player) > 18.0 * 18.0) continue;
            // Do not tour every decorative door in the house. Only consider doors that are close
            // to the block we are trying to reach or to the player's own room.
            if (door.getSquaredDistance(around) > 20.0 * 20.0
                    && door.getSquaredDistance(player) > 8.0 * 8.0) continue;
            BlockPos pocket = TravelService.standableWithinReach(door, 2, player, 2.0);
            if (pocket == null) pocket = TravelService.standableWithinReach(door, 3, player, 2.0);
            if (pocket == null) pocket = TravelService.standableWithinReach(door, 3, null, 0.0);
            if (pocket == null) continue;
            TravelService walk = new TravelService();
            TravelService.StartResult result = walk.start(pocket, TravelMode.WALK, 1.0,
                    Math.max(200, Math.min(600, module.targetTravelTimeoutTicks.get())), 1,
                    module.acceptBaritoneElytraTerms.get(), module.elytraMinDistance.get(),
                    module.travelStallGraceTicks.get());
            if (result == TravelService.StartResult.STARTED) {
                doorTravel = walk;
                doorTravelDoor = door;
                message("Walking to a closed door at " + pass(door)
                        + " to open the room for the builder.");
                statusDetail = "walking to a closed door at " + pass(door);
                return true;
            }
            if (result == TravelService.StartResult.ALREADY_THERE && McInteract.toggleOpen(door)) {
                TravelService.invalidateReachCache();
                doorTravelRetryAt = tickCounter + 300;
                statusDetail = "opened the door at " + pass(door);
                return true;
            }
        }
        doorTravelRetryAt = tickCounter + 60;
        return false;
    }

    private void tickLevelTravel() {
        TravelService.Status status = levelTravel.tick();
        switch (status.result()) {
            case ARRIVED -> {
                BlockPos target = levelTravelTarget;
                boolean recovery = levelRecoveryWalk;
                levelRecoveryWalk = false;
                levelTravel.cancel();
                levelTravel = null;
                levelTravelTarget = null;
                boolean atLevel = mc.player != null && target != null
                        && Math.abs(mc.player.getBlockY() - target.getY()) <= 1;
                LayerEntry requested = levelWalkEntry;
                levelWalkEntry = null;
                if (requested != null && !atLevel) {
                    // The walk ended on the wrong floor. Do not send the same position straight
                    // back into another 30-second level attempt.
                    requested.moveFailedAt = nextWalkDefer(requested);
                }
                if (atLevel && mc.player != null) {
                    // Remember the real arrival cell, not the requested goal. It is the top of the
                    // staircase the next layer will also need, and is a proven reachable route.
                    if (TravelService.isBaritoneGoalCell(mc.player.getBlockPos())) {
                        lastLevelPocket = mc.player.getBlockPos();
                    }
                }
                TravelService.invalidateReachCache();
                if (recovery) {
                    levelWalkFailures = 0;
                    levelRecoveryUntil = 0;
                    levelTravelRetryAt = tickCounter + 20;
                    message("Returned to the ground floor; retrying the working level from the main route.");
                    statusDetail = "recovered via the ground floor";
                    return;
                }
                levelTravelRetryAt = tickCounter + (atLevel ? 20 : 400);
                if (atLevel) levelWalkFailures = 0;
                message(atLevel
                        ? "Reached the working level (" + target.getY() + ")."
                        : "The working-level walk stopped at " + mc.player.getBlockPos().toShortString()
                        + " instead of " + (target == null ? "?" : pass(target)) + "; retrying later.");
                statusDetail = atLevel ? "reached the working level"
                        : "working-level walk ended at the wrong height";
            }
            case FAILED -> {
                String error = levelTravel.error();
                BlockPos failedTarget = levelTravelTarget;
                boolean recovery = levelRecoveryWalk;
                levelRecoveryWalk = false;
                levelTravel.cancel();
                levelTravel = null;
                levelTravelTarget = null;
                LayerEntry requested = levelWalkEntry;
                levelWalkEntry = null;
                if (requested != null) {
                    // This position chose a working-level goal Baritone could not reach. Back its
                    // own movement attempts off instead of letting it pick another impossible
                    // far-side goal a few seconds later.
                    requested.moveFailedAt = nextWalkDefer(requested);
                }
                // The pathfinder already explored this goal exhaustively. Do not immediately hand
                // it back; try the next candidate (last stair entry, flood-fill-reachable tile,
                // geometric tile) after the backoff.
                if (failedTarget != null) TravelService.blockPocket(failedTarget, 2400);
                if (recovery) {
                    levelWalkFailures = 0;
                    levelRecoveryUntil = tickCounter + 6000;
                    message("Could not return to the ground floor either; pausing working-level walks"
                            + " for 5 minutes so restocking and the next scan can find another route.");
                    statusDetail = "working-level recovery failed";
                    return;
                }
                levelWalkFailures++;
                message("Could not reach the working level"
                        + (error == null || error.isBlank() ? "" : ": " + error)
                        + (failedTarget == null ? "" : " (goal " + pass(failedTarget) + ")")
                        + " (retrying in 20s).");
                statusDetail = "working-level walk failed (retrying later)";
                // Being on the wrong floor is often caused by a sealed side room rather than a
                // missing route. After two failures, deliberately walk back to the ground floor
                // and let Baritone climb the main staircase again. This is a real walk; it is the
                // same route the restock landing uses, and avoids retrying an impossible goal for
                // half an hour.
                if (levelWalkFailures >= 2 && startLevelRecoveryWalk()) {
                    message("Working-level route looks sealed; walking down to the ground floor to recover.");
                    statusDetail = "walking down to the ground floor to recover";
                    return;
                }
                if (levelWalkFailures >= 4) {
                    levelWalkFailures = 0;
                    levelRecoveryUntil = tickCounter + 6000;
                    message("Working-level walks keep failing; pausing them for 5 minutes.");
                    statusDetail = "working-level walks paused after repeated failures";
                    return;
                }
                levelTravelRetryAt = tickCounter + 400;
            }
            default -> statusDetail = "walking to the working level ("
                    + Math.round(status.distance()) + " blocks)";
        }
    }

    /**
     * Moves the player onto the floor being built. Standing below a finished floor makes every
     * target on the next floor unreachable; the local flood fill only walks around the current
     * floor, so this explicitly asks Baritone for a standable cell at the target's Y.
     */
    private boolean startLevelWalk(BlockPos targetPos) {
        if (mc.player == null || mc.world == null || targetPos == null) return false;
        if (levelTravel != null || tickCounter < levelTravelRetryAt) return false;
        if (tickCounter < levelRecoveryUntil) return false;
        int level = targetPos.getY();
        BlockPos player = mc.player.getBlockPos();

        // Candidate order matters. The previous successful stair entry is the best predictor of a
        // route that really exists (the player physically walked it on the previous layer), then
        // any cell the current flood fill can already reach on that level, and only then a purely
        // geometric nearest cell. The old code tried only the geometric cell and repeatedly chose
        // a floating roof-trim slab on the opposite side of the house; Baritone explored millions
        // of nodes, never found a path, and the layer stalled for minutes.
        List<BlockPos> candidates = new ArrayList<>(8);
        // Reachable cells first. A geometric cell on the right Y is useless when the only route
        // to it crosses a wall or a sealed stairwell: Baritone spends the whole timeout failing
        // and the same candidate is retried. The strict flood fill now walks stair treads, so a
        // genuinely reachable cell exists as soon as the player is at the foot of a staircase.
        addLevelCandidate(candidates, TravelService.findReachableAtLevel(targetPos, level, 24));
        if (lastLevelPocket != null && Math.abs(lastLevelPocket.getY() - level) <= 3) {
            BlockPos remembered = TravelService.findStandableAtLevel(lastLevelPocket, level, 8);
            if (remembered != null && TravelService.isWalkReachable(remembered)) {
                addLevelCandidate(candidates, remembered);
            }
            BlockPos rememberedWide = TravelService.findStandableAtLevel(lastLevelPocket, level, 14);
            if (rememberedWide != null && TravelService.isWalkReachable(rememberedWide)) {
                addLevelCandidate(candidates, rememberedWide);
            }
        }
        if (progress != null && progress.hasAnchor) {
            BlockPos anchor = new BlockPos(progress.anchorX, level, progress.anchorZ);
            addLevelCandidate(candidates, TravelService.findReachableAtLevel(anchor, level, 32));
        }
        // Purely geometric fallbacks only make sense when the level is already underfoot (same
        // floor). Across floors they target cells the player cannot possibly walk to; leave the
        // position pending and let the next scan or restock return with a real route instead.
        if (Math.abs(player.getY() - level) <= 1) {
            addLevelCandidate(candidates, TravelService.findStandableAtLevel(targetPos, level, 8));
            addLevelCandidate(candidates, TravelService.findStandableAtLevel(targetPos, level, 14));
            if (progress != null && progress.hasAnchor) {
                BlockPos anchor = new BlockPos(progress.anchorX, level, progress.anchorZ);
                addLevelCandidate(candidates, TravelService.findStandableAtLevel(anchor, level, 14));
            }
        }
        // The floor of the layer being built may not exist yet: the staircase that reaches it is
        // part of that very layer. There are then no cells at the exact working level, and the old
        // code gave up and let the 90-second stagnation guard park the whole floor. Climb as high
        // as the completed stairs already allow instead. The next layer's blocks are one or two
        // above that landing, inside placement reach, and its first stair treads extend the route
        // upward. Only climb (never take an unrelated higher detour when descending).
        BlockPos highest = TravelService.findHighestReachableNear(targetPos, level, 24);
        if (highest == null) {
            // The target itself may be on the far side of the house from the only staircase that
            // currently reaches this floor. Climb the highest reachable cell near the player too;
            // the target's own pocket search runs again from that landing.
            highest = TravelService.findHighestReachableNear(player, level, 24);
        }
        if (highest != null && highest.getY() > player.getY()) {
            addLevelCandidate(candidates, highest);
        }

        BlockPos target = null;
        for (BlockPos candidate : candidates) {
            if (candidate == null) continue;
            if (candidate.getSquaredDistance(player) > 40.0 * 40.0) continue;
            target = candidate;
            break;
        }
        if (target == null) {
            levelTravelRetryAt = tickCounter + 120;
            return false;
        }
        TravelService walk = new TravelService();
        TravelService.StartResult result = walk.start(target, TravelMode.WALK, 1.5, 1200, 1,
                module.acceptBaritoneElytraTerms.get(), module.elytraMinDistance.get(),
                Math.max(80, module.travelStallGraceTicks.get()));
        if (result == TravelService.StartResult.STARTED) {
            levelTravel = walk;
            levelTravelTarget = target;
            message("Moving to the working level at " + pass(target)
                    + " (layer " + level + ").");
            statusDetail = "walking to the working level at " + pass(target);
            return true;
        }
        if (result == TravelService.StartResult.ALREADY_THERE) {
            TravelService.invalidateReachCache();
            levelTravelRetryAt = tickCounter + 100;
            return false;
        }
        levelTravelRetryAt = tickCounter + 200;
        return false;
    }

    private static void addLevelCandidate(List<BlockPos> candidates, BlockPos candidate) {
        if (candidate == null) return;
        if (!candidates.contains(candidate)) candidates.add(candidate);
    }

    /**
     * Forced variant used after repeated local-walk stalls. It ignores the normal retry cooldown
     * (but still rate-limits itself) so the bot leaves a pocket cluster that Baritone cannot path
     * through instead of retrying the same floor holes forever.
     */
    private boolean startLevelWalkForced(BlockPos targetPos) {
        if (mc.player == null || mc.world == null || targetPos == null) return false;
        if (isFarFromBuildSite()) return false;
        if (tickCounter - forcedLevelWalkAt < 600) return false;
        if (levelTravel != null) return false;
        levelTravelRetryAt = 0;
        if (!startLevelWalk(targetPos)) return false;
        forcedLevelWalkAt = tickCounter;
        return true;
    }

    /**
     * Deliberately walks back down to a full floor near the bottom of the build region, then lets
     * the normal working-level walk climb again. Used after repeated level-walk failures, when the
     * current floor is sealed off by a closed door, a slab lip or a missing stair tread and
     * Baritone has already exhausted every route from where the player is standing.
     *
     * <p>The recovery goal is Baritone-consistent (real air feet/head, full top surface) but is
     * deliberately not required to be in our strict flood fill: the whole point is to cross the
     * broken route and reach a floor we already know how to climb from.
     */
    private boolean startLevelRecoveryWalk() {
        if (mc.player == null || mc.world == null || region == null) return false;
        if (levelTravel != null || tickCounter < levelTravelRetryAt) return false;
        // Recovery is exactly for the case where the player is on the wrong floor, so the normal
        // vertical "far from the working level" test must not block it. Only refuse when the
        // player is genuinely away from the house (for example still at a storage platform).
        if (distanceToRegion(mc.player.getBlockPos()) > 24.0) return false;
        int groundY = region.minY() + 1;
        BlockPos around = progress != null && progress.hasAnchor
                ? new BlockPos(progress.anchorX, groundY, progress.anchorZ)
                : new BlockPos((region.minX() + region.maxX()) / 2, groundY,
                        (region.minZ() + region.maxZ()) / 2);
        BlockPos goal = TravelService.findRecoveryGoalAtLevel(around, groundY, 32);
        if (goal == null) goal = TravelService.findRecoveryGoalAtLevel(around, groundY, 48);
        if (goal == null) {
            levelTravelRetryAt = tickCounter + 200;
            return false;
        }
        TravelService walk = new TravelService();
        TravelService.StartResult result = walk.start(goal, TravelMode.WALK, 1.5, 3600, 1,
                module.acceptBaritoneElytraTerms.get(), module.elytraMinDistance.get(),
                Math.max(120, module.travelStallGraceTicks.get()));
        if (result != TravelService.StartResult.STARTED) {
            levelTravelRetryAt = tickCounter + 200;
            return false;
        }
        levelTravel = walk;
        levelTravelTarget = goal;
        levelRecoveryWalk = true;
        message("Walking down to the ground floor at " + pass(goal) + " to recover the route.");
        statusDetail = "walking down to the ground floor to recover";
        return true;
    }

    private void cancelLayerTravel() {
        if (layerTravel != null) {
            layerTravel.cancel();
            layerTravel = null;
        }
        if (doorTravel != null) {
            doorTravel.cancel();
            doorTravel = null;
            doorTravelDoor = null;
        }
        if (levelTravel != null) {
            levelTravel.cancel();
            levelTravel = null;
            levelTravelTarget = null;
            levelWalkEntry = null;
        }
        layerMoving = false;
        layerMoveEntry = null;
        layerMovePocket = null;
        layerMoveStalls = 0;
    }

    private PlacementScheduler.Limits placementLimits() {
        return new PlacementScheduler.Limits(module.actionsPerTick.get(),
                module.maxPendingVerifications.get(), module.placementDelayTicks.get(),
                module.retryDelayTicks.get(), module.verifyDelayTicks.get());
    }

    /** Returns false when the packet quota, work budget or verification window is saturated. */
    private boolean placementAllowed(PlacementScheduler.Limits limits) {
        PlacementScheduler.Decision decision = PlacementScheduler.canStart(actionsThisTick,
                verifying.size(), PlacementManager.get().getRemainingQuota(), tickCounter,
                lastPlacementTick, limits);
        if (decision.allowed()) return true;
        switch (decision.reason()) {
            case PACKET_QUOTA -> statusDetail = "waiting for the server packet quota";
            case VERIFICATION_WINDOW -> statusDetail = "waiting for "
                    + verifying.size() + " in-flight placement(s) to verify";
            case PLACEMENT_DELAY -> statusDetail = "pacing placements ("
                    + limits.placementDelayTicks() + " tick delay)";
            case ACTION_BUDGET -> {
                // Expected every tick; do not overwrite a useful status line.
            }
            default -> {
            }
        }
        return false;
    }

    private boolean waitingForMaterials() {
        if (unavailableDue.isEmpty()) return false;
        for (Long packed : unavailableDue.keySet()) {
            Work item = work.get(packed);
            if (item == null || item.itemId == null) continue;
            if (looseCount(item.itemId) <= 0) return true;
        }
        return false;
    }

    /** Cached loose-item counts; refreshed at most once every ten ticks and decremented on use. */
    private int looseCount(String itemId) {
        refreshLooseCacheIfNeeded();
        return looseCache.getOrDefault(itemId, 0);
    }

    private void refreshLooseCacheIfNeeded() {
        long now = tickCounter;
        if (looseCacheTick != Long.MIN_VALUE && now - looseCacheTick < 10) return;
        looseCache.clear();
        looseCache.putAll(InventoryService.looseCounts());
        looseCacheTick = now;
    }

    private void consumeCachedItem(String itemId) {
        if (itemId == null) return;
        refreshLooseCacheIfNeeded();
        Integer count = looseCache.get(itemId);
        if (count == null) return;
        if (count <= 1) looseCache.remove(itemId);
        else looseCache.put(itemId, count - 1);
    }

    private void invalidateLooseCache() {
        looseCacheTick = Long.MIN_VALUE;
    }

    private boolean advanceLayer() {
        while (layerIndex < layers.size()) {
            int coordinate = layers.get(layerIndex);
            BlockPos player = mc.player == null ? BlockPos.ORIGIN : mc.player.getBlockPos();
            positions = LayerPlanner.positions(region, module.layerAxis.get(), coordinate,
                    module.constructionOrder.get(), player.getX(), player.getY(), player.getZ());
            positionIndex = 0;
            progress.currentLayer = coordinate;
            statusDetail = "layer " + coordinate + " (" + (layerIndex + 1) + "/" + layers.size() + ")";
            buildLayerWork();
            if (layerWorkPendingCount() > 0) return true;
            if (layerDataIncomplete) {
                // Some positions in this layer could not be read from Litematica's schematic
                // world. Keep the layer and retry instead of skipping real pending blocks.
                layerDataRetryAt = tickCounter + 40;
                statusDetail = "waiting for Litematica schematic chunks ("
                        + layerDataUnavailable + " unreadable position(s))";
                return true;
            }
            // No eligible positions in this layer; release it and try the next one.
            layerWork.clear();
            layerWorkReady = false;
            layerIndex++;
        }
        if (layerIndex >= layers.size()) {
            if (!verifying.isEmpty()) {
                statusDetail = "waiting for " + verifying.size()
                        + " in-flight placement(s) before finishing";
                return false;
            }
            if (waitForRemainingMaterials()) return false;
            finalizeBuild();
            return false;
        }
        return false;
    }

    private void finishLayer() {
        if (!verifying.isEmpty()) {
            statusDetail = "verifying " + verifying.size() + " placement(s) before the next layer";
            return;
        }
        if (layerDataIncomplete) {
            // The readable part of this layer is done, but some expected states were unavailable.
            // Re-read the layer before declaring it complete; never skip unread positions.
            if (tickCounter < layerDataRetryAt) {
                statusDetail = "waiting for Litematica schematic chunks ("
                        + layerDataUnavailable + " unreadable position(s))";
                return;
            }
            buildLayerWork();
            if (layerWorkPendingCount() > 0) {
                statusDetail = "layer " + progress.currentLayer + " has newly readable work";
                return;
            }
            if (layerDataIncomplete) {
                layerDataRetryAt = tickCounter + 40;
                statusDetail = "waiting for Litematica schematic chunks ("
                        + layerDataUnavailable + " unreadable position(s))";
                return;
            }
        }
        positions = List.of();
        positionIndex = 0;
        layerWork.clear();
        layerWorkReady = false;
        layerMoving = false;
        layerMoveEntry = null;
        layerIndex++;
        layerStagnationPending = -1;
        layerStagnationSince = tickCounter;
        store.markDirty();
        saveProgress(false);
        if (layerIndex >= layers.size()) {
            if (waitForRemainingMaterials()) return;
            finalizeBuild();
            return;
        }
        progress.currentLayer = layers.get(layerIndex);
        statusDetail = "layer complete; preparing layer " + layers.get(layerIndex);
        // Load the upcoming layer before planning a restock. layerMaterialNeeds() must describe the
        // layer that is about to be built; with empty layer work it used to fall back to every
        // remaining house material and sent the player on long, repeated stash trips.
        if (!prepareNextLayer()) {
            if (waitForRemainingMaterials()) return;
            finalizeBuild();
            return;
        }
        triggerRecovery(true);
    }

    /**
     * Unblocks a layer whose remaining positions are all deferred by movement. A position that the
     * flood fill and Baritone both refuse for minutes will not become reachable by waiting; parking
     * it lets later layers fill the structure that can make it reachable, and the final world
     * verification reopens every missing block for correction. This only runs after a full 90 s
     * without a single layer position completing, with no walk in progress and no material
     * shortage that a restock could fix.
     */
    private void checkLayerStagnation() {
        if (state != State.BUILDING || layerWork.isEmpty() || progress == null) {
            layerStagnationPending = -1;
            return;
        }
        int pending = layerWorkPendingCount();
        if (pending == 0) {
            layerStagnationPending = 0;
            return;
        }
        if (pending != layerStagnationPending) {
            layerStagnationPending = pending;
            layerStagnationSince = tickCounter;
            return;
        }
        // The arrival at the build site deliberately holds local work for a short settle window.
        // The restock trip and the Elytra return can take minutes, and this method is not ticked
        // while the player is far away. Without resetting here, the stale 90-second timer from
        // before the trip fires on the first building tick after landing and parks positions that
        // the fresh haul just made buildable.
        if (tickCounter < buildResumeAtTick) {
            layerStagnationSince = tickCounter;
            return;
        }
        if (layerMoving || levelTravel != null || doorTravel != null || siteTravel != null) {
            layerStagnationSince = tickCounter;
            return;
        }
        if (!verifying.isEmpty()) {
            layerStagnationSince = tickCounter;
            return;
        }
        // Account for the *current layer only*. waitingForMaterials() scans every live Work
        // entry, including positions from floors that are not loaded yet, so during this run it
        // stayed true from the first missing later-layer block onwards and reset the timer every
        // tick. The 300 s hard timeout then needed five full minutes to free a single decorative
        // bush, and the old 90 s path never fired at all.
        int remaining = 0;
        int supportDeferred = 0;
        int materialDeferred = 0;
        for (LayerEntry entry : layerWork) {
            if (entry.completed || entry.ignored || entry.failed) continue;
            remaining++;
            BlockState actual = mc.world.getBlockState(entry.pos);
            boolean openOnly = McStates.isOpenOnlyMismatch(entry.expected, actual);
            if (!openOnly && !stateSupportReady(entry, actual)) supportDeferred++;
            if (!openOnly && (entry.itemId == null || looseCount(entry.itemId) <= 0)) {
                materialDeferred++;
            }
        }
        if (remaining == 0) return;
        // A layer that is only waiting for its own materials must stay pending; the restock
        // pipeline owns that state, not this guard.
        if (materialDeferred == remaining) {
            layerStagnationSince = tickCounter;
            return;
        }
        long idle = tickCounter - layerStagnationSince;
        boolean supportOnly = supportDeferred == remaining;
        // 90 s when every remaining cell needs support from a later layer. 45 s when only a
        // handful of decorations are left (garden bush behind glass, lantern under an unbuilt
        // ceiling): one stuck prop must not freeze an otherwise finished floor for five minutes.
        // Up to 32 cells gets 135 s; the earlier mass-parking disaster involved 160+ structural
        // cells and cannot reach that branch. Larger layers used to keep a five-minute window,
        // but a layer whose trim sits under the next floor can spend hours retrying impossible
        // jumps while placing one block every few minutes, which keeps resetting this timer.
        // Three minutes without a single placement is already far beyond a real walk, and the
        // next layer usually makes those trim cells reachable from above. The final world
        // verification reopens every parked position, so this only changes the build order.
        long idleNeeded = supportOnly ? 1800
                : (remaining <= 3 ? 900 : (remaining <= 32 ? 2700 : 3600));
        if (idle < idleNeeded) return;
        int parked = 0;
        int deferredRepairs = 0;
        for (LayerEntry entry : layerWork) {
            if (entry.completed || entry.ignored || entry.failed) continue;
            // Never turn a missing material into a failed position: it must stay pending until a
            // restock delivers it. Only movement/support-stuck cells are parked here.
            BlockState actual = mc.world.getBlockState(entry.pos);
            boolean openOnly = McStates.isOpenOnlyMismatch(entry.expected, actual);
            if (!openOnly && (entry.itemId == null || looseCount(entry.itemId) <= 0)) continue;
            if (entry.repair) {
                // This entry belongs to a lower layer that has already been released. Keep it
                // pending so the next layer (or the final verification) can retry it, but drop it
                // from this layer's work set so the current layer can advance. Marking it failed
                // globally used to abandon the floor holes that every layer above depended on.
                entry.failed = true;
                deferredRepairs++;
                continue;
            }
            // Derived halves are parked too: when their base cannot be reached for the whole idle
            // window the layer is otherwise blocked forever on a single door/bed half. The final
            // world verification reopens every parked position and `.autob retryfailed` retries it.
            // Parking every remaining non-material entry, not only the currently-backed-off
            // subset, avoids spending three or four idle windows on the same floor.
            entry.failed = true;
            progress.markFailed(entry.packed);
            failedThisSession++;
            parked++;
        }
        layerStagnationPending = -1;
        layerStagnationSince = tickCounter;
        if (parked > 0 || deferredRepairs > 0) {
            saveProgress(false);
            message((supportOnly
                    ? "Layer has only support-deferred positions"
                    : "Layer made no progress for " + Math.max(1, idle / 20) + "s")
                    + "; parked " + parked
                    + " deferred position(s) as failed"
                    + (deferredRepairs > 0
                        ? ", deferred " + deferredRepairs + " lower-layer repair(s)" : "")
                    + ". The final verification reopens them.");
        }
    }

    /**
     * Hard per-layer deadlock guard. The normal stagnation timer deliberately stands down while a
     * walk is in progress, but a layer can be trapped in a loop of working-level walks that all
     * time out and one occasional placement that resets the idle clock. Trimming stairs whose
     * pockets are under the next floor are the common case: the next layer makes them reachable
     * from above, so parking them here is the correct build order. This timer is independent of
     * walks and starts when the layer's work is loaded. Missing-material cells are never parked;
     * the restock pipeline owns them. The final world verification reopens every parked position.
     */
    private void checkLayerHardStall() {
        if (state != State.BUILDING || layerWork.isEmpty() || progress == null) return;
        if (tickCounter < buildResumeAtTick + 200) return;
        if (siteTravel != null || isFarFromBuildSite()) return;
        if (!verifying.isEmpty()) return;
        int pending = layerWorkPendingCount();
        if (pending == 0) return;
        long since = Math.max(lastPlacementTick, layerNoPlacementSince);
        if (tickCounter - since < 4800) return;
        int materialDeferred = 0;
        for (LayerEntry entry : layerWork) {
            if (entry.completed || entry.ignored || entry.failed) continue;
            BlockState actual = mc.world.getBlockState(entry.pos);
            boolean openOnly = McStates.isOpenOnlyMismatch(entry.expected, actual);
            if (!openOnly && (entry.itemId == null || looseCount(entry.itemId) <= 0)) {
                materialDeferred++;
            }
        }
        if (materialDeferred >= pending) return;
        // A stale level/recovery walk is part of the deadlock. Stop it before parking the cells it
        // was trying to reach; the next layer will start a fresh route from wherever the player is.
        if (layerTravel != null) {
            layerTravel.cancel();
            layerTravel = null;
        }
        layerMoving = false;
        layerMoveEntry = null;
        if (levelTravel != null) {
            levelTravel.cancel();
            levelTravel = null;
            levelTravelTarget = null;
            levelWalkEntry = null;
        }
        if (doorTravel != null) {
            doorTravel.cancel();
            doorTravel = null;
            doorTravelDoor = null;
        }
        int parked = 0;
        for (LayerEntry entry : layerWork) {
            if (entry.completed || entry.ignored || entry.failed) continue;
            BlockState actual = mc.world.getBlockState(entry.pos);
            boolean openOnly = McStates.isOpenOnlyMismatch(entry.expected, actual);
            if (!openOnly && (entry.itemId == null || looseCount(entry.itemId) <= 0)) continue;
            // Drop the cell from this layer only. Keep it in the persistent pending set: the
            // next layer's repair carry collects pending positions from the four layers below and
            // lets the builder place it from the floor above, which is exactly what makes trim
            // under a new floor reachable. Marking it failed here would hide it until the final
            // verification and force a full rewind instead of an opportunistic repair.
            entry.failed = true;
            parked++;
        }
        layerStagnationPending = -1;
        layerStagnationSince = tickCounter;
        if (parked > 0) {
            saveProgress(false);
            message("Layer made no placement for " + Math.max(1, (tickCounter - since) / 20)
                    + "s; deferred " + parked + " movement-blocked position(s) to the next"
                    + " layer's repair pass, which can reach them from above.");
            statusDetail = "deferred " + parked + " movement-blocked position(s)";
        }
    }

    /**
     * Loads the next layer that still has pending positions and caches its expected states. Called
     * by {@link #finishLayer()} before the layer-end restock so that request is scoped to the
     * upcoming layer instead of the whole remaining schematic.
     */
    private boolean prepareNextLayer() {
        while (layerIndex < layers.size()) {
            int coordinate = layers.get(layerIndex);
            BlockPos player = mc.player == null ? BlockPos.ORIGIN : mc.player.getBlockPos();
            positions = LayerPlanner.positions(region, module.layerAxis.get(), coordinate,
                    module.constructionOrder.get(), player.getX(), player.getY(), player.getZ());
            positionIndex = 0;
            progress.currentLayer = coordinate;
            statusDetail = "layer " + coordinate + " (" + (layerIndex + 1) + "/" + layers.size() + ")";
            buildLayerWork();
            if (layerWorkPendingCount() > 0) return true;
            if (layerDataIncomplete) {
                layerDataRetryAt = tickCounter + 40;
                statusDetail = "waiting for Litematica schematic chunks ("
                        + layerDataUnavailable + " unreadable position(s))";
                return true;
            }
            layerWork.clear();
            layerWorkReady = false;
            layerIndex++;
        }
        return false;
    }

    /**
     * Keeps a finished layer set alive while unavailable positions still have a bounded recheck
     * pending. Without this, a temporary material shortage at the last layer would end the job
     * before the player has a chance to restock. Rechecks eventually turn into failures, so this
     * cannot loop forever.
     */
    private boolean waitForRemainingMaterials() {
        if (progress.pending.isEmpty()) return false;
        boolean hasWork = false;
        for (Long packed : progress.pending) {
            Work item = work.get(packed);
            if (item != null && item.itemId != null) {
                hasWork = true;
                break;
            }
        }
        if (!hasWork) return false;
        if (unavailableDue.isEmpty()) reschedulePendingWork(false);
        if (tickCounter % 20 != 0) {
            statusDetail = "waiting for materials: " + progress.pending.size() + " positions pending";
            return true;
        }
        if (tryDueUnavailable()) return true;
        if (triggerRecovery(false)) return true;
        statusDetail = "waiting for materials: " + progress.pending.size()
                + " positions pending; rechecking every "
                + module.unavailableRecheckSeconds.get() + "s";
        return true;
    }

    private boolean startPosition(BlockPos pos, BlockState expectedHint, boolean extra) {
        // A local layer walk owns movement until it arrives. Starting a serial target now would
        // cancel that walk (see cancelLayerTravel below), which used to restart the same two-block
        // walk every tick and starve the whole layer. In-reach blocks are still placed in batches
        // while the walk runs.
        if (layerMoving || levelTravel != null || doorTravel != null) return false;
        long packed = PositionCodec.pack(pos.getX(), pos.getY(), pos.getZ());
        // A position that is already waiting for its placement to verify must never be started a
        // second time; that would double-count the item and send duplicate placement packets.
        if (verifying.containsKey(packed)) return false;
        BlockState expected = expectedHint;
        if (expected == null && !extra) expected = LitematicaBridge.expectedState(pos);
        BlockState actual = mc.world.getBlockState(pos);
        // An open-only door/trapdoor/fence-gate mismatch is repaired with a real right-click and
        // consumes no material. It must not be blocked by the missing-item gate below, and its Work
        // entry must not advertise a placement item that the restock planner would chase.
        boolean openOnlyMismatch = !extra && McStates.isOpenOnlyMismatch(expected, actual);
        if (extra && (actual.isAir() || actual.isReplaceable())) {
            progress.markCompleted(packed);
            return false;
        }
        MismatchDecision decision = extra
                ? classifyAir(actual, pos)
                : classify(expected, actual, packed);
        if (!extra) {
            if (decision.kind() == MismatchKind.NONE) {
                progress.markCompleted(packed);
                syncLayerEntry(packed, 1);
                decrementRequired(expected);
                return false;
            }
            if (decision.isIgnored() || decision.action() == MismatchAction.REPORT) {
                progress.markIgnored(packed);
                syncLayerEntry(packed, 2);
                if (decision.action() == MismatchAction.REPORT) {
                    reportOnce(packed, "Reported " + pass(pos) + ": " + decision.reason());
                }
                decrementRequired(expected);
                return false;
            }
        } else if (!decision.needsRemoval()) {
            progress.markIgnored(packed);
            if (decision.action() == MismatchAction.REPORT) {
                reportOnce(packed, "Reported extra block at " + pass(pos) + ": " + decision.reason());
            }
            return false;
        }

        if (decision.needsBreak() && isForbiddenBreak(actual, pos)) {
            progress.markIgnored(packed);
            syncLayerEntry(packed, 2);
            reportOnce(packed, "Protected block left in place at " + pass(pos));
            decrementRequired(expected);
            return false;
        }

        // Never place into the player's own body; the server rejects it. The layer scheduler treats
        // this position as unreachable and walks to a pocket from which it can be placed.
        if (decision.needsPlace() && playerOccupies(pos)) {
            statusDetail = "waiting to step out of " + pass(pos);
            return false;
        }

        if (!extra) {
            // A position that was completed earlier and is being reopened (usually a door or bed
            // broken for a state correction) is no longer part of requiredRemaining. Restore its
            // material requirement so a restock actually fetches the item instead of waiting
            // forever on "no loose ...".
            accountRequired(packed, expected);
            String requiredItem = openOnlyMismatch ? null : McStates.placementItemId(expected);
            // Any deferred position must wait out its backoff: missing material, a missing
            // structural support (hanging lantern ceiling, wall sign wall), or no solid neighbour.
            // This used to be limited to missing items, so a supported-only deferral with the item
            // in the inventory was restarted every tick and deferred again, burning a full walk
            // cycle and flooding the log. open-only toggles are always actionable.
            if (!openOnlyMismatch
                    && unavailableDue.getOrDefault(packed, 0L) > tickCounter) {
                return false;
            }
            if (requiredItem != null && looseCount(requiredItem) <= 0
                    && unavailableDue.getOrDefault(packed, 0L) > tickCounter) {
                return false;
            }
        }

        Target next = new Target(packed, pos.toImmutable(), expected, extra);
        if (!extra && expected != null
                && "minecraft:farmland".equals(McStates.blockId(expected.getBlock()))) {
            SevenBuilderAddon.LOG.info("[farmland] start {} actual {} kind {} action {} needsBreak {} needsPlace {}",
                    pass(pos), shortBlock(actual), decision.kind(), decision.action(),
                    decision.needsBreak(), decision.needsPlace());
        }
        String placementItem = extra || openOnlyMismatch ? null : McStates.placementItemId(expected);
        next.requiresItem = !extra && placementItem != null;
        next.method = extra ? PlacementMethod.AUTO : resolvePlacementMethod(expected);
        cancelLayerTravel();
        target = next;
        work.put(packed, new Work(packed, next.pos, expected, placementItem));
        actionsThisTick++;

        // A block that is already there but needs a real follow-up interaction (more candles,
        // lighting, waterlogging, a lectern book or brewing bottles) must not be broken and
        // re-placed: that only reproduces the same incomplete state.
        if (!extra) {
            StatePlacementAdvisor.FollowUp follow = StatePlacementAdvisor.neededFollowUp(expected, actual);
            if (follow != StatePlacementAdvisor.FollowUp.NONE) {
                next.followUp = follow;
                beginFollowUp(next);
                return target != null;
            }
        }

        // A door/trapdoor/fence gate whose only difference is `open` must be toggled, not broken.
        if (!extra && McStates.isOpenOnlyMismatch(expected, actual)) {
            next.toggleOpenOnly = true;
            beginPlace(next);
            return target != null;
        }
        // A double slab is created by using the same slab item on the existing half.
        if (!extra && McStates.isSlabMerge(expected, actual)) {
            next.merging = true;
            beginPlace(next);
            return target != null;
        }

        boolean directlyReplaceable = actual.isReplaceable() || actual.getBlock() instanceof FluidBlock;
        if (decision.needsBreak() && !directlyReplaceable) {
            beginBreak(next);
        } else if (decision.needsPlace()) {
            beginPlace(next);
        } else {
            target = null;
        }
        return target != null;
    }

    /**
     * Rebuilds a derived half by breaking and placing its base block. Used when the base block is
     * already correct but the upper door half or bed head is missing/wrong; breaking the upper
     * directly cannot recreate it, while breaking the base removes both halves and placing the
     * base item recreates them with the saved state.
     */
    private boolean startForcedBaseRepair(LayerEntry entry, BlockState baseExpected) {
        if (entry == null || entry.basePos == null || entry.basePacked == Long.MIN_VALUE) return false;
        if (layerMoving || levelTravel != null || doorTravel != null) return false;
        long packed = entry.basePacked;
        if (verifying.containsKey(packed)) return false;
        String itemId = McStates.placementItemId(baseExpected);
        if (itemId == null) return false;
        accountRequired(packed, baseExpected);
        if (looseCount(itemId) <= 0) {
            // The base item is not part of the remaining count any more (the base was completed
            // earlier), so layerMaterialNeeds() adds it explicitly while this repair is pending.
            triggerRecovery(false);
            statusDetail = "need " + shortId(itemId) + " to rebuild the base of "
                    + pass(entry.pos);
            return false;
        }
        Target next = new Target(packed, entry.basePos, baseExpected, false);
        next.forceReplace = true;
        next.requiresItem = true;
        next.method = resolvePlacementMethod(baseExpected);
        cancelLayerTravel();
        target = next;
        work.put(packed, new Work(packed, next.pos, baseExpected, itemId));
        actionsThisTick++;
        SevenBuilderAddon.LOG.info("[derived] rebuilding base {} (expected {}) to recreate {} at {}",
                pass(next.pos), shortBlock(baseExpected), shortBlock(entry.expected),
                pass(entry.pos));
        beginBreak(next);
        return target != null;
    }

    private void beginBreak(Target current) {
        if (target == null) return;
        BlockState actual = mc.world.getBlockState(current.pos);
        if (!isForbiddenBreak(actual, current.pos)) {
            current.phase = Phase.BREAK;
            // State correction breaks are subject to vanilla reach just like placements. Sending
            // break packets from across the room leaves the world unchanged and loops forever.
            if (!ensureBreakReach(current)) return;
            current.breakDeadline = tickCounter + module.breakTimeoutTicks.get();
            current.breakAttempts = 1;
            breaker.request(current.pos);
            statusDetail = "breaking " + pass(current.pos);
            return;
        }
        progress.markIgnored(current.packed);
        syncLayerEntry(current.packed, 2);
        reportOnce(current.packed, "Protected block at " + pass(current.pos) + " was not broken");
        decrementRequired(current.expected);
        target = null;
    }

    private void beginPlace(Target current) {
        if (target == null) return;
        if (current.expected == null || current.expected.isAir()) {
            target = null;
            return;
        }
        current.phase = Phase.PLACE;
        current.verifyAt = 0;
        tickPlace(current);
    }

    private void beginFollowUp(Target current) {
        if (target == null) return;
        current.phase = Phase.FOLLOW_UP;
        current.nextAttemptAt = tickCounter;
        current.followUpScreenRequested = false;
        current.followUpSendFailures = 0;
        statusDetail = "finishing " + shortBlock(current.expected) + " at " + pass(current.pos);
        tickFollowUp(current);
    }

    /**
     * Completes a placed block through real interactions instead of breaking it: extra candles,
     * lighting, waterlogging, a lectern book or brewing-stand bottles. The state is re-read after
     * every use, so a laggy server never causes a duplicate application.
     */
    private void tickFollowUp(Target current) {
        if (mc.world == null || mc.player == null) return;
        BlockState actual = mc.world.getBlockState(current.pos);
        StatePlacementAdvisor.FollowUp needed =
                StatePlacementAdvisor.neededFollowUp(current.expected, actual);
        if (needed == StatePlacementAdvisor.FollowUp.NONE) {
            closeFollowUpScreen();
            current.followUp = StatePlacementAdvisor.FollowUp.NONE;
            MismatchDecision decision = classify(current.expected, actual, current.packed);
            if (decision.kind() == MismatchKind.NONE) {
                enqueueVerification(current);
            } else if (decision.needsBreak()) {
                current.phase = Phase.BREAK;
                beginBreak(current);
            } else {
                current.phase = Phase.PLACE;
                current.nextAttemptAt = tickCounter;
                tickPlace(current);
            }
            return;
        }
        if (tickCounter < current.nextAttemptAt) return;
        if (!McInteract.withinReach(current.pos, 4.4)) {
            closeFollowUpScreen();
            if (target == current) target = null;
            return;
        }
        if (current.followUpAttempts >= 20) {
            closeFollowUpScreen();
            markUnavailable(current, "could not finish " + shortBlock(current.expected)
                    + " after " + current.followUpAttempts + " interactions");
            return;
        }
        current.followUp = needed;
        switch (needed) {
            case CANDLE_COUNT -> {
                String itemId = McStates.placementItemId(current.expected);
                if (itemId == null || looseCount(itemId) <= 0) {
                    markUnavailable(current, "no loose " + shortId(itemId));
                    return;
                }
                if (!McInteract.useItemOnBlock(current.pos, McStates.item(itemId))) {
                    if (++current.followUpSendFailures >= 20) {
                        markUnavailable(current, "could not send a candle use at " + pass(current.pos));
                        return;
                    }
                    current.nextAttemptAt = tickCounter + retryDelay();
                    statusDetail = "waiting to add a candle at " + pass(current.pos);
                    return;
                }
                current.followUpSendFailures = 0;
                consumeCachedItem(itemId);
                current.followUpAttempts++;
                current.nextAttemptAt = tickCounter + Math.max(2, module.verifyDelayTicks.get());
                statusDetail = "adding candle at " + pass(current.pos);
            }
            case CANDLE_LIGHT -> {
                if (InventoryService.countItem(Items.FLINT_AND_STEEL) <= 0) {
                    markUnavailable(current, "no flint and steel");
                    return;
                }
                if (!McInteract.useItemOnBlock(current.pos, Items.FLINT_AND_STEEL)) {
                    if (++current.followUpSendFailures >= 20) {
                        markUnavailable(current, "could not send a flint-and-steel use at " + pass(current.pos));
                        return;
                    }
                    current.nextAttemptAt = tickCounter + retryDelay();
                    statusDetail = "waiting to light " + pass(current.pos);
                    return;
                }
                current.followUpSendFailures = 0;
                current.nextAttemptAt = tickCounter + Math.max(2, module.verifyDelayTicks.get());
                current.followUpAttempts++;
                statusDetail = "lighting candle at " + pass(current.pos);
            }
            case WATERLOG -> {
                if (InventoryService.countItem(Items.WATER_BUCKET) <= 0) {
                    markUnavailable(current, "no water bucket");
                    return;
                }
                if (!McInteract.useItemOnBlockSneaking(current.pos, Items.WATER_BUCKET)) {
                    if (++current.followUpSendFailures >= 20) {
                        markUnavailable(current, "could not send a water-bucket use at " + pass(current.pos));
                        return;
                    }
                    current.nextAttemptAt = tickCounter + retryDelay();
                    statusDetail = "waiting to waterlog " + pass(current.pos);
                    return;
                }
                current.followUpSendFailures = 0;
                consumeCachedItem("minecraft:water_bucket");
                current.nextAttemptAt = tickCounter + Math.max(2, module.verifyDelayTicks.get());
                current.followUpAttempts++;
                statusDetail = "waterlogging " + pass(current.pos);
            }
            case BOOK -> {
                if (InventoryService.countItem(Items.WRITABLE_BOOK) <= 0) {
                    markUnavailable(current, "no writable book");
                    return;
                }
                if (!McInteract.useItemOnBlock(current.pos, Items.WRITABLE_BOOK)) {
                    if (++current.followUpSendFailures >= 20) {
                        markUnavailable(current, "could not send a book use at " + pass(current.pos));
                        return;
                    }
                    current.nextAttemptAt = tickCounter + retryDelay();
                    statusDetail = "waiting to place a book at " + pass(current.pos);
                    return;
                }
                current.followUpSendFailures = 0;
                consumeCachedItem("minecraft:writable_book");
                current.nextAttemptAt = tickCounter + Math.max(2, module.verifyDelayTicks.get());
                current.followUpAttempts++;
                statusDetail = "placing a book at " + pass(current.pos);
            }
            case BOTTLES -> tickBottleFollowUp(current, actual);
            case BONE_MEAL -> {
                if (InventoryService.countItem(Items.BONE_MEAL) <= 0) {
                    // Do not fail the position: a later restock can still bring bone meal. The
                    // follow-up tool plan requests the missing stages on the next idle tick.
                    markUnavailable(current, "no bone meal");
                    return;
                }
                if (!McInteract.useItemOnBlock(current.pos, Items.BONE_MEAL)) {
                    if (++current.followUpSendFailures >= 20) {
                        markUnavailable(current,
                                "could not send a bone-meal use at " + pass(current.pos));
                        return;
                    }
                    current.nextAttemptAt = tickCounter + retryDelay();
                    statusDetail = "waiting to grow " + shortBlock(current.expected)
                            + " at " + pass(current.pos);
                    return;
                }
                current.followUpSendFailures = 0;
                consumeCachedItem("minecraft:bone_meal");
                current.nextAttemptAt = tickCounter + Math.max(2, module.verifyDelayTicks.get());
                current.followUpAttempts++;
                statusDetail = "growing " + shortBlock(current.expected) + " at " + pass(current.pos);
            }
            default -> {
            }
        }
    }

    /**
     * Brewing stands cannot receive bottles by right-clicking the block; the real player action is
     * to open the stand and move glass bottles into its three potion slots. This uses the same
     * container service as restocking and only owns screens it opened itself.
     */
    private void tickBottleFollowUp(Target current, BlockState actual) {
        int want = StatePlacementAdvisor.bottleMask(current.expected);
        int have = StatePlacementAdvisor.bottleMask(actual);
        if (have == want) {
            closeFollowUpScreen();
            enqueueVerification(current);
            return;
        }
        if (followUpContainer == null) followUpContainer = new ContainerService();

        if (followUpContainer.isOpening()) {
            ContainerService.OpenResult result = followUpContainer.tickOpen();
            switch (result) {
                case OPENING -> statusDetail = "opening brewing stand at " + pass(current.pos);
                case OPENED -> {
                    current.nextAttemptAt = tickCounter + 2;
                    statusDetail = "adding bottles at " + pass(current.pos);
                }
                case FAILED -> {
                    String error = followUpContainer.error();
                    closeFollowUpScreen();
                    markUnavailable(current, "could not open brewing stand"
                            + (error == null || error.isBlank() ? "" : ": " + error));
                }
                default -> {
                }
            }
            return;
        }

        if (followUpContainer.isOpen()) {
            if (tickCounter < current.nextAttemptAt) return;
            int glassSlot = InventoryService.findSlot(Items.GLASS_BOTTLE);
            if (glassSlot < 0) {
                closeFollowUpScreen();
                markUnavailable(current, "no glass bottles");
                return;
            }
            if (!followUpContainer.quickMoveInventory(glassSlot)) {
                current.nextAttemptAt = tickCounter + retryDelay();
                return;
            }
            current.nextAttemptAt = tickCounter + 4;
            current.followUpAttempts++;
            statusDetail = "adding bottles at " + pass(current.pos);
            return;
        }

        if (current.followUpScreenRequested) {
            // The screen closed without the state becoming right (for example a server-side
            // rejection). Wait for the state to settle, then reopen once.
            current.followUpScreenRequested = false;
            current.nextAttemptAt = tickCounter + 5;
            return;
        }
        if (!followUpContainer.beginOpen(current.pos, module.containerOpenTimeoutTicks.get())) {
            String error = followUpContainer.error();
            followUpContainer = null;
            markUnavailable(current, "could not open brewing stand"
                    + (error == null || error.isBlank() ? "" : ": " + error));
            return;
        }
        current.followUpScreenRequested = true;
        current.nextAttemptAt = tickCounter + 1;
        statusDetail = "opening brewing stand at " + pass(current.pos);
    }

    private void closeFollowUpScreen() {
        if (followUpContainer != null) {
            followUpContainer.close();
            followUpContainer = null;
        }
    }

    private void tickTarget() {
        if (target == null) return;
        switch (target.phase) {
            case BREAK -> tickBreak(target);
            case PLACE -> tickPlace(target);
            case VERIFY -> verifyInFlight(target);
            case TRAVEL -> tickTargetTravel(target);
            case FOLLOW_UP -> tickFollowUp(target);
            case SUPPORT -> tickSupportRemoval(target);
        }
    }

    private void tickBreak(Target current) {
        if (!McInteract.withinReach(current.pos, 4.4)) {
            breaker.stop(false);
            current.phase = Phase.BREAK;
            if (!ensureBreakReach(current)) return;
        }
        BlockState actual = mc.world.getBlockState(current.pos);
        if (current.extra) {
            if (actual.isAir() || actual.isReplaceable()) {
                completeTarget(current, false, "extra block removed");
                return;
            }
        } else if (current.expected != null) {
            MismatchDecision decision = classify(current.expected, actual, current.packed);
            if (decision.kind() == MismatchKind.NONE) {
                decrementRequired(current.expected);
                completeTarget(current, false, decision.reason());
                return;
            }
            if (decision.isIgnored() || decision.action() == MismatchAction.REPORT) {
                progress.markIgnored(current.packed);
                syncLayerEntry(current.packed, 2);
                decrementRequired(current.expected);
                work.remove(current.packed);
                unavailableChecks.remove(current.packed);
                unavailableDue.remove(current.packed);
                if (decision.action() == MismatchAction.REPORT) {
                    reportOnce(current.packed, "Reported " + pass(current.pos) + ": " + decision.reason());
                }
                statusDetail = "ignored " + pass(current.pos) + ": " + decision.reason();
                target = null;
                breaker.stop(false);
                saveProgress(false);
                return;
            }
        }
        if (isForbiddenBreak(actual, current.pos)) {
            progress.markIgnored(current.packed);
            syncLayerEntry(current.packed, 2);
            work.remove(current.packed);
            unavailableChecks.remove(current.packed);
            unavailableDue.remove(current.packed);
            reportOnce(current.packed, "Protected block at " + pass(current.pos) + " was not broken");
            decrementRequired(current.expected);
            target = null;
            breaker.stop(false);
            saveProgress(false);
            return;
        }
        // The client predicts air as soon as its own mining progress completes, but the server
        // independently re-checks the break (it requires roughly 70% of the vanilla mining time
        // measured from START to STOP). A packet-order or tool-slot race can therefore leave the
        // server-side block in place, and an immediate placement interact is then swallowed by the
        // old block (barrels opened, chests merged, wall states unchanged). Wait for the block
        // update that confirms the removal before placing; if the old block comes back, resume
        // mining instead of placing into it.
        BlockState live = mc.world.getBlockState(current.pos);
        if (live.isAir()) {
            if (current.breakAirAt == 0) {
                current.breakAirAt = tickCounter;
                breaker.stop(false);
                statusDetail = "confirming break at " + pass(current.pos);
                return;
            }
            if (tickCounter - current.breakAirAt < BREAK_CONFIRM_TICKS) return;
            if (current.extra) {
                completeTarget(current, false, "extra block removed");
            } else if (current.requiresItem) {
                current.breakAirAt = 0;
                current.phase = Phase.PLACE;
                tickPlace(current);
            } else {
                completeTarget(current, false, "removed");
            }
            return;
        }
        current.breakAirAt = 0;
        // beginBreak() may have started a local walk before requesting the break. When the walk
        // arrives, tickTargetTravel only restores Phase.BREAK; without this request the breaker
        // kept a stale target and the block was never actually mined, then the position timed out
        // after the full break timeout. Always make the breaker own the current target.
        if (!current.pos.equals(breaker.target())) {
            if (current.breakDeadline <= tickCounter) {
                current.breakDeadline = tickCounter + module.breakTimeoutTicks.get();
            }
            if (current.breakAttempts <= 0) current.breakAttempts = 1;
            if (!breaker.request(current.pos)) {
                current.nextAttemptAt = tickCounter + retryDelay();
                statusDetail = "waiting to break " + pass(current.pos);
                return;
            }
            SevenBuilderAddon.LOG.info("[break] request {} expected {} actual {} distance {}",
                    pass(current.pos), shortBlock(current.expected), shortBlock(actual),
                    String.format(java.util.Locale.ROOT, "%.2f",
                            mc.player == null ? -1.0
                                    : mc.player.getEyePos().distanceTo(
                                            net.minecraft.util.math.Vec3d.ofCenter(current.pos))));
        }
        breaker.tick();
        if (mc.world.getBlockState(current.pos).isAir()) {
            // The block disappeared during this tick's mining update. Do not place yet: confirm
            // the removal survives the next few ticks (see the settle check above).
            current.breakAirAt = tickCounter;
            breaker.stop(false);
            statusDetail = "confirming break at " + pass(current.pos);
            return;
        }
        if (tickCounter >= current.breakDeadline) {
            current.breakAttempts++;
            if (current.breakAttempts > module.maxBreakAttempts.get()) {
                failTarget(current, "break timeout at " + pass(current.pos));
                return;
            }
            breaker.stop(true);
            current.breakDeadline = tickCounter + module.breakTimeoutTicks.get();
            statusDetail = "retrying break at " + pass(current.pos);
            breaker.request(current.pos);
        }
    }

    private void tickPlace(Target current) {
        if (current.expected == null || current.expected.isAir()) {
            clearTarget(current);
            return;
        }
        String itemId = McStates.placementItemId(current.expected);
        if (itemId == null) {
            if (McStates.isDerivedHalf(current.expected)) {
                // The base half creates this position. Verify it instead of trying to place it.
                enqueueVerification(current);
                return;
            }
            progress.markIgnored(current.packed);
            syncLayerEntry(current.packed, 2);
            decrementRequired(current.expected);
            clearTarget(current);
            return;
        }

        // Potted plants need two interactions: place the flower pot, then use the plant item on it.
        if (current.pottedPlantItemId != null) {
            BlockState actualNow = mc.world.getBlockState(current.pos);
            if (McStates.isPotted(actualNow)) {
                enqueueVerification(current);
                return;
            }
            if (actualNow.getBlock() == Blocks.FLOWER_POT) {
                if (looseCount(current.pottedPlantItemId) <= 0) {
                    markUnavailable(current, "no loose " + shortId(current.pottedPlantItemId));
                    return;
                }
                if (!McInteract.useItemOnBlock(current.pos,
                        McStates.item(current.pottedPlantItemId))) {
                    markUnavailable(current, "could not use " + shortId(current.pottedPlantItemId));
                    return;
                }
                consumeCachedItem(current.pottedPlantItemId);
                current.placedAtTick = tickCounter;
                current.pottedPlanted = true;
                current.phase = Phase.VERIFY;
                current.verifyAt = tickCounter + Math.max(3, module.verifyDelayTicks.get());
                verifying.put(current.packed, current);
                if (target == current) target = null;
                statusDetail = "planted " + shortId(current.pottedPlantItemId)
                        + " at " + pass(current.pos);
                return;
            }
        }

        if (!current.toggleOpenOnly && !current.merging) {
            BlockState liveCell = mc.world.getBlockState(current.pos);
            if (placementCellEmpty(liveCell) && !usesTemporarySupport(current.expected)
                    && !placementCellSupported(current.pos)) {
                // Do not walk to a block that has nothing to click against. Wait for the
                // surrounding structure instead of exhausting the placement attempts.
                deferUnsupported(current.packed, current.pos, "no solid neighbour");
                if (target == current) {
                    target = null;
                    breaker.stop(false);
                    if (currentTravel != null) {
                        currentTravel.cancel();
                        currentTravel = null;
                    }
                }
                statusDetail = "waiting for a neighbouring block at " + pass(current.pos);
                return;
            }
        }
        if (!current.toggleOpenOnly && looseCount(itemId) <= 0) {
            markUnavailable(current, "no loose " + shortId(itemId));
            return;
        }
        if (!McInteract.withinReach(current.pos, 4.4)) {
            if (module.autoTravelToTargets.get()) {
                int maxTravelAttempts = Math.max(1, module.targetTravelRetries.get());
                if (current.travelAttempts >= maxTravelAttempts) {
                    failTarget(current, "target remains out of reach at " + pass(current.pos));
                    return;
                }
                current.travelAttempts++;
                current.travelResumePhase = Phase.PLACE;
                TravelService.StartResult started = startTravelTo(current.pos);
                if (started == TravelService.StartResult.STARTED) {
                    current.phase = Phase.TRAVEL;
                    return;
                }
                if (started == TravelService.StartResult.ALREADY_THERE) {
                    // Retry placement on the next tick.
                    return;
                }
                if (travelStartError.startsWith("no reachable pocket")) {
                    // There is no walkable pocket from which this position can be placed. Do not
                    // burn all travel attempts and mark the block failed; release it and let the
                    // layer scheduler do other work until the structure makes it reachable.
                    deferUnreachableTarget(current);
                    return;
                }
                if (!TravelService.isBaritonePresent()) {
                    failTarget(current, "target is out of reach and Baritone is not installed at "
                            + pass(current.pos));
                    return;
                }
                if (current.travelAttempts < maxTravelAttempts) {
                    current.nextAttemptAt = tickCounter + retryDelay();
                    statusDetail = "retrying local travel to " + pass(current.pos)
                            + (travelStartError.isBlank() ? "" : " (" + travelStartError + ")");
                    return;
                }
            }
            failTarget(current, "target is out of reach and travel is unavailable at " + pass(current.pos)
                    + (travelStartError.isBlank() ? "" : " (" + travelStartError + ")"));
            return;
        }
        if (tickCounter < current.nextAttemptAt) return;

        if (playerOccupies(current.pos)) {
            // The player is standing inside this block space. The server rejects placement into the
            // player's own bounding box, and a serial target has no movement of its own, so waiting
            // here deadlocks the whole layer. Release the target (the position stays pending) and
            // let the layer scheduler pick a pocket and walk the player out of this one.
            if (target == current) target = null;
            breaker.stop(false);
            if (currentTravel != null) {
                currentTravel.cancel();
                currentTravel = null;
            }
            LayerEntry entry = layerWorkByPacked.get(current.packed);
            if (entry != null) entry.moveFailedAt = tickCounter + 20;
            statusDetail = "stepping away from " + pass(current.pos);
            return;
        }

        BlockState placeState = current.placementState == null
                ? current.expected : current.placementState;

        if (current.toggleOpenOnly) {
            if (!McInteract.withinReach(current.pos, 4.4)) {
                // The reach flow above already had a chance to walk here; if we still are not in
                // reach, release the target so the layer scheduler can pick a closer pocket.
                if (target == current) target = null;
                return;
            }
            if (McInteract.toggleOpen(current.pos)) {
                current.openToggles++;
                current.placedAtTick = tickCounter;
                lastPlacementTick = tickCounter;
                enqueueVerification(current);
                statusDetail = "toggled open at " + pass(current.pos);
            } else {
                current.nextAttemptAt = tickCounter + 1;
                statusDetail = "waiting to toggle open at " + pass(current.pos);
            }
            return;
        }

        if (current.merging) {
            if (looseCount(itemId) <= 0) {
                markUnavailable(current, "no loose " + shortId(itemId));
                return;
            }
            boolean used = PlacementService.useOnExisting(current.pos, current.expected.getBlock(),
                    module.useAirplace.get());
            if (used) {
                consumeCachedItem(itemId);
                current.placedAtTick = tickCounter;
                lastPlacementTick = tickCounter;
                enqueueVerification(current);
                statusDetail = "merging slab at " + pass(current.pos);
            } else {
                current.nextAttemptAt = tickCounter + 1;
                statusDetail = "waiting for quota to merge slab at " + pass(current.pos);
            }
            return;
        }

        if (module.stateAwarePlacement.get() && (current.attempt > 0 || current.stateAttempts > 0)) {
            StatePlacementAdvisor.Plan plan = StatePlacementAdvisor.planFor(placeState, current.attempt);
            SevenBuilderAddon.LOG.info("[state] place {} expected {} attempt {} stateAttempts {} side {} yaw {} pitch {}",
                    pass(current.pos), shortBlock(current.expected), current.attempt,
                    current.stateAttempts, plan.side(), plan.yaw(), plan.pitch());
        }

        // The world can change between attempts (terrain, another block, an earlier break that the
        // server has not acknowledged). If the cell is occupied by a real block that this position
        // still has to replace, sending another place packet would only be denied; break it first
        // and let the next tick place.
        BlockState liveActual = mc.world.getBlockState(current.pos);
        if (!current.merging && !current.toggleOpenOnly
                && !liveActual.isReplaceable() && !(liveActual.getBlock() instanceof FluidBlock)) {
            MismatchDecision live = classify(current.expected, liveActual, current.packed);
            if (live.needsBreak()) {
                SevenBuilderAddon.LOG.info("[place] {} occupied by {} (expected {}); breaking first",
                        pass(current.pos), shortBlock(liveActual), shortBlock(current.expected));
                beginBreak(current);
                return;
            }
        }

        // A state-dependent block may need a specific support face (a hanging lantern needs the
        // block above, a wall sign the wall behind it, a ladder the wall it is mounted on). If that
        // support is still pending in an earlier/unfinished layer, there is no valid click at all:
        // the airplace fallback will happily click some unrelated neighbour and the server rejects
        // every attempt. Defer until the real support exists instead of burning the fallback and
        // marking the position failed. This is exactly what happened to the hanging lantern at
        // -25,-49,-849: its cracked-deepslate ceiling was still missing, so the fallback clicked
        // the side of the adjacent spruce stairs eleven times and every interact returned FAIL.
        if (module.stateAwarePlacement.get() && !current.merging && !current.toggleOpenOnly
                && !placeState.contains(Properties.AXIS)
                && placementCellEmpty(mc.world.getBlockState(current.pos))) {
            StatePlacementAdvisor.Plan supportPlan = PlacementService.planForWorld(
                    current.pos, placeState, current.attempt);
            if (supportPlan.side() != null
                    && !PlacementService.planSupported(current.pos, supportPlan)) {
                deferUnsupported(current.packed, current.pos,
                        "support on the " + supportPlan.side().asString() + " face is still missing");
                if (target == current) {
                    target = null;
                    breaker.stop(false);
                    if (currentTravel != null) {
                        currentTravel.cancel();
                        currentTravel = null;
                    }
                }
                statusDetail = "waiting for " + supportPlan.side().asString()
                        + " support at " + pass(current.pos);
                return;
            }
        }

        // A pillar copies the axis of the clicked face. Never let the airplace fallback pick a
        // horizontal neighbour for a vertical log: use a real vertical face, and when the column is
        // floating (schematic air above and below) place a temporary support and use its top face.
        Direction forcedPillarSide = null;
        if (module.stateAwarePlacement.get() && placeState.contains(Properties.AXIS)) {
            BlockState pillarActual = mc.world.getBlockState(current.pos);
            if (!pillarActual.isAir() && !pillarActual.isReplaceable()
                    && pillarActual.getBlock() == placeState.getBlock()
                    && !pillarActual.equals(placeState)) {
                // A wrong-axis pillar occupies the cell; placing again is denied. Break it first so
                // the next attempt can use the real vertical face or the temporary support.
                beginBreak(current);
                return;
            }
            Direction supported = firstSupportedPillarSide(current.pos, placeState);
            if (supported != null) {
                forcedPillarSide = supported;
            } else if (placeState.get(Properties.AXIS) == Direction.Axis.Y) {
                tickScaffoldPlacement(current, itemId, placeState);
                return;
            }
        }

        PlacementService.Result result = PlacementService.placeChecked(current.pos, placeState,
                current.attempt, current.method, module.useAirplace.get(), forcedPillarSide,
                module.stateAwarePlacement.get());
        if (result.outcome() != PlacementService.Outcome.PLACED
                && result.outcome() != PlacementService.Outcome.NO_QUOTA
                && result.outcome() != PlacementService.Outcome.COOLDOWN) {
            boolean hotbarHasItem = itemId != null
                    && McStates.item(itemId) != null
                    && meteordevelopment.meteorclient.utils.player.InvUtils
                            .findInHotbar(McStates.item(itemId)).found();
            SevenBuilderAddon.LOG.info(
                    "[place] {} expected {} outcome {} reason {} actual {} hotbarItem={} loose={} selected={}",
                    pass(current.pos), shortBlock(current.expected), result.outcome(), result.reason(),
                    shortBlock(mc.world.getBlockState(current.pos)), hotbarHasItem,
                    itemId == null ? -1 : looseCount(itemId),
                    mc.player.getInventory().selectedSlot);
        }
        switch (result.outcome()) {
            case PLACED -> {
                current.placed = true;
                current.placedAtTick = tickCounter;
                lastPlacementTick = tickCounter;
                consumeCachedItem(itemId);
                if (current.pottedPlantItemId != null) {
                    // Keep the target so the next tick can plant the flower pot.
                    current.nextAttemptAt = tickCounter + 2;
                    statusDetail = "flower pot placed; planting "
                            + shortId(current.pottedPlantItemId);
                } else {
                    enqueueVerification(current);
                }
            }
            case NO_ITEM -> markUnavailable(current, "no hotbar stack of " + shortId(itemId));
            case NO_QUOTA -> {
                current.nextAttemptAt = tickCounter + 1;
                statusDetail = "waiting for the server packet quota";
            }
            case COOLDOWN -> current.nextAttemptAt = tickCounter + 1;
            case OUT_OF_REACH -> {
                current.attempt++;
                current.nextAttemptAt = tickCounter + retryDelay();
                if (current.attempt >= module.maxPlaceAttempts.get()) {
                    failTarget(current, "placement denied (out of reach) at " + pass(current.pos));
                }
            }
            case DENIED, FAILED -> {
                current.attempt++;
                current.nextAttemptAt = tickCounter + retryDelay();
                if (current.attempt >= module.maxPlaceAttempts.get()) {
                    if (module.fallbackPlacement.get() && !current.fallbackUsed) {
                        current.fallbackUsed = true;
                        current.method = current.method == PlacementMethod.VANILLA
                                ? PlacementMethod.AUTO : PlacementMethod.VANILLA;
                        current.attempt = 0;
                        statusDetail = "placement fallback for " + pass(current.pos);
                    } else {
                        failTarget(current, "placement failed at " + pass(current.pos)
                                + " (" + result.reason() + ")");
                    }
                }
            }
            default -> {
                current.nextAttemptAt = tickCounter + retryDelay();
            }
        }
    }

    /**
     * Places a floating vertical pillar correctly. Vanilla derives a pillar's axis from the clicked
     * face, so a column with schematic air above and below offers no real vertical face; the
     * airplace fallback used a horizontal neighbour and produced axis=x/z forever. Put a temporary
     * block directly below the target, place the pillar on the support's top face, then remove the
     * support before verification.
     */
    private void tickScaffoldPlacement(Target current, String itemId, BlockState placeState) {
        if (current.expected == null || itemId == null) {
            failTarget(current, "floating pillar has no item at " + pass(current.pos));
            return;
        }
        BlockState targetState = mc.world.getBlockState(current.pos);
        if (!targetState.isAir() && !targetState.isReplaceable()) {
            // Another block appeared meanwhile; let the normal path classify/break it first.
            clearTarget(current);
            return;
        }
        if (current.supportPos == null) {
            BlockPos support = current.pos.down();
            BlockState existing = mc.world.getBlockState(support);
            if (!existing.isAir() && !existing.isReplaceable()) {
                // A real support already exists (terrain or a lower floor); normal placement works.
                clearTarget(current);
                return;
            }
            if (playerOccupies(support)) {
                if (target == current) target = null;
                LayerEntry entry = layerWorkByPacked.get(current.packed);
                if (entry != null) entry.moveFailedAt = tickCounter + 20;
                statusDetail = "stepping away from temporary support at " + pass(support);
                return;
            }
            if (!McInteract.withinReach(support, 4.4)) {
                if (target == current) target = null;
                LayerEntry entry = layerWorkByPacked.get(current.packed);
                if (entry != null) entry.moveFailedAt = tickCounter + 20;
                statusDetail = "temporary support out of reach at " + pass(support);
                return;
            }
            PlacementService.Result result = PlacementService.placeChecked(support,
                    current.expected.getBlock().getDefaultState(), 0, current.method,
                    module.useAirplace.get(), null, false);
            switch (result.outcome()) {
                case PLACED -> {
                    current.supportPos = support.toImmutable();
                    // Do not reset the retry counter here. A server that rejects the support, or
                    // removes it immediately, used to look like a fresh "placed" result every
                    // tick, so the 10-try cap never tripped and the same column logged dozens of
                    // support placements. The counter now only clears when the pillar is placed;
                    // a support that vanishes is counted below.
                    current.nextAttemptAt = tickCounter + 1;
                    statusDetail = "placed temporary support at " + pass(support)
                            + " for " + pass(current.pos);
                    SevenBuilderAddon.LOG.info("[state] temporary support {} for vertical pillar {}",
                            pass(support), pass(current.pos));
                }
                case NO_QUOTA, COOLDOWN -> current.nextAttemptAt = tickCounter + 1;
                default -> {
                    current.supportAttempts++;
                    current.nextAttemptAt = tickCounter + retryDelay();
                    if (current.supportAttempts >= 10) {
                        failTarget(current, "could not place temporary support at " + pass(support));
                    }
                }
            }
            return;
        }

        BlockState supportState = mc.world.getBlockState(current.supportPos);
        if (supportState.isAir() || supportState.isReplaceable()) {
            // The support interaction was not accepted, or the support was removed again. Count
            // these cycles, otherwise a rejected placement looped forever because the successful
            // return value reset the cap before the next world read.
            current.supportPos = null;
            current.supportAttempts++;
            current.nextAttemptAt = tickCounter + 1;
            if (current.supportAttempts >= 10) {
                failTarget(current, "temporary support kept disappearing at "
                        + pass(current.pos.down()));
            }
            return;
        }
        if (tickCounter < current.nextAttemptAt) return;
        PlacementService.Result result = PlacementService.placeChecked(current.pos, placeState,
                current.attempt, current.method, module.useAirplace.get(), Direction.UP, true);
        switch (result.outcome()) {
            case PLACED -> {
                current.placed = true;
                current.placedAtTick = tickCounter;
                lastPlacementTick = tickCounter;
                consumeCachedItem(itemId);
                current.phase = Phase.SUPPORT;
                current.supportBreakAt = tickCounter + 2;
                current.supportBreakAttempts = 0;
                statusDetail = "placed vertical pillar on temporary support at " + pass(current.pos);
            }
            case NO_QUOTA, COOLDOWN -> current.nextAttemptAt = tickCounter + 1;
            default -> {
                current.attempt++;
                current.supportAttempts++;
                current.nextAttemptAt = tickCounter + retryDelay();
                if (current.supportAttempts >= 10) {
                    // Remove the support first; verification then retries the pillar normally.
                    current.phase = Phase.SUPPORT;
                    current.supportBreakAt = tickCounter;
                }
            }
        }
    }

    /** Removes the temporary support placed under a floating pillar, then verifies the pillar. */
    private void tickSupportRemoval(Target current) {
        if (current.supportPos == null) {
            breaker.stop(false);
            enqueueVerification(current);
            return;
        }
        BlockState support = mc.world.getBlockState(current.supportPos);
        if (support.isAir() || support.isReplaceable()) {
            breaker.stop(false);
            current.supportPos = null;
            invalidateLooseCache();
            enqueueVerification(current);
            return;
        }
        if (!McInteract.withinReach(current.supportPos, 4.4)) {
            breaker.stop(false);
            if (current.supportBreakAttempts >= 6) {
                orphanTemporarySupport(current);
                return;
            }
            current.supportBreakAttempts++;
            TravelService.StartResult started = startTravelTo(current.supportPos);
            if (started == TravelService.StartResult.STARTED) {
                current.phase = Phase.TRAVEL;
                current.travelResumePhase = Phase.SUPPORT;
                return;
            }
            current.supportBreakAt = tickCounter + 20;
            return;
        }
        if (tickCounter < current.supportBreakAt) {
            breaker.tick();
            return;
        }
        if (current.supportBreakAttempts >= 8) {
            orphanTemporarySupport(current);
            return;
        }
        current.supportBreakAttempts++;
        breaker.request(current.supportPos);
        breaker.tick();
        current.supportBreakAt = tickCounter + 40;
        statusDetail = "removing temporary support at " + pass(current.supportPos);
    }

    private void orphanTemporarySupport(Target current) {
        breaker.stop(false);
        BlockPos pos = current.supportPos;
        current.supportPos = null;
        if (pos != null) {
            message("Temporary support at " + pass(pos)
                    + " could not be removed; the final world verification will report it.");
            SevenBuilderAddon.LOG.warn("[state] orphaned temporary support at {}", pass(pos));
        }
        invalidateLooseCache();
        enqueueVerification(current);
    }

    private int retryDelay() {
        return Math.max(1, module.retryDelayTicks.get());
    }

    /**
     * True when a block space intersects the player's body. The server rejects placement into the
     * player's own bounding box, so such a position must be treated like an unreachable one and the
     * builder must walk to a different pocket instead of burning attempts and failing the position.
     */
    private boolean playerOccupies(BlockPos pos) {
        if (mc.player == null || pos == null) return false;
        Box body = mc.player.getBoundingBox();
        return body.intersects(pos.getX(), pos.getY(), pos.getZ(),
                pos.getX() + 1.0, pos.getY() + 1.0, pos.getZ() + 1.0);
    }

    private void enqueueVerification(Target current) {
        current.phase = Phase.VERIFY;
        current.verifyAt = PlacementScheduler.verifyAt(tickCounter, placementLimits());
        verifying.put(current.packed, current);
        if (target == current) target = null;
        statusDetail = "verifying " + pass(current.pos);
    }

    private void clearTarget(Target current) {
        if (target == current) target = null;
    }

    /**
     * Checks every placement whose verification delay elapsed. Verification is independent of the
     * serial break/travel target; a failed check is re-queued rather than blocking the pipeline.
     */
    private void tickVerifications() {
        if (verifying.isEmpty()) return;
        List<Target> due = new ArrayList<>();
        for (Target current : verifying.values()) {
            if (tickCounter >= current.verifyAt) due.add(current);
        }
        for (Target current : due) {
            if (!verifying.containsKey(current.packed)) continue;
            // Successful verifications must keep flowing while a serial target is active. Retry
            // paths inside verifyInFlight() defer themselves when the target slot is busy.
            verifyInFlight(current);
        }
    }

    private void verifyInFlight(Target current) {
        verifying.remove(current.packed);
        BlockState actual = mc.world.getBlockState(current.pos);
        MismatchDecision decision = classify(current.expected, actual, current.packed);
        if (decision.kind() == MismatchKind.NONE) {
            placedThisSession++;
            long now = System.currentTimeMillis();
            verifiedTimestamps.addLast(now);
            pruneVerified(now);
            completeTarget(current, true, "placed");
            return;
        }
        // Leaves recalculate `distance` from nearby logs. A distance-only difference is derived,
        // not a failed placement; report it and never break the leaf block.
        if (decision.kind() == MismatchKind.STATE_MISMATCH
                && McStates.isLeafDistanceOnly(current.expected, actual,
                decision.differingProperties())) {
            progress.markIgnored(current.packed);
            syncLayerEntry(current.packed, 2);
            decrementRequired(current.expected);
            work.remove(current.packed);
            unavailableChecks.remove(current.packed);
            unavailableDue.remove(current.packed);
            reportOnce(current.packed, "Reported derived leaf distance at " + pass(current.pos)
                    + ": " + decision.differingProperties());
            statusDetail = "ignored derived leaf distance at " + pass(current.pos);
            saveProgress(false);
            return;
        }
        if (decision.kind() == MismatchKind.STATE_MISMATCH
                && McStates.isContextDerivedOnly(current.expected, actual,
                decision.differingProperties())) {
            // Neighbour-derived state (wall/fence/pane connection, stair shape, fence-gate in_wall)
            // settles when the neighbours exist. Breaking it now recreates the same state; accept
            // the placement and let the final world verification re-check it at the end.
            completeTarget(current, true, "placed (neighbour-derived state deferred)");
            return;
        }
        if (decision.isIgnored() || decision.action() == MismatchAction.REPORT) {
            progress.markIgnored(current.packed);
            syncLayerEntry(current.packed, 2);
            decrementRequired(current.expected);
            work.remove(current.packed);
            unavailableChecks.remove(current.packed);
            unavailableDue.remove(current.packed);
            if (decision.action() == MismatchAction.REPORT) {
                reportOnce(current.packed, "Reported " + pass(current.pos) + ": " + decision.reason());
            } else {
                reportOnce(current.packed, "State mismatch ignored at " + pass(current.pos)
                        + ": " + decision.reason());
            }
            statusDetail = "ignored " + pass(current.pos) + ": " + decision.reason();
            saveProgress(false);
            return;
        }
        // A laggy server can acknowledge the interact packet long after the client sent it. Do not
        // count that as a failed attempt, and do not send a duplicate placement, until the grace
        // period expires. This is especially important for integrated servers running behind.
        if (decision.kind() == MismatchKind.MISSING
                && PlacementScheduler.verificationGraceActive(current.placedAtTick, tickCounter,
                        module.verifyDelayTicks.get(), module.verificationTimeoutTicks.get())) {
            current.phase = Phase.VERIFY;
            current.verifyAt = tickCounter + Math.max(1, module.verifyDelayTicks.get());
            verifying.put(current.packed, current);
            statusDetail = "waiting for server confirmation at " + pass(current.pos);
            return;
        }
        if (current.pottedPlantItemId != null && actual.getBlock() == Blocks.FLOWER_POT
                && PlacementScheduler.verificationGraceActive(current.placedAtTick, tickCounter,
                        module.verifyDelayTicks.get(), module.verificationTimeoutTicks.get())) {
            // The plant interaction may still be in flight; do not break the flower pot yet.
            deferVerification(current);
            return;
        }
        // A placed block may only need a real follow-up interaction (more candles, lighting,
        // waterlogging, a lectern book or brewing bottles). Never break/re-place it for those.
        if (decision.kind() == MismatchKind.STATE_MISMATCH) {
            StatePlacementAdvisor.FollowUp follow =
                    StatePlacementAdvisor.neededFollowUp(current.expected, actual);
            if (follow != StatePlacementAdvisor.FollowUp.NONE) {
                if (target != null) {
                    deferVerification(current);
                    return;
                }
                current.followUp = follow;
                current.followUpScreenRequested = false;
                current.phase = Phase.FOLLOW_UP;
                current.nextAttemptAt = tickCounter;
                target = current;
                tickFollowUp(current);
                return;
            }
        }
        // A wooden door/trapdoor/fence gate only needs its `open` bit toggled. Breaking and
        // re-placing it will just reproduce open=false, so use the real interaction instead.
        if (McStates.isOpenOnlyMismatch(current.expected, actual)) {
            if (target != null) {
                deferVerification(current);
                return;
            }
            if (current.openToggles < 4) {
                current.toggleOpenOnly = true;
                current.merging = false;
                current.phase = Phase.PLACE;
                current.nextAttemptAt = tickCounter;
                target = current;
                return;
            }
            current.toggleOpenOnly = false;
        }
        // A double slab is created by using the slab item on the existing half.
        if (McStates.isSlabMerge(current.expected, actual)) {
            if (target != null) {
                deferVerification(current);
                return;
            }
            current.toggleOpenOnly = false;
            current.merging = true;
            current.phase = Phase.PLACE;
            current.nextAttemptAt = tickCounter;
            target = current;
            return;
        }
        current.toggleOpenOnly = false;
        current.merging = false;
        if (decision.kind() == MismatchKind.STATE_MISMATCH
                && current.stateAttempts < module.maxStateAttempts.get()) {
            if (target != null) {
                deferVerification(current);
                return;
            }
            // Log only when a correction is actually started. Logging before the deferral check
            // produced one line per tick while another target occupied the serial slot.
            SevenBuilderAddon.LOG.info("[state] mismatch {} expected {} actual {} state={} differs={} attempt {} stateAttempts {}",
                    pass(current.pos), shortBlock(current.expected), shortBlock(actual),
                    actual.getEntries(), decision.differingProperties(),
                    current.attempt, current.stateAttempts);
            current.stateAttempts++;
            current.attempt = Math.max(current.attempt, current.stateAttempts);
            target = current;
            beginBreak(current);
            return;
        }
        if (current.attempt >= module.maxPlaceAttempts.get() + module.maxStateAttempts.get()) {
            if (target != null) {
                deferVerification(current);
                return;
            }
            if (module.fallbackPlacement.get() && !current.fallbackUsed) {
                current.fallbackUsed = true;
                current.method = current.method == PlacementMethod.VANILLA
                        ? PlacementMethod.AUTO : PlacementMethod.VANILLA;
                current.attempt = 0;
                current.phase = Phase.PLACE;
                current.nextAttemptAt = tickCounter + retryDelay();
                target = current;
                return;
            }
            if (decision.kind() == MismatchKind.STATE_MISMATCH) {
                failTarget(current, "could not reproduce state for " + shortBlock(current.expected)
                        + " at " + pass(current.pos));
            } else {
                failTarget(current, "verification failed at " + pass(current.pos)
                        + " (" + decision.reason() + ")");
            }
            return;
        }
        current.phase = decision.needsBreak() ? Phase.BREAK : Phase.PLACE;
        if (target != null) {
            deferVerification(current);
            return;
        }
        current.attempt++;
        current.nextAttemptAt = tickCounter + retryDelay();
        target = current;
        if (current.phase == Phase.BREAK) {
            beginBreak(current);
        }
    }

    private void deferVerification(Target current) {
        current.phase = Phase.VERIFY;
        current.verifyAt = tickCounter + Math.max(1, module.retryDelayTicks.get());
        verifying.put(current.packed, current);
    }

    private void tickTargetTravel(Target current) {
        // A walk is only a means to get the block inside reach. Baritone sometimes stops one cell
        // short of its goal (a diagonal corner, a jump it refuses) and then reports no progress for
        // the whole timeout even though the requested block is already placeable from here. Stop
        // the walk and let the normal placement/break path run instead of failing the position.
        if (McInteract.withinReach(current.pos, 4.4) && !playerOccupies(current.pos)) {
            if (currentTravel != null) {
                currentTravel.cancel();
                currentTravel = null;
            }
            current.phase = current.travelResumePhase;
            statusDetail = "in reach of " + pass(current.pos) + "; stopping the walk";
            return;
        }
        TravelService.Status status = siteTravelOfTarget();
        if (status == null) {
            current.phase = Phase.PLACE;
            return;
        }
        switch (status.result()) {
            case ARRIVED -> current.phase = current.travelResumePhase;
            case FAILED, IDLE -> {
                if (current.travelAttempts < Math.max(1, module.targetTravelRetries.get())) {
                    current.phase = current.travelResumePhase;
                    current.nextAttemptAt = tickCounter + retryDelay();
                    statusDetail = "retrying local travel to " + pass(current.pos)
                            + ": " + status.message();
                } else {
                    failTarget(current, "could not travel to " + pass(current.pos)
                            + ": " + status.message());
                }
            }
            default -> {
            }
        }
    }

    private TravelService.Status siteTravelOfTarget() {
        if (currentTravel == null) return null;
        return currentTravel.tick();
    }

    private TravelService currentTravel;
    private String travelStartError = "";

    /**
     * Makes sure a block that has to be broken is within vanilla reach, walking to it when needed.
     * Returns true when the break can be requested now; false when a walk was started or the target
     * was failed.
     */
    private boolean ensureBreakReach(Target current) {
        if (McInteract.withinReach(current.pos, 4.4)) return true;
        if (module.autoTravelToTargets.get()) {
            int maxTravelAttempts = Math.max(1, module.targetTravelRetries.get());
            if (current.travelAttempts >= maxTravelAttempts) {
                failTarget(current, "break target remains out of reach at " + pass(current.pos));
                return false;
            }
            current.travelAttempts++;
            current.travelResumePhase = Phase.BREAK;
            TravelService.StartResult started = startTravelTo(current.pos);
            if (started == TravelService.StartResult.STARTED) {
                current.phase = Phase.TRAVEL;
                statusDetail = "walking to break " + pass(current.pos);
                return false;
            }
            if (started == TravelService.StartResult.ALREADY_THERE) return true;
            if (travelStartError.startsWith("no reachable pocket")) {
                deferUnreachableTarget(current);
                return false;
            }
            if (!TravelService.isBaritonePresent()) {
                failTarget(current, "break target is out of reach and Baritone is not installed at "
                        + pass(current.pos));
                return false;
            }
            current.nextAttemptAt = tickCounter + retryDelay();
            statusDetail = "retrying local travel to break " + pass(current.pos)
                    + (travelStartError.isBlank() ? "" : " (" + travelStartError + ")");
            return false;
        }
        failTarget(current, "break target is out of reach and travel is disabled at "
                + pass(current.pos));
        return false;
    }

    private TravelService.StartResult startTravelTo(BlockPos pos) {
        travelStartError = "";
        if (!TravelService.isBaritonePresent()) {
            travelStartError = "Baritone is not installed";
            return TravelService.StartResult.FAILED;
        }
        // A serial target owns movement while it travels; a background layer walk must not keep
        // running in parallel or both services will fight over Baritone's process control.
        cancelLayerTravel();
        if (currentTravel != null) currentTravel.cancel();
        currentTravel = new TravelService();
        BlockPos walkTarget = TravelService.standableWithinReach(pos, 2, null, 0.0);
        if (walkTarget == null) walkTarget = TravelService.standableWithinReach(pos, 3, null, 0.0);
        if (walkTarget == null) walkTarget = TravelService.standableWithinReach(pos, 4, null, 0.0);
        if (walkTarget == null) {
            // Never walk to a cell that is not genuinely reachable: Baritone stalls there for the
            // whole timeout. Report the position as unreachable so the caller can defer it.
            travelStartError = "no reachable pocket near " + pass(pos);
            if (currentTravel != null) {
                currentTravel.cancel();
                currentTravel = null;
            }
            return TravelService.StartResult.FAILED;
        }
        TravelService.StartResult result = currentTravel.start(walkTarget, TravelMode.WALK, 1.0,
                module.targetTravelTimeoutTicks.get(), module.targetTravelRetries.get(),
                module.acceptBaritoneElytraTerms.get(), module.elytraMinDistance.get(),
                module.travelStallGraceTicks.get());
        if (result != TravelService.StartResult.STARTED) {
            travelStartError = currentTravel.error();
            currentTravel = null;
        }
        return result;
    }

    /**
     * Releases a serial target whose block has no walkable pocket right now. The position stays
     * pending (never failed) and is retried after the surroundings have changed; otherwise a
     * half-built floor would permanently fail every block that is only reachable from a cell that
     * does not exist yet.
     */
    private void deferUnreachableTarget(Target current) {
        if (current == null) return;
        if (target == current) target = null;
        breaker.stop(false);
        if (currentTravel != null) {
            currentTravel.cancel();
            currentTravel = null;
        }
        LayerEntry entry = layerWorkByPacked.get(current.packed);
        // A base-half repair is owned by the derived upper-half entry when the base sits in an
        // earlier layer: there is no layer entry for the base itself. Defer that owner so the
        // scheduler does not retry the same unreachable base on every tick.
        if (entry == null) entry = derivedOwnerByBase.get(current.packed);
        if (entry != null) entry.moveFailedAt = tickCounter + 200;
        statusDetail = "no reachable pocket for " + pass(current.pos) + "; deferring";
    }

    private void completeTarget(Target current, boolean placed, String why) {
        verifying.remove(current.packed);
        progress.markCompleted(current.packed);
        requiredAccounted.remove(current.packed);
        // The cached layer entry must follow the persisted state. Without this the scheduler kept
        // offering a target that had just been completed, which produced duplicate work batches.
        syncLayerEntry(current.packed, 1);
        if (placed) {
            decrementRequired(current.expected);
        } else if (current.extra) {
            // No material was consumed for an extra block.
        }
        work.remove(current.packed);
        unavailableChecks.remove(current.packed);
        unavailableDue.remove(current.packed);
        progress.hasResume = true;
        progress.resumeX = current.pos.getX();
        progress.resumeY = current.pos.getY();
        progress.resumeZ = current.pos.getZ();
        statusDetail = (why == null || why.isBlank() ? "completed" : why) + " " + pass(current.pos);
        if (target == current) {
            target = null;
            breaker.stop(false);
            if (currentTravel != null) {
                currentTravel.cancel();
                currentTravel = null;
            }
        }
        saveProgress(false);
    }

    private void failTarget(Target current, String reason) {
        failedThisSession++;
        verifying.remove(current.packed);
        progress.markFailed(current.packed);
        requiredAccounted.remove(current.packed);
        // Keep the in-memory layer entry in sync. Otherwise the scheduler restarted the same failed
        // position from scratch (attempt = 0) forever instead of moving on to the next one.
        syncLayerEntry(current.packed, 3);
        decrementRequired(current.expected);
        work.remove(current.packed);
        unavailableChecks.remove(current.packed);
        unavailableDue.remove(current.packed);
        reportOnce(current.packed, "Failed " + pass(current.pos) + ": " + reason);
        if (target == current) {
            target = null;
            breaker.stop(true);
            if (currentTravel != null) {
                currentTravel.cancel();
                currentTravel = null;
            }
        }
        statusDetail = reason;
        saveProgress(false);
    }

    /**
     * A missing material must never turn into a failed position. The job stays active and pending
     * while the restock pipeline looks for the item; only an explicit user stop or a real world
     * mismatch may remove it. This is what allows a house larger than the inventory to be built in
     * several restock trips instead of failing the whole job after three checks.
     */
    private void markUnavailable(Target current, String reason) {
        long alreadyDue = unavailableDue.getOrDefault(current.packed, 0L);
        if (alreadyDue > tickCounter) {
            // The caller ignored the backoff (usually a start/verify retry path). Do not count the
            // same shortage again: thousands of duplicate chat lines made the log unreadable and
            // inflated the check counter without changing the outcome.
            if (target == current) {
                target = null;
                breaker.stop(false);
                if (currentTravel != null) {
                    currentTravel.cancel();
                    currentTravel = null;
                }
            }
            return;
        }
        verifying.remove(current.packed);
        progress.markPending(current.packed);
        work.put(current.packed, new Work(current.packed, current.pos, current.expected,
                McStates.placementItemId(current.expected)));
        int checks = unavailableChecks.merge(current.packed, 1, Integer::sum);
        long backoffTicks = Math.max(5, module.unavailableRecheckSeconds.get()) * 20L;
        // Slowly back off repeated checks so a missing item does not spam the log or the scheduler,
        // but keep the position pending forever instead of declaring it failed.
        long due = tickCounter + Math.min(backoffTicks * Math.max(1, checks), 20L * 60L);
        unavailableDue.put(current.packed, due);
        if (checks == 1 || (checks % 10 == 0 && module.debug.get())) {
            message("Waiting for " + pass(current.pos) + " (" + reason + ", check " + checks + ")");
        }
        if (target == current) {
            target = null;
            breaker.stop(false);
            if (currentTravel != null) {
                currentTravel.cancel();
                currentTravel = null;
            }
        }
        if (!triggerRecovery(false)) {
            statusDetail = "waiting for materials at " + pass(current.pos);
        }
    }

    private boolean tryDueUnavailable() {
        if (unavailableDue.isEmpty() || tickCounter % 20 != 0) return false;
        long now = tickCounter;
        List<Long> due = new ArrayList<>();
        for (Map.Entry<Long, Long> entry : unavailableDue.entrySet()) {
            if (entry.getValue() <= now) due.add(entry.getKey());
        }
        PlacementScheduler.Limits limits = placementLimits();
        for (Long packed : due) {
            Work item = work.get(packed);
            if (item == null) {
                unavailableDue.remove(packed);
                continue;
            }
            if (item.itemId != null && looseCount(item.itemId) <= 0) {
                int checks = unavailableChecks.merge(packed, 1, Integer::sum);
                long backoffTicks = Math.max(5, module.unavailableRecheckSeconds.get()) * 20L;
                unavailableDue.put(packed,
                        tickCounter + Math.min(backoffTicks * Math.max(1, checks), 20L * 60L));
                continue;
            }
            // Keep the due entry until the scheduler actually allows a start. Removing it first
            // would silently drop this pending position when the packet quota or verification
            // window is saturated.
            if (!placementAllowed(limits)) return false;
            unavailableDue.remove(packed);
            if (startPosition(item.pos, item.expected, false)) return true;
            if (state != State.BUILDING) return false;
        }
        return false;
    }

    private void resetFinalVerificationCounters() {
        finalVerifyCorrect = 0;
        finalVerifyMissing = 0;
        finalVerifyWrongType = 0;
        finalVerifyWrongState = 0;
        finalVerifyIgnored = 0;
        finalVerifyProtected = 0;
        finalVerifyUnavailable = 0;
        finalVerifyUnresolved = 0;
        finalVerifyExamples.clear();
        finalVerifyReopened.clear();
    }

    /**
     * Starts an acceptance pass over the real world. The progress sets are not trusted: every
     * non-air schematic position is re-read, compared to its expected state, and a wrong position is
     * reopened for a bounded correction round. This is what makes "COMPLETE" mean the world matches
     * the schematic instead of merely meaning the builder stopped sending packets.
     */
    private boolean beginFinalVerification() {
        if (finalVerifyActive) return true;
        if (progress == null) return false;
        if (!verifying.isEmpty()) {
            statusDetail = "waiting for " + verifying.size()
                    + " in-flight placement(s) before final verification";
            return true;
        }
        if (!LitematicaBridge.isSchematicWorldReady()) {
            statusDetail = "final verification waiting for Litematica's schematic world";
            return true;
        }
        if (region == null) return false;
        if (finalVerifyPass >= MAX_FINAL_VERIFY_PASSES) return false;

        finalVerifyActive = true;
        finalVerifyPass++;
        finalVerifyIndex = 0;
        resetFinalVerificationCounters();
        List<int[]> all = new ArrayList<>();
        for (int y = region.minY(); y <= region.maxY(); y++) {
            for (int z = region.minZ(); z <= region.maxZ(); z++) {
                for (int x = region.minX(); x <= region.maxX(); x++) {
                    all.add(new int[]{x, y, z});
                }
            }
        }
        finalVerifyPositions = all;
        state = State.FINAL_VERIFY;
        statusDetail = "final verification pass " + finalVerifyPass + "/" + MAX_FINAL_VERIFY_PASSES;
        message("Final world verification pass " + finalVerifyPass + "/" + MAX_FINAL_VERIFY_PASSES
                + ": checking " + all.size() + " positions against the real world.");
        saveProgress(true);
        return true;
    }

    private void tickFinalVerification() {
        if (!finalVerifyActive || progress == null) return;
        if (!LitematicaBridge.isSchematicWorldReady()) {
            statusDetail = "final verification waiting for Litematica's schematic world";
            return;
        }
        int end = Math.min(finalVerifyPositions.size(),
                finalVerifyIndex + FINAL_VERIFY_POSITIONS_PER_TICK);
        for (; finalVerifyIndex < end; finalVerifyIndex++) {
            int[] xyz = finalVerifyPositions.get(finalVerifyIndex);
            BlockPos pos = new BlockPos(xyz[0], xyz[1], xyz[2]);
            BlockState expected = LitematicaBridge.expectedState(pos);
            long packed = PositionCodec.pack(xyz[0], xyz[1], xyz[2]);
            if (expected == null) {
                // A failed read is never air and never success. Report it honestly and keep the
                // build from being declared complete.
                finalVerifyUnavailable++;
                addFinalVerifyExample("unavailable", pos, "the expected state could not be read");
                continue;
            }
            if (expected.isAir()) continue; // only non-air positions are part of the build
            BlockState actual = mc.world.getBlockState(pos);

            if (McStates.isIgnoredExpected(expected)) {
                finalVerifyIgnored++;
                continue;
            }
            if (progress.isIgnored(packed)) {
                MismatchDecision ignoredDecision = classify(expected, actual, packed);
                if (ignoredDecision.kind() == MismatchKind.NONE) {
                    finalVerifyCorrect++;
                    continue;
                }
                if (ignoredDecision.kind() == MismatchKind.STATE_MISMATCH
                        && McStates.isLeafDistanceOnly(expected, actual,
                        ignoredDecision.differingProperties())) {
                    finalVerifyIgnored++;
                    addFinalVerifyExample("ignored", pos, "derived leaf distance");
                    continue;
                }
                finalVerifyIgnored++;
                addFinalVerifyExample("ignored", pos, ignoredDecision.reason());
                continue;
            }

            MismatchDecision decision = classify(expected, actual, packed);
            if (decision.kind() == MismatchKind.NONE) {
                finalVerifyCorrect++;
                if (!progress.isCompleted(packed)) {
                    // A failed or pending position that already matches the world is genuinely done.
                    progress.markCompleted(packed);
                }
                continue;
            }
            if (decision.kind() == MismatchKind.STATE_MISMATCH
                    && McStates.isLeafDistanceOnly(expected, actual,
                    decision.differingProperties())) {
                finalVerifyIgnored++;
                addFinalVerifyExample("ignored", pos, "derived leaf distance"
                        + decision.differingProperties());
                continue;
            }
            if (decision.kind() == MismatchKind.STATE_MISMATCH
                    && McStates.isContextDerivedOnly(expected, actual,
                    decision.differingProperties())) {
                // Farmland moisture next to the pond, wall/fence/pane connections, stair shapes
                // and fence-gate in_wall are computed by the server from the surrounding world.
                // The saved state cannot be forced without breaking the block, which would only
                // reproduce the same derived state. Treat the block as correct and report the
                // mismatch as context-derived rather than reopening it forever.
                finalVerifyCorrect++;
                if (!progress.isCompleted(packed)) progress.markCompleted(packed);
                continue;
            }
            if (decision.isIgnored() || decision.action() == MismatchAction.REPORT) {
                if (isProtectionReason(decision.reason())) {
                    finalVerifyProtected++;
                    addFinalVerifyExample("protected", pos, decision.reason());
                } else {
                    finalVerifyIgnored++;
                    addFinalVerifyExample("ignored", pos, decision.reason());
                }
                continue;
            }

            switch (decision.kind()) {
                case MISSING -> finalVerifyMissing++;
                case TYPE_MISMATCH -> finalVerifyWrongType++;
                case STATE_MISMATCH -> finalVerifyWrongState++;
                default -> {
                }
            }
            addFinalVerifyExample(decision.kind().name().toLowerCase(Locale.ROOT), pos,
                    shortBlock(expected) + " actual " + shortBlock(actual));
            int attempts = finalVerifyAttempts.merge(packed, 1, Integer::sum);
            if (finalVerifyPass >= MAX_FINAL_VERIFY_PASSES
                    || attempts >= MAX_FINAL_VERIFY_PASSES) {
                finalVerifyUnresolved++;
                continue;
            }
            progress.markPending(packed);
            finalVerifyReopened.add(packed);
            unavailableDue.remove(packed);
            unavailableChecks.remove(packed);
            reported.remove(packed);
        }
        statusDetail = "final verification " + finalVerifyIndex + "/"
                + finalVerifyPositions.size() + " (pass " + finalVerifyPass + ")";
        if (finalVerifyIndex < finalVerifyPositions.size()) return;

        finalVerifyActive = false;
        reportFinalVerification();
        if (!finalVerifyReopened.isEmpty()) {
            int reopened = finalVerifyReopened.size();
            int earliest = earliestLayerFor(finalVerifyReopened);
            if (earliest != Integer.MAX_VALUE) layerIndex = earliest;
            positions = List.of();
            layerWork.clear();
            layerWorkByPacked.clear();
            layerWorkReady = false;
            state = State.BUILDING;
            statusDetail = "final verification reopened " + reopened + " position(s) for correction";
            message("Final verification found " + reopened
                    + " corrected position(s); rebuilding them before the next pass.");
            saveProgress(true);
            return;
        }

        int bad = finalVerifyMissing + finalVerifyWrongType + finalVerifyWrongState
                + finalVerifyUnavailable + finalVerifyUnresolved;
        if (bad == 0) {
            state = State.COMPLETE;
            statusDetail = "verified complete: " + finalVerifyCorrect + " correct, "
                    + finalVerifyIgnored + " ignored, " + finalVerifyProtected + " protected";
            message("Build verified complete against the real world. " + statusDetail + ".");
            saveProgress(true);
            if (module.disableOnComplete.get()) {
                module.info("Disabling Auto Builder.");
                module.toggle();
            }
        } else {
            state = State.FAILED;
            lastError = "final world verification found " + bad
                    + " position(s) that still do not match the schematic";
            statusDetail = lastError;
            message("Build NOT complete. " + lastError + ". See the verification report above.");
            saveProgress(true);
        }
        userPaused = false;
    }

    private void reportFinalVerification() {
        int checked = finalVerifyIndex;
        String summary = "Final verification pass " + finalVerifyPass + ": checked " + checked
                + " positions, correct=" + finalVerifyCorrect
                + ", missing=" + finalVerifyMissing
                + ", wrong-type=" + finalVerifyWrongType
                + ", wrong-state=" + finalVerifyWrongState
                + ", ignored=" + finalVerifyIgnored
                + ", protected=" + finalVerifyProtected
                + ", unavailable=" + finalVerifyUnavailable
                + ", unresolved=" + finalVerifyUnresolved;
        message(summary);
        SevenBuilderAddon.LOG.info(summary);
        int shown = 0;
        for (String line : finalVerifyExamples) {
            message("  " + line);
            SevenBuilderAddon.LOG.info("Final verification example: {}", line);
            if (++shown >= 30) break;
        }
    }

    private int earliestLayerFor(Set<Long> packedPositions) {
        if (layers.isEmpty() || module == null) return Integer.MAX_VALUE;
        LayerAxis axis = module.layerAxis.get();
        for (int i = 0; i < layers.size(); i++) {
            int coordinate = layers.get(i);
            for (Long packed : packedPositions) {
                int value = switch (axis) {
                    case X -> PositionCodec.unpackX(packed);
                    case Y -> PositionCodec.unpackY(packed);
                    case Z -> PositionCodec.unpackZ(packed);
                };
                if (value == coordinate) return i;
            }
        }
        return Integer.MAX_VALUE;
    }

    private void addFinalVerifyExample(String kind, BlockPos pos, String detail) {
        if (finalVerifyExamples.size() >= 30) return;
        finalVerifyExamples.add(kind + " " + pass(pos) + " " + detail);
    }

    private static boolean isProtectionReason(String reason) {
        return reason != null && reason.toLowerCase(Locale.ROOT).contains("protect");
    }

    /** Index of the lowest layer that still contains a pending position, or MAX if none. */
    private int earliestPendingLayerIndex() {
        if (progress == null || layers.isEmpty()) return Integer.MAX_VALUE;
        LayerAxis axis = module.layerAxis.get();
        for (int i = 0; i < layers.size(); i++) {
            int coordinate = layers.get(i);
            for (Long packed : progress.pending) {
                int value = switch (axis) {
                    case X -> PositionCodec.unpackX(packed);
                    case Y -> PositionCodec.unpackY(packed);
                    case Z -> PositionCodec.unpackZ(packed);
                };
                if (value == coordinate) return i;
            }
        }
        return Integer.MAX_VALUE;
    }

    private void finalizeBuild() {
        target = null;
        breaker.stop(false);
        // A job with pending positions is not finished. Litematica chunks that were not loaded
        // when a layer was read used to make every layer look empty, so retryfailed/finalization
        // could end a job with thousands of positions still pending. Rewind to the lowest pending
        // layer and keep building instead; only failed/ignored/completed positions may finish.
        if (progress != null && !progress.pending.isEmpty()) {
            int earliest = earliestPendingLayerIndex();
            if (earliest != Integer.MAX_VALUE) {
                layerIndex = earliest;
                positions = List.of();
                positionIndex = 0;
                layerWork.clear();
                layerWorkByPacked.clear();
                derivedOwnerByBase.clear();
                layerWorkReady = false;
                layerDataIncomplete = false;
                state = State.BUILDING;
                statusDetail = "cannot finish: " + progress.pending.size()
                        + " position(s) still pending; resuming layer " + layers.get(earliest);
                message("Build finalization refused: " + progress.pending.size()
                        + " position(s) are still pending. Resuming layer " + layers.get(earliest) + ".");
                return;
            }
        }
        // The progress sets are only a claim. Before the build may report COMPLETE (or the final
        // failure counts), the engine re-reads every non-air position from the real world.
        if (progress != null && progress.pending.isEmpty() && beginFinalVerification()) return;
        int pending = progress.pending.size();
        int failed = progress.failed.size();
        saveProgress(true);
        String saved = lastSaveFailed ? " WARNING: progress could not be saved; check the log."
                : " Progress was saved.";
        if (failed > 0) {
            state = State.FAILED;
            lastError = failed + " positions failed";
            statusDetail = lastError + (pending > 0 ? ", " + pending + " still pending" : "");
            message("Build finished with failures: " + statusDetail + "." + saved);
        } else if (pending > 0) {
            state = State.FAILED;
            lastError = pending + " positions still need materials";
            statusDetail = lastError;
            message("Build paused as failed: " + lastError + ". Add materials and resume." + saved);
        } else {
            state = State.COMPLETE;
            statusDetail = "complete: " + progress.completed.size() + " built, "
                    + progress.ignored.size() + " ignored";
            message("Build complete. " + statusDetail + "." + saved);
            if (module.disableOnComplete.get()) {
                module.info("Disabling Auto Builder.");
                module.toggle();
            }
        }
        userPaused = false;
    }

    // ---------------------------------------------------------------------------------------------
    // Travel to the build site
    // ---------------------------------------------------------------------------------------------

    /**
     * The Y level the builder must stand at to work on the current layer. The saved working layer
     * is used when it is inside the build region; before a layer is loaded (or for an old session
     * with a stale zero), fall back to the saved anchor.
     */
    private int workingLevelY() {
        if (progress != null && region != null) {
            int layer = progress.currentLayer;
            if (layer >= region.minY() - 2 && layer <= region.maxY() + 2) return layer;
        }
        if (progress != null && progress.hasAnchor) return progress.anchorY;
        return region == null ? 0 : region.minY();
    }

    /**
     * True only when the player is genuinely at the build level near the saved interior anchor.
     * This is deliberately stricter than {@link #distanceToRegion}: the region is a 3D box, so a
     * surface landing a few blocks above its top is "close" while being dozens of blocks above the
     * layer being built. Treating that as arrival made every local walk fail from above the house.
     */
    private boolean nearBuildAnchorLevel() {
        if (mc.player == null || progress == null || region == null) return false;
        BlockPos pos = mc.player.getBlockPos();
        if (Math.abs(pos.getX() - progress.anchorX) > 6) return false;
        if (Math.abs(pos.getZ() - progress.anchorZ) > 6) return false;
        // A stash trip starts wherever the builder happens to stand, which is not always the layer
        // currently being built: it may have walked down to a door or a support position. The saved
        // anchor is that real interior spot, so accept its level too. The normal layer work
        // level-walks from there. Anything outside the house's vertical range is still rejected, so
        // a surface landing above the open roof is never mistaken for arrival.
        int y = pos.getY();
        if (y < region.minY() - 2 || y > region.maxY() + 2) return false;
        return Math.abs(y - workingLevelY()) <= 2
                || Math.abs(y - progress.anchorY) <= 2;
    }

    /**
     * True when local building work cannot be trusted: either the player is far away in the
     * horizontal plane or they are far above/below the working layer. Local walks started in this
     * state fail for every position, so callers must defer instead of recording failures.
     */
    private boolean isFarFromBuildSite() {
        if (region == null || mc.player == null) return false;
        // A return trip deliberately walks to the saved interior anchor, which may be on a lower
        // floor than the layer being built (the builder can be on the ground floor when it starts
        // a stash trip). Treating that exact spot as "far" made travelToBuildSiteIfNeeded start a
        // new trip every tick: the trip instantly arrived at the anchor, the arrival check passed,
        // and the far check immediately fired again. Local work is safe here; the layer logic
        // climbs from the anchor with a working-level walk.
        if (nearBuildAnchorLevel()) return false;
        BlockPos pos = mc.player.getBlockPos();
        if (distanceToRegion(pos) > 24.0) return true;
        return Math.abs(pos.getY() - workingLevelY()) > 8;
    }

    /**
     * Releases the serial placement/break target and its local walk without changing progress.
     * Movement ownership is moving to a restock trip or a return-to-site flight; a frozen walk
     * would otherwise resume with a stale Baritone goal after control returns.
     */
    private void releaseLocalTarget() {
        if (target == null && currentTravel == null) return;
        if (currentTravel != null) {
            currentTravel.cancel();
            currentTravel = null;
        }
        if (target != null) {
            if (target.phase == Phase.TRAVEL) {
                LayerEntry entry = layerWorkByPacked.get(target.packed);
                if (entry != null) entry.moveFailedAt = tickCounter + 20;
            }
            if (target.phase == Phase.BREAK) breaker.stop(false);
            target = null;
        }
    }

    /**
     * Picks the goal for a trip back to the build. Baritone's native Elytra pathfinder must land on
     * a real outdoor column; giving it the saved interior anchor (a room inside the house) made
     * nether-pathfinder throw {@code IllegalArgumentException: Invalid y1 or y2} and left the player
     * stranded hundreds of blocks away. For long Elytra trips use an open-sky standable cell just
     * outside a real ground-floor door instead, then let the normal descent walk enter the house.
     * Walking trips keep the interior anchor because there is no landing phase.
     */
    private BlockPos buildSiteTravelTarget(BlockPos anchor) {
        if (anchor == null || region == null || mc.player == null) return anchor;
        TravelMode mode = module.travelMode.get();
        boolean willElytra = mode == TravelMode.ELYTRA
                || (mode == TravelMode.AUTO
                    && mc.player.getPos().distanceTo(Vec3d.of(anchor))
                        >= Math.max(1.0, module.elytraMinDistance.get()));
        if (!willElytra) return anchor;
        BlockPos staging = siteElytraStaging(anchor);
        if (staging == null) return anchor;
        if (SevenBuilderAddon.LOG.isInfoEnabled()) {
            SevenBuilderAddon.LOG.info("[travel] elytra goal {} (outdoor door staging) instead of interior anchor {}",
                    staging.toShortString(), anchor.toShortString());
        }
        return staging;
    }

    /**
     * Finds an open-sky standable cell in front of a ground-floor door. The door itself gives the
     * route into the house, so the descent walk after landing has a real entrance instead of being
     * dropped on a roof or inside a sealed room.
     */
    private BlockPos siteElytraStaging(BlockPos anchor) {
        if (region == null || anchor == null) return null;
        if (siteStagingTarget != null) return siteStagingTarget;
        int groundY = region.minY() + 1;
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (int x = region.minX(); x <= region.maxX(); x++) {
            for (int z = region.minZ(); z <= region.maxZ(); z++) {
                int adx = x - anchor.getX();
                int adz = z - anchor.getZ();
                if ((long) adx * adx + (long) adz * adz > 64L * 64L) continue;
                for (int y = groundY; y <= groundY + 3; y++) {
                    BlockPos doorPos = new BlockPos(x, y, z);
                    BlockState state = LitematicaBridge.expectedState(doorPos);
                    if (state == null || !(state.getBlock() instanceof DoorBlock)) continue;
                    if (!state.contains(Properties.DOUBLE_BLOCK_HALF)
                            || state.get(Properties.DOUBLE_BLOCK_HALF) != DoubleBlockHalf.LOWER) {
                        continue;
                    }
                    if (!state.contains(Properties.HORIZONTAL_FACING)) continue;
                    Direction facing = state.get(Properties.HORIZONTAL_FACING);
                    for (Direction dir : new Direction[]{facing, facing.getOpposite()}) {
                        for (int d = 2; d <= 8; d++) {
                            BlockPos feet = doorPos.offset(dir, d);
                            if (!openSchematicColumn(feet, 16)) continue;
                            // Prefer the first open cell outside the door; break ties between
                            // several doors by distance to the saved anchor.
                            double score = d * 100.0 + feet.getSquaredDistance(anchor);
                            if (score < bestScore) {
                                bestScore = score;
                                best = feet;
                            }
                            break;
                        }
                    }
                }
            }
        }
        if (best == null) {
            // No ground-floor door is present in the schematic (or it has no open approach).
            // Fall back to the open-sky column nearest the anchor.
            for (int x = region.minX(); x <= region.maxX(); x++) {
                for (int z = region.minZ(); z <= region.maxZ(); z++) {
                    BlockPos feet = new BlockPos(x, groundY, z);
                    if (!openSchematicColumn(feet, 16)) continue;
                    double score = feet.getSquaredDistance(anchor);
                    if (score < bestScore) {
                        bestScore = score;
                        best = feet;
                    }
                }
            }
        }
        if (best != null) {
            siteStagingTarget = best.toImmutable();
            if (SevenBuilderAddon.LOG.isInfoEnabled()) {
                SevenBuilderAddon.LOG.info("[travel] chose outdoor build staging {} (clear column)",
                        siteStagingTarget.toShortString());
            }
        }
        return siteStagingTarget;
    }

    /** True when the schematic has real ground below this cell and 16 blocks of air above it. */
    private boolean openSchematicColumn(BlockPos feet, int height) {
        BlockState below = LitematicaBridge.expectedState(feet.down());
        if (below == null || below.isAir()) return false;
        for (int dy = 0; dy <= height; dy++) {
            BlockState state = LitematicaBridge.expectedState(feet.up(dy));
            if (state != null && !state.isAir()) return false;
        }
        return true;
    }

    private boolean travelToBuildSiteIfNeeded() {
        if (mc.player == null || region == null) return false;
        if (!isFarFromBuildSite()) return false;
        double distance = distanceToRegion(mc.player.getBlockPos());
        if (!module.autoTravelToTargets.get()) return false;
        if (!TravelService.isBaritonePresent()) {
            siteTravelFailed = true;
            message("Player is away from the build level (" + mc.player.getBlockPos().toShortString()
                    + ") but Baritone is not installed.");
            return false;
        }
        if (siteTravel != null) {
            // Never leak an elytra process behind a replacement travel object.
            siteTravel.cancel();
            siteTravel = null;
        }
        ensureBuildAnchor();
        BlockPos anchor = new BlockPos(progress.anchorX, progress.anchorY, progress.anchorZ);
        BlockPos travelTarget = buildSiteTravelTarget(anchor);
        // A short walk from the surface near the house to the interior anchor is exactly the route
        // Baritone could not solve from an arbitrary landing spot (it explored millions of
        // movements without moving). Use the two-leg descent (outdoor door staging first, then the
        // interior anchor) for those returns as well, instead of starting the doomed direct walk.
        if (travelTarget.equals(anchor) && distanceToRegion(mc.player.getBlockPos()) <= 48.0
                && !nearBuildAnchorLevel()) {
            if (mc.player.isFallFlying() || !mc.player.isOnGround()) {
                // A landing is still settling. Starting a walk now makes TravelService refuse
                // ("still finishing the Elytra landing"); wait for real ground instead.
                siteTravelFailed = true;
                statusDetail = "waiting for the landing to settle";
                return true;
            }
            startSiteDescentWalk("returning from " + mc.player.getBlockPos().toShortString());
            return true;
        }
        siteDescentWalk = false;
        siteDescentViaStaging = false;
        siteGroundTicks = 0;
        siteTravel = new TravelService();
        TravelService.StartResult result = siteTravel.start(travelTarget, module.travelMode.get(),
                Math.max(2.5, module.arrivalDistance.get()),
                module.travelTimeoutTicks.get(), module.travelRetries.get(),
                module.acceptBaritoneElytraTerms.get(), module.elytraMinDistance.get(),
                module.travelStallGraceTicks.get());
        if (result == TravelService.StartResult.FAILED) {
            siteTravelFailed = true;
            siteDescentWalk = false;
            siteDescentViaStaging = false;
            siteGroundTicks = 0;
            String travelError = siteTravel.error();
            siteTravel = null;
            message("Could not travel to the build site: "
                    + (travelError == null || travelError.isBlank() ? "travel could not start" : travelError));
            return false;
        }
        if (result == TravelService.StartResult.ALREADY_THERE) {
            siteTravel = null;
            siteDescentWalk = false;
            siteDescentViaStaging = false;
            siteGroundTicks = 0;
            return false;
        }
        statusDetail = "travelling to build site (" + Math.round(distance) + " blocks away)";
        return true;
    }

    private void tickSiteTravel() {
        if (siteTravel == null) return;
        if (mc.player == null) return;
        boolean grounded = !mc.player.isFallFlying() && mc.player.isOnGround();

        // Arrival means the player is at the working level near the saved interior anchor. A
        // landing a few blocks above the top of the 3D region is not arrival: the house is open at
        // the top while it is being built, and building from the surface above it fails every
        // position. This check used to accept exactly that landing.
        if (grounded && nearBuildAnchorLevel()) {
            siteTravel.cancel();
            siteTravel = null;
            siteDescentWalk = false;
            siteDescentViaStaging = false;
            siteGroundTicks = 0;
            buildResumeAtTick = tickCounter + 600;
            message("Arrived at the build site.");
            return;
        }

        // A real Elytra flight can only land on the first safe ground near the goal, which for an
        // open-roofed house is the surface above it. The flight is over at that point, but the
        // builder is not at the build level. Walk the last stretch to the saved interior anchor
        // instead of declaring arrival and then failing every layer position from above.
        if (!siteDescentWalk && grounded && siteTravel.usedElytra()
                && distanceToRegion(mc.player.getBlockPos()) <= 48.0) {
            // Baritone's native elytra process must finish its own landing sequence; resetting it
            // during "landed, but still moving" can crash in nether-pathfinder. Wait for it to
            // release control, then give the player a short settle before walking.
            if (siteTravel.elytraProcessActive()) {
                siteGroundTicks = 0;
                statusDetail = "landed near the build site; letting Baritone finish the landing";
                return;
            }
            siteGroundTicks++;
            if (siteGroundTicks >= 40) {
                startSiteDescentWalk("landed at " + mc.player.getBlockPos().toShortString());
                return;
            }
            statusDetail = "landed near the build site; preparing to walk down";
            return;
        }
        siteGroundTicks = 0;

        TravelService.Status status = siteTravel.tick();
        if (status.result() == TravelService.TickResult.ARRIVED) {
            if (nearBuildAnchorLevel()) {
                siteTravel = null;
                siteDescentWalk = false;
                siteDescentViaStaging = false;
                siteGroundTicks = 0;
                buildResumeAtTick = tickCounter + 600;
                message("Arrived at the build site.");
            } else if (siteDescentViaStaging) {
                // First leg done: the player is at the outdoor door staging. From here the door
                // and interior staircase give a short, known-good route to the saved anchor.
                BlockPos anchor = anchorForDescent();
                startSiteDescentLeg(anchor, false, anchor, "outdoor staging reached");
            } else if (!siteDescentWalk) {
                startSiteDescentWalk("the trip stopped short of the working level");
            } else if (insideBuildRegion(mc.player.getBlockPos())) {
                // The player is already inside the footprint, just on a lower floor (the return
                // flight lands on the ground floor while the working level is above it and the
                // interior stairs may not exist yet). Pausing here would strand a perfectly valid
                // position: the layer loop can walk to reachable pockets and defers the rest
                // honestly, and the next climb/level move is handled by the normal layer logic.
                BlockPos landed = mc.player.getBlockPos();
                siteTravel = null;
                siteDescentWalk = false;
                siteDescentViaStaging = false;
                siteGroundTicks = 0;
                buildResumeAtTick = tickCounter + 200;
                statusDetail = "building from the ground floor at " + pass(landed);
                message("Could not reach the working level from " + pass(landed)
                        + "; resuming from this floor inside the build region."
                        + " Positions out of reach stay pending.");
            } else {
                String reason = "descent walk ended at " + mc.player.getBlockPos().toShortString()
                        + " (working level " + workingLevelY() + "), not at the build interior";
                siteTravel = null;
                siteDescentWalk = false;
                siteDescentViaStaging = false;
                siteGroundTicks = 0;
                siteTravelFailed = true;
                saveProgress(true);
                message("Travel to build site failed: " + reason
                        + ". Progress is saved; the job is paused so it cannot build from the wrong place.");
                pauseInternal("travel to build site failed: " + reason);
            }
        } else if (status.result() == TravelService.TickResult.FAILED) {
            String reason = status.message();
            siteTravel = null;
            if (siteDescentViaStaging) {
                // The staging approach failed. Try the interior anchor directly once; if that
                // fails too, the normal handling below parks the trip instead of looping.
                siteDescentViaStaging = false;
                message("Could not reach the outdoor door staging (" + reason
                        + "); walking to the interior anchor directly.");
                BlockPos anchor = anchorForDescent();
                startSiteDescentLeg(anchor, false, anchor, "staging walk failed");
                return;
            }
            siteDescentWalk = false;
            siteDescentViaStaging = false;
            siteGroundTicks = 0;
            siteTravelFailed = true;
            if (insideBuildRegion(mc.player.getBlockPos())) {
                buildResumeAtTick = tickCounter + 200;
                statusDetail = "building from the ground floor";
                message("Could not walk up to the working level (" + reason
                        + "); resuming from " + pass(mc.player.getBlockPos())
                        + " inside the build region. Positions out of reach stay pending.");
                return;
            }
            saveProgress(true);
            message("Travel to build site failed: " + reason
                    + ". Progress is saved; the job is paused so it cannot walk in circles.");
            pauseInternal("travel to build site failed: " + reason);
        } else {
            statusDetail = "travelling: " + Math.round(status.distance()) + " blocks";
        }
    }

    /**
     * Ends a flight/site trip that stopped above (or otherwise short of) the working level and
     * walks to the saved interior anchor. The interior can be behind a door and a staircase, so
     * this uses a generous walk budget rather than the short local-placement timeout.
     *
     * <p>An Elytra landing can be on the far side of the house, and asking Baritone to path from
     * there straight to the interior anchor made it explore millions of movements without moving.
     * The descent is split in two: first walk to the outdoor door staging cell (a short surface
     * route), then walk from the door to the saved anchor (the short interior route).
     */
    private void startSiteDescentWalk(String why) {
        if (mc.player == null || progress == null || region == null) return;
        // Baritone's native elytra process reports the trip as arrived while it is still in its
        // "landed, but still moving" phase. TravelService nulls its process handle on stop, so
        // elytraProcessActive() alone can be false here even though Baritone still owns movement;
        // check the player's real airborne state as well. Leave the trip active; the normal
        // grounded/settle branch in tickSiteTravel starts the descent once it is safe.
        if (siteTravel != null && siteTravel.usedElytra()
                && (mc.player.isFallFlying() || !mc.player.isOnGround()
                    || siteTravel.elytraProcessActive())) {
            statusDetail = "landed near the build site; letting Baritone finish the landing";
            return;
        }
        if (siteTravel != null) {
            siteTravel.cancel();
            siteTravel = null;
        }
        ensureBuildAnchor();
        BlockPos anchor = anchorForDescent();
        BlockPos staging = siteElytraStaging(anchor);
        if (staging != null && !staging.equals(anchor)
                && mc.player.getBlockPos().getManhattanDistance(staging) > 2) {
            startSiteDescentLeg(staging, true, anchor, why);
            return;
        }
        startSiteDescentLeg(anchor, false, anchor, why);
    }

    /**
     * Starts one leg of a site descent. {@code viaStaging} marks the surface leg to the outdoor
     * door staging cell; once that leg arrives {@link #tickSiteTravel()} starts the interior leg.
     */
    private void startSiteDescentLeg(BlockPos goal, boolean viaStaging, BlockPos anchor, String why) {
        if (mc.player == null || goal == null) return;
        siteDescentWalk = true;
        siteDescentViaStaging = viaStaging;
        siteGroundTicks = 0;
        siteTravelFailed = false;
        siteTravel = new TravelService();
        TravelService.StartResult result = siteTravel.start(goal, TravelMode.WALK, 3.0,
                Math.max(1200, module.travelTimeoutTicks.get()), 1,
                module.acceptBaritoneElytraTerms.get(), module.elytraMinDistance.get(),
                // Interior climbs are short and Baritone may need several seconds just to compute a
                // path through a half-built house. A 3 s grace declared a healthy walk stalled.
                Math.max(200, module.travelStallGraceTicks.get()));
        if (result == TravelService.StartResult.FAILED) {
            String travelError = siteTravel.error();
            siteTravel = null;
            if (viaStaging) {
                message("Could not walk to the outdoor door staging (" + why + "): "
                        + (travelError == null || travelError.isBlank()
                        ? "travel could not start" : travelError)
                        + ". Trying the interior anchor directly.");
                startSiteDescentLeg(anchor, false, anchor, why);
                return;
            }
            siteTravelFailed = true;
            siteDescentWalk = false;
            siteDescentViaStaging = false;
            if (travelError != null && travelError.contains("still finishing the Elytra landing")) {
                // The landing phase has not released movement yet. This is transient, not a
                // reason to pause the whole job; the normal retry loop starts the descent again.
                statusDetail = "waiting for Baritone to finish the Elytra landing";
                return;
            }
            saveProgress(true);
            message("Could not walk down to the build interior (" + why + "): "
                    + (travelError == null || travelError.isBlank()
                    ? "travel could not start" : travelError)
                    + ". Progress is saved; the job is paused.");
            pauseInternal("could not descend to the build interior: " + travelError);
            return;
        }
        if (result == TravelService.StartResult.ALREADY_THERE) {
            siteTravel = null;
            if (viaStaging) {
                // Already at the staging cell: walk the interior leg now.
                startSiteDescentLeg(anchor, false, anchor, why);
                return;
            }
            siteDescentWalk = false;
            siteDescentViaStaging = false;
            if (nearBuildAnchorLevel()) {
                message("Arrived at the build site.");
            } else {
                siteTravelFailed = true;
                saveProgress(true);
                message("The descent walk reported the anchor was reached, but the player is at "
                        + mc.player.getBlockPos().toShortString() + " (working level "
                        + workingLevelY() + "). Progress is saved; the job is paused.");
                pauseInternal("descent walk ended at the wrong level");
            }
            return;
        }
        if (viaStaging) {
            message("Landed near the build site (" + why
                    + "); walking to the outdoor door staging " + pass(goal) + ".");
            statusDetail = "walking to the build entrance at " + pass(goal);
        } else {
            message("At the build entrance; walking down to the saved interior anchor "
                    + pass(goal) + ".");
            statusDetail = "walking down to the build interior at " + pass(goal);
        }
    }

    /** The persisted interior anchor, or a safe fallback when none has been saved yet. */
    private BlockPos anchorForDescent() {
        ensureBuildAnchor();
        return new BlockPos(progress.anchorX, progress.anchorY, progress.anchorZ);
    }

    /**
     * Records the player's current working position as the return anchor for stash trips. The guard
     * prevents a position at a distant stash from replacing the real build-site anchor.
     */
    private void rememberBuildAnchor() {
        if (mc.player == null || progress == null || region == null) return;
        BlockPos pos = mc.player.getBlockPos();
        if (distanceToRegion(pos) > 48.0) return;
        setBuildAnchor(pos, true);
    }

    /** Loads a persisted anchor, records the player's start position, or derives a safe fallback. */
    private void ensureBuildAnchor() {
        if (progress == null) return;
        if (progress.hasAnchor) return;
        if (mc.player != null && region != null && distanceToRegion(mc.player.getBlockPos()) <= 64.0) {
            setBuildAnchor(mc.player.getBlockPos(), true);
            return;
        }
        setBuildAnchor(deriveBuildAnchor(), true);
    }

    private void setBuildAnchor(BlockPos pos, boolean save) {
        if (progress == null || pos == null) return;
        progress.anchorX = pos.getX();
        progress.anchorY = pos.getY();
        progress.anchorZ = pos.getZ();
        progress.hasAnchor = true;
        if (save) saveProgress(true);
    }

    /** Finds a standing position near the centre of the build when no player position was saved. */
    private BlockPos deriveBuildAnchor() {
        int x = (region.minX() + region.maxX()) / 2;
        int z = (region.minZ() + region.maxZ()) / 2;
        if (mc.world == null) {
            return new BlockPos(x, MathHelper.clamp(region.maxY() + 2, -62, 318), z);
        }
        int bottom = mc.world.getBottomY();
        int top = Math.min(mc.world.getTopY(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, x, z), 319);
        int start = Math.min(top, Math.max(region.maxY() + 2, bottom + 2));
        for (int y = start; y > bottom + 1; y--) {
            BlockPos pos = new BlockPos(x, y, z);
            if (mc.world.isAir(pos) && mc.world.isAir(pos.up())
                    && !mc.world.getBlockState(pos.down()).isAir()) {
                return pos;
            }
        }
        return new BlockPos(x, MathHelper.clamp(region.minY(), bottom + 2, 318), z);
    }

    /**
     * True when the player stands inside the house footprint at a level the building logic can use.
     * A return flight lands on the ground floor; the interior stairs that lead to the working level
     * may not exist yet, so a failed climb must not discard a valid interior position.
     */
    private boolean insideBuildRegion(BlockPos pos) {
        if (pos == null || region == null) return false;
        if (pos.getX() < region.minX() || pos.getX() > region.maxX()) return false;
        if (pos.getZ() < region.minZ() || pos.getZ() > region.maxZ()) return false;
        return pos.getY() >= region.minY() - 2 && pos.getY() <= region.maxY() + 2;
    }

    private double distanceToRegion(BlockPos pos) {
        int x = Math.max(region.minX(), Math.min(region.maxX(), pos.getX()));
        int y = Math.max(region.minY(), Math.min(region.maxY(), pos.getY()));
        int z = Math.max(region.minZ(), Math.min(region.maxZ(), pos.getZ()));
        return Math.sqrt(pos.getSquaredDistance(new BlockPos(x, y, z)));
    }

    // ---------------------------------------------------------------------------------------------
    // Restocking and shulkers
    // ---------------------------------------------------------------------------------------------

    private boolean triggerRecovery(boolean layerEnd) {
        return triggerRecovery(layerEnd, false);
    }

    private boolean triggerRecovery(boolean layerEnd, boolean manual) {
        recoveryReason = "";
        if (manual) materialExhaustedUntil.clear();
        if (state != State.BUILDING) {
            recoveryReason = "the build is not in the building state";
            return false;
        }
        if (!layerEnd && progress.pending.isEmpty() && extraBlocks.isEmpty()) {
            recoveryReason = "nothing is missing";
            return false;
        }
        if (!manual && restockRetryAtTick > tickCounter) {
            recoveryReason = "waiting for the automatic retry cooldown ("
                    + Math.max(1, (restockRetryAtTick - tickCounter + 19) / 20) + "s)";
            return false;
        }

        // Every recovery path funnels through here: idle recovery, a failed state follow-up, an
        // unavailable position and a finished shulker cycle. Gating only retryIdleRecovery() left
        // markUnavailable() free to launch a trip in the same tick the player landed, so the
        // builder never used the haul it had just collected and simply flew back. A walk in
        // progress is progress too; restocking over it loses the route and repeats the trip.
        if (!manual) {
            if (layerMoving || levelTravel != null || doorTravel != null
                    || siteTravel != null || currentTravel != null) {
                recoveryReason = "a walk is still in progress";
                return false;
            }
            if (tickCounter < buildResumeAtTick) {
                recoveryReason = "letting the fresh haul build first";
                return false;
            }
            // Placements are still flowing, so the layer is not idle and a trip cannot add
            // anything yet. Ten seconds without a real placement is the honest "needs materials".
            if (lastPlacementTick > 0 && tickCounter - lastPlacementTick < 200) {
                recoveryReason = "placements are still flowing";
                return false;
            }
        }

        // Recovery takes ownership of movement. A layer walk or serial target that was still
        // running when the trip started would otherwise stay frozen while the state is
        // RESTOCKING/SHULKER, and after the return it would resume with a stale target/Baritone
        // goal and fail with "travel stalled" hundreds of blocks from the house.
        cancelLayerTravel();
        releaseLocalTarget();

        String shulkerItem = findShulkerCandidate();
        if (shulkerItem != null) {
            ShulkerService.Policy policy = shulkerPolicy();
            ShulkerService service = new ShulkerService();
            if (service.request(shulkerItem, policy)) {
                shulkerService = service;
                shulkerWanted = shulkerItem;
                state = State.SHULKER;
                statusDetail = "unloading shulker for " + shortId(shulkerItem);
                message("Unloading a carried shulker above the player for " + shortId(shulkerItem) + ".");
                return true;
            }
            shulkerRetryAt.put(shulkerItem, tickCounter + 600);
            message("Could not start shulker unloading: " + service.error());
        }

        Map<String, Integer> wanted = buildRestockWanted(layerEnd, manual);
        if (wanted.isEmpty()) {
            recoveryReason = layerWorkReady
                    ? "no layer material is actually short (inventory and shulkers already cover it)"
                    : "the current layer has no material needs";
            if (module.debug.get()) {
                SevenBuilderAddon.LOG.info(
                        "Restock not needed: wanted=0, layerNeeds={}, requiredRemaining={}, pending={}",
                        layerMaterialNeeds().size(), requiredRemaining.size(), progress.pending.size());
            }
            return false;
        }
        if (module.debug.get() || manual) {
            SevenBuilderAddon.LOG.info("Restock wanted {} material type(s): {}", wanted.size(),
                    previewWanted(wanted));
        } else {
            SevenBuilderAddon.LOG.info("Restock wanted {}: {}", wanted.size(), previewWanted(wanted));
        }
        // With a full inventory a stash trip can only help when some block stack can be deposited
        // at the container. Later-layer materials and genuine surplus over the current layer's
        // need count as room; if every slot holds a deficit of a material this layer still needs,
        // keep placing instead so those slots free themselves without a round trip.
        if (InventoryService.freeSlots() <= module.inventoryReserveSlots.get()
                && !RestockService.hasDepositCandidates(layerKeepMaterialNeeds())) {
            recoveryReason = "inventory is full of materials this layer still needs";
            statusDetail = "inventory full of materials this layer still needs; placing available blocks first";
            return false;
        }
        List<StorageEntry> stashes = StorageManager.get().enabledForRestock(currentDimension());
        // Rotate the starting stash across trips. Chests hold different material groups, and a
        // trip that fills every free slot at the first chest would otherwise never reach the
        // later ones, permanently starving whatever only they contain.
        if (stashes.size() > 1) {
            int shift = Math.floorMod(restockStashCursor, stashes.size());
            List<StorageEntry> rotated = new ArrayList<>(stashes.size());
            rotated.addAll(stashes.subList(shift, stashes.size()));
            rotated.addAll(stashes.subList(0, shift));
            stashes = rotated;
            restockStashCursor++;
        }
        if (stashes.isEmpty()) {
            recoveryReason = "no enabled storage waypoint is in " + currentDimension();
            if (module.debug.get()) {
                message("Materials are low but no enabled storage waypoint is in " + currentDimension() + ".");
            }
            return false;
        }
        if (!module.restockEnabled.get()) {
            recoveryReason = "restocking is disabled in the module settings";
            return false;
        }
        if (restockDisabled) {
            recoveryReason = "restocking is disabled for this job after the retry limit";
            return false;
        }
        if (restockRuns >= module.maxRestockAttempts.get()) {
            restockDisabled = true;
            recoveryReason = "maximum restock attempts (" + module.maxRestockAttempts.get() + ") reached";
            message("Restocking disabled for this job: max restock attempts reached.");
            return false;
        }

        // The player is at the build when a stash trip starts. Keep that exact working position so
        // the return trip can bring them back to it instead of an arbitrary point above the region.
        rememberBuildAnchor();

        RestockService service = new RestockService();
        if (service.start(wanted, stashes, restockPolicy())) {
            restockService = service;
            restockRuns++;
            restockRetryAtTick = 0;
            state = State.RESTOCKING;
            // The trip can last minutes; the layer stagnation timer must not include travel time.
            layerStagnationPending = -1;
            layerStagnationSince = tickCounter;
            statusDetail = "restocking " + wanted.size() + " materials";
            message("Restocking " + wanted.size() + " materials from " + stashes.size() + " storage waypoint(s).");
            return true;
        }
        restockRetryAtTick = tickCounter + 100;
        recoveryReason = "the trip could not start: " + service.error();
        message("Restock could not start: " + service.error());
        return false;
    }

    /** Short, bounded description of a restock request for the log. */
    private static String previewWanted(Map<String, Integer> wanted) {
        StringBuilder text = new StringBuilder();
        int shown = 0;
        for (Map.Entry<String, Integer> entry : wanted.entrySet()) {
            if (shown == 10) {
                text.append(", +").append(wanted.size() - shown).append(" more");
                break;
            }
            if (shown > 0) text.append(", ");
            text.append(entry.getKey()).append(' ').append(entry.getValue());
            shown++;
        }
        return text.toString();
    }

    private String findShulkerCandidate() {
        if (!module.unloadShulkers.get()) return null;
        for (String id : requiredRemaining.keySet()) {
            if (requiredRemaining.getOrDefault(id, 0) <= 0) continue;
            if (InventoryService.countBlocks(id) >= requiredRemaining.getOrDefault(id, 0)) continue;
            if (shulkerRetryAt.getOrDefault(id, 0L) > tickCounter) continue;
            for (InventoryService.ShulkerStack shulker : InventoryService.carriedShulkers()) {
                if (shulker.count(id) > 0) return id;
            }
        }
        return null;
    }

    private Map<String, Integer> buildRestockWanted(boolean layerEnd, boolean manual) {
        Map<String, Integer> wanted = new LinkedHashMap<>();
        Map<String, Integer> shulkerStock = InventoryService.shulkerContentsCounts();

        // Restock what this layer still needs, not every remaining schematic item at once. Asking
        // for the whole house fills the inventory with late-game blocks and starves the layer that
        // is actually being built, which previously caused a restock trip every few seconds.
        Map<String, Integer> layerNeeds = layerMaterialNeeds();
        // Only fall back to the whole remaining schematic at the very end (waiting for leftover
        // materials) or for an explicit manual restock. While a layer is being built, an empty
        // layerNeeds map only means the layer is not loaded yet or has no current shortage; using
        // requiredRemaining there launched a round trip for every type in the house.
        boolean endOfSchematic = layerIndex >= layers.size();
        Map<String, Integer> source = layerNeeds.isEmpty()
                ? (manual || endOfSchematic ? requiredRemaining : Map.of())
                : layerNeeds;
        int threshold = Math.max(0, module.restockThreshold.get());
        int stackTarget = Math.max(1, module.restockTargetStacks.get()) * 64;
        for (Map.Entry<String, Integer> entry : source.entrySet()) {
            String id = BlockKey.normalise(entry.getKey());
            int need = entry.getValue();
            int global = requiredRemaining.getOrDefault(id, 0);
            if (global > 0) need = Math.min(need, global);
            if (need <= 0) continue;
            // Containers that genuinely have none of this type are not worth another round trip.
            // The positions stay pending and are reported honestly; a manual .autob restock clears
            // the mark immediately.
            if (!manual) {
                Long until = materialExhaustedUntil.get(id);
                if (until != null && until > tickCounter) continue;
            }
            int loose = InventoryService.countBlocks(id);
            int inShulkers = shulkerStock.getOrDefault(id, 0);
            int available = loose + inShulkers;
            // Top up to the configured stack target (default two stacks), capped by what the whole
            // build still needs. A layer-only target of two items sent the player on a separate
            // Elytra round trip for every scarce type on the floor (observed: farmland 1,
            // spruce_door 2, andesite 2). The restocker withdraws whole stacks anyway, so asking
            // for the real buffer costs nothing extra and lets the next layers run without a trip.
            int target = Math.min(global, Math.max(need, stackTarget));
            // A type whose entire remaining supply fits in the buffer is fetched up to its global
            // remainder as soon as it is short, even when this layer still has enough of it.
            // Otherwise every scarce type on the floor (farmland 1, spruce_door 5, gray_carpet 1)
            // became short at a different moment and forced its own Elytra round trip; the run
            // spent most of its time travelling for one item. Scarce types are now carried along
            // on whichever trip happens next, so a single flight fetches all of them.
            boolean scarce = global <= stackTarget;
            if (available >= (scarce ? target : need)) continue;
            int lowMark = Math.min(target, Math.max(threshold, 1));
            boolean low = available < lowMark || available <= module.emergencyThreshold.get();
            boolean belowThreshold = layerEnd && module.restockAtLayerEnd.get()
                    && available < threshold;
            if (!low && !belowThreshold) continue;
            int amount = Math.max(0, target - available);
            if (amount > 0) wanted.put(id, amount);
        }

        // A position from an earlier layer can run out of its item after it was completed once
        // (for example a door broken for a state correction). The current layer's needs do not
        // mention it, so merge every genuinely missing item that still has a pending work entry
        // and a counted requirement. This is what turns "Waiting for ... (no loose spruce_door)"
        // into a real stash trip instead of an endless wait.
        for (Work item : work.values()) {
            if (item.itemId == null || item.expected == null) continue;
            int global = requiredRemaining.getOrDefault(item.itemId, 0);
            if (global <= 0) continue;
            if (InventoryService.countBlocks(item.itemId) > 0) continue;
            int target = Math.min(global, Math.max(1, stackTarget));
            wanted.merge(item.itemId, target, Math::max);
        }

        // Keep a single trip small enough that the first chest can satisfy it. Requesting 31 types
        // and two stacks each filled the 36-slot inventory before the later types were reached,
        // so every trip ended with "inventory full during withdrawal" and toured all ten chests.
        wanted = capWantedToCapacity(wanted);

        // Follow-up tools are not schematic materials but the saved state cannot be completed
        // without them (flint and steel, a water bucket, lectern books, brewing bottles).
        for (Map.Entry<String, Integer> tool : followUpToolNeeds().entrySet()) {
            int have = InventoryService.countItem(tool.getKey());
            int need = tool.getValue() - have;
            if (need > 0) wanted.merge(tool.getKey(), need, Integer::sum);
        }

        // Elytra travel needs a real supply of rockets. They are a travel consumable, not a
        // schematic material, so they are added separately and never deposited by makeRoom()
        // (which only moves block items). Do not launch a trip solely to top up the reserve: a
        // chest run for nothing but rockets reports "stashes exhausted", keeps the builder idle
        // for ten minutes and wastes a full Elytra round trip. Top up whenever a trip is already
        // happening for build materials or tools, and only force a trip when the supply is
        // genuinely dangerous.
        int rocketReserve = module.elytraFireworkReserve.get();
        if (rocketReserve > 0 && restockUsesElytra()) {
            int have = InventoryService.countItem(Items.FIREWORK_ROCKET);
            if (have < rocketReserve && (!wanted.isEmpty() || have < 8)) {
                wanted.put("minecraft:firework_rocket", rocketReserve - have);
            }
        }
        return wanted;
    }

    /**
     * Bounds one restock request to what a single chest stop can realistically carry. Types the
     * player has none of come first, followed by the smallest deficits, and when more types than
     * slots are missing every selected type is trimmed to one stack. Later trips fetch the rest,
     * which is far cheaper than touring all ten chests with a full inventory on every trip.
     */
    private Map<String, Integer> capWantedToCapacity(Map<String, Integer> wanted) {
        if (wanted.isEmpty()) return wanted;
        int free = InventoryService.freeSlots();
        int reserve = Math.max(0, module.inventoryReserveSlots.get());
        // makeRoom() can open roughly a dozen slots by depositing later-layer stacks. Keep the
        // request within that envelope even when the inventory is currently full.
        int capacity = Math.max(8, Math.min(24, free - reserve));
        if (wanted.size() <= capacity) return wanted;
        List<Map.Entry<String, Integer>> entries = new ArrayList<>(wanted.entrySet());
        entries.sort(Comparator
                .comparingInt((Map.Entry<String, Integer> entry) ->
                        InventoryService.countBlocks(entry.getKey()) <= 0 ? 0 : 1)
                .thenComparingInt(entry -> entry.getValue()));
        Map<String, Integer> capped = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : entries) {
            if (capped.size() >= capacity) break;
            capped.put(entry.getKey(), Math.min(entry.getValue(), 64));
        }
        if (module.debug.get()) {
            SevenBuilderAddon.LOG.info(
                    "Capped restock request from {} to {} type(s) ({} free slots, reserve {})",
                    wanted.size(), capped.size(), free, reserve);
        }
        return capped;
    }

    /**
     * Tools consumed by state follow-ups on the current layer. Only counts positions whose real
     * world state is still missing the interaction, so a just-finished candle/lectern does not
     * cause another pointless stash trip while its verification is in flight.
     */
    private Map<String, Integer> followUpToolNeeds() {
        Map<String, Integer> needs = new LinkedHashMap<>();
        if (!layerWorkReady || mc.world == null) return needs;
        for (LayerEntry entry : layerWork) {
            if (entry.completed || entry.ignored || entry.failed) continue;
            BlockState expected = entry.expected;
            if (expected == null) continue;
            BlockState actual = mc.world.getBlockState(entry.pos);
            String id = McStates.blockId(expected.getBlock());

            // Only an already placed but unlit candle needs the lighter. Counting every pending
            // candle requested a separate flint-and-steel per position even though one tool can
            // light the whole layer, which launched pointless stash trips before the candles were
            // even placed. The tool is reusable, so one is enough for the whole layer.
            if (id != null && id.endsWith("_candle")
                    && expected.contains(Properties.LIT) && expected.get(Properties.LIT)
                    && actual.contains(Properties.LIT) && !actual.get(Properties.LIT)) {
                needs.put("minecraft:flint_and_steel", 1);
            }
            if (expected.contains(Properties.WATERLOGGED) && expected.get(Properties.WATERLOGGED)
                    && (!actual.contains(Properties.WATERLOGGED)
                        || !actual.get(Properties.WATERLOGGED))) {
                needs.merge("minecraft:water_bucket", 1, Integer::sum);
            }
            if ("minecraft:lectern".equals(id)
                    && expected.contains(Properties.HAS_BOOK) && expected.get(Properties.HAS_BOOK)
                    && (!actual.contains(Properties.HAS_BOOK) || !actual.get(Properties.HAS_BOOK))) {
                needs.merge("minecraft:writable_book", 1, Integer::sum);
            }
            if ("minecraft:brewing_stand".equals(id)) {
                int missing = StatePlacementAdvisor.bottleMask(expected)
                        & ~StatePlacementAdvisor.bottleMask(actual);
                int count = Integer.bitCount(missing);
                if (count > 0) needs.merge("minecraft:glass_bottle", count, Integer::sum);
            }
            if ("minecraft:sweet_berry_bush".equals(id)
                    && expected.contains(Properties.AGE_3) && actual.contains(Properties.AGE_3)) {
                int missing = expected.get(Properties.AGE_3) - actual.get(Properties.AGE_3);
                if (missing > 0) needs.merge("minecraft:bone_meal", missing, Integer::sum);
            }
        }
        return needs;
    }

    /**
     * True when at least one enabled storage round trip would be long enough for the configured
     * travel mode to select elytra. A WALK-only profile deliberately requests no rockets.
     */
    private boolean restockUsesElytra() {
        TravelMode mode = module.travelMode.get();
        if (mode == TravelMode.WALK) return false;
        if (mode == TravelMode.ELYTRA) return true;
        if (mc.player == null) return false;
        double min = Math.max(1.0, module.elytraMinDistance.get());
        Vec3d pos = mc.player.getPos();
        for (StorageEntry entry : StorageManager.get().enabledForRestock(currentDimension())) {
            if (pos.distanceTo(Vec3d.ofCenter(entry.pos())) >= min) return true;
        }
        return false;
    }

    /** Item counts still required by the current layer's pending positions. */
    private Map<String, Integer> layerMaterialNeeds() {
        return layerMaterialNeeds(false);
    }

    /**
     * Item counts the current layer and its lower-layer repair carry must not lose while making
     * room in a storage screen. This deliberately includes positions whose movement is currently
     * deferred: the trip planner skips them, but the deposit logic must not. Observed live: a
     * polished-blackstone-button request was collected, the button position was deferred after a
     * failed walk, the next restock asked only for andesite, and the button stack was deposited as
     * "unrelated". The moment its defer expired the builder requested the same buttons again and
     * flew a second round trip. Keeping deferred positions in the deposit keep-set breaks that
     * loop without re-enabling restock requests for unreachable work.
     */
    private Map<String, Integer> layerKeepMaterialNeeds() {
        return layerMaterialNeeds(true);
    }

    private Map<String, Integer> layerMaterialNeeds(boolean includeDeferred) {
        Map<String, Integer> needs = new LinkedHashMap<>();
        if (!layerWorkReady) return needs;
        for (LayerEntry entry : layerWork) {
            if (entry.completed || entry.ignored || entry.failed) continue;
            // Do not launch a multi-minute stash trip for a position the scheduler is currently
            // refusing to walk to. Unreachable balcony cells keep moveFailedAt set for minutes;
            // counting their materials here made every failed walk immediately request a restock,
            // and each completed trip reset the layer's stagnation clock. The item still counts in
            // requiredRemaining for global sizing; only this layer's trip request skips it. The
            // deposit keep-set passes includeDeferred=true so carried materials are never dumped.
            if (!includeDeferred && entry.moveFailedAt > tickCounter) continue;
            // An open-only door/trapdoor/fence-gate mismatch needs a right-click, not a new item.
            // Counting its placement item here launched a restock trip for doors that were already
            // standing in the world and only needed to be toggled.
            boolean openOnly = mc.world != null
                    && McStates.isOpenOnlyMismatch(entry.expected, mc.world.getBlockState(entry.pos));
            // placementItems() contains every item a position really consumes (including all
            // candles of a candles=2..4 block, both slabs of a double slab, and flower pot + plant
            // for a potted plant). Derived door/bed halves correctly return no items.
            if (!openOnly) {
                for (Map.Entry<String, Integer> item : McStates.placementItems(entry.expected).entrySet()) {
                    if (item.getValue() > 0) needs.merge(item.getKey(), item.getValue(), Integer::sum);
                }
            }
            // A derived upper half whose base is missing or has the wrong type can only be fixed
            // by rebuilding the base. That base was already counted as completed when it was
            // first placed, so requiredRemaining may no longer contain its item; request it here
            // explicitly. An open-only mismatch is repaired by a toggle and needs no item.
            if (entry.derivedHalf && entry.basePacked != Long.MIN_VALUE && entry.basePos != null
                    && mc.world != null) {
                BlockState baseExpected = entry.baseExpected != null
                        ? entry.baseExpected : LitematicaBridge.expectedState(entry.basePos);
                if (baseExpected != null) {
                    BlockState actualUpper = mc.world.getBlockState(entry.pos);
                    BlockState actualBase = mc.world.getBlockState(entry.basePos);
                    MismatchDecision upperDecision = classify(entry.expected, actualUpper, entry.packed);
                    MismatchDecision baseDecision = classify(baseExpected, actualBase, entry.basePacked);
                    boolean togglesOpen = McStates.isOpenOnlyMismatch(entry.expected, actualUpper);
                    if (!togglesOpen && (upperDecision.kind() != MismatchKind.NONE
                            || baseDecision.kind() != MismatchKind.NONE)) {
                        for (Map.Entry<String, Integer> item
                                : McStates.placementItems(baseExpected).entrySet()) {
                            if (item.getValue() > 0) {
                                needs.merge(item.getKey(), item.getValue(), Integer::sum);
                            }
                        }
                    }
                }
            }
        }
        return needs;
    }

    private RestockService.Policy restockPolicy() {
        return new RestockService.Policy(
                module.travelMode.get(),
                module.travelTimeoutTicks.get(),
                module.travelRetries.get(),
                module.travelStallGraceTicks.get(),
                module.arrivalDistance.get(),
                module.acceptBaritoneElytraTerms.get(),
                module.elytraMinDistance.get(),
                module.stashRadius.get(),
                module.containerOpenTimeoutTicks.get(),
                module.withdrawPerTick.get(),
                module.inventoryReserveSlots.get(),
                module.restockShulkers.get(),
                module.maxCarriedShulkers.get(),
                module.twoStackThreshold.get(),
                module.preferredShulkerFill.get(),
                module.preferFullShulkers.get(),
                module.preferPartialShulkers.get(),
                module.exactStackCollection.get(),
                module.preferExactStackCollection.get(),
                module.materialPriority.get(),
                // Deposit safety uses the full current-layer/repair keep-set, including positions
                // whose walk is temporarily deferred. The trip planner still uses the filtered
                // layerMaterialNeeds(), so unreachable work does not trigger flights by itself.
                layerKeepMaterialNeeds()
        );
    }

    private ShulkerService.Policy shulkerPolicy() {
        return new ShulkerService.Policy(
                module.shulkerAboveHead.get(),
                module.shulkerFallback.get(),
                module.containerOpenTimeoutTicks.get(),
                module.shulkerPlaceRetries.get(),
                module.shulkerPickupTimeoutTicks.get(),
                module.inventoryReserveSlots.get(),
                module.breakTimeoutTicks.get()
        );
    }

    private void tickRestock() {
        if (restockService == null) {
            state = State.BUILDING;
            return;
        }
        if (restockService.isActive()) {
            restockService.tick(restockPolicy());
            RestockService.Phase phase = restockService.phase();
            statusDetail = "restock: " + phase.name().toLowerCase(Locale.ROOT).replace('_', ' ')
                    + (restockService.message().isEmpty() ? "" : " - " + restockService.message());
            if (restockService.isActive()) return;
        }
        boolean success = restockService.wasSuccessful();
        Map<String, Integer> collected = restockService.collected();
        String summary = restockService.message();
        if (!success && !restockService.error().isEmpty()) summary = restockService.error();
        int collectedItems = 0;
        for (int count : collected.values()) collectedItems += Math.max(0, count);
        for (int count : restockService.shulkerCredit().values()) {
            collectedItems += Math.max(0, count);
        }
        boolean collectedSomething = collectedItems > 0;
        boolean partial = !success && collectedSomething;
        // Remember which requested types the containers simply do not hold. Without this, an
        // absent material (campfire, cracked deepslate tiles) launches a full Elytra round trip
        // every few minutes forever and every trip returns the same answer.
        if (!success) {
            Map<String, Integer> offered = restockService.offered();
            for (Map.Entry<String, Integer> entry : restockService.remaining().entrySet()) {
                String id = BlockKey.normalise(entry.getKey());
                int got = collected.getOrDefault(entry.getKey(), collected.getOrDefault(id, 0))
                        + restockService.shulkerCredit().getOrDefault(entry.getKey(),
                          restockService.shulkerCredit().getOrDefault(id, 0));
                if (got > 0 || entry.getValue() <= 0) {
                    materialExhaustedUntil.remove(id);
                } else if (offered.getOrDefault(id, 0) > 0) {
                    // The chests did hold this material, but the inventory ran out of room (or the
                    // withdrawal stopped early). It is not exhausted: flying back later can still
                    // collect it, so never hide it behind the ten-minute absent-material backoff.
                    materialExhaustedUntil.remove(id);
                } else {
                    materialExhaustedUntil.put(id, tickCounter + 600L * 20L);
                }
            }
        }
        message("Restock finished: " + summary
                + (partial ? " (partial haul: " + collectedItems + " item(s))" : ""));
        restockService = null;
        state = State.BUILDING;
        // The trip and the return flight are not layer-building time. Start a fresh stagnation
        // window so the first post-haul positions are not parked before they can be attempted.
        layerStagnationPending = -1;
        layerStagnationSince = tickCounter;
        // A stash trip changes the situation: give the return-to-build-site travel a fresh chance
        // instead of resuming construction from a distant landing point.
        siteTravelFailed = false;
        invalidateLooseCache();
        if (success || partial) {
            // A useful haul means a previously failed carried-shulker item may be worth retrying;
            // nothing in that set is authoritative any more. A partial haul also gives the layer
            // new materials even though the whole request was not satisfied.
            shulkerRetryAt.clear();
        }
        refreshMaterialPlan();
        reschedulePendingWork(success || partial);
        if (success) {
            statusDetail = "restock complete";
        } else if (partial) {
            // Do not treat a full-inventory partial haul as exhaustion. The player now carries
            // real materials; build with them before flying back. A short delay lets the layer
            // consume the haul, and the normal idle-recovery hook starts the next trip if needed.
            restockRetryAtTick = tickCounter + 100;
            statusDetail = "partial restock: collected " + collectedItems + " item(s)";
        } else {
            long cooldownSeconds = module.unavailableRecheckSeconds.get();
            // A full sweep that found nothing useful will not magically change by flying 500 blocks
            // again two minutes later. Back off hard for absent materials; manual `.autob restock`
            // still bypasses this, and a later successful trip clears the state normally.
            if (summary.contains("stashes exhausted")) {
                // Distinguish "the chests were searched and are empty" from "a chest could not be
                // opened this time". The former deserves a long backoff; the latter is transient
                // and should be retried soon because the materials are probably still there.
                boolean transientFailure = summary.contains("could not open")
                        || summary.contains("did not open")
                        || summary.contains("could not approach")
                        || summary.contains("could not reach")
                        || summary.contains("could not travel")
                        || summary.contains("travel failed")
                        || summary.contains("container closed");
                if (transientFailure) {
                    cooldownSeconds = Math.min(cooldownSeconds, 60L);
                    message("A storage container failed transiently; retrying in "
                            + cooldownSeconds + "s (use .autob restock to retry now).");
                } else {
                    cooldownSeconds = Math.max(cooldownSeconds, 600L);
                    message("Storage has none of the remaining materials; not retrying for "
                            + (cooldownSeconds / 60) + " minutes (use .autob restock to retry now).");
                }
            } else {
                cooldownSeconds = Math.min(cooldownSeconds, 60L);
                message("Restock failed: " + summary + "; retrying in "
                        + cooldownSeconds + "s (use .autob restock to retry now).");
            }
            restockRetryAtTick = tickCounter + Math.max(20L, cooldownSeconds * 20L);
            statusDetail = "restock failed; retry in " + cooldownSeconds + "s";
        }
        // Deliberately no immediate triggerRecovery() here. Starting another stash trip before the
        // player has spent the freshly collected materials caused chained Elytra round trips. The
        // layer loop resumes; retryIdleRecovery() requests the next trip only if nothing can be
        // placed and the cooldown has expired.
    }

    /**
     * Pending positions must be retried after a restock or shulker cycle. Without this, the
     * end-of-build wait can see pending work but has no due entries and would wait forever.
     */
    private void reschedulePendingWork(boolean resetChecks) {
        // A restock exists to feed the positions that were waiting for materials. Setting a new
        // future due here parked every pending position for the full unavailable-recheck
        // interval: the builder landed, refused every walk for five minutes and launched the next
        // trip, so the haul was never used. Clear the backoff instead; the next scheduler pass is
        // allowed to place or walk immediately.
        unavailableDue.clear();
        if (resetChecks) unavailableChecks.clear();
    }

    private void tickShulker() {
        if (shulkerService == null) {
            state = State.BUILDING;
            return;
        }
        if (shulkerService.isActive()) {
            shulkerService.tick(shulkerPolicy());
            statusDetail = "shulker: " + shulkerService.phase().name().toLowerCase(Locale.ROOT).replace('_', ' ');
            if (shulkerService.isActive()) return;
        }
        boolean success = shulkerService.wasSuccessful();
        String error = shulkerService.error();
        if (success) {
            if (shulkerWanted != null) shulkerRetryAt.remove(shulkerWanted);
            message("Shulker unloaded and recovered.");
        } else {
            if (shulkerWanted != null) shulkerRetryAt.put(shulkerWanted, tickCounter + 600);
            message("Shulker unloading failed: " + error);
        }
        shulkerService = null;
        shulkerWanted = null;
        state = State.BUILDING;
        invalidateLooseCache();
        refreshMaterialPlan();
        reschedulePendingWork(success);
        if (!success) {
            restockRetryAtTick = tickCounter
                    + Math.max(20L, module.unavailableRecheckSeconds.get() * 20L);
        }
        if (userPaused || !pauseReason.isEmpty()) {
            statusDetail = "shulker cycle finished; still paused";
            return;
        }
        if (!triggerRecovery(false)) statusDetail = "building";
    }

    // ---------------------------------------------------------------------------------------------
    // Rules and progress
    // ---------------------------------------------------------------------------------------------

    private void buildRules(boolean force) {
        if (!force && !rulesDirty) return;
        if (!force && System.currentTimeMillis() - lastRulesBuildMs < 500L) return;
        CorrectionRules.Builder builder = CorrectionRules.builder()
                .defaultTypeAction(module.defaultTypeAction.get())
                .defaultStateAction(module.defaultStateAction.get())
                .defaultExtraAction(module.defaultExtraAction.get())
                .extraRemovalEnabled(module.removeExtraBlocks.get())
                .protectContainers(module.protectContainers.get())
                .containerProtectionExempt(ctx -> isSchematicCellWithEmptyInventory(new BlockPos(
                        PositionCodec.unpackX(ctx.packedPosition()),
                        PositionCodec.unpackY(ctx.packedPosition()),
                        PositionCodec.unpackZ(ctx.packedPosition()))))
                .protectedBlocks(blockIds(module.protectedBlocks.get()).toArray(String[]::new))
                .ignoredTypeBlocks(blockIds(module.ignoreTypeBlocks.get()).toArray(String[]::new))
                .alwaysReplaceBlocks(blockIds(module.alwaysReplaceBlocks.get()).toArray(String[]::new))
                .ignoredStateBlocks(blockIds(module.ignoreStateBlocks.get()).toArray(String[]::new))
                .alwaysCorrectStateBlocks(blockIds(module.alwaysCorrectStateBlocks.get()).toArray(String[]::new))
                .ignoredExtraBlocks(blockIds(module.extraBlockIgnore.get()).toArray(String[]::new))
                .globalIgnoredProperties(module.ignoredProperties.get().toArray(new String[0]))
                .globalRequiredProperties(module.requiredProperties.get().toArray(new String[0]))
                .sessionRules(CorrectionRuleParser.parseScope(module.sessionRule.get()));

        for (Map.Entry<String, ScopeRules> entry : CorrectionRuleParser
                .parseSchematicRules(module.schematicRules.get()).entrySet()) {
            builder.schematicRules(entry.getKey(), entry.getValue());
        }
        for (Map.Entry<Integer, ScopeRules> entry : CorrectionRuleParser
                .parseLayerRules(module.layerRules.get()).entrySet()) {
            builder.layerRules(entry.getKey(), entry.getValue());
        }
        for (Map.Entry<String, ScopeRules> entry : CorrectionRuleParser
                .parseBlockRules(module.blockCorrectionRules.get()).entrySet()) {
            builder.blockRules(entry.getKey(), entry.getValue());
        }
        for (Map.Entry<BlockCategory, ScopeRules> entry : CorrectionRuleParser
                .parseCategoryRules(module.categoryCorrectionRules.get()).entrySet()) {
            builder.categoryRules(entry.getKey(), entry.getValue());
        }
        for (CorrectionRuleParser.BlockPropertyRule rule : CorrectionRuleParser
                .parseBlockPropertyRules(module.blockPropertyRules.get())) {
            builder.blockPropertyRule(rule.blockId(), rule.property(), rule.mode());
        }
        builder.protectedPositions(CorrectionRuleParser.parseProtectedPositions(
                module.protectedPositions.get(), currentDimension()));

        rules = builder.build();
        placementRules = PlacementRules.parse(module.placementRules.get());
        rulesDirty = false;
        lastRulesBuildMs = System.currentTimeMillis();
    }

    /**
     * Covers that still let enough light through for grass to stay green. Partial covers such as
     * stairs are not in this list: they shade the cell enough that vanilla converts the grass to
     * dirt, so those cells are reported as environment conversions instead of being re-planted.
     * This mirrors {@code is_opaque_cover} in tools/verify_house_world.py.
     */
    private static final Set<String> GRASS_CLEAR_COVERS = Set.of(
            "minecraft:air", "minecraft:cave_air", "minecraft:void_air", "minecraft:water",
            "minecraft:torch", "minecraft:wall_torch", "minecraft:lantern",
            "minecraft:soul_lantern", "minecraft:flower_pot", "minecraft:brewing_stand",
            "minecraft:ladder", "minecraft:vine");

    private static final String[] GRASS_CLEAR_COVER_SUFFIXES = {
            "_glass", "_glass_pane", "_leaves", "_slab", "_trapdoor", "_fence", "_fence_gate",
            "_wall", "_pane", "_carpet", "_button", "_pressure_plate", "_torch", "_sign",
            "_banner", "_door", "_bed", "_candle", "_chain"};

    private static boolean isGrassCover(BlockState aboveState) {
        if (aboveState.isAir()) return false;
        String id = Registries.BLOCK.getId(aboveState.getBlock()).toString();
        if (GRASS_CLEAR_COVERS.contains(id)) return false;
        int colon = id.indexOf(':');
        String path = colon >= 0 ? id.substring(colon + 1) : id;
        for (String suffix : GRASS_CLEAR_COVER_SUFFIXES) {
            if (path.endsWith(suffix)) return false;
        }
        return true;
    }

    private MismatchDecision classify(BlockState expected, BlockState actual, long packed) {
        if (rules == null) buildRules(true);
        // A grass block under an opaque cover cannot stay grass: vanilla SpreadableBlock converts
        // it to dirt on a random tick. The schematic captured such cells as grass, but no placement
        // can keep that state while the house floor is above it. Report the environment conversion
        // as ignored instead of breaking and replacing the same cell forever.
        if (expected.getBlock() == Blocks.GRASS_BLOCK && actual.getBlock() == Blocks.DIRT
                && mc.world != null) {
            BlockPos above = new BlockPos(PositionCodec.unpackX(packed),
                    PositionCodec.unpackY(packed) + 1, PositionCodec.unpackZ(packed));
            BlockState aboveState = mc.world.getBlockState(above);
            if (aboveState.getOpacity(mc.world, above) >= 15 || isGrassCover(aboveState)) {
                return new MismatchDecision(MismatchKind.TYPE_MISMATCH, MismatchAction.IGNORE,
                        Set.of(), Set.of(), "grass block converted to dirt under an opaque cover");
            }
        }
        StateSignature expectedSig = McStates.signature(expected);
        StateSignature actualSig = McStates.signature(actual);
        if (expectedSig == null) return MismatchDecision.none();
        if (actualSig == null) actualSig = StateSignature.of("minecraft:air");
        RuleContext context = new RuleContext(expectedSig.block(),
                BlockCategory.fromId(expectedSig.block().id()), schematicName(),
                layerCoordinate(packed), sessionKey, packed);
        return rules.classify(expectedSig, actualSig, context);
    }

    private MismatchDecision classifyAir(BlockState actual, BlockPos pos) {
        if (rules == null) buildRules(true);
        StateSignature expected = StateSignature.of("minecraft:air");
        StateSignature actualSig = McStates.signature(actual);
        if (actualSig == null) return MismatchDecision.none();
        // An empty shulker box is a recoverable artifact of the builder's own restock cycle, not a
        // user container that must be protected. Returning REMOVE here lets the normal extra-block
        // path break it with the pickaxe and pick the box back up; non-empty shulkers still hit the
        // container protection below and are left untouched.
        if (actual.getBlock() instanceof ShulkerBoxBlock && isShulkerEmpty(pos)) {
            return new MismatchDecision(MismatchKind.EXTRA, MismatchAction.REMOVE,
                    Set.of(), Set.of(), "empty shulker box left by a restock cycle");
        }
        long packed = PositionCodec.pack(pos.getX(), pos.getY(), pos.getZ());
        RuleContext context = new RuleContext(expected.block(), BlockCategory.fromId(expected.block().id()),
                schematicName(), layerCoordinate(packed), sessionKey, packed);
        return rules.classify(expected, actualSig, context);
    }

    private int layerCoordinate(long packed) {
        return switch (module.layerAxis.get()) {
            case X -> PositionCodec.unpackX(packed);
            case Y -> PositionCodec.unpackY(packed);
            case Z -> PositionCodec.unpackZ(packed);
        };
    }

    private PlacementMethod resolvePlacementMethod(BlockState expected) {
        if (expected == null) return module.placementMethod.get();
        String id = McStates.blockId(expected.getBlock());
        return placementRules.resolve(id, BlockCategory.fromId(id), module.placementMethod.get());
    }

    private boolean isForbiddenBreak(BlockState state, BlockPos pos) {
        if (state == null || state.isAir() || state.isReplaceable()) return false;
        if (state.getHardness(mc.world, pos) < 0) return true;
        // A non-empty shulker must never be broken by the builder, even when the user disables the
        // general container/block-entity protections. The box may only be broken after its contents
        // have been verified empty.
        if (state.getBlock() instanceof ShulkerBoxBlock) {
            if (!isShulkerEmpty(pos)) return true;
            // An empty box can be recovered safely even when container protection is on. This is
            // what lets a failed restock cycle clean up the box it placed instead of leaving a
            // permanent extra block in the build.
            return false;
        }
        boolean schematicCell = isSchematicCellWithEmptyInventory(pos);
        if (module.protectBlockEntities.get() && state.hasBlockEntity() && !schematicCell) return true;
        if (module.protectContainers.get()) {
            BlockCategory category = BlockCategory.fromId(McStates.blockId(state.getBlock()));
            if ((category == BlockCategory.CONTAINER || category == BlockCategory.SHULKER)
                    && !schematicCell) return true;
        }
        return false;
    }

    /**
     * True when this position belongs to the schematic (the expected state is not air) and the
     * actual block entity holds no items. A schematic chest, barrel, sign or campfire that was
     * placed with the wrong state must be breakable for correction; a container with player items
     * stays protected even inside the build region.
     */
    private boolean isSchematicCellWithEmptyInventory(BlockPos pos) {
        if (mc.world == null || pos == null) return false;
        BlockState expected = LitematicaBridge.expectedState(pos);
        if (expected == null || expected.isAir()) return false;
        if (mc.world.getBlockEntity(pos) instanceof Inventory inventory) {
            for (int i = 0; i < inventory.size(); i++) {
                if (!inventory.getStack(i).isEmpty()) return false;
            }
        }
        return true;
    }

    /** True only when the shulker's real block-entity inventory is present and empty. */
    private boolean isShulkerEmpty(BlockPos pos) {
        if (mc.world == null || pos == null) return false;
        if (!(mc.world.getBlockEntity(pos) instanceof Inventory inventory)) return false;
        for (int i = 0; i < inventory.size(); i++) {
            if (!inventory.getStack(i).isEmpty()) return false;
        }
        return true;
    }

    private String currentDimension() {
        return mc.world == null ? "" : mc.world.getRegistryKey().getValue().toString();
    }

    private Box3i resolveRegion() {
        Box3i bounds = snapshot.boundingBox();
        BuildMode mode = module.mode.get();
        LayerAxis axis = module.layerAxis.get();
        if (mode == BuildMode.FULL_SCHEMATIC) return bounds;
        if (mode == BuildMode.SELECTED_REGION) {
            String selected = snapshot.selectedSubRegion();
            Box3i selectedBox = selected.isEmpty() ? null : snapshot.subRegions().get(selected);
            if (selectedBox == null) {
                failStart("selected-region mode needs a selected Litematica sub-region (selected: '"
                        + selected + "')");
                return null;
            }
            return selectedBox;
        }
        int min = LayerPlanner.min(bounds, axis);
        int max = LayerPlanner.max(bounds, axis);
        if (mode == BuildMode.SINGLE_LAYER) {
            int requested = module.layerCoordinate.get();
            int coordinate = LayerPlanner.clampCoordinate(bounds, axis, requested);
            if (coordinate != requested) {
                module.layerCoordinate.set(coordinate);
                startWarning = "Layer coordinate " + requested + " is outside the schematic range "
                        + min + ".." + max + " on " + axis + "; using " + coordinate
                        + " instead of blocking the build.";
            }
            return LayerPlanner.layerBox(bounds, axis, coordinate);
        }

        int requestedStart = module.layerStart.get();
        int requestedEnd = module.layerEnd.get();
        LayerPlanner.Range range = LayerPlanner.clampRange(bounds, axis, requestedStart, requestedEnd);
        if (range.adjusted()) {
            module.layerStart.set(range.start());
            module.layerEnd.set(range.end());
            startWarning = "Layer range " + Math.min(requestedStart, requestedEnd) + ".."
                    + Math.max(requestedStart, requestedEnd) + " was clamped to "
                    + range.start() + ".." + range.end() + " (schematic range " + min + ".."
                    + max + " on " + axis + ").";
        }
        return switch (axis) {
            case Y -> new Box3i(bounds.minX(), range.start(), bounds.minZ(),
                    bounds.maxX(), range.end(), bounds.maxZ());
            case X -> new Box3i(range.start(), bounds.minY(), bounds.minZ(),
                    range.end(), bounds.maxY(), bounds.maxZ());
            case Z -> new Box3i(bounds.minX(), bounds.minY(), range.start(),
                    bounds.maxX(), bounds.maxY(), range.end());
        };
    }

    private String buildSessionKey() {
        BlockPos origin = snapshot.origin();
        return schematicName() + "@" + origin.getX() + "," + origin.getY() + "," + origin.getZ()
                + "|" + currentDimension() + "|" + region + "|" + module.mode.get().name()
                + "|" + module.layerAxis.get().name()
                + "|" + snapshot.rotation() + "|" + snapshot.mirror()
                + "|" + snapshot.fileHash();
    }

    private void initialiseProgressMetadata() {
        progress.schematicName = schematicName();
        progress.schematicHash = snapshot.fileHash();
        progress.rotation = snapshot.rotation();
        progress.mirror = snapshot.mirror();
        progress.layerAxis = module.layerAxis.get().name();
        progress.dimension = currentDimension();
        progress.mode = module.mode.get().name();
        progress.originX = snapshot.origin().getX();
        progress.originY = snapshot.origin().getY();
        progress.originZ = snapshot.origin().getZ();
        progress.minX = region.minX();
        progress.minY = region.minY();
        progress.minZ = region.minZ();
        progress.maxX = region.maxX();
        progress.maxY = region.maxY();
        progress.maxZ = region.maxZ();
        progress.layerStart = layers.isEmpty() ? 0 : layers.getFirst();
        progress.layerEnd = layers.isEmpty() ? 0 : layers.getLast();
        progress.updatedAt = System.currentTimeMillis();
        store.markDirty();
    }

    private void loadStore() {
        if (store != null) return;
        store = new ProgressStore(progressFile);
        try {
            store.load();
        } catch (IOException e) {
            message("Progress file could not be read: " + e.getMessage());
            SevenBuilderAddon.LOG.warn("Could not load auto-builder progress", e);
        }
    }

    /** True when a saved session still has pending positions inside the current schematic/world. */
    private boolean hasSavedPendingSession() {
        loadStore();
        if (store == null || module == null || mc.world == null) return false;
        SchematicAccess.PlacementSnapshot current = LitematicaBridge.snapshot();
        if (current == null) return false;
        String dimension = currentDimension();
        if (dimension.isEmpty()) return false;
        String name = placementName(current);
        Box3i bounds = current.boundingBox();
        LayerAxis axis = module.layerAxis.get();
        int axisMin = LayerPlanner.min(bounds, axis);
        int axisMax = LayerPlanner.max(bounds, axis);
        Box3i preview;
        int layerMin;
        int layerMax;
        BuildMode mode = module.mode.get();
        if (mode == BuildMode.FULL_SCHEMATIC) {
            preview = bounds;
            layerMin = axisMin;
            layerMax = axisMax;
        } else if (mode == BuildMode.SELECTED_REGION) {
            String selected = current.selectedSubRegion();
            Box3i selectedBox = selected.isEmpty() ? null : current.subRegions().get(selected);
            if (selectedBox == null) return false;
            preview = selectedBox;
            layerMin = LayerPlanner.min(selectedBox, axis);
            layerMax = LayerPlanner.max(selectedBox, axis);
        } else if (mode == BuildMode.SINGLE_LAYER) {
            int coordinate = LayerPlanner.clampCoordinate(bounds, axis, module.layerCoordinate.get());
            preview = LayerPlanner.layerBox(bounds, axis, coordinate);
            layerMin = coordinate;
            layerMax = coordinate;
        } else {
            LayerPlanner.Range range = LayerPlanner.clampRange(bounds, axis,
                    module.layerStart.get(), module.layerEnd.get());
            preview = switch (axis) {
                case Y -> new Box3i(bounds.minX(), range.start(), bounds.minZ(),
                        bounds.maxX(), range.end(), bounds.maxZ());
                case X -> new Box3i(range.start(), bounds.minY(), bounds.minZ(),
                        range.end(), bounds.maxY(), bounds.maxZ());
                case Z -> new Box3i(bounds.minX(), bounds.minY(), range.start(),
                        bounds.maxX(), bounds.maxY(), range.end());
            };
            layerMin = range.start();
            layerMax = range.end();
        }
        int bottom = worldBottom();
        int top = worldTop();
        for (ProgressStore.SessionProgress session : store.sessions()) {
            if (session.key.isEmpty() || session.pending.isEmpty()) continue;
            if (!session.dimension.isEmpty() && !session.dimension.equals(dimension)) continue;
            if (!name.isEmpty() && !session.schematicName.isEmpty() && !session.schematicName.equals(name)) {
                continue;
            }
            if (!identityMatches(current.fileHash(), session.schematicHash)) continue;
            if (!identityMatches(current.rotation(), session.rotation)) continue;
            if (!identityMatches(current.mirror(), session.mirror)) continue;
            if (!identityMatches(axis.name(), session.layerAxis)) continue;
            if (ProgressReconciler.countValidPending(session, preview, axis, layerMin, layerMax,
                    bottom, top) > 0) {
                return true;
            }
        }
        return false;
    }

    private static boolean identityMatches(String current, String stored) {
        if (current == null || current.isEmpty() || stored == null || stored.isEmpty()) return true;
        return current.equals(stored);
    }

    private void saveProgress(boolean force) {
        if (store == null || progress == null) return;
        long now = System.currentTimeMillis();
        store.markDirty();
        if (!force && now - lastSaveMs < 1000L) return;
        progress.totalCompleted = progress.completed.size();
        progress.totalIgnored = progress.ignored.size();
        progress.totalFailed = progress.failed.size();
        store.markDirty();
        try {
            store.save();
            lastSaveMs = now;
            lastSaveFailed = false;
        } catch (IOException e) {
            lastSaveFailed = true;
            SevenBuilderAddon.LOG.warn("Could not save auto-builder progress", e);
            if (force) message("Could not save progress: " + e.getMessage());
        }
    }

    /** Human-readable save status for pause/stop messages. */
    private String saveNote() {
        return lastSaveFailed
                ? "WARNING: progress could not be saved; check the log."
                : "Progress saved.";
    }

    private void refreshMaterialPlan() {
        if (module != null && !module.planMaterials.get()) {
            materialPlan = MaterialPlanner.plan(Map.of(), Map.of(), Map.of(), Map.of(), List.of());
            return;
        }
        materialPlan = MaterialPlanner.plan(requiredRemaining, InventoryService.looseCounts(),
                InventoryService.shulkerContentsCounts(), Map.of(), module == null ? List.of() : module.materialPriority.get());
    }

    private void decrementRequired(BlockState expected) {
        if (expected == null) return;
        for (Map.Entry<String, Integer> item : McStates.placementItems(expected).entrySet()) {
            String id = item.getKey();
            Integer count = requiredRemaining.get(id);
            if (count == null || count <= 0) continue;
            int decrement = Math.min(count, item.getValue());
            if (count == decrement) requiredRemaining.remove(id);
            else requiredRemaining.put(id, count - decrement);
        }
    }

    /**
     * Makes sure the placement items of {@code packed} are represented in requiredRemaining.
     * Called whenever a target is started, so a position that was once completed, then broken for
     * a state correction, adds its material back exactly once per open work episode.
     */
    private void accountRequired(long packed, BlockState expected) {
        if (expected == null || !requiredAccounted.add(packed)) return;
        for (Map.Entry<String, Integer> item : McStates.placementItems(expected).entrySet()) {
            if (item.getValue() > 0) {
                requiredRemaining.merge(item.getKey(), item.getValue(), Integer::sum);
            }
        }
        refreshMaterialPlan();
    }

    private void resetRuntimeForStart() {
        target = null;
        verifying.clear();
        looseCache.clear();
        looseCacheTick = Long.MIN_VALUE;
        breaker.stop(true);
        cancelLayerTravel();
        if (siteTravel != null) {
            siteTravel.cancel();
            siteTravel = null;
        }
        scanAwaitingTravel = false;
        siteTravelFailed = false;
        travelStartError = "";
        if (restockService != null) {
            restockService.cancel();
            restockService = null;
        }
        if (shulkerService != null) {
            shulkerService.abort();
            shulkerService = null;
        }
        if (currentTravel != null) {
            currentTravel.cancel();
            currentTravel = null;
        }
        resumeOnJoin = false;
        suspended = false;
        restartRequested = false;
        deathPaused = false;
        finalVerifyActive = false;
        finalVerifyPositions = List.of();
        finalVerifyIndex = 0;
        finalVerifyPass = 0;
        finalVerifyAttempts.clear();
        finalVerifyReopened.clear();
        finalVerifyExamples.clear();
        resetFinalVerificationCounters();
    }

    private void cancelActiveWork(boolean abort) {
        target = null;
        verifying.clear();
        looseCache.clear();
        looseCacheTick = Long.MIN_VALUE;
        breaker.stop(abort);
        cancelLayerTravel();
        if (siteTravel != null) {
            siteTravel.cancel();
            siteTravel = null;
        }
        scanAwaitingTravel = false;
        if (currentTravel != null) {
            currentTravel.cancel();
            currentTravel = null;
        }
        if (restockService != null) {
            restockService.cancel();
            restockService = null;
        }
        if (shulkerService != null) {
            if (abort) shulkerService.abort();
            shulkerService = null;
        }
        closeFollowUpScreen();
        siteTravelFailed = false;
    }

    private void failStart(String reason) {
        state = State.FAILED;
        lastError = reason;
        statusDetail = reason;
        message("Cannot start: " + reason);
    }

    private void reportOnce(long packed, String text) {
        if (reported.size() >= MAX_REPORT_MESSAGES) return;
        if (reported.add(packed)) message(text);
    }

    private void message(String text) {
        if (module == null || !module.showMessages.get()) return;
        module.info(text);
    }

    private List<String> blockIds(List<Block> blocks) {
        List<String> ids = new ArrayList<>();
        if (blocks == null) return ids;
        for (Block block : blocks) {
            String id = McStates.blockId(block);
            if (id != null) ids.add(id);
        }
        return ids;
    }

    private static int percent(long value, long total) {
        if (total <= 0) return 0;
        return (int) Math.round(Math.min(100.0, value * 100.0 / total));
    }

    private static String pass(BlockPos pos) {
        return pos.getX() + "," + pos.getY() + "," + pos.getZ();
    }

    private static String shortId(String id) {
        if (id == null) return "air";
        int colon = id.indexOf(':');
        return colon >= 0 ? id.substring(colon + 1) : id;
    }

    private static String shortBlock(BlockState state) {
        if (state == null) return "air";
        return shortId(McStates.blockId(state.getBlock()));
    }

    // ---------------------------------------------------------------------------------------------
    // Status API (HUD, commands, module info)
    // ---------------------------------------------------------------------------------------------

    public State state() {
        return state;
    }

    public boolean isPaused() {
        return userPaused || !pauseReason.isEmpty();
    }

    public boolean isRunning() {
        return state == State.SCANNING || state == State.BUILDING || state == State.RESTOCKING
                || state == State.SHULKER;
    }

    public String pauseReason() {
        return pauseReason;
    }

    public String statusShort() {
        if (state == State.IDLE) return "Ready";
        if (isPaused()) return "Paused";
        return switch (state) {
            case SCANNING -> "Scanning " + percent(scannedPositions, scanVolume) + "%";
            case BUILDING -> "Building " + progressPercent() + "%";
            case RESTOCKING -> "Restocking";
            case SHULKER -> "Shulker";
            case COMPLETE -> "Complete";
            case FAILED -> "Failed";
            case STOPPED -> "Stopped";
            case SUSPENDED -> "Disconnected";
            default -> "Ready";
        };
    }

    public String statusLine() {
        String base = state.title();
        if (isPaused()) {
            base += " (paused: " + pauseReason + ")";
        } else if (state == State.BUILDING || state == State.SCANNING) {
            base += " " + progressPercent() + "%";
        }
        if (!statusDetail.isEmpty()) base += " - " + statusDetail;
        return base;
    }

    public int progressPercent() {
        if (state == State.SCANNING) return percent(scannedPositions, scanVolume);
        return progress == null ? 0 : progress.progressPercent();
    }

    public int totalPositions() {
        if (progress == null) return 0;
        return progress.completed.size() + progress.ignored.size() + progress.pending.size()
                + progress.failed.size();
    }

    public int completedPositions() {
        return progress == null ? 0 : progress.completed.size();
    }

    public int ignoredPositions() {
        return progress == null ? 0 : progress.ignored.size();
    }

    public int pendingPositions() {
        return progress == null ? 0 : progress.pending.size();
    }

    public int failedPositions() {
        return progress == null ? 0 : progress.failed.size();
    }

    public String currentLayerText() {
        if (layers.isEmpty() || layerIndex >= layers.size()) return "layer -";
        return "layer " + layers.get(layerIndex);
    }

    /** Shows the actual schematic layer bounds, not the possibly-stale requested settings. */
    public String layerBoundsText() {
        if (region == null || module == null) return "layer bounds: -";
        LayerAxis axis = module.layerAxis.get();
        return "layer " + axis + " " + LayerPlanner.min(region, axis) + ".."
                + LayerPlanner.max(region, axis) + " (" + layers.size() + " layers)";
    }

    public int inFlightVerifications() {
        return verifying.size();
    }

    public double placementRatePerMinute() {
        if (placedThisSession <= 0 || sessionStartedMs <= 0L) return 0.0;
        long elapsed = System.currentTimeMillis() - sessionStartedMs;
        if (elapsed < 1000L) return 0.0;
        return placedThisSession * 60000.0 / elapsed;
    }

    private void pruneVerified(long now) {
        while (!verifiedTimestamps.isEmpty() && verifiedTimestamps.peekFirst() <= now - 1000L) {
            verifiedTimestamps.removeFirst();
        }
    }

    /** Verified placements observed in the last rolling second, not packets merely sent. */
    public int verifiedPerSecond() {
        long now = System.currentTimeMillis();
        pruneVerified(now);
        return verifiedTimestamps.size();
    }

    public long verifiedThisSession() {
        return placedThisSession;
    }

    public long failedThisSession() {
        return failedThisSession;
    }

    public String printStatsText() {
        PlacementManager manager = PlacementManager.get();
        int rateLimit = manager.getRateConfig().effectiveLimit();
        return String.format(Locale.ROOT,
                "verified %d | %d/s | %.1f/min avg | %d pending | %d failed | rate %d/%d/s peak %d | waits quota=%d cooldown=%d",
                placedThisSession, verifiedPerSecond(), placementRatePerMinute(), verifying.size(),
                failedThisSession, manager.getPlacedLastSecond(), rateLimit, manager.getPeakLastSecond(),
                manager.getRateDenied(), manager.getCooldownDenied());
    }

    public String materialSummary() {
        if (materialPlan == null || materialPlan.lines().isEmpty()) return "no material scan";
        if (materialPlan.complete()) return "materials ok";
        List<MaterialPlanner.MaterialLine> missing = materialPlan.missingLines();
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < Math.min(3, missing.size()); i++) {
            if (i > 0) out.append(", ");
            out.append(shortId(missing.get(i).itemId())).append(" ").append(missing.get(i).remaining());
        }
        if (missing.size() > 3) out.append(", +").append(missing.size() - 3);
        return "missing " + out;
    }

    public String lastError() {
        return lastError;
    }

    public double measuredTps() {
        return measuredTps;
    }

    public String statusDetail() {
        return statusDetail;
    }

    public String sessionKey() {
        return sessionKey;
    }

    public String schematicName() {
        return snapshot == null ? "" : placementName(snapshot);
    }

    /**
     * The active job's schematic, or the currently selected Litematica placement while idle. The
     * idle fallback is diagnostic only; it never starts or resumes a job.
     */
    public String liveSchematicName() {
        String active = schematicName();
        if (!active.isBlank()) return active;
        return placementName(LitematicaBridge.snapshot());
    }

    private static String placementName(SchematicAccess.PlacementSnapshot value) {
        if (value == null) return "";
        return value.schematicName().isEmpty() ? value.placementName() : value.schematicName();
    }

    private int worldBottom() {
        return mc.world == null ? -64 : mc.world.getBottomY();
    }

    private int worldTop() {
        return mc.world == null ? 319 : mc.world.getTopY() - 1;
    }

    public boolean isSuspended() {
        return suspended;
    }

    private record Work(long packed, BlockPos pos, BlockState expected, String itemId) {
    }

    private static final class Target {
        final long packed;
        final BlockPos pos;
        final BlockState expected;
        final boolean extra;
        boolean requiresItem;
        boolean fallbackUsed;
        boolean placed;
        int attempt;
        int stateAttempts;
        int openToggles;
        int breakAttempts;
        int travelAttempts;
        Phase phase = Phase.PLACE;
        /** Phase to resume after a local walk; a break target must not silently become a place. */
        Phase travelResumePhase = Phase.PLACE;
        long breakDeadline;
        /** Tick at which the client first predicted air for this break; 0 while the block exists. */
        long breakAirAt;
        long placedAtTick;
        long verifyAt;
        long nextAttemptAt;
        PlacementMethod method = PlacementMethod.AUTO;
        /** State actually placed in the world (flower pot for potted plants; otherwise expected). */
        BlockState placementState;
        /** Plant item that still has to be used on a placed flower pot. */
        String pottedPlantItemId;
        boolean pottedPlanted;
        /** This target merges an existing single slab into a double slab. */
        boolean merging;
        /** This target only toggles the open state of an existing hand-openable block. */
        boolean toggleOpenOnly;
        /**
         * A correct base block is deliberately broken to recreate a missing or wrong derived half
         * (door upper half, bed head). Normal targets complete when their own state matches.
         */
        boolean forceReplace;
        /** Real interaction that turns the placed block into the saved state. */
        StatePlacementAdvisor.FollowUp followUp = StatePlacementAdvisor.FollowUp.NONE;
        /** Bounded attempts so a rejected follow-up cannot block the whole build forever. */
        int followUpAttempts;
        /** Consecutive follow-up interactions that could not be sent (limiter, screen, hotbar). */
        int followUpSendFailures;
        /** True once the brewing-stand screen has been requested for this target. */
        boolean followUpScreenRequested;
        /**
         * Temporary support placed directly below a floating pillar so it can be placed on a real
         * top face with axis=y. Removed again before the target is verified.
         */
        BlockPos supportPos;
        long supportBreakAt;
        int supportAttempts;
        int supportBreakAttempts;

        Target(long packed, BlockPos pos, BlockState expected, boolean extra) {
            this.packed = packed;
            this.pos = pos;
            this.expected = expected;
            this.extra = extra;
            this.placementState = McStates.placementState(expected);
            this.pottedPlantItemId = McStates.pottedPlantItem(expected);
        }
    }

    /** One pending schematic position in the current layer, with the expected state cached. */
    private static final class LayerEntry {
        final BlockPos pos;
        final long packed;
        final BlockState expected;
        final String itemId;
        final BlockState placementState;
        final boolean derivedHalf;
        final String pottedPlantItemId;
        /**
         * True for a pending position from a lower layer that is carried into this layer's work
         * set. Building the floor below the current layer is what makes the current layer's
         * supports real; without this, a layer whose own floor was parked could never be repaired
         * from above and every later layer inherited the same holes.
         */
        boolean repair;
        BlockPos basePos;
        long basePacked = Long.MIN_VALUE;
        BlockState baseExpected;
        boolean hasDerivedChild;
        boolean completed;
        boolean ignored;
        boolean failed;
        long moveFailedAt = Long.MIN_VALUE;
        /** Consecutive local-walk failures; after a few, the position is parked as failed. */
        int walkFailures;
        /** Exponential movement backoff so unreachable positions stop costing a full walk each retry. */
        int walkDefers;
        /** Cached density of pending positions around this one (same state weighted higher). */
        int clusterScore;

        LayerEntry(BlockPos pos, long packed, BlockState expected) {
            this.pos = pos;
            this.packed = packed;
            this.expected = expected;
            this.itemId = McStates.placementItemId(expected);
            this.placementState = McStates.placementState(expected);
            this.derivedHalf = McStates.isDerivedHalf(expected);
            this.pottedPlantItemId = McStates.pottedPlantItem(expected);
        }
    }
}
