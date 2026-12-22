package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.model.session.client.ClientModelSession.WorldUseStatus;
import org.jetbrains.annotations.Nullable;

/**
 * Read after handback. The frame may retain this revocation marker across the hand without retaining its entity.
 *
 * <p>
 * Seam: [world effects](docs/architecture/animation/entity-lifecycle.md#世界特效交接).
 */
public final class EffectPresentation {
    private final int subject;
    private @Nullable WorldUseStatus authorization;
    private boolean revoked;

    EffectPresentation(int subject) {
        this.subject = subject;
    }

    void attach(WorldUseStatus status) {
        authorization = status;
    }

    void revoke() {
        revoked = true;
    }

    public boolean valid() {
        return !revoked && (authorization == null || !authorization.revoked());
    }

    public boolean retainsSubject(EffectSettings admitted, EffectSettings current) {
        return valid() && current.retainsSubject(admitted, subject);
    }

    /** Permissions must remain uninterrupted. The blend mode only needs to support the selected output now. */
    public boolean retains(EffectSettings admitted, EffectSettings current, EffectSettings.Feature feature,
        boolean usesBloom, boolean weighted) {
        return retainsSubject(admitted, current) && current.retains(admitted, feature)
            && (!usesBloom || current.retains(admitted, EffectSettings.Feature.LIGHT))
            && (!weighted || current.weightedOit());
    }
}
