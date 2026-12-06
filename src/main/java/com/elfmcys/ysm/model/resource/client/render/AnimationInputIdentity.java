package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.storage.ModelHashing;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Objects;

/** Exact unbound input identity; execution declarations and compiler backends do not participate. */
public record AnimationInputIdentity(Hash256 fingerprint, Hash256 containerId, String targetId, ExpressionSet set) {

    private static final String DOMAIN = "ysm:" + BakedAnimationCache.CACHE_ABI;

    public AnimationInputIdentity {
        Objects.requireNonNull(fingerprint);
        Objects.requireNonNull(containerId);
        Objects.requireNonNull(set);
        if (Objects.requireNonNull(targetId).isBlank())
            throw new IllegalArgumentException("Empty animation input target");
    }

    public static AnimationInputIdentity create(Hash256 containerId, String targetId, ExpressionSet set) {
        try {
            var bytes = new ByteArrayOutputStream();
            try (var output = new DataOutputStream(bytes)) {
                output.writeUTF(DOMAIN);
                output.write(containerId.bytes());
                output.writeUTF(targetId);
                output.writeUTF(set.id());
            }
            return new AnimationInputIdentity(ModelHashing.blake3(bytes.toByteArray()), containerId, targetId, set);
        } catch (IOException impossible) {
            throw new AssertionError(impossible);
        }
    }

    public String key() {
        return fingerprint.toString();
    }
}
