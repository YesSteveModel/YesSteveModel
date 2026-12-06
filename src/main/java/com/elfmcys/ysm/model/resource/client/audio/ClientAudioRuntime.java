package com.elfmcys.ysm.model.resource.client.audio;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.api.client.audio.AudioBackend;
import com.elfmcys.ysm.client.animation.AnimationExecutionTrace.Event;
import com.elfmcys.ysm.client.sound.instance.AudioHost;
import com.elfmcys.ysm.client.sound.instance.AudioPlaybackFactory;
import com.elfmcys.ysm.client.sound.instance.ICanStopSound;
import com.elfmcys.ysm.client.sound.instance.PlaybackControl;
import com.elfmcys.ysm.client.ClientTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.schema.model.views.SoundMedia;
import com.elfmcys.ysm.model.resource.client.SoundSource;
import org.jetbrains.annotations.Nullable;

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;

/** Client owner for backend selection, exact playback identity, and default playback resources. */
public final class ClientAudioRuntime implements AutoCloseable {
    private static final int COMPLETIONS_PER_TICK = 16;
    private final ConcurrentLinkedQueue<Runnable> completions = new ConcurrentLinkedQueue<>();
    private final Executor workers;
    private final AccessResolver accessResolver;
    private final AudioHost host;
    private final @Nullable AudioBackend externalBackend;
    private final AudioRetentionCache retention;
    private final AudioRuntimeCapacity capacity;
    private final Set<Playback> playbacks = Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean closed;

    public ClientAudioRuntime(Executor workers, AccessResolver accessResolver, AudioHost host,
        @Nullable AudioBackend externalBackend) {
        this(workers, accessResolver, host, externalBackend, new AudioRetentionCache(), new AudioRuntimeCapacity());
    }

    ClientAudioRuntime(Executor workers, AccessResolver accessResolver, AudioHost host,
        @Nullable AudioBackend externalBackend, AudioRetentionCache retention, AudioRuntimeCapacity capacity) {
        this.workers = Objects.requireNonNull(workers, "workers");
        this.accessResolver = Objects.requireNonNull(accessResolver, "accessResolver");
        this.host = Objects.requireNonNull(host, "host");
        this.externalBackend = externalBackend;
        this.retention = Objects.requireNonNull(retention, "retention");
        this.capacity = Objects.requireNonNull(capacity, "capacity");
    }

    public AudioPlaybackFactory createPlayback(SoundSource source) {
        Objects.requireNonNull(source, "source");
        return control -> accept(source, control);
    }

    public void maintain() {
        for (int i = 0; i < COMPLETIONS_PER_TICK; i++) {
            var event = completions.poll();
            if (event == null)
                break;
            event.run();
        }
        retention.maintain();
        ArrayList<Playback> active;
        synchronized (this) {
            active = new ArrayList<>(playbacks);
        }
        if (active.isEmpty())
            return;
        boolean paused = host.paused();
        active.forEach(playback -> playback.maintainOnOwner(paused));
    }

    public void stopAll() {
        stopAll(AudioBackend.CancelReason.SCOPE_RETIRED);
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
        }
        stopAll(AudioBackend.CancelReason.RUNTIME_CLOSED);
        completions.clear();
        retention.close();
    }

    private @Nullable Playback accept(SoundSource source, PlaybackControl control) {
        final Playback playback;
        synchronized (this) {
            if (closed || !capacity.acquireActive()) {
                return null;
            }
            playback = new Playback(source, control);
            playbacks.add(playback);
        }
        try {
            host.execute(playback::startOnOwner);
        } catch (RuntimeException failure) {
            completions.add(() -> playback.failOnOwner(failure));
        }
        return playback;
    }

    private void stopAll(AudioBackend.CancelReason reason) {
        ArrayList<Playback> active;
        synchronized (this) {
            active = new ArrayList<>(playbacks);
        }
        for (var playback : active) {
            playback.seal(reason);
            playback.finishOnOwner(true);
        }
    }

    private void unregister(Playback playback) {
        synchronized (this) {
            if (playbacks.remove(playback)) {
                capacity.releaseActive();
            }
        }
    }

    private boolean publishPcm(Playback playback, CachedAudio audio, AudioRetentionCache.Receipt receipt) {
        synchronized (this) {
            synchronized (playback) {
                if (closed || !playback.canPublish()) {
                    return false;
                }
                return retention.publish(playback.key, audio, receipt, playback.trace);
            }
        }
    }

    private final class Playback implements ICanStopSound {
        private final SoundSource source;
        private final PlaybackControl control;
        private final AudioCacheKey key;
        private final TraceContext trace;
        private boolean sealed;
        private boolean terminal;
        private boolean preparing;
        private AudioBackend.CancelReason cancelReason;
        private Throwable streamFailure;
        private PlaybackAudioStream stream;
        private AudioHost.HostPlayback hostPlayback;
        private AudioBackend.Playback externalPlayback;
        private ApiChunkAccess externalAccess;

        private Playback(SoundSource source, PlaybackControl control) {
            this.source = source;
            this.control = Objects.requireNonNull(control, "control");
            key = AudioCacheKey.from(source);
            var origin = control.traceContext();
            trace = origin == null ? ClientTrace.context() : origin;
        }

        private void startOnOwner() {
            boolean abandoned;
            synchronized (this) {
                abandoned = sealed || terminal;
            }
            if (abandoned) {
                finishOnOwner(false);
                return;
            }
            final VerifiedChunkAccess access;
            try (var ignored = StorageTrace.use(trace)) {
                access = accessResolver.resolve(source);
            } catch (Throwable failure) {
                AudioResourceTrace.Failure.INPUT.report(trace, key, unwrap(failure));
                failOnOwner(failure);
                return;
            }
            if (externalBackend == null) {
                startDefault(access);
            } else {
                startExternal(access);
            }
        }

        private void startDefault(VerifiedChunkAccess access) {
            if (!capacity.acquirePreparing()) {
                access.close();
                failOnOwner(AssetLoadException.access("Audio preparation capacity is exhausted"));
                return;
            }
            boolean abandoned;
            synchronized (this) {
                abandoned = sealed || terminal;
                if (!abandoned) {
                    preparing = true;
                }
            }
            if (abandoned) {
                capacity.releasePreparing();
                access.close();
                finishOnOwner(false);
                return;
            }

            final PlaybackAudioStream opened;
            try {
                var lookup = retention.begin(key, trace);
                opened = new PlaybackAudioStream(source.media(), access, lookup.audio(), control.isLooping(), workers,
                    capacity, lookup.receipt(), this::canPublish, (audio, receipt) -> publishPcm(this, audio, receipt),
                    this::streamClosed, this::streamFailed, trace);
            } catch (Throwable failure) {
                AudioResourceTrace.Failure.PREPARE.report(trace, key, unwrap(failure));
                access.close();
                releasePreparing();
                failOnOwner(failure);
                return;
            }
            boolean accepted;
            synchronized (this) {
                accepted = !sealed && !terminal;
                if (accepted) {
                    stream = opened;
                }
            }
            if (!accepted) {
                opened.close();
                releasePreparing();
                finishOnOwner(false);
                return;
            }
            opened.whenPrepared(() -> {
                try {
                    host.execute(() -> preparedOnOwner(opened));
                } catch (RuntimeException rejected) {
                    completions.add(() -> failOnOwner(rejected));
                }
            });
        }

        private void preparedOnOwner(PlaybackAudioStream preparedStream) {
            boolean cancelled;
            synchronized (this) {
                if (stream != preparedStream || terminal)
                    return;
                cancelled = sealed;
            }
            if (cancelled) {
                finishOnOwner(true);
                return;
            }

            final AudioHost.HostPlayback submitted;
            boolean accepted;
            try {
                // Publication uses the same lock order; a synchronous host callback may reenter the runtime.
                synchronized (ClientAudioRuntime.this) {
                    synchronized (this) {
                        cancelled = closed || sealed || terminal || stream != preparedStream;
                        submitted = cancelled ? null : host.submit(preparedStream, control);
                        accepted = submitted != null && !closed && !sealed && !terminal && stream == preparedStream;
                        if (accepted) {
                            hostPlayback = submitted;
                        }
                    }
                }
            } catch (Throwable submitFailure) {
                releasePreparing();
                failOnOwner(submitFailure);
                return;
            }
            releasePreparing();
            if (cancelled) {
                finishOnOwner(true);
                return;
            }
            if (submitted == null) {
                failOnOwner(AssetLoadException.access("Minecraft rejected the prepared model sound"));
                return;
            }
            if (!accepted) {
                submitted.stopPlayback();
                finishOnOwner(true);
            }
        }

        private void startExternal(VerifiedChunkAccess access) {
            var apiAccess = new ApiChunkAccess(access);
            final AudioBackend.PlayResult result;
            try {
                var request =
                    new AudioBackend.PlaybackRequest(media(source.media()), apiAccess, control.snapshot(host.paused()));
                synchronized (this) {
                    if (sealed || terminal) {
                        apiAccess.close();
                        return;
                    }
                    // The backend may reenter stop before play returns its handle.
                    externalAccess = apiAccess;
                }
                result = Objects.requireNonNull(externalBackend.play(request), "Audio backend returned no play result");
            } catch (Throwable failure) {
                apiAccess.close();
                failOnOwner(failure);
                return;
            }
            if (result instanceof AudioBackend.Rejected rejected) {
                apiAccess.close();
                failOnOwner(
                    AssetLoadException.access("External audio backend rejected playback: " + rejected.reason()));
                return;
            }
            var accepted = (AudioBackend.Accepted)result;
            var backendPlayback = accepted.playback();
            Event.BACKEND_ACCEPT.record(trace, source.media().name(), "external");
            AudioBackend.CancelReason rejectedReason = null;
            synchronized (this) {
                if (sealed || terminal) {
                    rejectedReason = cancelReason == null ? AudioBackend.CancelReason.AUTHOR_STOP : cancelReason;
                } else {
                    externalPlayback = backendPlayback;
                }
            }
            if (rejectedReason != null) {
                apiAccess.seal();
                finishExternal(apiAccess, backendPlayback, rejectedReason);
                finishOnOwner(false);
                return;
            }
            // The backend may retain its stage past disconnection. Only the live playback table owns playback.
            var target = new WeakReference<>(this);
            var inbox = completions;
            try {
                backendPlayback.terminal()
                    .whenComplete((outcome, failure) -> inbox.add(new ExternalTerminal(target, outcome, failure)));
            } catch (Throwable failure) {
                failOnOwner(failure);
            }
        }

        private void maintainOnOwner(boolean paused) {
            final AudioBackend.Playback external;
            final AudioHost.HostPlayback submitted;
            synchronized (this) {
                if (sealed || terminal) {
                    return;
                }
                external = externalPlayback;
                submitted = hostPlayback;
            }
            if (control.isRetired()) {
                setStopped(AudioBackend.CancelReason.SCOPE_RETIRED);
                return;
            }
            if (external != null) {
                try {
                    external.control(control.snapshot(paused));
                } catch (Throwable failure) {
                    failOnOwner(failure);
                }
            } else if (submitted != null && !submitted.active()) {
                setStopped(AudioBackend.CancelReason.HOST_TERMINATED);
            }
        }

        private void externalTerminalOnOwner(AudioBackend.Terminal outcome, Throwable failure) {
            synchronized (this) {
                if (sealed || terminal) {
                    return;
                }
                if (failure != null || outcome == null || outcome.kind() == AudioBackend.TerminalKind.FAILED) {
                    streamFailure = failure != null ? unwrap(failure)
                        : outcome == null
                            ? new IllegalStateException("External audio backend completed without a terminal result")
                            : outcome.cause() == null ? new IllegalStateException(outcome.detail()) : outcome.cause();
                }
                sealed = true;
            }
            finishOnOwner(false, outcome);
        }

        private void streamFailed(Throwable failure) {
            synchronized (this) {
                if (!terminal) {
                    streamFailure = failure;
                }
            }
        }

        private void streamClosed() {
            final boolean stopHost;
            synchronized (this) {
                if (terminal) {
                    return;
                }
                sealed = true;
                stopHost = streamFailure != null || cancelReason != null;
            }
            scheduleFinish(stopHost);
        }

        private void failOnOwner(Throwable failure) {
            synchronized (this) {
                if (terminal) {
                    return;
                }
                streamFailure = unwrap(failure);
                sealed = true;
                cancelReason = AudioBackend.CancelReason.BACKEND_FAILURE;
            }
            finishOnOwner(true);
        }

        private void scheduleFinish(boolean stopHost) {
            Runnable finish = () -> finishOnOwner(stopHost);
            try {
                host.execute(finish);
            } catch (RuntimeException rejected) {
                completions.add(finish);
            }
        }

        @Override
        public void setStopped() {
            setStopped(AudioBackend.CancelReason.AUTHOR_STOP);
        }

        @Override
        public void setStopped(AudioBackend.CancelReason reason) {
            if (seal(reason))
                scheduleFinish(true);
        }

        private boolean seal(AudioBackend.CancelReason reason) {
            final PlaybackAudioStream ownedStream;
            synchronized (this) {
                if (externalAccess != null)
                    externalAccess.seal();
                if (sealed || terminal) {
                    return false;
                }
                sealed = true;
                cancelReason = Objects.requireNonNull(reason, "reason");
                ownedStream = stream;
            }
            if (ownedStream != null) {
                ownedStream.close();
            }
            return true;
        }

        @Override
        public synchronized boolean isPlaybackStopped() {
            return sealed || terminal;
        }

        private void finishOnOwner(boolean stopHost) {
            finishOnOwner(stopHost, null);
        }

        private void finishOnOwner(boolean stopHost, @Nullable AudioBackend.Terminal outcome) {
            final PlaybackAudioStream ownedStream;
            final AudioHost.HostPlayback submitted;
            final AudioBackend.Playback external;
            final ApiChunkAccess chunks;
            final AudioBackend.CancelReason reason;
            final Throwable failure;
            synchronized (this) {
                if (terminal) {
                    return;
                }
                terminal = true;
                sealed = true;
                ownedStream = stream;
                stream = null;
                submitted = hostPlayback;
                hostPlayback = null;
                external = externalPlayback;
                chunks = externalAccess;
                if (chunks != null)
                    chunks.seal();
                externalAccess = null;
                externalPlayback = null;
                reason = cancelReason;
                failure = streamFailure;
            }
            releasePreparing();
            if (external != null)
                finishExternal(chunks, external,
                    !stopHost ? null : reason == null ? AudioBackend.CancelReason.BACKEND_FAILURE : reason);
            if (ownedStream != null) {
                ownedStream.close();
            }
            if (stopHost && submitted != null) {
                submitted.stopPlayback();
            }
            unregister(this);
            if (failure != null) {
                Event.AUDIO_FAIL.record(trace, source.media().name(), failure.getClass().getSimpleName());
                YesSteveModel.LOGGER.debug("Model audio playback failed: {}", source.media().name(), failure);
            } else if (reason != null) {
                Event.AUDIO_CANCEL.record(trace, source.media().name(), reason.name());
            } else if (outcome != null && outcome.kind() == AudioBackend.TerminalKind.CANCELLED) {
                Event.AUDIO_CANCEL.record(trace, source.media().name(), outcome.detail());
            } else {
                Event.AUDIO_END.record(trace, source.media().name(), outcome == null ? "host-terminal" : "external");
            }
        }

        // The admission gate is already sealed. A failing backend still releases every pending interest.
        private void finishExternal(ApiChunkAccess chunks, AudioBackend.Playback backend,
            @Nullable AudioBackend.CancelReason reason) {
            try {
                if (reason != null)
                    backend.cancel(reason);
            } catch (Throwable failure) {
                YesSteveModel.LOGGER.debug("External model audio backend cancel failed: {}", source.media().name(),
                    failure);
            } finally {
                chunks.close();
            }
        }

        private void releasePreparing() {
            synchronized (this) {
                if (!preparing) {
                    return;
                }
                preparing = false;
            }
            capacity.releasePreparing();
        }

        private synchronized boolean canPublish() {
            return !sealed && !terminal;
        }
    }

    private record ExternalTerminal(WeakReference<Playback> playback, AudioBackend.Terminal outcome,
        Throwable failure) implements Runnable {
        @Override
        public void run() {
            var active = playback.get();
            if (active != null)
                active.externalTerminalOnOwner(outcome, failure);
        }
    }

    private static AudioBackend.Media media(SoundMedia media) {
        return new AudioBackend.Media(media.mediaIdentity().bytes(), media.channels(), media.frames(), media.preSkip(),
            media.outputGain(), media.firstPage(), media.chunkInfos().stream().map(chunk -> chunk.size()).toList());
    }

    private static Throwable unwrap(Throwable failure) {
        var current = failure;
        while (current instanceof CompletionException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    @FunctionalInterface
    public interface AccessResolver {
        VerifiedChunkAccess resolve(SoundSource source) throws AssetLoadException;
    }

    private static final class ApiChunkAccess implements AudioBackend.ChunkAccess {
        private VerifiedChunkAccess delegate;
        private boolean closed;

        private ApiChunkAccess(VerifiedChunkAccess delegate) {
            this.delegate = Objects.requireNonNull(delegate, "delegate");
        }

        @Override
        public synchronized int chunkCount() {
            requireOpen();
            return delegate.media().chunkInfos().size();
        }

        @Override
        public CompletableFuture<AudioBackend.Chunk> request(int index) {
            final VerifiedChunkAccess cursor;
            synchronized (this) {
                requireOpen();
                cursor = delegate;
            }
            var result = new CompletableFuture<AudioBackend.Chunk>();
            var cancel = cursor.request(index, (chunk, failure) -> {
                if (failure != null) {
                    result.completeExceptionally(failure);
                    return false;
                }
                try {
                    return result.complete(new ApiChunk(chunk));
                } catch (RuntimeException | Error deliveryFailure) {
                    result.completeExceptionally(deliveryFailure);
                    return false;
                }
            });
            result.whenComplete((ignored, failure) -> {
                if (result.isCancelled())
                    cancel.run();
            });
            return result;
        }

        @Override
        public synchronized AudioBackend.ChunkAccess restart() {
            requireOpen();
            delegate = delegate.restart();
            return this;
        }

        // Pending-result callbacks may await backend cancellation, so admission must seal without notifying them.
        private synchronized void seal() {
            closed = true;
            if (delegate != null)
                delegate.seal();
        }

        @Override
        public void close() {
            final VerifiedChunkAccess access;
            synchronized (this) {
                seal();
                access = delegate;
                delegate = null;
            }
            if (access != null) {
                access.close();
            }
        }

        private void requireOpen() {
            if (closed) {
                throw new IllegalStateException("Audio chunk access is closed");
            }
        }
    }

    private static final class ApiChunk implements AudioBackend.Chunk {
        private final VerifiedChunkAccess.Chunk delegate;

        private ApiChunk(VerifiedChunkAccess.Chunk delegate) {
            this.delegate = delegate;
        }

        @Override
        public int index() {
            return delegate.index();
        }

        @Override
        public ByteBuffer data() {
            return delegate.borrowBuffer();
        }

        @Override
        public void close() {
            delegate.close();
        }
    }
}
