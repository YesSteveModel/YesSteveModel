package com.elfmcys.ysm.diagnostics;

import com.elfmcys.ysm.format.AssetLoadException;
import java.util.concurrent.CancellationException;

/** Outcomes of individual renderer and page image operations. */
public enum TextureTrace {
    COLD_DECODE("tex-cold"), CACHE_DECODE("tex-cache"), CACHE_WRITTEN("tex-cache-write"),
    CACHE_WRITE_FAILED("tex-cache-fail", "failed"), PIXELS_REUSED("tex-pixels"), RESIDENT_REUSED("tex-resident"),
    RELOAD_DECODE("tex-redecode"), UPLOADED("tex-upload"), REGISTERED("tex-register"), PUBLISHED("tex-publish"),
    RETIRED("tex-retire"), HOST_CLOSED("tex-host-close"), GPU_QUEUED("tex-gpu-queue"), GPU_RELEASED("tex-gpu-free"),
    IMAGE_FREED("tex-image-free");

    private final String action;
    private final String result;

    TextureTrace(String key) {
        this(key, "success");
    }

    TextureTrace(String key, String result) {
        action = key;
        this.result = result;
    }

    public void report(TraceContext trace, Object identity) {
        ResourceTrace.info(trace, action, identity, result);
    }

    public enum Failure {
        DECODE_ACCESS("t-decode-access"), DECODE_CONTENT("t-decode-content"), UPLOAD("t-upload"),
        REGISTER("t-register");

        private final String action;

        Failure(String key) {
            action = key;
        }

        public void report(TraceContext trace, Object identity, Throwable failure) {
            if (!(failure instanceof CancellationException))
                ResourceTrace.error(trace, action, identity, failure);
        }
    }

    public static void decodeFailed(TraceContext trace, Object identity, Throwable failure) {
        var outcome = failure instanceof AssetLoadException asset && asset.reason() == AssetLoadException.Reason.ACCESS
            ? Failure.DECODE_ACCESS : Failure.DECODE_CONTENT;
        outcome.report(trace, identity, failure);
    }
}
