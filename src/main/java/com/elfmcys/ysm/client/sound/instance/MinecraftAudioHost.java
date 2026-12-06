package com.elfmcys.ysm.client.sound.instance;

import com.elfmcys.ysm.client.sound.stream.CustomAudioStream;
import com.elfmcys.ysm.init.ModSounds;
import net.minecraft.client.Minecraft;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.sound.SoundEvent.SoundSourceEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;

/** Public Minecraft interfaces only; it owns no decoder, cursor, or playback registry. */
@Mod.EventBusSubscriber(value = Dist.CLIENT)
public final class MinecraftAudioHost implements AudioHost {
    @SubscribeEvent
    public static void onSourceStarted(SoundSourceEvent event) {
        if (event.getSound() instanceof MinecraftSoundInstance instance)
            instance.sourceStarted(event.getChannel());
    }

    @Override
    public void execute(Runnable task) {
        Minecraft.getInstance().execute(task);
    }

    @Override
    public boolean paused() {
        return Minecraft.getInstance().isPaused();
    }

    @Override
    public @Nullable HostPlayback submit(CustomAudioStream stream, PlaybackControl control) {
        if (!(control instanceof SoundControl minecraftControl)) {
            throw new IllegalArgumentException("Minecraft audio requires a Minecraft sound control");
        }
        var instance = new CustomSoundInstance(ModSounds.CUSTOM, stream, minecraftControl);
        minecraftControl.apply(instance);
        var sounds = Minecraft.getInstance().getSoundManager();
        sounds.play(instance);
        return sounds.isActive(instance) ? instance : null;
    }
}
