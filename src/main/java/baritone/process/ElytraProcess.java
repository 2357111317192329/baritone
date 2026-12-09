/*
 * This file is part of Baritone.
 *
 * Baritone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Baritone is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Baritone.  If not, see <https://www.gnu.org/licenses/>.
 */

package baritone.process;

import baritone.Baritone;
import baritone.api.IBaritone;
import baritone.api.event.events.*;
import baritone.api.event.events.type.EventState;
import baritone.api.event.listener.AbstractGameEventListener;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalXZ;
import baritone.api.pathing.goals.GoalYLevel;
import baritone.api.pathing.movement.IMovement;
import baritone.api.pathing.path.IPathExecutor;
import baritone.api.process.IBaritoneProcess;
import baritone.api.process.IElytraProcess;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import baritone.api.utils.input.Input;
import baritone.cache.WorldData;
import baritone.pathing.movement.CalculationContext;
import baritone.pathing.movement.movements.MovementFall;
import baritone.process.elytra.*;
import baritone.utils.BaritoneProcessHelper;
import baritone.utils.PathingCommandContext;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.ChatFormatting;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.AirBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkSource;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.*;
import java.util.concurrent.TimeUnit;

import static baritone.api.pathing.movement.ActionCosts.COST_INF;

public class ElytraProcess extends BaritoneProcessHelper implements IBaritoneProcess, IElytraProcess, AbstractGameEventListener {
    public State state;
    private boolean goingToLandingSpot;
    private BetterBlockPos landingSpot;
    private boolean reachedGoal; // this basically just prevents potential notification spam
    private Goal goal;
    private volatile ElytraBehavior behavior;
    private NetherPathfinderContext npfContext;
    private boolean predictingTerrain;
    private double landingSpotscandist;
    private double tmpdist;
    private int tmpft;
    private boolean firstadd;
    private BetterBlockPos landingSpotScanPathEnd;
    // The search is anchored on this position (the end of the path) so it can continue across
    // ticks. landingSpotscandist is both the distance at which the search starts and the radius
    // that is currently being searched; it grows by one block every time the current radius is
    // fully checked without finding a spot, so the landing spot is as close to the goal as possible.
    private BetterBlockPos landingSearchCenter;
    private boolean landingSearchStarted;
    private int landingSearchRetryCooldown;

    private boolean allowTight;
    private boolean allowAboveBuildLimit;
    private boolean allowAboveRoof;

    private static final int TAKEOFF_MIN_DROP = 8;
    private static final int WALK_OFF_STALL_TICKS = 60;
    private static final int STANDING_JUMP_TIMEOUT_TICKS = 40;
    private static final int TAKEOFF_BOOST_TIMEOUT_TICKS = 20;
    private static final int MAX_STANDING_ATTEMPTS = 2;
    private static final int MAX_TAKEOFF_EXIT_HEIGHT = 64;
    private int takeoffTicks;
    private int standingAttempts;
    private boolean standingJumpAirborne;
    private boolean takeoffBoostPending;
    private boolean lavaPathRequested;

    private static final int SHORT_LANDING_COLUMN_HEIGHT = 15;
    private static final int LONG_LANDING_COLUMN_HEIGHT = 39;
    private static final long LANDING_SEARCH_BUDGET_NANOS = TimeUnit.MILLISECONDS.toNanos(25); // half a tick
    private static final int LANDING_SEARCH_LOG_STEP = 10;
    private int landingColumnHeight = SHORT_LANDING_COLUMN_HEIGHT;
    private Set<BetterBlockPos> badLandingSpots = new HashSet<>();
    private LandingSearchState landingSearchState;

    @Override
    public void onLostControl() {
        onLostControl(true);
    }

    public void onLostControl(boolean destroyNpf) {
        this.state = State.START_FLYING; // TODO: null state?
        this.goingToLandingSpot = false;
        this.landingSpot = null;
        this.landingSearchState = null;
        this.reachedGoal = false;
        this.goal = null;
        resetLandingSpotScanDistance();
        this.landingSpotScanPathEnd = null;
        this.takeoffTicks = 0;
        this.standingAttempts = 0;
        this.standingJumpAirborne = false;
        this.takeoffBoostPending = false;
        this.lavaPathRequested = false;
        if (this.behavior != null) {
            this.behavior.destroy();
            this.behavior = null;
        }
        if (destroyNpf && this.npfContext != null) {
            this.npfContext.destroy();
            this.npfContext = null;
        }
    }

    private void resetLandingSpotScanDistance() {
        this.landingSpotscandist = Baritone.settings().elytralandingspotdistance.value;
        this.landingSearchCenter = null;
        this.landingSearchStarted = false;
        this.landingSearchRetryCooldown = 0;
        this.landingSearchState = null;
        this.tmpdist = 1000000;
        this.tmpft = 0;
        this.firstadd = true;
    }

    private void restoreChestplateIfNeeded() {
        if (!Baritone.settings().elytraReturnChestplate.value
                || ctx.player() == null
                || ctx.player().containerMenu != ctx.player().inventoryMenu
                || ctx.player().getItemBySlot(EquipmentSlot.CHEST).getItem() != Items.ELYTRA) {
            return;
        }

        int chestplateSlot = findChestplateSlot();
        if (chestplateSlot == -1) {
            return;
        }

        final int chestSlotId = 6;
        final int inventorySlotId = chestplateSlot < 9 ? chestplateSlot + 36 : chestplateSlot;
        ctx.playerController().windowClick(ctx.player().inventoryMenu.containerId, inventorySlotId, 0, ContainerInput.PICKUP, ctx.player());
        ctx.playerController().windowClick(ctx.player().inventoryMenu.containerId, chestSlotId, 0, ContainerInput.PICKUP, ctx.player());
        ctx.playerController().windowClick(ctx.player().inventoryMenu.containerId, inventorySlotId, 0, ContainerInput.PICKUP, ctx.player());
    }

    private int findChestplateSlot() {
        NonNullList<ItemStack> inv = ctx.player().getInventory().getNonEquipmentItems();
        for (int i = 0; i < inv.size(); i++) {
            if (isChestplate(inv.get(i))) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isChestplate(ItemStack stack) {
        if (stack.isEmpty()) {
            return false;
        }
        return BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath().endsWith("_chestplate");
    }

    private ElytraProcess(Baritone baritone) {
        super(baritone);
        baritone.getGameEventHandler().registerEventListener(this);
    }

    public static IElytraProcess create(final Baritone baritone) {
        return new ElytraProcess(baritone);
    }

    @Override
    public boolean isActive() {
        return this.behavior != null;
    }

    @Override
    public void resetState() {
        BlockPos destination = this.currentDestination();
        this.onLostControl();
        if (destination != null) {
            this.pathTo(destination);
        }
    }

    private static final String AUTO_JUMP_FAILURE_MSG = "Failed to compute a walking path to a spot to jump off from. Consider starting from a higher location, near an overhang. Or, you can disable elytraAutoJump and just manually begin gliding.";

    @Override
    public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
        if (this.behavior == null || ctx.player() == null || ctx.world() == null) {
            this.onLostControl();
            return new PathingCommand(null, PathingCommandType.CANCEL_AND_SET_GOAL);
        }
        try {
            final long seedSetting = Baritone.settings().elytraNetherSeed.value;
            if (seedSetting != this.behavior.npfContext.getSeed()) {
                logDirect("Nether seed changed, recalculating path");
                this.resetState();
            }
            if (predictingTerrain != Baritone.settings().elytraPredictTerrain.value && ctx.player().level().dimension() == Level.NETHER) {
                logDirect("elytraPredictTerrain setting changed, recalculating path from scratch");
                predictingTerrain = Baritone.settings().elytraPredictTerrain.value;
                this.resetState();
            }
            if (allowTight != Baritone.settings().elytraAllowTightSpaces.value) {
                logDirect("elytraAllowTightSpaces setting changed, recalculating path from scratch");
                allowTight = Baritone.settings().elytraAllowTightSpaces.value;
                this.resetState();
            }
            if (allowAboveBuildLimit != Baritone.settings().elytraAllowAboveBuildLimit.value) {
                logDirect("elytraAllowAboveBuildLimit setting changed, recalculating path from scratch");
                allowAboveBuildLimit = Baritone.settings().elytraAllowAboveBuildLimit.value;
                this.resetState();
            }
            if (allowAboveRoof != Baritone.settings().elytraAllowAboveRoof.value && ctx.player().level().dimension() == Level.NETHER) {
                logDirect("elytraAllowAboveRoof setting changed, recalculating path from scratch");
                allowAboveRoof = Baritone.settings().elytraAllowAboveRoof.value;
                this.resetState();
            }
        } catch (IllegalArgumentException e) {
            logDirect(e.getMessage(), ChatFormatting.RED);
            return new PathingCommand(null, PathingCommandType.CANCEL_AND_SET_GOAL);
        }

        this.behavior.onTick();

        final boolean inLava = ctx.player().isInLava();
        if (inLava && !ctx.player().isFallFlying()) {
            return lavaTakeoff();
        }
        if (!inLava) {
            this.lavaPathRequested = false;
        }
        if (calcFailed && !ctx.player().isFallFlying()) {
            if (this.state == State.LOCATE_JUMP || this.state == State.GET_TO_JUMP) {
                return standingTakeoff();
            }
            return abortTakeoff(AUTO_JUMP_FAILURE_MSG);
        }
        if (this.state == State.TAKEOFF_JUMP && ctx.player().isFallFlying()) {
            this.takeoffBoostPending = true;
            this.takeoffTicks = 0;
        }

        boolean safetyLanding = false;
        if (!inLava && !this.takeoffBoostPending && ctx.player().isFallFlying() && shouldLandForSafety()) {
            if (Baritone.settings().elytraAllowEmergencyLand.value) {
                logDirect("Emergency landing - almost out of elytra durability or fireworks");
                safetyLanding = true;
            } else {
                logDirect("almost out of elytra durability or fireworks, but I'm going to continue since elytraAllowEmergencyLand is false");
            }
        }
        if (!inLava && !this.takeoffBoostPending && ctx.player().isFallFlying() && this.state != State.LANDING
                && (this.behavior.pathManager.isComplete() || safetyLanding)) {
            final BetterBlockPos last = this.behavior.pathManager.path.getLast();
            boolean foundLandingSpotThisTick = false;
            if (last != null && (!goingToLandingSpot || (safetyLanding && this.landingSpot == null))) {
                if (!last.equals(this.landingSpotScanPathEnd)) {
                    resetLandingSpotScanDistance();
                    this.landingSpotScanPathEnd = last;
                }

                // Only *start* looking for a landing spot once we're close enough to the end of the path
                // (or when we're forced to land for safety). After that the search keeps running every
                // tick and its radius grows until a spot is found, so it ends up as close to the goal
                // as possible instead of starting over from scratch each time the player moves.
                if (!this.landingSearchStarted
                        && (safetyLanding || ctx.player().position().distanceToSqr(last.getCenter()) <= (landingSpotscandist * landingSpotscandist))) {
                    this.landingSearchStarted = true;
                    this.landingSearchRetryCooldown = 0;
                    // Anchor the search so it isn't restarted every time the player moves. Normally we
                    // search around the end of the path; for an emergency landing we search where we are.
                    this.landingSearchCenter = (safetyLanding || !isChunkLoaded(last)) ? ctx.playerFeet() : last;
                    if (safetyLanding) {
                        this.landingSpotscandist = Math.max(this.landingSpotscandist, 48.0);
                    }
                    logDirect("Path complete, searching for safe landing spot...");
                }

                if (this.landingSearchStarted) {
                    if (this.landingSearchRetryCooldown > 0) {
                        // Everything in the loaded area was checked without success; wait a bit before
                        // sweeping it again instead of hammering it (and the log) every tick.
                        this.landingSearchRetryCooldown--;
                        this.goingToLandingSpot = false;
                    } else {
                        BetterBlockPos landingSpot = findSafeLandingSpot();
                        if (landingSpot != null) {
                            logDirect(String.format("Found potential landing spot at %d, %d, %d.", landingSpot.x, landingSpot.y, landingSpot.z));
                            this.pathTo0(landingSpot, true);
                            foundLandingSpotThisTick = true;
                        } else if (this.landingSearchState == null) {
                            // Nothing in the currently loaded area, retry later as more chunks get loaded.
                            this.landingSearchRetryCooldown = 100;
                            logDirect("No safe landing spot in the loaded area, still searching...");
                            this.goingToLandingSpot = false;
                        } else {
                            // The search is spread out over multiple ticks, keep orbiting and continue.
                            this.goingToLandingSpot = false;
                        }
                    }
                } else {
                    // Not close enough to the end yet, keep flying. If we keep overshooting the last node,
                    // slowly widen the distance at which we start looking for a landing spot.
                    if (this.behavior.remainingFireworkTicks > 0 && tmpft == 0 && ctx.player().position().distanceToSqr(last.getCenter()) > tmpdist) {
                        if (firstadd) {
                            firstadd = false;
                        } else {
                            landingSpotscandist = landingSpotscandist + 1;
                            logDirect("No LandingSpot found, landingSpotscandist set to " + landingSpotscandist);
                        }
                    }
                }
                tmpdist = ctx.player().position().distanceToSqr(last.getCenter());
                tmpft = this.behavior.remainingFireworkTicks;
            }

            // While we're still looking for a landing spot, reaching the end of the path is not
            // "arrival" - we keep orbiting until a spot is found (or the user intervenes).
            if (!foundLandingSpotThisTick && !this.landingSearchStarted && last != null && ctx.player().position().distanceToSqr(last.getCenter()) < 1) {
                if (Baritone.settings().notificationOnPathComplete.value && !reachedGoal) {
                    logNotification("Pathing complete", false);
                }
                if (Baritone.settings().disconnectOnArrival.value && !reachedGoal) {
                    // don't be active when the user logs back in
                    this.restoreChestplateIfNeeded();
                    this.onLostControl();
                    if (ctx.world() instanceof ClientLevel clientLevel) {
                        clientLevel.disconnect(Component.literal("[Baritone] Arrived at goal!"));
                    }
                    return new PathingCommand(null, PathingCommandType.CANCEL_AND_SET_GOAL);
                }
                reachedGoal = true;

                // we are goingToLandingSpot and we are in the last node of the path
                if (this.goingToLandingSpot && last.equals(this.landingSpot)) {
                    this.state = State.LANDING;
                    logDirect("Above the landing spot, landing...");
                }
            }
        }

        if (this.state == State.LANDING) {
            final BetterBlockPos endPos = this.landingSpot != null ? this.landingSpot : behavior.pathManager.path.getLast();
            if (ctx.player().isFallFlying() && endPos != null) {
                Vec3 from = ctx.player().position();
                Vec3 to = new Vec3(((double) endPos.x) + 0.5, from.y, ((double) endPos.z) + 0.5);
                Rotation rotation = RotationUtils.calcRotationFromVec3d(from, to, ctx.playerRotations());
                baritone.getLookBehavior().updateTarget(new Rotation(rotation.getYaw(), 0), false); // this will be overwritten, probably, by behavior tick

                if (ctx.player().position().y < endPos.y - this.landingColumnHeight) {
                    logDirect("bad landing spot, trying again...");
                    landingSpotIsBad(endPos);
                }
            }
        }

        if (ctx.player().isFallFlying()) {
            final ElytraBehavior flight = this.behavior;
            flight.landingMode = this.state == State.LANDING;
            if (!flight.landingMode) {
                this.state = State.FLYING;
            }
            this.goal = null;
            baritone.getInputOverrideHandler().clearAllKeys();
            if (inLava || this.takeoffBoostPending) {
                if (inLava) {
                    requestLavaExitPath();
                    baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);
                }
                final boolean boosted = flight.boostUpwards();
                if (this.takeoffBoostPending && (boosted || ++this.takeoffTicks >= TAKEOFF_BOOST_TIMEOUT_TICKS)) {
                    this.takeoffBoostPending = false;
                }
            } else if (flight.npfContext.tryAcquireReadLock()) {
                try {
                    if (flight.pathManager.getPath().isEmpty() && !flight.pathManager.isCalculating()) {
                        requestFlightPath(ctx.playerFeet(), State.FLYING);
                    }
                    if (this.behavior == flight) {
                        flight.tick();
                    }
                } finally {
                    flight.npfContext.releaseReadLock();
                }
            }
            return new PathingCommand(null, PathingCommandType.CANCEL_AND_SET_GOAL);
        } else if (this.state == State.LANDING) {
            if (ctx.playerMotion().multiply(1, 0, 1).length() > 0.001) {
                logDirect("Landed, but still moving, waiting for velocity to die down... ");
                baritone.getInputOverrideHandler().setInputForceState(Input.SNEAK, true);
                return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
            }
            logDirect("Done :)");
            baritone.getInputOverrideHandler().clearAllKeys();
            this.restoreChestplateIfNeeded();
            this.onLostControl();
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        if (this.state == State.FLYING || this.state == State.START_FLYING) {
            this.state = ctx.player().onGround() && Baritone.settings().elytraAutoJump.value
                    ? State.LOCATE_JUMP
                    : State.START_FLYING;
            this.takeoffTicks = 0;
            this.takeoffBoostPending = false;
        }

        if (this.state == State.LOCATE_JUMP) {
            if (shouldLandForSafety()) {
                logDirect("Not taking off, because elytra durability or fireworks are so low that I would immediately emergency land anyway.");
                onLostControl();
                return new PathingCommand(null, PathingCommandType.CANCEL_AND_SET_GOAL);
            }
            final int feetY = ctx.playerFeet().y;
            final int minY = ctx.world().getMinY();
            if (this.standingAttempts > 0 || feetY - minY < TAKEOFF_MIN_DROP) {
                return standingTakeoff();
            }
            if (this.goal == null) {
                final int lowerLevel = ctx.world().dimension() == Level.NETHER ? minY + 31 : minY;
                this.goal = new GoalDescendTo(Math.min(feetY - TAKEOFF_MIN_DROP, lowerLevel));
            }
            IPathExecutor executor = baritone.getPathingBehavior().getCurrent();
            if (executor != null && executor.getPath().getGoal() != this.goal) {
                baritone.getPathingBehavior().secretInternalSegmentCancel();
                executor = null;
            }
            if (executor != null) {
                final IMovement fall = executor.getPath().movements().stream()
                        .filter(movement -> movement instanceof MovementFall)
                        .findFirst().orElse(null);

                if (fall != null) {
                    final BetterBlockPos from = new BetterBlockPos(
                            (fall.getSrc().x + fall.getDest().x) / 2,
                            (fall.getSrc().y + fall.getDest().y) / 2,
                            (fall.getSrc().z + fall.getDest().z) / 2
                    );
                    this.state = State.PAUSE;
                    requestFlightPath(from, State.GET_TO_JUMP);
                } else {
                    return standingTakeoff();
                }
            } else if (baritone.getPathingBehavior().getInProgress().isPresent()) {
                this.takeoffTicks = 0;
            } else if (++this.takeoffTicks > WALK_OFF_STALL_TICKS) {
                return standingTakeoff();
            }
            return new PathingCommandContext(this.goal, PathingCommandType.SET_GOAL_AND_PAUSE, new WalkOffCalculationContext(baritone));
        }

        // yucky
        if (this.state == State.PAUSE) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }

        if (this.state == State.TAKEOFF_JUMP) {
            return tickStandingJump();
        }

        if (this.state == State.GET_TO_JUMP) {
            final IPathExecutor executor = baritone.getPathingBehavior().getCurrent();
            // TODO 1.21.5: replace `ctx.player().getDeltaMovement().y < -0.377` with `ctx.player().fallDistance > 1.0f`
            final boolean canStartFlying = ctx.player().getDeltaMovement().y < -0.377
                    && !isSafeToCancel
                    && executor != null
                    && executor.getPosition() < executor.getPath().movements().size()
                    && executor.getPath().movements().get(executor.getPosition()) instanceof MovementFall;

            if (canStartFlying) {
                this.state = State.START_FLYING;
            } else if (executor == null && baritone.getPathingBehavior().getInProgress().isEmpty()) {
                return standingTakeoff();
            } else {
                return new PathingCommand(null, PathingCommandType.SET_GOAL_AND_PATH);
            }
        }

        if (this.state == State.START_FLYING) {
            if (!isSafeToCancel) {
                // owned
                baritone.getPathingBehavior().secretInternalSegmentCancel();
            }
            baritone.getInputOverrideHandler().clearAllKeys();
            // TODO 1.21.5: replace `ctx.player().getDeltaMovement().y < -0.377` with `ctx.player().fallDistance > 1.0f`
            if (ctx.player().getDeltaMovement().y < -0.377) {
                baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);
            }
        }
        return new PathingCommand(null, PathingCommandType.CANCEL_AND_SET_GOAL);
    }

    private PathingCommand standingTakeoff() {
        this.goal = null;
        baritone.getPathingBehavior().secretInternalSegmentCancel();
        baritone.getInputOverrideHandler().clearAllKeys();
        if (!ctx.player().onGround()) {
            this.state = State.START_FLYING;
            return new PathingCommand(null, PathingCommandType.CANCEL_AND_SET_GOAL);
        }
        if (!Baritone.settings().elytraStandingTakeoff.value || shouldLandForSafety()) {
            return abortTakeoff(AUTO_JUMP_FAILURE_MSG);
        }
        if (this.standingAttempts >= MAX_STANDING_ATTEMPTS) {
            return abortTakeoff("Standing elytra takeoff did not get airborne.");
        }

        final BetterBlockPos exit = findTakeoffExit(ctx.playerFeet());
        if (exit == null) {
            return abortTakeoff("No reachable air space above the player for standing elytra takeoff.");
        }
        if (!this.behavior.selectFirework()) {
            return abortTakeoff("No usable fireworks for standing elytra takeoff.");
        }
        this.standingAttempts++;
        this.takeoffTicks = 0;
        this.standingJumpAirborne = false;
        this.state = State.PAUSE;
        requestFlightPath(exit, State.TAKEOFF_JUMP);
        return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
    }

    private PathingCommand tickStandingJump() {
        baritone.getInputOverrideHandler().clearAllKeys();
        if (++this.takeoffTicks > STANDING_JUMP_TIMEOUT_TICKS) {
            return abortTakeoff("Could not open the elytra during standing takeoff.");
        }
        if (ctx.player().onGround()) {
            this.standingJumpAirborne = false;
            if (this.behavior.hasFireworkInHand()) {
                baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);
            }
        } else if (this.standingJumpAirborne) {
            baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);
            openElytra();
        } else {
            // Release jump for a tick so the client sends the ordinary second jump press.
            this.standingJumpAirborne = true;
        }
        return new PathingCommand(null, PathingCommandType.CANCEL_AND_SET_GOAL);
    }

    private PathingCommand lavaTakeoff() {
        baritone.getPathingBehavior().secretInternalSegmentCancel();
        baritone.getInputOverrideHandler().clearAllKeys();
        baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);
        requestLavaExitPath();
        if (!ctx.player().onGround()) {
            openElytra();
        }
        return new PathingCommand(null, PathingCommandType.CANCEL_AND_SET_GOAL);
    }

    private void requestLavaExitPath() {
        if (this.lavaPathRequested || this.behavior.pathManager.isCalculating() || !this.behavior.pathManager.getPath().isEmpty()) {
            return;
        }
        this.lavaPathRequested = true;
        final BetterBlockPos feet = ctx.playerFeet();
        final BetterBlockPos exit = findTakeoffExit(feet);
        this.behavior.pathManager.pathToDestination(exit == null ? feet : exit);
    }

    private void openElytra() {
        if (ctx.player().tryToStartFallFlying()) {
            ctx.player().connection.send(new ServerboundPlayerCommandPacket(ctx.player(), ServerboundPlayerCommandPacket.Action.START_FALL_FLYING));
            this.state = State.START_FLYING;
            // Use the firework on the next tick, after the glide request has been sent.
            this.takeoffBoostPending = true;
            this.takeoffTicks = 0;
        }
    }

    private void requestFlightPath(BlockPos from, State nextState) {
        final ElytraBehavior flight = this.behavior;
        flight.pathManager.pathToDestination(from).whenComplete((result, error) -> {
            if (this.behavior != flight) {
                return;
            }
            if (error != null) {
                if (ctx.player() == null || !ctx.player().isInLava()) {
                    this.onLostControl();
                }
            } else if (this.state == State.PAUSE) {
                this.state = nextState;
            }
        });
    }

    private PathingCommand abortTakeoff(String reason) {
        this.onLostControl();
        logDirect(reason);
        return new PathingCommand(null, PathingCommandType.CANCEL_AND_SET_GOAL);
    }

    /** Find the first pathfinder-aligned cube reachable by climbing directly above the player. */
    private BetterBlockPos findTakeoffExit(BetterBlockPos feet) {
        if (!isChunkLoaded(feet)) {
            return null;
        }
        final int minY = ctx.world().getMinY();
        final int top = minY + this.behavior.npfContext.getMaxHeight();
        final int x = feet.x & ~3;
        final int z = feet.z & ~3;
        final int firstY = minY + ((feet.y - minY) & ~3);
        final AABB playerBox = ctx.player().getBoundingBox();
        final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        cubes:
        for (int y = firstY; y + 4 <= top && y <= feet.y + MAX_TAKEOFF_EXIT_HEIGHT; y += 4) {
            if (!ctx.world().noCollision(ctx.player(), playerBox.expandTowards(0, Math.max(0, y + 4 - playerBox.maxY), 0))) {
                return null;
            }
            for (int dx = 0; dx < 4; dx++) {
                for (int dy = 0; dy < 4; dy++) {
                    for (int dz = 0; dz < 4; dz++) {
                        if (!ctx.world().getBlockState(pos.set(x + dx, y + dy, z + dz)).isAir()) {
                            continue cubes;
                        }
                    }
                }
            }
            return new BetterBlockPos(x + 2, y + 2, z + 2);
        }
        return null;
    }

    private record GoalDescendTo(int level) implements Goal {

        @Override
        public boolean isInGoal(int x, int y, int z) {
            return y <= this.level;
        }

        @Override
        public double heuristic(int x, int y, int z) {
            return y > this.level ? GoalYLevel.calculate(this.level, y) : 0;
        }
    }

    public void landingSpotIsBad(BetterBlockPos endPos) {
        badLandingSpots.add(endPos);
        goingToLandingSpot = false;
        this.landingSpot = null;
        this.landingSearchState = null;
        this.landingSearchStarted = false;
        this.landingSearchRetryCooldown = 0;
        this.landingSpotScanPathEnd = null;
        this.state = State.FLYING;
    }

    @Override
    public double priority() {
        return 0; // higher priority than CustomGoalProcess
    }

    @Override
    public String displayName0() {
        return "Elytra - " + this.state.description;
    }

    @Override
    public void repackChunks() {
        if (this.npfContext == null || ctx.player() == null || ctx.world() == null) return;

        ChunkSource chunkProvider = ctx.world().getChunkSource();
        BetterBlockPos playerPos = ctx.playerFeet();

        int playerChunkX = playerPos.getX() >> 4;
        int playerChunkZ = playerPos.getZ() >> 4;

        int minX = playerChunkX - 40;
        int minZ = playerChunkZ - 40;
        int maxX = playerChunkX + 40;
        int maxZ = playerChunkZ + 40;

        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                LevelChunk chunk = chunkProvider.getChunk(x, z, false);

                if (chunk != null && !chunk.isEmpty()) {
                    npfContext.queueForPacking(chunk);
                }
            }
        }
    }

    @Override
    public BlockPos currentDestination() {
        final ElytraBehavior flight = this.behavior;
        return flight != null ? flight.destination : null;
    }

    @Override
    public List<BetterBlockPos> getPath() {
        final ElytraBehavior flight = this.behavior;
        return flight != null ? flight.pathManager.getPath() : Collections.emptyList();
    }

    @Override
    public void pathTo(BlockPos destination) {
        if (ctx.world() == null || ctx.player() == null) {
            throw new IllegalArgumentException("No player is loaded");
        }
        if (!isSupportedPos(destination)) {
            throw new IllegalArgumentException("The goal must be within bounds to use elytra flight.");
        }

        if (!isSupportedPos(ctx.playerFeet())) {
            throw new IllegalArgumentException("The player must be within bounds to use elytra flight.");
        }

        this.pathTo0(destination, false);
    }

    private void pathTo0(BlockPos destination, boolean appendDestination) {
        if (ctx.player() == null) {
            return;
        }
        this.onLostControl(false);
        this.predictingTerrain = ctx.player().level().dimension() == Level.NETHER && Baritone.settings().elytraPredictTerrain.value;
        this.allowTight = Baritone.settings().elytraAllowTightSpaces.value;
        this.allowAboveBuildLimit = Baritone.settings().elytraAllowAboveBuildLimit.value;
        this.allowAboveRoof = Baritone.settings().elytraAllowAboveRoof.value;
        this.behavior = new ElytraBehavior(this.baritone, this, getNpfContext(), destination, appendDestination);
        if (appendDestination) {
            this.landingSpot = this.behavior.destination;
            this.goingToLandingSpot = true;
        }

        if (ctx.world() != null) {
            this.repackChunks();
        }
        this.behavior.pathTo();
    }

    @Override
    public void pathTo(Goal iGoal) {
        final int x;
        final int y;
        final int z;
        if (iGoal instanceof GoalXZ) {
            GoalXZ goal = (GoalXZ) iGoal;
            x = goal.getX();
            // ElytraBehavior will automatically change the destination height depending on if we're above or below the roof
            y = 64;
            z = goal.getZ();
        } else if (iGoal instanceof GoalBlock) {
            GoalBlock goal = (GoalBlock) iGoal;
            x = goal.x;
            y = goal.y;
            z = goal.z;
        } else {
            throw new IllegalArgumentException("The goal must be a GoalXZ or GoalBlock");
        }

        this.pathTo((new BlockPos(x, y, z)));
    }

    private boolean isSupportedPos(BlockPos pos) {
        final boolean isNether = ctx.world().dimension() == Level.NETHER;
        final int minY = ctx.world().dimensionType().minY();
        final int maxY = (isNether && !Baritone.settings().elytraAllowAboveRoof.value) ? 127 : Math.min(minY + 384, ctx.world().dimensionType().height() + minY);

        final boolean aboveRoof = Baritone.settings().elytraAllowAboveRoof.value;
        final boolean aboveBuild = Baritone.settings().elytraAllowAboveBuildLimit.value;

        final boolean enforceMaxY = isNether ? !(aboveRoof && aboveBuild) : !aboveBuild;

        if (pos.getY() < minY) {
            return false;
        }

        return !enforceMaxY || pos.getY() < maxY;
    }

    private boolean shouldLandForSafety() {
        ItemStack chest = ctx.player().getItemBySlot(EquipmentSlot.CHEST);
        if (chest.getItem() != Items.ELYTRA || chest.getMaxDamage() - chest.getDamageValue() < Baritone.settings().elytraMinimumDurability.value) {
            // elytrabehavior replaces when durability <= minimumDurability, so if durability < minimumDurability then we can reasonably assume that the elytra will soon be broken without replacement
            return true;
        }

        NonNullList<ItemStack> inv = ctx.player().getInventory().getNonEquipmentItems();
        ItemStack offhand = ctx.player().getItemBySlot(EquipmentSlot.OFFHAND);
        int qty = ElytraBehavior.isFireworks(offhand) ? offhand.getCount() : 0;
        for (int i = 0; i < 36; i++) {
            if (ElytraBehavior.isFireworks(inv.get(i))) {
                qty += inv.get(i).getCount();
            }
        }
        if (qty <= Baritone.settings().elytraMinFireworksBeforeLanding.value) {
            return true;
        }
        return false;
    }

    @Override
    public boolean isLoaded() {
        return true;
    }

    @Override
    public boolean isSafeToCancel() {
        return !this.isActive() || !(this.state == State.FLYING || this.state == State.START_FLYING || this.state == State.TAKEOFF_JUMP);
    }

    public enum State {
        LOCATE_JUMP("Finding spot to jump off"),
        PAUSE("Waiting for elytra path"),
        GET_TO_JUMP("Walking to takeoff"),
        TAKEOFF_JUMP("Taking off"),
        START_FLYING("Begin flying"),
        FLYING("Flying"),
        LANDING("Landing");

        public final String description;

        State(String desc) {
            this.description = desc;
        }
    }

    @Override
    public void onRenderPass(RenderEvent event) {
        if (this.behavior != null) this.behavior.onRenderPass(event);
    }

    @Override
    public void onWorldEvent(WorldEvent event) {
        if (event.getState() == EventState.POST) {
            this.onLostControl();
        }
    }

    @Override
    public void onChunkEvent(ChunkEvent event) {
        if (this.behavior != null) this.behavior.onChunkEvent(event);
    }

    @Override
    public void onBlockChange(BlockChangeEvent event) {
        if (this.behavior != null) this.behavior.onBlockChange(event);
    }

    @Override
    public void onReceivePacket(PacketEvent event) {
        ElytraBehavior flight = this.behavior;
        if (flight != null) flight.onReceivePacket(event);
    }

    @Override
    public void onPostTick(TickEvent event) {
        IBaritoneProcess procThisTick = baritone.getPathingControlManager().mostRecentInControl().orElse(null);
        if (this.behavior != null && procThisTick == this) this.behavior.onPostTick(event);
    }

    /**
     * Custom calculation context which makes the player fall into lava
     */
    public static final class WalkOffCalculationContext extends CalculationContext {

        public WalkOffCalculationContext(IBaritone baritone) {
            super(baritone, true);
            this.allowFallIntoLava = true;
            this.minFallHeight = TAKEOFF_MIN_DROP;
            this.maxFallHeightNoWater = 10000;
        }

        @Override
        public double costOfPlacingAt(int x, int y, int z, BlockState current) {
            return COST_INF;
        }

        @Override
        public double breakCostMultiplierAt(int x, int y, int z, BlockState current) {
            return COST_INF;
        }

        @Override
        public double placeBucketCost() {
            return COST_INF;
        }
    }

    private static boolean isInBounds(Level dim, BlockPos pos) {
        DimensionType dimType = dim.dimensionType();
        int minY = dimType.minY();
        int maxY = (dim.dimension() == Level.NETHER && !Baritone.settings().elytraAllowAboveRoof.value) ? 127 : Math.min(minY + 384, dimType.height() + minY);
        return pos.getY() >= minY && pos.getY() < maxY;
    }

    private boolean isSafeBlock(Block block) {
        if (block == Blocks.NETHER_BRICKS) {
            return Baritone.settings().elytraAllowLandOnNetherFortress.value;
        }
        return Baritone.settings().elytraSafeLandingBlocks.value.contains(block);
    }

    private boolean isSafeBlock(BlockPos pos) {
        return isSafeBlock(ctx.world().getBlockState(pos).getBlock());
    }

    private boolean isAtEdge(BlockPos pos) {
        return !isSafeBlock(pos.north())
                || !isSafeBlock(pos.south())
                || !isSafeBlock(pos.east())
                || !isSafeBlock(pos.west())
                // corners
                || !isSafeBlock(pos.north().west())
                || !isSafeBlock(pos.north().east())
                || !isSafeBlock(pos.south().west())
                || !isSafeBlock(pos.south().east());
    }

    private boolean isColumnAir(BlockPos landingSpot, int minHeight) {
        BlockPos.MutableBlockPos mut = new BlockPos.MutableBlockPos(landingSpot.getX(), landingSpot.getY(), landingSpot.getZ());
        final int maxY = mut.getY() + minHeight;
        for (int y = mut.getY() + 1; y <= maxY; y++) {
            mut.set(mut.getX(), y, mut.getZ());
            if (!(ctx.world().getBlockState(mut).getBlock() instanceof AirBlock)) {
                return false;
            }
        }
        return true;
    }

    private boolean hasAirBubble(BlockPos pos) {
        final int radius = 4; // Half of the full width, rounded down, as we're counting blocks in each direction from the center
        BlockPos.MutableBlockPos mut = new BlockPos.MutableBlockPos();
        for (int x = -radius; x <= radius; x++) {
            for (int y = -radius; y <= radius; y++) {
                for (int z = -radius; z <= radius; z++) {
                    mut.set(pos.getX() + x, pos.getY() + y, pos.getZ() + z);
                    if (!(ctx.world().getBlockState(mut).getBlock() instanceof AirBlock)) {
                        return false;
                    }
                }
            }
        }

        return true;
    }

    private BetterBlockPos checkLandingSpot(BlockPos pos, LongOpenHashSet checkedSpots) {
        BlockPos.MutableBlockPos mut = new BlockPos.MutableBlockPos(pos.getX(), pos.getY(), pos.getZ());
        while (mut.getY() >= ctx.world().dimensionType().minY()) {
            if (checkedSpots.contains(mut.asLong())) {
                return null;
            }
            checkedSpots.add(mut.asLong());
            Block block = ctx.world().getBlockState(mut).getBlock();

            if (isSafeBlock(block)) {
                if (!isAtEdge(mut)) {
                    return new BetterBlockPos(mut);
                }
                return null;
            } else if (!(block instanceof AirBlock)) {
                return null;
            }
            mut.set(mut.getX(), mut.getY() - 1, mut.getZ());
        }
        return null; // void
    }

    private BetterBlockPos findSafeLandingSpot() {
        // Search around the end of the path if that area is actually loaded, otherwise around the player.
        final BetterBlockPos center = this.landingSearchCenter != null ? this.landingSearchCenter : ctx.playerFeet();
        final boolean useHeightmap = ctx.player().getY() > ctx.world().getHeight(Heightmap.Types.MOTION_BLOCKING, center.getX(), center.getZ());
        if (this.landingSearchState == null || !this.landingSearchState.isCompatible(center, useHeightmap)) {
            this.landingSearchState = new LandingSearchState(center, useHeightmap);
        }

        BetterBlockPos landingSpot = this.landingSearchState.advance();
        if (landingSpot != null || this.landingSearchState.exhausted) {
            this.landingSearchState = null;
        }
        return landingSpot;
    }

    private boolean isChunkLoaded(BetterBlockPos pos) {
        return ctx.world().getChunkSource().hasChunk(pos.x >> 4, pos.z >> 4);
    }

    private final class LandingSearchState {
        private final BetterBlockPos center;
        private final boolean useHeightmap;
        private final Queue<BetterBlockPos> queue;
        private final Set<BetterBlockPos> visited = new HashSet<>();
        private final LongOpenHashSet checkedPositions = new LongOpenHashSet();
        private boolean exhausted;

        private LandingSearchState(BetterBlockPos center, boolean useHeightmap) {
            this.center = center;
            this.useHeightmap = useHeightmap;

            this.queue = new PriorityQueue<>(Comparator.<BetterBlockPos>comparingInt(pos -> (pos.x - center.x) * (pos.x - center.x) + (pos.z - center.z) * (pos.z - center.z)).thenComparingInt(pos -> -pos.y));
            enqueue(center);
            if (!useHeightmap && (!isChunkLoaded(center) || !isInBounds(ctx.world(), center) || !ctx.world().getBlockState(center).isAir())) {
                // A solid endpoint can't seed an underground flood fill. Seed it from the flyer,
                // but keep the endpoint as the center for distance and radius calculations.
                enqueue(ctx.playerFeet());
            }
        }

        private boolean isCompatible(BetterBlockPos center, boolean useHeightmap) {
            // Keep the state alive while the player flies around the search center so the search can
            // continue (and keep growing outward) over many ticks.
            return this.useHeightmap == useHeightmap && this.center.equals(center);
        }

        private int horizontalDistanceSq(BetterBlockPos pos) {
            final int dx = pos.x - this.center.x;
            final int dz = pos.z - this.center.z;
            return dx * dx + dz * dz;
        }

        private void enqueue(BetterBlockPos pos) {
            // Enqueue everything, even positions just outside the current radius. The queue is ordered
            // by distance to the center, so they will be the next ring when the radius grows.
            if (this.visited.add(pos)) {
                this.queue.add(pos);
            }
        }

        private BetterBlockPos advance() {
            final long deadline = System.nanoTime() + LANDING_SEARCH_BUDGET_NANOS;
            while (!this.queue.isEmpty()) {
                if (System.nanoTime() >= deadline) {
                    return null;
                }
                final BetterBlockPos qPos = this.queue.peek();
                final int distSq = this.horizontalDistanceSq(qPos);
                if (distSq > landingSpotscandist * landingSpotscandist) {
                    // Everything within the current radius has been checked. Grow the radius by one
                    // block (the next ring is already queued) and keep going, so we find the closest
                    // possible spot instead of only searching a fixed box.
                    landingSpotscandist += 1.0;
                    if (((int) landingSpotscandist) % LANDING_SEARCH_LOG_STEP == 0) {
                        logDirect("No safe landing spot within " + (int) landingSpotscandist + " blocks, expanding search...");
                    }
                    continue;
                }
                this.queue.poll();
                if (!isChunkLoaded(qPos)) {
                    continue;
                }
                BetterBlockPos landing = this.useHeightmap ? this.advanceHeightmap(qPos) : this.advanceUnderground(qPos);
                if (landing != null) {
                    return landing;
                }
            }
            this.exhausted = true;
            return null;
        }

        private BetterBlockPos advanceUnderground(BetterBlockPos pos) {
            if (isInBounds(ctx.world(), pos) && ctx.world().getBlockState(pos).isAir()) {
                BetterBlockPos actualLandingSpot = checkLandingSpot(pos, this.checkedPositions);
                if (actualLandingSpot != null) {
                    landingColumnHeight = SHORT_LANDING_COLUMN_HEIGHT;
                    if (isColumnAir(actualLandingSpot, landingColumnHeight) && hasAirBubble(actualLandingSpot.above(landingColumnHeight)) && !badLandingSpots.contains(actualLandingSpot.above(landingColumnHeight))) {
                        return actualLandingSpot.above(landingColumnHeight);
                    }
                }
                enqueue(pos.north());
                enqueue(pos.east());
                enqueue(pos.south());
                enqueue(pos.west());
                enqueue(pos.above());
                enqueue(pos.below());
            }
            return null;
        }

        private BetterBlockPos advanceHeightmap(BetterBlockPos qPos) {
            int height = ctx.world().getHeight(Heightmap.Types.MOTION_BLOCKING, qPos.getX(), qPos.getZ());
            BetterBlockPos pos = new BetterBlockPos(qPos.getX(), height + 1, qPos.getZ());
            if (isInBounds(ctx.world(), pos) && ctx.world().getBlockState(pos).isAir()) {
                BetterBlockPos actualLandingSpot = checkLandingSpot(pos, this.checkedPositions);
                if (actualLandingSpot != null) {
                    landingColumnHeight = ctx.playerFeet().y - actualLandingSpot.y < LONG_LANDING_COLUMN_HEIGHT ? SHORT_LANDING_COLUMN_HEIGHT : LONG_LANDING_COLUMN_HEIGHT;
                    if (hasAirBubble(actualLandingSpot.above(landingColumnHeight)) && !badLandingSpots.contains(actualLandingSpot.above(landingColumnHeight))) {
                        return actualLandingSpot.above(landingColumnHeight);
                    }
                }
                enqueue(pos.north());
                enqueue(pos.east());
                enqueue(pos.south());
                enqueue(pos.west());
            }
            return null;
        }
    }

    private NetherPathfinderContext getNpfContext() {
        if (this.npfContext == null) {
            WorldData data = Baritone.settings().elytraUseCache.value ? baritone.getWorldProvider().getCurrentWorld() : null;
            this.npfContext = new NetherPathfinderContext(
                    Baritone.settings().elytraNetherSeed.value,
                    data == null ? null : data.directory.resolve("cache"),
                    ctx.world()
            );
        }
        return this.npfContext;
    }

}
