package com.elfmcys.ysm.client.sound.instance;

import com.elfmcys.ysm.api.client.audio.AudioBackend;

import java.util.ArrayList;

/** One preview can lose sound permission across all of its author scopes at once. */
public final class PreviewSoundPlayback {
    private final ArrayList<ICanStopSound> sounds = new ArrayList<>();
    private boolean interactive;

    public boolean isInteractive() {
        return interactive;
    }

    public void setInteractive(boolean interactive) {
        this.interactive = interactive;
        if (interactive) {
            sounds.removeIf(playback -> playback.isPlaybackStopped()
                || playback instanceof MinecraftSoundInstance namespaced && namespaced.hasFinishedOnClientThread());
        } else {
            stopAll();
        }
    }

    public void track(ICanStopSound playback) {
        if (interactive) {
            sounds.add(playback);
        } else {
            playback.setStopped(AudioBackend.CancelReason.SCOPE_RETIRED);
        }
    }

    public void stopAll() {
        for (var playback : sounds) {
            if (!playback.isPlaybackStopped()) {
                playback.setStopped(AudioBackend.CancelReason.SCOPE_RETIRED);
            }
        }
        sounds.clear();
    }
}
