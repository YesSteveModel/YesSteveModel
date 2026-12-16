package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.client.animation.AnimationParallelTicker;
import com.elfmcys.ysm.client.animation.physics.PhysicsManager;
import com.elfmcys.ysm.client.demand.ClientDemandCoordinator.InstallationResult;
import com.elfmcys.ysm.client.sound.instance.AudioPlaybackFactory;
import com.elfmcys.ysm.expression.host.PlayerQueryAccess;
import com.elfmcys.ysm.expression.host.PlayerQueryProjection;
import com.elfmcys.ysm.expression.host.SubjectSample;
import com.elfmcys.ysm.expression.host.SubjectSampleAccess;
import com.elfmcys.ysm.geckolib3.core.PlayState;
import com.elfmcys.ysm.geckolib3.core.controller.BedrockAnimationController;
import com.elfmcys.ysm.geckolib3.core.controller.CodedAnimationController;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.elfmcys.ysm.geckolib3.core.manager.AnimationData;
import com.elfmcys.ysm.geckolib3.geo.RenderContext;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.resource.client.ResourceLease;
import com.elfmcys.ysm.model.resource.client.ResourceRequest;
import com.elfmcys.ysm.util.StringPool;
import com.elfmcys.ysm.util.UnsafeUtil;
import net.minecraft.SharedConstants;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.WalkAnimationState;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.*;

public final class PlayerAnimationHostFixture {
    private PlayerAnimationHostFixture() {}

    public static void verifyControllerRoaming(ResourceRequest request, ResourceLease lease, ModelRenderTarget target,
        ModelContent content) throws Exception {
        var subject = headlessPlayer();
        var owner = new HostOwner(subject, new EntityModelBinding(new FixtureModels(request, content))) {
            @Override
            protected void prepareAnimationControllers(ModelRenderTarget target, AnimationData animations) {
                animations.addAnimationController(new BedrockAnimationController<>(this, "controller.main", 0));
            }
        };
        try {
            owner.installReadyForPreview(request, lease);
            assertSame(target, owner.getModelRenderTarget());
            subject.tickCount = 20;
            assertTrue(owner.animationOnly(0, RenderContext.levelImmutable()));
            assertEquals(1F, owner.roaming("only"));
        } finally {
            owner.retire();
        }
    }

    public static void verifyOptionalAnimationPlayback(ResourceRequest request, ResourceLease lease,
        ModelRenderTarget target, ModelContent content) throws Exception {
        var body = RenderContext.levelImmutable();
        var subject = headlessPlayer();
        var owner = new HostOwner(subject, new EntityModelBinding(new FixtureModels(request, content))) {
            @Override
            protected void prepareAnimationControllers(ModelRenderTarget target, AnimationData animations) {
                animations.addAnimationController(new CodedAnimationController<>(this, "optional", 0, event -> {
                    event.getCodedController().setAnimation(event.getEntityTickCount() == 20 ? "bad" : "healthy");
                    return PlayState.CONTINUE;
                }));
            }

            @Override
            protected void codeAnimation(AnimationEvent<? extends AnimatableEntity<HostPlayer>> event,
                boolean update) {}
        };
        try {
            owner.installReadyForPreview(request, lease);
            assertSame(target, owner.getModelRenderTarget());

            subject.tickCount = 20;
            assertTrue(owner.animationOnly(0, body));
            assertEquals(AnimationStore.State.FAILED, target.animations().state("bad"));

            subject.tickCount = 21;
            assertTrue(owner.animationOnly(0, body));
            assertEquals(2.0F, owner.bodyX(), 0.0001F);
            subject.tickCount = 26;
            assertTrue(owner.animationOnly(0, body));
            assertEquals(6.0F, owner.bodyX(), 0.0001F);
            assertSame(target, owner.getModelRenderTarget());
        } finally {
            owner.retire();
        }
    }

    public static void verifySubjectSample(ResourceRequest request, ResourceLease lease, ModelContent content)
        throws Exception {
        var subject = headlessPlayer(SprintingHostPlayer.class);
        var walkAnimation = LivingEntity.class.getField("walkAnimation");
        walkAnimation.setAccessible(true);
        walkAnimation.set(subject, new WalkAnimationState());
        subject.abilities = new Abilities();
        var owner = new HostOwner(subject, new EntityModelBinding(new FixtureModels(request, content)));
        try {
            owner.installReadyForPreview(request, lease);
            subject.tickCount = 20;
            subject.setXRot(-35F);
            subject.xRotO = -35F;
            assertTrue(owner.animationOnly(0, RenderContext.levelImmutable()));
            assertEquals(35F, owner.roaming("pitch"));
            assertEquals(1F, owner.roaming("running"));
            assertFalse(owner.animation.createEvent(0, RenderContext.levelImmutable(), null).isMoving());
            for (float direction : new float[] {-1, 1}) {
                assertMovement(owner, direction * 0.14f, false);
                assertMovement(owner, direction * 0.15f, true);
                assertMovement(owner, direction * 0.5f, true);
            }
        } finally {
            owner.retire();
        }
    }

    private static void assertMovement(HostOwner owner, float speed, boolean expected) {
        // At partial tick zero the event reads the previous walk speed.
        owner.entity.walkAnimation.update(speed, 1);
        owner.entity.walkAnimation.update(0, 1);
        var event = owner.animation.createEvent(0, RenderContext.levelImmutable(), null);
        assertEquals(speed, event.getLimbSwingAmount());
        assertEquals(expected, event.isMoving());
    }

    public static void verifyRenderPasses(ResourceRequest request, ResourceLease lease, ModelContent content)
        throws Exception {
        var body = RenderContext.levelImmutable();
        var inventory = new RenderContext(false, false, false, true, false, false, false);
        var subject = headlessPlayer();
        HostOwner owner = new HostOwner(subject, new EntityModelBinding(new FixtureModels(request, content))) {
            @Override
            protected boolean worldSubjectSamplePublisher(HostPlayer player) {
                return true;
            }
        };
        try {
            owner.installReadyForPreview(request, lease);
            subject.tickCount = 20;
            var canonical = assertNotNullResult(owner.update(0, body));
            var sample = assertNotNullResult(subject.ysm$subjectSample());
            assertNotSame(SubjectSample.MISSING, sample);
            var poses = assertNotNullResult(canonical.modelState.getNativeState().getBonePoses());
            assertSame(canonical, owner.update(0, body));
            assertSame(poses, canonical.modelState.getNativeState().getBonePoses());

            var alternate = assertNotNullResult(owner.update(0, inventory));
            assertNotSame(canonical, alternate);
            assertSame(canonical.modelState, owner.outputs.previousModelState());
            assertSame(canonical, owner.update(0, body));
            assertNotSame(poses, canonical.modelState.getNativeState().getBonePoses());
            assertSame(sample, subject.ysm$subjectSample());
            assertEquals(1, owner.mainTicks);

            var failure = new IllegalStateException("draw failed");
            assertSame(failure,
                assertThrows(IllegalStateException.class, () -> owner.consumePrepared(canonical, data -> {
                    assertTrue(owner.canConsume(data, body));
                    assertFalse(owner.canConsume(alternate, inventory));
                    throw failure;
                })));
            assertTrue(owner.canConsume(alternate, inventory));
            assertTrue(owner.consumePrepared(canonical, data -> {
                owner.retire();
                assertFalse(owner.canConsume(data, body));
                assertTrue(data.modelState.isValid());
                return true;
            }));
            assertFalse(canonical.modelState.isValid());
            assertFalse(alternate.modelState.isValid());
            assertSame(SubjectSample.MISSING, subject.ysm$subjectSample());
        } finally {
            owner.retire();
        }
    }

    private enum Pass {
        MAIN, OBSERVE, REUSE
    }

    public static void verifyAdmission(ResourceRequest request, ResourceLease lease, ModelContent content,
        boolean mutableFirst) throws Exception {
        var body = RenderContext.levelImmutable();
        var inventory = new RenderContext(false, false, false, true, false, false, false);
        var subject = headlessPlayer();
        HostOwner owner = new HostOwner(subject, new EntityModelBinding(new FixtureModels(request, content)), true) {
            @Override
            public int getFrameRateLimit() {
                return 10;
            }

            @Override
            protected boolean worldSubjectSamplePublisher(HostPlayer player) {
                return true;
            }
        };
        try {
            owner.world.join();
            owner.updateModelAndTexture(content.modelId(), request.requestedTexture());
            assertEquals(InstallationResult.INSTALLED, owner.install(request, lease, false, true));
            assertPass(owner, 0, 0, mutableFirst ? inventory : body, Pass.MAIN);
            assertPass(owner, 0, 0, body, mutableFirst ? Pass.OBSERVE : Pass.REUSE);
            assertPass(owner, 0, 0, body, Pass.REUSE);
            assertPass(owner, 0, 0, inventory, Pass.OBSERVE);
            assertPass(owner, 0, 0, body, Pass.OBSERVE);

            // A 10 Hz main sample costs two ticks. Mutable draws still need their own poses between samples.
            assertPass(owner, 0, 0.5F, body, Pass.REUSE);
            assertPass(owner, 1, 0.75F, inventory, Pass.OBSERVE);
            assertPass(owner, 1, 0.75F, body, Pass.OBSERVE);
            assertPass(owner, 1, 0.75F, body, Pass.REUSE);
            assertPass(owner, 2, 0, inventory, Pass.OBSERVE);
            assertPass(owner, 2, 0, inventory, Pass.OBSERVE);
            assertPass(owner, 2, 0, body, Pass.MAIN);
            assertPass(owner, 2, 0, inventory, Pass.OBSERVE);
            assertPass(owner, 2, 0, body, Pass.OBSERVE);
            assertPass(owner, 2, 0, body, Pass.REUSE);

            // An opportunity reserved by a mutable pass expires when animation time advances.
            assertPass(owner, 4, 0, inventory, Pass.OBSERVE);
            assertPass(owner, 4, 0.25F, body, Pass.OBSERVE);
            assertPass(owner, 4, 0.25F, body, Pass.REUSE);
            // The headless host has no local player to enumerate owners. Submit this one in the real frame window.
            subject.tickCount = 6;
            AnimationParallelTicker.beginFrame();
            AnimationParallelTicker.renderWorld(0.25F, () -> {
                owner.world.submit(0.25F);
                assertTrue(owner.hasPendingUpdate());
                assertNotNull(owner.update(0.25F, body));
                assertFalse(owner.hasPendingUpdate());
                assertEquals(3, owner.mainTicks);
                assertPass(owner, 6, 0.25F, inventory, Pass.OBSERVE);
                assertPass(owner, 6, 0.25F, body, Pass.OBSERVE);
                assertPass(owner, 6, 0.25F, body, Pass.REUSE);
            });
            AnimationParallelTicker.beginFrame();
            AnimationParallelTicker.renderWorld(0.25F, () -> owner.world.submit(0.25F));
            assertFalse(owner.hasPendingUpdate());
            assertEquals(3, owner.mainTicks);
            subject.tickCount = 8;
            AnimationParallelTicker.beginFrame();
            AnimationParallelTicker.renderWorld(0.25F, () -> owner.world.submit(0.25F));
            assertTrue(owner.completedWorldSample);
            assertEquals(4, owner.mainTicks);
            assertPass(owner, 8, 0.25F, body, Pass.REUSE);
        } finally {
            owner.retire();
            AnimationParallelTicker.retireLevel(subject.level());
        }
    }

    private static void assertPass(HostOwner owner, int tick, float partialTick, RenderContext context, Pass expected) {
        var subject = owner.getEntity();
        subject.tickCount = tick;
        var sample = subject.ysm$subjectSample();
        var main = owner.mainTicks;
        var observations = owner.observations;
        assertNotNull(owner.update(partialTick, context));
        assertEquals(expected == Pass.MAIN ? 1 : 0, owner.mainTicks - main);
        assertEquals(expected == Pass.OBSERVE ? 1 : 0, owner.observations - observations);
        assertEquals(expected == Pass.MAIN, subject.ysm$subjectSample() != sample);
        assertEquals(expected == Pass.MAIN && context.isWorldBody(), owner.completedWorldSample);
        assertEquals(tick + partialTick, owner.animation.seekTime());
    }

    public static void verifyOrdinaryTimeline(ResourceRequest main, ResourceLease first, ResourceRequest blue,
        ResourceLease compatible, ResourceLease replacement, ModelContent content) throws Exception {
        var body = RenderContext.levelImmutable();
        var inventory = new RenderContext(false, false, false, true, false, false, false);
        var shadow = new RenderContext(false, true, false, false, false, false, false);
        var subject = headlessPlayer();
        var sounds = new ArrayList<String>();
        var springs = new HashMap<RenderContext, PhysicsManager>();
        HostOwner owner = new HostOwner(subject, new EntityModelBinding(new FixtureModels(main, content))) {
            @Override
            public Optional<AudioPlaybackFactory> getSoundPlayback(String name) {
                sounds.add(name);
                return Optional.empty();
            }

            @Override
            protected void codeAnimation(AnimationEvent<? extends AnimatableEntity<HostPlayer>> event, boolean update) {
                super.codeAnimation(event, update);
                springs.put(event.getRenderContext(), getPhysicsManager(event));
            }
        };
        try {
            owner.installReadyForPreview(main, first);
            subject.tickCount = 20;
            assertTrue(owner.animationOnly(0, body));
            assertTrue(owner.completedWorldSample);
            assertTrue(owner.animationOnly(0, inventory));
            assertFalse(owner.completedWorldSample);
            assertEquals(12, owner.roaming("updates"));
            assertEquals(0, owner.roaming("age"));
            assertEquals(1, owner.roaming("init"));
            assertEquals(List.of("tick"), sounds);

            subject.tickCount++;
            assertTrue(owner.animationOnly(0, inventory));
            assertFalse(owner.completedWorldSample);
            assertEquals(122, owner.roaming("updates"));
            assertEquals(0.05F, owner.roaming("age"));
            assertEquals(1, owner.mainTicks);
            assertTrue(owner.animationOnly(0, body));
            assertTrue(owner.completedWorldSample);
            assertEquals(1221, owner.roaming("updates"));
            assertEquals(List.of("tick", "tick"), sounds);

            owner.installReadyForPreview(blue, compatible);
            assertEquals(1, owner.animation.modelAgeTicks());
            assertEquals(1221, owner.roaming("updates"));

            owner.selectModel(content.modelId(), main.requestedTexture(), new Object());
            owner.installReadyForPreview(main, replacement);
            assertEquals(0, owner.animation.modelAgeTicks());
            assertEquals(1, owner.animation.seekTime());
            assertTrue(owner.animationOnly(0, inventory));
            assertFalse(owner.completedWorldSample);
            assertTrue(owner.animationOnly(0, body));
            assertFalse(owner.completedWorldSample, "Restoring the pose after mutable startup cannot drive physics");
            assertEquals(3, owner.mainTicks);
            assertEquals(12, owner.roaming("updates"));
            assertEquals(0, owner.roaming("age"));
            assertEquals(1, owner.roaming("init"));
            assertEquals(List.of("tick", "tick"), sounds,
                "The first inventory pass can advance scripts without playing the world owner's sound");
            assertTrue(owner.animationOnly(0, shadow));
            assertFalse(owner.completedWorldSample);
            assertSame(springs.get(body), assertNotNullResult(springs.get(shadow)));
            assertNotSame(springs.get(body), assertNotNullResult(springs.get(inventory)));

            owner.limitByDraw = true;
            owner.animation.countRender();
            subject.tickCount++;
            assertTrue(owner.animationOnly(0, body));
            assertTrue(owner.completedWorldSample);
            assertEquals(4, owner.mainTicks, "The previous draw makes the higher rate available immediately");

            subject.tickCount++;
            assertTrue(owner.animationOnly(0, body));
            assertFalse(owner.completedWorldSample);
            assertEquals(4, owner.mainTicks, "A frame without a draw makes the lower rate apply immediately");
            assertEquals(3, owner.animation.seekTime());
            assertEquals(1, owner.getStateTracker().getRenderTickDelta());

            owner.cancelNextSample = true;
            subject.tickCount += 2;
            assertTrue(owner.animationOnly(0, body));
            assertFalse(owner.cancelNextSample);
            assertFalse(owner.completedWorldSample, "A cancelled main update cannot drive physics");
            assertEquals(3, owner.getStateTracker().getRenderTickDelta(), "The admitted sample includes skipped time");
            subject.tickCount--;
            assertTrue(owner.animationOnly(0, body));
            assertEquals(5, owner.animation.seekTime());
            assertEquals(5, owner.mainTicks, "A backwards observation cannot replay the cancelled sample");
            subject.tickCount += 3;
            assertTrue(owner.animationOnly(0, body));
            assertEquals(2, owner.getStateTracker().getRenderTickDelta(), "An admitted sample is not rolled back");
            assertEquals(6, owner.mainTicks);
        } finally {
            owner.retire();
        }
    }

    private static <T> T assertNotNullResult(T value) {
        assertNotNull(value);
        return value;
    }

    private record FixtureModels(ResourceRequest request,
        ModelContent content) implements EntityModelBinding.ModelAccess {
        @Override
        public ModelContent content(ModelId modelId) {
            return content.modelId().equals(modelId) ? content : null;
        }

        @Override
        public ResourceRequest resourceRequest(ModelId modelId, String targetId, String textureName) {
            return request;
        }

        @Override
        public ResourceRequest defaultResourceRequest(String targetId) {
            return null;
        }

        @Override
        public void reportActiveModelFailure(ModelContent content, boolean fallbackAvailable) {
            fail("The fixture model failed");
        }
    }

    public static Entity animationSubject() throws Exception {
        return headlessPlayer();
    }

    private static HostPlayer headlessPlayer() throws Exception {
        return headlessPlayer(HostPlayer.class);
    }

    private static <P extends HostPlayer> P headlessPlayer(Class<P> type) throws Exception {
        SharedConstants.tryDetectVersion();
        var bootstrapped = Bootstrap.class.getDeclaredField("isBootstrapped");
        bootstrapped.setAccessible(true);
        var previous = bootstrapped.getBoolean(null);
        bootstrapped.setBoolean(null, true);
        try {
            BuiltInRegistries.REGISTRY.size();
            var player = type.cast(UnsafeUtil.getUnsafe().allocateInstance(type));
            var position = Entity.class.getDeclaredField("position");
            position.setAccessible(true);
            position.set(player, Vec3.ZERO);
            var uuid = Entity.class.getDeclaredField("uuid");
            uuid.setAccessible(true);
            uuid.set(player, UUID.fromString("00000000-0000-0000-0000-000000000001"));
            player.ysm$playerQueryProjection(PlayerQueryProjection.MISSING);
            player.ysm$subjectSample(SubjectSample.MISSING);
            return player;
        } finally {
            bootstrapped.setBoolean(null, previous);
        }
    }

    private static class HostPlayer extends RemotePlayer implements PlayerQueryAccess, SubjectSampleAccess {
        private PlayerQueryProjection projection;
        private SubjectSample sample;

        private HostPlayer() {
            super(null, null);
        }

        @Override
        public boolean isAlive() {
            return false;
        }

        @Override
        public boolean isDeadOrDying() {
            return true;
        }

        @Override
        public boolean isSleeping() {
            return false;
        }

        @Override
        public boolean isFullyFrozen() {
            return false;
        }

        @Override
        public boolean isCrouching() {
            return false;
        }

        @Override
        public boolean isSpectator() {
            return true;
        }

        @Override
        public boolean isBaby() {
            return false;
        }

        @Override
        public Pose getPose() {
            return Pose.STANDING;
        }

        @Override
        public net.minecraft.network.chat.Component getName() {
            return net.minecraft.network.chat.Component.literal("HostAnimationFixture");
        }

        @Override
        public PlayerQueryProjection ysm$playerQueryProjection() {
            return projection;
        }

        @Override
        public void ysm$playerQueryProjection(PlayerQueryProjection projection) {
            this.projection = projection;
        }

        @Override
        public SubjectSample ysm$subjectSample() {
            return sample;
        }

        @Override
        public void ysm$subjectSample(SubjectSample sample) {
            this.sample = sample;
        }

    }

    private static final class SprintingHostPlayer extends HostPlayer {
        private Abilities abilities;

        @Override
        public Abilities getAbilities() {
            return abilities;
        }

        @Override
        public boolean isAlive() {
            return true;
        }

        @Override
        public boolean isDeadOrDying() {
            return false;
        }

        @Override
        public boolean isAutoSpinAttack() {
            return false;
        }

        @Override
        public boolean isSwimming() {
            return false;
        }

        @Override
        public boolean onClimbable() {
            return false;
        }

        @Override
        public boolean onGround() {
            return true;
        }

        @Override
        public boolean isSprinting() {
            return true;
        }
    }

    private static class HostOwner extends CustomHumanoidEntity<HostPlayer> {
        private int mainTicks;
        private int observations;
        private boolean limitByDraw;
        private boolean completedWorldSample;
        private boolean cancelNextSample;

        HostOwner(HostPlayer player, EntityModelBinding binding) {
            this(player, binding, false);
        }

        HostOwner(HostPlayer player, EntityModelBinding binding, boolean world) {
            super(player, world, binding);
        }

        @Override
        public boolean isActive() {
            return true;
        }

        @Override
        public int getFrameRateLimit() {
            return limitByDraw && !animation.lastFrameRendered ? 10 : 60;
        }

        @Override
        protected boolean determineImmutableContext(RenderContext context) {
            return !context.irisShadow() && super.determineImmutableContext(context);
        }

        @Override
        protected void prepareAnimationControllers(ModelRenderTarget target, AnimationData animations) {}

        @Override
        protected void postAnimationSetup(float seekTime, boolean shouldTick) {
            if (shouldTick) {
                mainTicks++;
                if (cancelNextSample) {
                    cancelNextSample = false;
                    throw new CancellationException("cancel main animation sample");
                }
            } else
                observations++;
        }

        @Override
        protected boolean tickAnimation(AnimationEvent<AnimatableEntity<HostPlayer>> event) {
            completedWorldSample = super.tickAnimation(event);
            return completedWorldSample;
        }

        @Override
        protected void codeAnimation(AnimationEvent<? extends AnimatableEntity<HostPlayer>> event, boolean update) {
            getLoadedGeoModel().getBoneMap().get(StringPool.computeIfAbsent("body"))
                .setPosition(event.getRenderContext().irisShadow() ? 3.0F : 0.25F, 0, 0);
        }

        float bodyX() {
            return getLoadedGeoModel().getBoneMap().get(StringPool.computeIfAbsent("body")).getPositionX();
        }

        float roaming(String field) {
            var state = getExpressionRuntime().roamingState().orElseThrow();
            int index = state.fieldNames().indexOf(field);
            assertTrue(index >= 0, field);
            return state.read((short)index);
        }

        boolean animationOnly(float partialTick, RenderContext context) {
            return updateAnimationOnly(partialTick, context);
        }
    }
}
