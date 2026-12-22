package com.elfmcys.ysm.client.renderer.effects;

import com.elfmcys.ysm.client.GlOwner;
import com.elfmcys.ysm.client.GlOwner.Kind;
import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.buffer.NativeStorage;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.client.entity.EffectSnapshot.Instance;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrameInputs.Body;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrameInputs.Source;
import java.lang.ref.Reference;
import java.nio.ByteBuffer;
import java.util.IdentityHashMap;
import org.jetbrains.annotations.Nullable;

import static org.lwjgl.opengl.GL41C.*;

/**
 * One orphaned store per stage. Only the CPU prefix is a template. All returned offsets are relative to the uploaded
 * bytes after that prefix, and expire on end. No address or mutable uniform storage crosses the hand.
 */
final class EffectUniforms {
    private static final int TEMPLATE = 640;

    private record Shared(int offset, int bytes) {
    }

    private final IdentityHashMap<Body, Shared> builtins = new IdentityHashMap<>();
    private NativeStorage storage;
    private ByteBuffer data;
    private int size, alignment, flags, buffer;
    private EffectView view;

    void begin(EffectView view, int alignment, boolean firstPersonNoBody, float hostMin, float hostMax) {
        this.view = view;
        this.alignment = alignment;
        flags = (view.shaderPack() ? 1 : 0) | (firstPersonNoBody ? 2 : 0);
        ensure(TEMPLATE);
        view.viewProj().get(0, data);
        view.invViewProj().get(64, data);
        view.proj().get(128, data);
        view.invProj().get(192, data);
        view.view().get(256, data);
        view.invView().get(320, data);
        for (int i = 384; i < TEMPLATE; i += Long.BYTES)
            data.putLong(i, 0);
        view.fogColor().get(400, data);
        data.putFloat(432, view.near()).putFloat(436, view.far());
        data.putFloat(440, view.fogStart()).putFloat(444, view.fogEnd());
        data.putFloat(472, hostMin).putFloat(476, hostMax);
        view.cameraForward().get(480, data);
        for (int i = 0; i < 4; i++)
            data.putFloat(528 + i * 20, 1);
        for (int i = 0; i < 3; i++)
            data.putFloat(592 + i * 20, 1);
    }

    int frame(int bytes, @Nullable Source source, @Nullable Body body, @Nullable Instance instance, int width,
        int height, boolean depth) {
        if (bytes == 0)
            return 0;
        // Built-in geometry programs only use the body's transform and full-size view inputs.
        boolean shared = body != null && instance == null;
        if (shared) {
            var existing = builtins.get(body);
            if (existing != null && existing.bytes >= bytes)
                return existing.offset;
        }
        int offset = reserve(bytes);
        if (shared)
            builtins.put(body, new Shared(offset, bytes));
        int start = TEMPLATE + offset;
        data.put(start, data, 0, TEMPLATE);
        data.putFloat(start + 416, width).putFloat(start + 420, height);
        data.putFloat(start + 424, 1f / width).putFloat(start + 428, 1f / height);
        data.putInt(start + 464, flags | (depth ? 4 : 0));
        if (source != null) {
            data.putFloat(start + 448, source.time());
            relative(start + 512, source.x(), source.y(), source.z());
        }
        if (instance != null) {
            data.putFloat(start + 384, instance.a()).putFloat(start + 388, instance.b());
            data.putFloat(start + 392, instance.c()).putFloat(start + 396, instance.d());
            data.putFloat(start + 452, instance.age()).putFloat(start + 456, instance.duration());
            data.putFloat(start + 460, instance.progress());
            relative(start + 496, instance.startupX(), instance.startupY(), instance.startupZ());
        }
        if (body != null) {
            body.modelToCameraRelative().get(start + 528, data);
            var normal = body.normal();
            for (int column = 0; column < 3; column++)
                for (int row = 0; row < 3; row++)
                    data.putFloat(start + 592 + column * 16 + row * 4, normal.get(column, row));
        }
        return offset;
    }

    private void relative(int offset, double x, double y, double z) {
        data.putFloat(offset, (float)(x - view.cameraX()));
        data.putFloat(offset + 4, (float)(y - view.cameraY()));
        data.putFloat(offset + 8, (float)(z - view.cameraZ()));
    }

    int parameters(int bytes, @Nullable int[] words) {
        if (bytes == 0)
            return 0;
        int offset = reserve(bytes);
        for (int i = 0; i < words.length; i++)
            data.putInt(TEMPLATE + offset + i * 4, words[i]);
        return offset;
    }

    int distortion(int bytes, float scale) {
        int offset = reserve(bytes);
        data.putFloat(TEMPLATE + offset, scale);
        return offset;
    }

    private int reserve(int bytes) {
        int offset = Math.addExact(size, (alignment - size % alignment) % alignment);
        size = Math.addExact(offset, bytes);
        ensure(Math.addExact(TEMPLATE, size));
        return offset;
    }

    private void ensure(int capacity) {
        if (storage != null && storage.size() >= capacity)
            return;
        int next = storage == null ? 8192 : Math.min(UniBuffer.MAX_SIZE, storage.size() * 2);
        try (var replacement = NativeBuffer.allocateWithScope(Math.max(capacity, next))) {
            var bytes = replacement.get().nio();
            if (storage != null) {
                bytes.put(0, data, 0, data.capacity());
                storage.close();
            }
            storage = replacement.release();
            data = bytes;
        }
    }

    int uploadBytes() {
        return size;
    }

    void upload() {
        if (size == 0)
            return;
        if (buffer == 0)
            buffer = glGenBuffers();
        glBindBuffer(GL_UNIFORM_BUFFER, buffer);
        try {
            glBufferData(GL_UNIFORM_BUFFER, data.slice(TEMPLATE, size), GL_STREAM_DRAW);
        } finally {
            Reference.reachabilityFence(storage);
        }
    }

    void bind(int slot, int offset, int bytes) {
        if (bytes > 0)
            glBindBufferRange(GL_UNIFORM_BUFFER, slot, buffer, offset, bytes);
    }

    void end() {
        builtins.clear();
        view = null;
        size = 0;
    }

    void reset(GlOwner owner) {
        if (storage != null) {
            storage.close();
            storage = null;
            data = null;
        }
        owner.retire(Kind.BUFFER, buffer);
        buffer = 0;
    }
}
