package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.capability.PlayerAnimatableCapability;
import com.elfmcys.ysm.client.physics.debug.PhysicsDebugController;
import com.elfmcys.ysm.config.ClientConfig;
import it.unimi.dsi.fastutil.ints.Int2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Comparator;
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
        private final Int2DoubleOpenHashMap behindSinceTicks = new Int2DoubleOpenHashMap();

        public Tracker() {
            behindSinceTicks.defaultReturnValue(Double.NaN);
        }

        public List<LodMode> evaluate(List<Candidate> candidates, Config config, long worldFrame, double worldTicks) {
            int count = candidates.size();
            var result = new ArrayList<LodMode>(count);
            for (int i = 0; i < count; i++) {
                result.add(LodMode.SUSPENDED);
            }
            double maxDistSq = config.maxDistance() * config.maxDistance();
            double reducedDistSq = config.reducedRateDistance() * config.reducedRateDistance();
            var eligible = new ArrayList<Integer>(count);
            var nextBehind = behindSinceTicks.isEmpty() ? null : new Int2DoubleOpenHashMap(behindSinceTicks.size());
            if (nextBehind != null) {
                nextBehind.defaultReturnValue(Double.NaN);
            }
            for (int i = 0; i < count; i++) {
                var candidate = candidates.get(i);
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
                    if (nextBehind == null) {
                        nextBehind = new Int2DoubleOpenHashMap(4);
                        nextBehind.defaultReturnValue(Double.NaN);
                    }
                    nextBehind.put(candidate.entityId(), recorded);
                    if (!Double.isNaN(first) && worldTicks - first >= config.offscreenGraceTicks()) {
                        continue;
                    }
                }
                eligible.add(i);
            }
            behindSinceTicks.clear();
            if (nextBehind != null && !nextBehind.isEmpty()) {
                behindSinceTicks.putAll(nextBehind);
            }
            if (eligible.isEmpty() || config.maxActivePlayers() <= 0) {
                return result;
            }
            if (eligible.size() > config.maxActivePlayers()) {
                eligible.sort(Comparator.comparingDouble(index -> candidates.get(index).distanceSq()));
            }
            int limit = Math.min(eligible.size(), config.maxActivePlayers());
            for (int rank = 0; rank < limit; rank++) {
                int index = eligible.get(rank);
                var candidate = candidates.get(index);
                if (candidate.distanceSq() <= reducedDistSq) {
                    result.set(index, LodMode.FULL);
                } else {
                    boolean stepThisFrame = ((worldFrame + candidate.entityId()) & 1L) == 0L;
                    result.set(index, stepThisFrame ? LodMode.FULL : LodMode.REUSE_ONLY);
                }
            }
            return result;
        }

        public void clear() {
            behindSinceTicks.clear();
        }
    }

    private static final Tracker TRACKER = new Tracker();
    private static final Map<AnimatableEntity<?>, LodMode> FRAME_MODES = new Reference2ObjectOpenHashMap<>(32);

    private PhysicsLodScheduler() {}

    public static void beginFrame(List<WeakReference<AnimatableEntity<?>>> owners, float partialTick, long worldFrame) {
        FRAME_MODES.clear();
        var mc = Minecraft.getInstance();
        if (mc == null || mc.level == null) {
            return;
        }
        var camera = mc.gameRenderer.getMainCamera();
        var camPos = camera.getPosition();
        var lookVec = camera.getLookVector();
        double lx = lookVec.x(), ly = lookVec.y(), lz = lookVec.z();
        double worldTicks = (double)mc.level.getGameTime() + partialTick;
        var activeOwners = new ArrayList<AnimatableEntity<?>>(owners.size());
        var candidates = new ArrayList<Candidate>(owners.size());
        for (var ref : owners) {
            var owner = ref.get();
            if (owner == null || !owner.isActive() || !owner.isWorldPlayer()) {
                continue;
            }
            var entity = owner.getEntity();
            boolean local = owner instanceof PlayerAnimatableCapability player && player.isLocalPlayer();
            boolean debugged = PhysicsDebugController.tokenFor(owner) != null;
            double ex = Mth.lerp(partialTick, entity.xOld, entity.getX());
            double ey = Mth.lerp(partialTick, entity.yOld, entity.getY()) + entity.getBbHeight() * 0.5;
            double ez = Mth.lerp(partialTick, entity.zOld, entity.getZ());
            double dx = ex - camPos.x, dy = ey - camPos.y, dz = ez - camPos.z;
            double distSq = dx * dx + dy * dy + dz * dz;
            boolean behind = false;
            if (!local && !debugged && distSq > BEHIND_MIN_DISTANCE_SQ) {
                double invDist = 1.0 / Math.sqrt(distSq);
                double dot = (dx * lx + dy * ly + dz * lz) * invDist;
                behind = dot < BEHIND_DOT_THRESHOLD;
            }
            activeOwners.add(owner);
            candidates.add(new Candidate(entity.getId(), local || debugged, distSq, behind));
        }
        if (activeOwners.isEmpty()) {
            TRACKER.clear();
            return;
        }
        var modes = TRACKER.evaluate(candidates, Config.current(), worldFrame, worldTicks);
        for (int i = 0; i < activeOwners.size(); i++) {
            FRAME_MODES.put(activeOwners.get(i), modes.get(i));
        }
    }

    public static LodMode modeFor(AnimatableEntity<?> owner) {
        var scheduled = FRAME_MODES.get(owner);
        if (scheduled != null) {
            return scheduled;
        }
        return Config.current().enabled() ? LodMode.FULL : LodMode.SUSPENDED;
    }

    public static void endFrame() {
        FRAME_MODES.clear();
    }

    public static void reset() {
        FRAME_MODES.clear();
        TRACKER.clear();
    }
}
