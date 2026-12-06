package com.elfmcys.ysm.client.sound.instance;

import com.elfmcys.ysm.api.client.audio.AudioBackend;
import com.elfmcys.ysm.client.animation.AnimationExecutionTrace.Event;
import com.elfmcys.ysm.config.ClientConfig;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.mojang.blaze3d.audio.Channel;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.AbstractTickableSoundInstance;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Entity;
import org.jetbrains.annotations.Nullable;

public class MinecraftSoundInstance extends AbstractTickableSoundInstance implements ICanStopSound {
    protected final Entity entity;
    private final TraceContext trace;
    private final String soundName;
    protected float configuredVolume = 1.0f;
    private volatile boolean stopRequested;
    private boolean submitted;

    public MinecraftSoundInstance(SoundEvent soundEvent, SoundControl control) {
        super(soundEvent, SoundSource.PLAYERS, SoundInstance.createUnseededRandom());
        this.entity = control.entity();
        this.trace = control.traceContext();
        this.soundName = control.soundName();
        this.x = this.entity.getX();
        this.y = this.entity.getY();
        this.z = this.entity.getZ();
    }

    @Override
    public void tick() {
        this.volume = this.configuredVolume * ClientConfig.SOUND_VOLUME.get().floatValue() / 100.0f;
        if (this.entity.isRemoved()) {
            var wasPendingOrActive = !isStopped();
            this.stop();
            if (wasPendingOrActive && !(this instanceof CustomSoundInstance))
                Event.AUDIO_CANCEL.record(trace, soundName, AudioBackend.CancelReason.SCOPE_RETIRED.name());
        } else {
            this.x = this.entity.getX();
            this.y = this.entity.getY();
            this.z = this.entity.getZ();
        }
    }

    @Override
    public boolean canPlaySound() {
        return !isPlaybackStopped();
    }

    @Override
    public boolean isPlaybackStopped() {
        return stopRequested || super.isStopped();
    }

    public void setConfiguredVolume(float volume) {
        this.configuredVolume = volume;
    }

    public void setPitch(float pitch) {
        this.pitch = pitch;
    }

    public void setAsUI() {
        this.attenuation = Attenuation.NONE;
        this.relative = true;
    }

    @Override
    public void setStopped() {
        setStopped(null);
    }

    @Override
    public void setStopped(@Nullable AudioBackend.CancelReason reason) {
        var firstStop = !isPlaybackStopped();
        stopRequested = true;
        this.stop();
        Minecraft.getInstance().execute(() -> {
            var sounds = Minecraft.getInstance().getSoundManager();
            var active = firstStop && reason != null && !(this instanceof CustomSoundInstance) && sounds.isActive(this);
            sounds.stop(this);
            if (active)
                Event.AUDIO_CANCEL.record(trace, soundName, reason.name());
        });
    }

    void submit() {
        if (isPlaybackStopped()) {
            return;
        }
        var sounds = Minecraft.getInstance().getSoundManager();
        sounds.play(this);
        submitted = sounds.isActive(this);
        if (!submitted) {
            rejectedByHost();
        }
    }

    boolean hasFinishedOnClientThread() {
        // Queued sounds don't have a channel yet. Natural completion doesn't set the tickable stop flag.
        return submitted && !Minecraft.getInstance().getSoundManager().isActive(this);
    }

    private void rejectedByHost() {
        var rejected = !isPlaybackStopped();
        setStopped();
        if (rejected)
            Event.AUDIO_FAIL.record(trace, soundName, "host-rejected");
    }

    void sourceStarted(Channel channel) {
        if (trace.enabled(TraceCategory.ANIMATION) && channel.playing())
            Event.AUDIO_START.record(trace, soundName, "minecraft");
    }

    public void setLooping(boolean looping) {
        this.looping = looping;
    }
}
