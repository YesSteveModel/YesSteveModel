package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.client.animation.physics.PhysicsManager;
import com.elfmcys.ysm.client.sound.instance.AudioPlaybackFactory;
import com.elfmcys.ysm.expression.host.PlayerQueryAccess;
import com.elfmcys.ysm.expression.host.PlayerQueryProjection;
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
        } finally {
            owner.retire();
        }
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
            assertEquals(1, owner.getModelAgeTicks());
            assertEquals(1221, owner.roaming("updates"));

            owner.selectModel(content.modelId(), main.requestedTexture(), new Object());
            owner.installReadyForPreview(main, replacement);
            assertEquals(0, owner.getModelAgeTicks());
            assertEquals(1, owner.getSeekTime());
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
            owner.countRender();
            subject.tickCount++;
            assertTrue(owner.animationOnly(0, body));
            assertTrue(owner.completedWorldSample);
            assertEquals(4, owner.mainTicks, "The previous draw makes the higher rate available immediately");

            subject.tickCount++;
            assertTrue(owner.animationOnly(0, body));
            assertFalse(owner.completedWorldSample);
            assertEquals(4, owner.mainTicks, "A frame without a draw makes the lower rate apply immediately");

            owner.cancelNextSample = true;
            subject.tickCount += 2;
            assertTrue(owner.animationOnly(0, body));
            assertFalse(owner.cancelNextSample);
            assertFalse(owner.completedWorldSample, "A cancelled main update cannot drive physics");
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
            return player;
        } finally {
            bootstrapped.setBoolean(null, previous);
        }
    }

    private static class HostPlayer extends RemotePlayer implements PlayerQueryAccess {
        private PlayerQueryProjection projection;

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
        private boolean limitByDraw;
        private boolean completedWorldSample;
        private boolean cancelNextSample;

        HostOwner(HostPlayer player, EntityModelBinding binding) {
            super(player, false, binding);
        }

        @Override
        public boolean isActive() {
            return true;
        }

        @Override
        public int getFrameRateLimit() {
            return limitByDraw && !lastFrameRendered ? 10 : 60;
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
            }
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
