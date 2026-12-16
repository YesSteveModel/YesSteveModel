package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.capability.PlayerAnimatableCapability;
import com.elfmcys.ysm.client.physics.debug.PhysicsDebugController;
import com.elfmcys.ysm.config.ClientConfig;
import it.unimi.dsi.fastutil.ints.Int2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import org.jetbrains.annotations.Nullable;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Main-thread per-frame LOD and budget scheduler for visual physics.
 *
 * <p>
 * Decisions are computed once before parallel animation submission and published in a frame-local map read by
 * {@link AnimatableEntity} on the main thread during frame capture, avoiding worker-thread contention.
 */
public final class PhysicsLodScheduler {
    private static final double BEHIND_DOT_THRESHOLD = -0.25;
    private static final double BEHIND_MIN_DISTANCE_SQ = 36.0;

    public enum LodMode {
        FULL, REUSE_ONLY, SUSPENDED
    }

    public record Config(boolean enabled, double maxDistance, double reducedRateDistance, int maxActivePlayers,
        int offscreenGraceTicks) {

        public static final Config DEFAULT = new Config(true, 32.0, 16.0, 16, 30);

        public static Config current() {
            try {
                if (ClientConfig.PHYSICS_ENABLED == null) {
                    return DEFAULT;
                }
                return new Config(ClientConfig.PHYSICS_ENABLED.get(), ClientConfig.PHYSICS_MAX_DISTANCE.get(),
                    ClientConfig.PHYSICS_REDUCED_RATE_DISTANCE.get(), ClientConfig.PHYSICS_MAX_ACTIVE_PLAYERS.get(),
                    ClientConfig.PHYSICS_OFFSCREEN_GRACE_TICKS.get());
            } catch (IllegalStateException ignored) {
                return DEFAULT;
            }
        }
    }

    public record Candidate(int entityId, boolean exempt, double distanceSq, boolean behindCamera) {
    }

    public static final class Tracker {
        private Int2DoubleOpenHashMap behindSinceTicks = new Int2DoubleOpenHashMap();
        private Int2DoubleOpenHashMap nextBehind = new Int2DoubleOpenHashMap();
        private final IntArrayList eligible = new IntArrayList();

        public Tracker() {
            behindSinceTicks.defaultReturnValue(Double.NaN);
            nextBehind.defaultReturnValue(Double.NaN);
        }

        /** Replaces the caller's modes in candidate order, including players excluded from the budget. */
        public void evaluate(List<Candidate> candidates, Config config, long worldFrame, double worldTicks,
            List<LodMode> result) {
            int count = candidates.size();
            result.clear();
            eligible.clear();
            nextBehind.clear();
            double maxDistSq = config.maxDistance() * config.maxDistance();
            double reducedDistSq = config.reducedRateDistance() * config.reducedRateDistance();
            for (int i = 0; i < count; i++) {
                var candidate = candidates.get(i);
                result.add(LodMode.SUSPENDED);
                if (candidate.exempt()) {
                    result.set(i, config.enabled() ? LodMode.FULL : LodMode.SUSPENDED);
                    continue;
                }
                if (!config.enabled() || candidate.distanceSq() > maxDistSq) {
                    continue;
                }
                if (candidate.behindCamera()) {
                    double first = behindSinceTicks.get(candidate.entityId());
                    double recorded = Double.isNaN(first) ? worldTicks : first;
                    nextBehind.put(candidate.entityId(), recorded);
                    if (worldTicks - recorded >= config.offscreenGraceTicks()) {
                        continue;
                    }
                }
                eligible.add(i);
            }
            var previous = behindSinceTicks;
            behindSinceTicks = nextBehind;
            nextBehind = previous;
            if (eligible.isEmpty() || config.maxActivePlayers() <= 0) {
                return;
            }
            if (eligible.size() > config.maxActivePlayers()) {
                // Preserve registration order for equal distances without boxing or a stable sort buffer.
                eligible.unstableSort((int a, int b) -> {
                    int order = Double.compare(candidates.get(a).distanceSq(), candidates.get(b).distanceSq());
                    return order != 0 ? order : Integer.compare(a, b);
                });
            }
            int limit = Math.min(eligible.size(), config.maxActivePlayers());
            for (int rank = 0; rank < limit; rank++) {
                int index = eligible.getInt(rank);
                var candidate = candidates.get(index);
                if (candidate.distanceSq() <= reducedDistSq) {
                    result.set(index, LodMode.FULL);
                } else {
                    boolean stepThisFrame = ((worldFrame + candidate.entityId()) & 1L) == 0L;
                    result.set(index, stepThisFrame ? LodMode.FULL : LodMode.REUSE_ONLY);
                }
            }
        }

        public void clear() {
            behindSinceTicks.clear();
            nextBehind.clear();
        }
    }

    private static final Tracker TRACKER = new Tracker();
    private static final List<AnimatableEntity<?>> ACTIVE_OWNERS = new ArrayList<>();
    private static final List<Candidate> CANDIDATES = new ArrayList<>();
    private static final List<LodMode> MODES = new ArrayList<>();
    private static final Map<AnimatableEntity<?>, LodMode> FRAME_MODES = new Reference2ObjectOpenHashMap<>(32);
    private static @Nullable Config frameConfig;

    // Only the main thread observes configuration. Discarding the token revokes even unrequested GUI histories.
    private static @Nullable Object enabledEpoch;

    public static void observeEnabled() {
        boolean enabled;
        try {
            enabled = ClientConfig.PHYSICS_ENABLED == null || ClientConfig.PHYSICS_ENABLED.get();
        } catch (IllegalStateException ignored) {
            enabled = Config.DEFAULT.enabled();
        }
        if (!enabled)
            enabledEpoch = null;
        else if (enabledEpoch == null)
            enabledEpoch = new Object();
    }

    static @Nullable Object epoch() {
        return enabledEpoch;
    }

    private PhysicsLodScheduler() {}

    public static void beginFrame(List<WeakReference<AnimatableEntity<?>>> owners, float partialTick, long worldFrame) {
        FRAME_MODES.clear();
        frameConfig = Config.current();
        var mc = Minecraft.getInstance();
        if (!frameConfig.enabled() || mc == null || mc.level == null) {
            TRACKER.clear();
            return;
        }
        var camera = mc.gameRenderer.getMainCamera();
        var camPos = camera.getPosition();
        var lookVec = camera.getLookVector();
        double lx = lookVec.x(), ly = lookVec.y(), lz = lookVec.z();
        double worldTicks = (double)mc.level.getGameTime() + partialTick;
        for (var ref : owners) {
            var owner = ref.get();
            if (owner == null || !owner.isActive() || !owner.world.canSamplePhysics()) {
                continue;
            }
            var entity = owner.getEntity();
            boolean exempt = isExempt(owner);
            double ex = Mth.lerp(partialTick, entity.xOld, entity.getX());
            double ey = Mth.lerp(partialTick, entity.yOld, entity.getY()) + entity.getBbHeight() * 0.5;
            double ez = Mth.lerp(partialTick, entity.zOld, entity.getZ());
            double dx = ex - camPos.x, dy = ey - camPos.y, dz = ez - camPos.z;
            double distSq = dx * dx + dy * dy + dz * dz;
            boolean behind = false;
            if (!exempt && distSq > BEHIND_MIN_DISTANCE_SQ) {
                double invDist = 1.0 / Math.sqrt(distSq);
                double dot = (dx * lx + dy * ly + dz * lz) * invDist;
                behind = dot < BEHIND_DOT_THRESHOLD;
            }
            ACTIVE_OWNERS.add(owner);
            CANDIDATES.add(new Candidate(entity.getId(), exempt, distSq, behind));
        }
        TRACKER.evaluate(CANDIDATES, frameConfig, worldFrame, worldTicks, MODES);
        for (int i = 0; i < ACTIVE_OWNERS.size(); i++) {
            FRAME_MODES.put(ACTIVE_OWNERS.get(i), MODES.get(i));
        }
    }

    private static boolean isExempt(AnimatableEntity<?> owner) {
        return owner instanceof PlayerAnimatableCapability player && player.isLocalPlayer()
            || PhysicsDebugController.tokenFor(owner) != null;
    }

    public static LodMode modeFor(AnimatableEntity<?> owner) {
        if (enabledEpoch == null)
            return LodMode.SUSPENDED;
        if (frameConfig == null)
            return LodMode.FULL;
        if (!frameConfig.enabled())
            return LodMode.SUSPENDED;
        var scheduled = FRAME_MODES.get(owner);
        if (scheduled != null)
            return scheduled;
        // A remote installation becoming ready during dispatch enters the next frame's ranking.
        return isExempt(owner) ? LodMode.FULL : LodMode.SUSPENDED;
    }

    public static void endFrame() {
        ACTIVE_OWNERS.clear();
        CANDIDATES.clear();
        MODES.clear();
        FRAME_MODES.clear();
        frameConfig = null;
    }

    public static void reset() {
        enabledEpoch = null;
        endFrame();
        TRACKER.clear();
    }
}
