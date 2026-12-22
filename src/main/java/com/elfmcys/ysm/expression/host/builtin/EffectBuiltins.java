package com.elfmcys.ysm.expression.host.builtin;

import com.elfmcys.ysm.api.annotation.DefaultValue;
import com.elfmcys.ysm.api.molang.MolangEffect;
import com.elfmcys.ysm.client.entity.EffectSessionState;
import com.elfmcys.ysm.api.molang.MolangContextView;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.client.sound.instance.SoundInstanceManager;
import com.elfmcys.ysm.expression.annotation.BuiltinComponent;
import com.elfmcys.ysm.expression.annotation.BuiltinFunction;
import com.elfmcys.ysm.expression.host.EntityComponent;
import com.elfmcys.ysm.expression.host.EventArguments;
import com.elfmcys.ysm.expression.host.ModelSoundId;
import com.elfmcys.ysm.expression.host.MolangContext;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoBone;
import com.elfmcys.ysm.util.StringPool;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import org.apache.commons.lang3.StringUtils;
import org.joml.Vector3d;

@BuiltinComponent("ysm")
public final class EffectBuiltins implements EntityComponent<Entity> {
    private final AnimatableEntity<?> owner;

    public EffectBuiltins(AnimatableEntity<Entity> owner) {
        this.owner = owner;
    }

    private EffectSessionState effects;

    /** Bound once for a world installation. Other scopes can use the same declarations without acquiring state. */
    public void bindEffects(EffectSessionState effects) {
        this.effects = effects;
    }

    @BuiltinFunction(value = "fx_pulse", alwaysOrigin = true, effect = MolangEffect.ACTION)
    public void fxPulse(MolangContextView<Entity> context, int argc, String name, float duration,
        @DefaultValue("0") float a, @DefaultValue("0") float b, @DefaultValue("0") float c,
        @DefaultValue("0") float d) {
        if (effects != null)
            effects.pulse(name, duration, a, b, c, d);
    }

    @BuiltinFunction(value = "fx_age", alwaysOrigin = true, effect = MolangEffect.CONTEXT)
    public float fxAge(MolangContextView<Entity> context) {
        return effects == null ? 0 : effects.age();
    }

    @BuiltinFunction(value = "fx_duration", alwaysOrigin = true, effect = MolangEffect.CONTEXT)
    public float fxDuration(MolangContextView<Entity> context) {
        return effects == null ? 0 : effects.duration();
    }

    @BuiltinFunction(value = "fx_progress", alwaysOrigin = true, effect = MolangEffect.CONTEXT)
    public float fxProgress(MolangContextView<Entity> context) {
        return effects == null ? 0 : effects.progress();
    }

    @BuiltinFunction(value = "fx_arg", alwaysOrigin = true, effect = MolangEffect.CONTEXT)
    public float fxArg(MolangContextView<Entity> context, int index) {
        return effects == null ? 0 : effects.arg(index);
    }

    @BuiltinFunction(value = "bone_bloom", alwaysOrigin = true, effect = MolangEffect.ACTION)
    public void boneBloom(MolangContextView<Entity> context, int argc, String name, float intensity,
        @DefaultValue("1") float red, @DefaultValue("1") float green, @DefaultValue("1") float blue) {
        if (effects != null && effects.acceptsBloom()
            && owner.getBone(StringPool.getName(name)) instanceof AnimatedGeoBone bone)
            effects.bloom(bone.getBoneIndex(), intensity, red, green, blue);
    }

    @BuiltinFunction(value = "bone_distortion", alwaysOrigin = true, effect = MolangEffect.ACTION)
    public void boneDistortion(MolangContextView<Entity> context, String name, float strength) {
        if (effects != null && effects.acceptsDistortion()
            && owner.getBone(StringPool.getName(name)) instanceof AnimatedGeoBone bone)
            effects.distortion(bone.getBoneIndex(), strength);
    }

    @BuiltinFunction(value = "camera_fx", alwaysOrigin = true, effect = MolangEffect.ACTION)
    public void cameraFx(MolangContextView<Entity> context, int argc, String channel, float intensity,
        @DefaultValue("1") float red, @DefaultValue("1") float green, @DefaultValue("1") float blue) {
        if (effects != null)
            effects.camera(channel, intensity, argc > 2 ? red : 1, argc > 3 ? green : 1, argc > 4 ? blue : 1);
    }

    @BuiltinFunction(value = "camera_pulse", alwaysOrigin = true, effect = MolangEffect.ACTION)
    public void cameraPulse(MolangContextView<Entity> context, int argc, String channel, float duration,
        float intensity, @DefaultValue("1") float red, @DefaultValue("1") float green, @DefaultValue("1") float blue) {
        if (effects != null)
            effects.cameraPulse(channel, duration, intensity, argc > 3 ? red : 1, argc > 4 ? green : 1,
                argc > 5 ? blue : 1);
    }

    @BuiltinFunction(value = "bone_glow", alwaysOrigin = true, effect = MolangEffect.ACTION)
    public void boneGlow(MolangContextView<Entity> context, String name, float glow) {
        var bone = owner.getBone(StringPool.computeIfAbsent(name));
        var value = Mth.clamp(Math.round(glow), -1, 15);
        if (bone instanceof AnimatedGeoBone target)
            target.setGlow(value);
    }

    @BuiltinFunction(value = "bone_transparency", alwaysOrigin = true, effect = MolangEffect.ACTION)
    public void boneTransparency(MolangContextView<Entity> context, String name, float alpha) {
        var bone = owner.getBone(StringPool.computeIfAbsent(name));
        var value = Mth.clamp(Math.round(alpha), 0, 255);
        if (bone instanceof AnimatedGeoBone target)
            target.setTransparency(value);
    }

    @BuiltinFunction(value = "bone_color", alwaysOrigin = true, effect = MolangEffect.ACTION)
    public void boneColor(MolangContextView<Entity> context, String name, float red, float green, float blue) {
        var bone = owner.getBone(StringPool.computeIfAbsent(name));
        var r = Mth.clamp(Math.round(red), 0, 255);
        var g = Mth.clamp(Math.round(green), 0, 255);
        var b = Mth.clamp(Math.round(blue), 0, 255);
        if (bone instanceof AnimatedGeoBone target)
            target.setColor(r, g, b);
    }

    @BuiltinFunction(value = "play_sound", alwaysOrigin = true, effect = MolangEffect.ACTION)
    public void playSound(MolangContextView<Entity> context, int argc, int id, String name,
        @com.elfmcys.ysm.api.annotation.DefaultValue("0") float mode,
        @com.elfmcys.ysm.api.annotation.DefaultValue("1") float volume,
        @com.elfmcys.ysm.api.annotation.DefaultValue("1") float pitch) {
        playSound(context, ModelSoundId.numeric(id), name, (int)mode, volume, pitch);
    }

    @BuiltinFunction(value = "play_sound", alwaysOrigin = true, effect = MolangEffect.ACTION)
    public void playSound(MolangContextView<Entity> context, int argc, String id, String name,
        @com.elfmcys.ysm.api.annotation.DefaultValue("0") float mode,
        @com.elfmcys.ysm.api.annotation.DefaultValue("1") float volume,
        @com.elfmcys.ysm.api.annotation.DefaultValue("1") float pitch) {
        playSound(context, ModelSoundId.string(id), name, (int)mode, volume, pitch);
    }

    // An untyped null must keep selecting the empty string ID on an overload tie.
    @BuiltinFunction(value = "stop_sound", alwaysOrigin = true, effect = MolangEffect.ACTION)
    public void stopSound(MolangContextView<Entity> context, int argc, String id,
        @com.elfmcys.ysm.api.annotation.DefaultValue("false") boolean global) {
        stopSound(context, ModelSoundId.string(id), global);
    }

    @BuiltinFunction(value = "stop_sound", alwaysOrigin = true, effect = MolangEffect.ACTION)
    public void stopSound(MolangContextView<Entity> context, int argc, int id,
        @com.elfmcys.ysm.api.annotation.DefaultValue("false") boolean global) {
        stopSound(context, ModelSoundId.numeric(id), global);
    }

    @BuiltinFunction(value = "stop_all_sounds", alwaysOrigin = true, effect = MolangEffect.ACTION)
    public void stopAllSounds(MolangContextView<Entity> context, int argc,
        @com.elfmcys.ysm.api.annotation.DefaultValue("false") boolean global) {
        var manager = soundManager(context, global);
        manager.stopAllPlayingSounds();
    }

    @BuiltinFunction(value = "particle", alwaysOrigin = true, effect = MolangEffect.ACTION)
    public void particle(MolangContextView<Entity> context, int argc, String name, float... values) {
        particle(context, name, values, false);
    }

    @BuiltinFunction(value = "abs_particle", alwaysOrigin = true, effect = MolangEffect.ACTION)
    public void absoluteParticle(MolangContextView<Entity> context, int argc, String name, float... values) {
        particle(context, name, values, true);
    }

    @BuiltinFunction(value = "require_reset", alwaysOrigin = true, effect = MolangEffect.ACTION)
    public void requireReset(MolangContextView<Entity> context) {
        if (owner instanceof com.elfmcys.ysm.client.entity.CustomPlayerEntity player)
            player.requireAnimationReset();
    }

    @BuiltinFunction(value = "sync", alwaysOrigin = true, effect = MolangEffect.ACTION, maxArgs = 16)
    public void sync(MolangContextView<Entity> context, int argc, float... values) {
        var packed = EventArguments.sync(values);
        if (owner instanceof com.elfmcys.ysm.client.entity.CustomPlayerEntity player
            && (player.isLocalPlayer() || player.isFakePlayer())) {
            owner.getExpressionRuntime().enqueueLocalSync(packed, player.animation.processor(), owner.traceContext(),
                player.isLocalPlayer() ? player.selectionProducer() : null);
        }
    }

    private SoundInstanceManager soundManager(MolangContextView<Entity> context, boolean global) {
        if (!global) {
            var inputs = MolangContext.internal(context);
            var animation = inputs.animationState();
            if (animation != null)
                return animation.soundManager();
            var controller = inputs.controllerState();
            if (controller != null) {
                var manager = controller.soundManager();
                if (manager != null)
                    return manager;
            }
        }
        return owner.animation.processor().globalSoundManager();
    }

    private void playSound(MolangContextView<Entity> context, ModelSoundId id, String name, int mode, float volume,
        float pitch) {
        var manager = soundManager(context, (mode & 2) != 0);
        var valid = id.playable() && !StringUtils.isBlank(name) && mode >= 0 && mode <= 7;
        if (valid)
            manager.playSound(owner, id, name, (mode & 1) != 0, instance -> {
                if (instance != null) {
                    instance.setLooping((mode & 4) != 0);
                    instance.setConfiguredVolume(Mth.clamp(volume, 0.001f, 1000f));
                    instance.setPitch(Mth.clamp(pitch, 0.001f, 1000f));
                }
            });
    }

    private void stopSound(MolangContextView<Entity> context, ModelSoundId id, boolean global) {
        var manager = soundManager(context, global);
        if (id.playable())
            manager.stopPlayingSound(id);
    }

    private void particle(MolangContextView<Entity> context, String id, float[] values, boolean absolute) {
        if (values.length > 254)
            throw new IllegalArgumentException("particle accepts at most 254 values");
        for (float value : values)
            if (!Float.isFinite(value))
                throw new IllegalArgumentException("non-finite particle argument");
        if (owner.isFakePlayer())
            return;
        var pos = new Vector3d(argument(values, 0, 0), argument(values, 1, 0), argument(values, 2, 0));
        var delta = new Vector3d(argument(values, 3, 0), argument(values, 4, 0), argument(values, 5, 0));
        com.elfmcys.ysm.client.particle.ParticleSpawner.spawnParticle(owner.getEntity(), id, pos, delta,
            argument(values, 6, 0), Math.max((int)argument(values, 7, 0), 0), Math.max((int)argument(values, 8, 20), 1),
            absolute, owner.animation.processor().randomSource());
    }

    private static float argument(float[] values, int index, float fallback) {
        return index < values.length ? values[index] : fallback;
    }
}
