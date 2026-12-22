package com.elfmcys.ysm.client.renderer.effects;

import com.elfmcys.ysm.client.entity.EffectPresentation;
import com.elfmcys.ysm.client.entity.EffectSettings;
import com.elfmcys.ysm.client.entity.EffectSnapshot;
import com.elfmcys.ysm.client.entity.EffectSnapshot.Instance;
import com.elfmcys.ysm.format.schema.model.effects.EffectPlan;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.resource.client.render.BaseTexture;
import com.elfmcys.ysm.natives.render.NativeEffectExtractor;
import java.util.List;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3fc;
import org.joml.Matrix4fc;

/**
 * Ordered read-only values for one world call. The consumer borrows body slices until A returns. Only selected local
 * values and independently pinned device resources may cross the hand. No host borrow survives collection.
 *
 * <p>
 * Seam: [world submissions](docs/architecture/integration/overview.md#世界特效交接).
 */
public record EffectsFrameInputs(EffectView view, EffectSettings settings, List<Body> bodies, @Nullable Local local,
    boolean firstPersonNoBody) {
    /** Subtract the view camera in double precision before packing either the origin or an instance's startup point. */
    public record Source(ModelRenderTarget.Effects resources, float time, double x, double y, double z, boolean local,
        EffectPresentation presentation, EffectSettings admitted) {
        public EffectPlan.Entry entry(Instance instance) {
            return resources.parameters().plan().entries().get(instance.index());
        }
    }

    public record Local(Source source, List<Instance> screens, @Nullable EffectSnapshot.Camera camera) {
    }

    /** Pulses of the same declaration share one extraction. */
    public sealed interface Submission permits Draw, Surface, Stars, Contour {
        Instance instance();
    }

    public record Draw(Instance instance, NativeEffectExtractor slice) implements Submission {
    }

    /** One or both batches are nonempty. A missing batch had no faces, not a failed extraction. */
    record Surface(Instance instance, @Nullable NativeEffectExtractor skin,
        @Nullable NativeEffectExtractor shell) implements Submission {
    }

    record Contour(Instance instance) implements Submission {
    }

    record Stars(Instance instance, StarPoints points) implements Submission {
    }

    /**
     * A missing base rejects only users of that sampler. A failed mask forbids dependent items, whereas the absence of
     * a submitted local body means a zero mask. A successfully extracted empty slice is still a valid result.
     */
    public record Body(Source source, Matrix4fc modelToCameraRelative, Matrix3fc normal, @Nullable BaseTexture base,
        List<Submission> draws, @Nullable NativeEffectExtractor bloom, @Nullable NativeEffectExtractor mask,
        boolean maskFailed) {
    }
}
