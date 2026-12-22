package com.elfmcys.ysm.client.renderer.effects;

import com.elfmcys.ysm.client.entity.EffectSnapshot.Instance;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrameInputs.Body;
import com.elfmcys.ysm.client.renderer.effects.gl.ShaderProgramManager.Pin;
import com.elfmcys.ysm.format.schema.model.effects.EffectPreset.Kind;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.joml.Matrix4fc;

import static java.lang.Float.floatToRawIntBits;

/** One ordered union for one selection attempt. World tags are never handed to a screen program. */
final class Contours {
    static final int ROWS = 18;
    private static final int STYLES = 256 * 4;

    /** Only numeric scratch may stay with the working images across views. */
    static final class Tables {
        final int[] styles = new int[2 * STYLES];
        final List<int[]> tags = new ArrayList<>();
        final int[] bands = new int[ROWS];
        final EffectBounds projected, expanded, area;
        final int width, height;

        Tables(int width, int height) {
            this.width = width;
            this.height = height;
            projected = new EffectBounds(width, height);
            expanded = new EffectBounds(width, height);
            area = new EffectBounds(width, height);
        }

        int[] resetTags(int i) {
            if (i == tags.size())
                tags.add(new int[256]);
            else
                Arrays.fill(tags.get(i), 0);
            return tags.get(i);
        }

        void include(Matrix4fc projection, Body body, boolean grid) {
            projected.clear();
            projected.include(projection, body.modelToCameraRelative(), body.mask().bounds());
            expanded.filtered(projected, 4);
            area.include(expanded);
            if (!grid)
                return;
            int left = (int)(32L * expanded.x0() / width);
            int right = (int)((32L * expanded.x1() + width - 1) / width);
            int bits = (int)((1L << right) - (1L << left));
            int top = (int)(((long)ROWS * expanded.y1() + height - 1) / height);
            for (int y = (int)((long)ROWS * expanded.y0() / height); y < top; y++)
                bands[y] |= bits;
        }

        boolean sparse() {
            int cells = 0;
            for (int band : bands)
                cells += Integer.bitCount(band);
            long rectangle = (long)(area.x1() - area.x0()) * (area.y1() - area.y0());
            return 2L * cells * width * height < 32L * ROWS * rectangle;
        }
    }

    final Pin source, composite;
    final Tables tables;
    final List<Body> bodies = new ArrayList<>();
    private final long[] available = new long[4];
    private int count;
    private int radius;

    Contours(Tables tables, Pin source, Pin composite) {
        this.tables = tables;
        this.source = source;
        this.composite = composite;
        tables.area.clear();
        Arrays.fill(tables.bands, 0);
    }

    boolean full() {
        return count == 255;
    }

    static boolean matches(Body body, Instance instance) {
        var groups = body.source().entry(instance).preset().contour();
        for (int i = 0; i < 4; i++)
            if ((groups.word(i) & body.mask().groupWord(i)) != 0)
                return true;
        return false;
    }

    void add(Body body, Instance instance) {
        var preset = body.source().entry(instance).preset();
        boolean first = bodies.isEmpty() || bodies.get(bodies.size() - 1) != body;
        int[] mapping = null;
        for (int i = 0; i < 4; i++) {
            if (first)
                available[i] = body.mask().groupWord(i);
            long selected = preset.contour().word(i) & available[i];
            if (selected == 0)
                continue;
            if (mapping == null) {
                if (first) {
                    mapping = tables.resetTags(bodies.size());
                    bodies.add(body);
                } else {
                    mapping = tables.tags.get(bodies.size() - 1);
                }
                style(preset.kind(), instance.parameters());
            }
            available[i] ^= selected;
            for (; selected != 0; selected &= selected - 1)
                mapping[64 * i + Long.numberOfTrailingZeros(selected)] = count;
        }
    }

    private void style(Kind kind, int[] words) {
        int at = 4 * ++count;
        var data = tables.styles;
        System.arraycopy(words, 0, data, at, 4);
        at += STYLES;
        boolean rim = kind == Kind.RIM;
        int extent = rim ? 0 : kind == Kind.OUTLINE ? 2 : 4;
        double angle = rim ? Math.toRadians(Float.intBitsToFloat(words[4])) : 0;
        data[at] = rim ? floatToRawIntBits((float)Math.cos(angle)) : 0;
        data[at + 1] = rim ? floatToRawIntBits((float)-Math.sin(angle)) : 0;
        data[at + 2] = floatToRawIntBits(extent);
        // Zero is background. Its radius limits the search, including when this view has only inner rims.
        radius = Math.max(radius, extent);
        data[STYLES + 2] = floatToRawIntBits(radius);
    }
}
