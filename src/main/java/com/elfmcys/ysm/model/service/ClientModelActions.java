package com.elfmcys.ysm.model.service;

import com.elfmcys.ysm.capability.PlayerAnimatableCapability;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceCounter;
import com.elfmcys.ysm.expression.inventory.ProgramRole;
import com.elfmcys.ysm.info.roulette.forms.ConfigActionRoute;
import com.elfmcys.ysm.network.protocol.ExpressionProtocol;
import com.elfmcys.ysm.proto.network.ConfigActionProto;
import it.unimi.dsi.fastutil.floats.FloatList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.InteractionHand;
import org.jetbrains.annotations.Nullable;

/** Qualifies client actions against the live scope before handing them to its transport. */
public final class ClientModelActions {
    private static final TraceCounter SYNC_SENT = TraceCounter.info(TraceCategory.ANIMATION, 4, "local_sync_sent");
    private static final TraceCounter SYNC_UNSENT = TraceCounter.info(TraceCategory.ANIMATION, 5, "local_sync_lost");

    private ClientModelActions() {}

    /** The installation that supplied the options, retained while the roulette is open. */
    public record AnimationSource(PlayerAnimatableCapability player, @Nullable Object operation, long generation) {
        public boolean canAct() {
            if (player.getEntity() != Minecraft.getInstance().player)
                return false;
            player.waitForAsyncUpdate();
            return player.installedSelectionOperation() == operation
                && player.getExpressionRuntime().generation() == generation;
        }

        public boolean confirmReset() {
            var scope = scope();
            return scope != null && scope.selection().confirmReset(player, operation, generation);
        }
    }

    public static AnimationSource animationSource(PlayerAnimatableCapability player) {
        player.waitForAsyncUpdate();
        return new AnimationSource(player, player.installedSelectionOperation(),
            player.getExpressionRuntime().generation());
    }

    public static boolean playSelfAnimation(AnimationSource source, String animation) {
        if (!source.canAct())
            return false;
        source.player().playExtraAnimation(animation);
        reportAnimation(source.player(), source.operation(), animation);
        return true;
    }

    public static void stopSelfAnimation(AnimationSource source) {
        if (source.canAct()) {
            source.player().stopExtraAnimation();
            reportAnimation(source.player(), source.operation(), "");
        }
    }

    public static void reportAnimationStopped(AnimatableEntity<?> entity, Object operation) {
        if (entity instanceof PlayerAnimatableCapability player)
            reportAnimation(player, operation, "");
    }

    private static void reportAnimation(PlayerAnimatableCapability player, @Nullable Object operation,
        String animation) {
        var scope = scope();
        if (scope != null)
            scope.selection().reportAnimation(player, operation, animation);
    }

    public static void emitMolangSync(AnimatableEntity<?> entity, Object operation, FloatList values) {
        var scope = scope();
        if (scope != null && scope.session().businessActive() && entity instanceof PlayerAnimatableCapability player
            && scope.selection().isInstalledProducer(player, operation)) {
            var intent = scope.selection().currentSelection().intentId();
            boolean sent = scope.protocol().gateway().molangSync(player.entityId(), intent, values);
            var trace = player.traceContext();
            if (trace.enabled(TraceCategory.ANIMATION))
                trace.count(sent ? SYNC_SENT : SYNC_UNSENT, 1,
                    () -> "entity=" + player.entityId() + " intent=" + intent + " arguments=" + values.size());
        }
    }

    public static void swingHand(LocalPlayer player, InteractionHand hand) {
        var scope = scope();
        if (scope != null && currentPlayer(scope) == player)
            scope.swingHand(hand);
    }

    private static @Nullable LocalPlayer currentPlayer(@Nullable ClientSessionScope scope) {
        var minecraft = Minecraft.getInstance();
        var player = minecraft == null ? null : minecraft.player;
        return scope != null && player != null && player.connection != null
            && scope.matches(player.connection.getConnection()) ? player : null;
    }

    private static @Nullable ClientSessionScope scope() {
        return ClientModelService.current().map(ClientModelService::connectionScope).orElse(null);
    }

    public static void submitConfigBoolean(AnimatableEntity<?> animatable, long generation, ConfigActionRoute route,
        boolean value) {
        submitConfigAction(animatable, generation, route, ConfigActionProto.newBuilder().setBoolValue(value));
    }

    public static void submitConfigFloat(AnimatableEntity<?> animatable, long generation, ConfigActionRoute route,
        float value) {
        if (!Float.isFinite(value)) {
            throw new IllegalArgumentException("config F32 value must be finite");
        }
        submitConfigAction(animatable, generation, route, ConfigActionProto.newBuilder().setF32Value(value));
    }

    public static void submitConfigLabel(AnimatableEntity<?> animatable, long generation, ConfigActionRoute route,
        String labelName, int labelIndex) {
        submitConfigAction(animatable, generation, route,
            ConfigActionProto.newBuilder().setLabelIndex(labelIndex).setLabelName(labelName));
    }

    private static void submitConfigAction(AnimatableEntity<?> animatable, long generation, ConfigActionRoute route,
        ConfigActionProto.Builder actionBuilder) {
        animatable.waitForAsyncUpdate();
        var runtime = animatable.getExpressionRuntime();
        if (generation <= 0 || runtime.generation() != generation) {
            throw new IllegalStateException("config action belongs to a stale entity generation");
        }
        var action = actionBuilder.setButtonId(route.buttonId()).setFormIndex(route.formIndex()).build();
        if (!ExpressionProtocol.validConfigAction(action)) {
            throw new IllegalArgumentException("config action violates the wire contract");
        }
        if (action.hasBoolValue()) {
            runtime.validateConfigAction(generation, route.location(), ProgramRole.CONFIG_WRITE_BOOL, "write");
        } else if (action.hasF32Value()) {
            runtime.validateConfigAction(generation, route.location(), ProgramRole.CONFIG_WRITE_F32, "write");
        } else {
            runtime.validateConfigAction(generation, route.labelLocation(), ProgramRole.CONFIG_LABEL_ACTION,
                route.labelDiscriminator(action.labelName(), action.labelIndex()));
        }
        var target = animatable.getModelRenderTarget();
        if (target == null)
            throw new IllegalStateException("entity has no consumer render target");
        var scope = scope();
        var player = currentPlayer(scope);
        var entity = animatable.getEntity();
        if (scope != null && scope.session().businessActive() && player != null && entity.level() == player.level())
            scope.protocol().gateway().configAction(target.sharedSemantics(), entity.getId(), action);
    }
}
