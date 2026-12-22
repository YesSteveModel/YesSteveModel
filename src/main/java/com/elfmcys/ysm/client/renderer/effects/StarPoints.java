package com.elfmcys.ysm.client.renderer.effects;

import com.elfmcys.ysm.client.entity.EffectSnapshot.Instance;
import com.elfmcys.ysm.format.schema.model.effects.EffectPreset.Star;
import com.elfmcys.ysm.natives.render.BonePoseView;
import com.elfmcys.ysm.natives.render.NativeModelState;
import java.util.Arrays;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector4f;

import static java.lang.Float.intBitsToFloat;

/** Camera-relative points shared by the pulses of one declaration. Only Capture borrows the body pose. */
final class StarPoints {
    private final boolean cross;
    private final float[] positions;
    private int size;

    private StarPoints(Star star) {
        cross = star.cross();
        positions = new float[star.points().size() * 4];
    }

    static final class Capture {
        private final int visible;
        private final float alpha;
        private final Matrix4fc root;
        private final BonePoseView poses;
        private final Matrix4f[] transforms;
        private final Vector3f position = new Vector3f();

        Capture(NativeModelState state, Matrix4fc root, int argb) {
            this.root = root;
            visible = state.getVisibleStarMask();
            alpha = (argb >>> 24) / (255f * 255f);
            poses = state.getBonePoses();
            transforms = new Matrix4f[Integer.SIZE - Integer.numberOfLeadingZeros(visible)];
        }

        @Nullable
        StarPoints collect(Star star) {
            StarPoints result = null;
            for (var point : star.points()) {
                int slot = point.slot();
                // Skipped subtrees can retain both the previous pose and the previous alpha.
                if ((visible & (1 << slot)) == 0)
                    continue;
                float opacity = alpha * (poses.getColor(point.bone()) >>> 24);
                if (opacity == 0)
                    continue;
                var transform = transforms[slot];
                if (transform == null) {
                    transform = poses.getPose(point.bone(), new Matrix4f());
                    transforms[slot] = root.mulAffine(transform, transform);
                }
                transform.transformPosition(point.x(), point.y(), point.z(), position);
                if (!position.isFinite())
                    continue;
                if (result == null)
                    result = new StarPoints(star);
                result.positions[result.size++] = position.x;
                result.positions[result.size++] = position.y;
                result.positions[result.size++] = position.z;
                result.positions[result.size++] = opacity;
            }
            return result;
        }
    }

    /** The same encoded axes and pixel centers drive both the strip and the light bounds. */
    record Batch(boolean cross, float[] data) {
        static final int WORDS = 12;
        static final int STRIDE = WORDS * Float.BYTES;

        int count() {
            return data.length / WORDS;
        }

        void include(EffectBounds bounds) {
            float x = Math.abs(data[4]), y = Math.abs(data[5]);
            float length = data[6] + 1, half = data[7] * .5f + 4;
            // The first strip also carries the core. The second only needs room for its own feather.
            float dx = x * Math.max(length, 24) + y * Math.max(half, 24);
            float dy = y * Math.max(length, 24) + x * Math.max(half, 24);
            if (cross) {
                dx = Math.max(dx, y * length + x * half);
                dy = Math.max(dy, x * length + y * half);
            }
            for (int i = 0; i < data.length; i += WORDS)
                bounds.include(data[i], data[i + 1], dx, dy);
        }
    }

    @Nullable
    Batch project(Matrix4fc viewProj, int width, int height, Instance instance, int remaining) {
        var clip = new Vector4f();
        var words = instance.parameters();
        double angle = Math.toRadians(intBitsToFloat(words[7]));
        float ax = (float)Math.cos(angle), ay = -(float)Math.sin(angle);
        int limit = Math.min(remaining, size / 4) * Batch.WORDS;
        float[] data = null;
        int cursor = 0;
        for (int i = 0; i < size && cursor < limit; i += 4) {
            float x = positions[i], y = positions[i + 1], z = positions[i + 2];
            viewProj.transform(x, y, z, 1, clip);
            if (!clip.isFinite() || clip.w <= 0 || Math.abs(clip.z) > clip.w)
                continue;
            float cx = (clip.x / clip.w * .5f + .5f) * width;
            float cy = (clip.y / clip.w * .5f + .5f) * height;
            float distance = Vector3f.length(x, y, z);
            if (!(cx >= 0 && cx < width && cy >= 0 && cy < height && Float.isFinite(distance)))
                continue;
            if (data == null)
                data = new float[limit];
            data[cursor++] = cx;
            data[cursor++] = cy;
            data[cursor++] = clip.z / clip.w * .5f + .5f;
            data[cursor++] = distance;
            data[cursor++] = ax;
            data[cursor++] = ay;
            data[cursor++] = intBitsToFloat(words[4]);
            data[cursor++] = intBitsToFloat(words[5]);
            float gain = positions[i + 3] * intBitsToFloat(words[3]);
            data[cursor++] = intBitsToFloat(words[0]) * gain;
            data[cursor++] = intBitsToFloat(words[1]) * gain;
            data[cursor++] = intBitsToFloat(words[2]) * gain;
            data[cursor++] = intBitsToFloat(words[6]);
        }
        return data == null ? null : new Batch(cross, cursor == limit ? data : Arrays.copyOf(data, cursor));
    }
}
