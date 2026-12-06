package com.elfmcys.ysm.expression.aot;

import com.elfmcys.ysm.compatibility.AbiVersion;
import com.elfmcys.ysm.expression.host.ExpressionBinding;
import com.elfmcys.ysm.expression.host.ExpressionIdentityHash;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.model.domain.Hash256;
import dev.semaweave.compilation.ExpectedArtifactIdentity;
import dev.semaweave.identity.Fingerprint;
import dev.semaweave.program.ReadOnlyBytes;

import java.nio.charset.StandardCharsets;

/** Couples the independently computed expectation to the on-disk host envelope. */
public record ExpressionArtifactIdentity(ExpressionArtifactLookup lookup, Fingerprint fingerprint) {
    private static final String DOMAIN = "ysm:aot-only-v2:" + AbiVersion.CACHE_ANIMATION + ":";

    public static ExpressionArtifactIdentity create(ExpressionArtifactLookup lookup) {
        var fingerprint = Fingerprint.compute(ExpressionIdentityHash.SHA_256,
            ReadOnlyBytes.copyOf((DOMAIN + lookup.key()).getBytes(StandardCharsets.UTF_8)));
        return new ExpressionArtifactIdentity(lookup, fingerprint);
    }

    public ExpectedArtifactIdentity expected() {
        return lookup.expected();
    }

    public Hash256 containerId() {
        return lookup.containerId();
    }

    public String targetId() {
        return lookup.targetId();
    }

    public ExpressionSet set() {
        return lookup.set();
    }

    public ExpressionBinding expressionBinding() {
        return lookup.expressionBinding();
    }

    public Fingerprint configFingerprint() {
        return lookup.configFingerprint();
    }

    public Fingerprint eventCatalogFingerprint() {
        return lookup.eventCatalogFingerprint();
    }

    public String cacheKey() {
        return fingerprint.value().toString();
    }

    public String lookupKey() {
        return lookup.key();
    }
}
