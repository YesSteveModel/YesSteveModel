package com.elfmcys.ysm.model.resource.client.audio;

import com.elfmcys.ysm.diagnostics.ResourceTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.diagnostics.TraceCounter;
import com.elfmcys.ysm.format.AssetLoadException;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;

/** Outcomes of PCM preparation, sound input and native decoder lifetime. */
public enum AudioResourceTrace {
    PREFIX_VALIDATED("aud-prefix"), PREFIX_REUSED("aud-prefix-use"), PREFIX_RETIRED("aud-prefix-end"),
    LOCAL_CHUNK("aud-local-chunk"), CACHED_CHUNK("aud-cache-chunk"), FETCHED_CHUNK("aud-fetch-chunk"),
    PCM_MISS("aud-pcm-miss", "miss"), PCM_COMPLETE_HIT("aud-pcm-hit"), PCM_PREFIX_HIT("aud-prefix-hit"),
    PCM_RETAINED("aud-retain"), PCM_NOT_RETAINED("aud-no-retain", "rejected"), PCM_EXPIRED("aud-expire"),
    PCM_EVICTED("aud-evict"), PCM_CACHE_CLOSED("aud-cache-close"), DECODER_CREATED("aud-decode-cold"),
    DECODER_RESTORED("aud-restore"), PCM_PREPARED("aud-pcm-ready"), DECODE_COMPLETE("aud-decode-done"),
    STREAM_RETIRED("aud-stream-end"), STREAM_RELEASED("aud-stream-free"), DECODER_RELEASED("aud-decoder-free");

    private final TraceCounter column;
    private final String action;
    private final String result;

    AudioResourceTrace(String key) {
        this(key, "success");
    }

    AudioResourceTrace(String key, String result) {
        column = TraceCounter.info(TraceCategory.RESOURCE, 128 + ordinal(), key);
        action = key;
        this.result = result;
    }

    public void report(TraceContext trace, Object identity) {
        ResourceTrace.info(trace, action, identity, result);
    }

    public void count(TraceContext trace, Object identity) {
        if (trace.enabled(TraceCategory.RESOURCE))
            count(trace, identity::toString);
    }

    public void count(TraceContext trace, Supplier<String> sample) {
        trace.count(column, 1, sample);
    }

    public enum Failure {
        PREFIX("a-prefix"), INPUT("a-read"), PREPARE("a-prep");

        private final String access;
        private final String content;

        Failure(String key) {
            access = key + "-access";
            content = key + "-content";
        }

        public void report(TraceContext trace, Object identity, Throwable failure) {
            if (failure instanceof CancellationException)
                return;
            var action =
                failure instanceof AssetLoadException asset && asset.reason() == AssetLoadException.Reason.CONTENT
                    ? content : access;
            ResourceTrace.error(trace, action, identity, failure);
        }
    }
}
