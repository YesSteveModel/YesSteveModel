package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.buffer.SharedNativeBuffer;
import com.elfmcys.ysm.client.renderer.effects.gl.GlEffectTextures;
import com.elfmcys.ysm.client.renderer.effects.gl.EffectPreparation;
import com.elfmcys.ysm.format.schema.file.PBRImageSources;
import com.elfmcys.ysm.format.schema.model.effects.EffectPlan;
import com.elfmcys.ysm.natives.image.Image;
import com.elfmcys.ysm.natives.image.ImageSource;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectColorSpace;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class EffectImagesTest {
    private static GlEffectTextures.Key key(EffectImages.Binding binding) {
        return new GlEffectTextures.Key(new com.elfmcys.ysm.model.domain.Hash256(new byte[32]), false,
            binding.image().content);
    }

    @Test
    void imageKeyCoalescesAcrossRepresentationsAndRetirementCancelsQueuedWork() throws IOException {
        var rejected = new AtomicInteger();
        var opens = new AtomicInteger();
        var jobs = new ArrayDeque<Runnable>();
        var queue = new EffectPreparation(action -> {
            if (rejected.getAndIncrement() == 0)
                throw new RejectedExecutionException();
            jobs.add(action);
        }, new EffectPreparation.Budget());
        try (var textures = new GlEffectTextures(queue)) {
            var images = images(opens);
            var data = images.emissive();
            var color = new EffectImages.Binding(1, data.image(), EffectColorSpace.COLOR);
            var settled = new AtomicInteger();
            Runnable one = settled::incrementAndGet;
            Runnable two = settled::incrementAndGet;
            Runnable three = settled::incrementAndGet;
            var first = textures.retain(key(data), data, one);
            assertTrue(first.enqueue());
            queue.dispatch();
            assertTrue(jobs.isEmpty());
            var second = textures.retain(key(color), color, two);
            assertSame(first, textures.retain(key(data), data, three));
            queue.dispatch();
            assertEquals(1, jobs.size());
            assertEquals(1, opens.get());
            jobs.remove().run();
            textures.harvest();
            assertEquals(0, settled.get());
            queue.dispatch();
            assertEquals(1, jobs.size());
            jobs.remove().run();
            textures.harvest();
            assertEquals(3, settled.get());
            assertFalse(first.ready());
            assertFalse(second.ready());
            first.release(one);
            second.release(two);
            first.release(three);
            textures.reload();
            var last = textures.retain(key(color), color, one);
            assertTrue(last.enqueue());
            queue.dispatch();
            assertEquals(1, jobs.size());
            last.release(one);
            jobs.remove().run();
            assertEquals(3, opens.get());
            assertEquals(3, settled.get());
            assertTrue(jobs.isEmpty());
        }
    }

    @Test
    void inFlightReservationsSurviveReloadUntilWorkersReturn() throws IOException {
        var jobs = new ArrayDeque<Runnable>();
        var queue = new EffectPreparation(jobs::add, new EffectPreparation.Budget());
        try (var textures = new GlEffectTextures(queue)) {
            var images = images(new AtomicInteger());
            for (int i = 0; i < 12; i++) {
                textures.retain(key(images.emissive()), images.emissive(), () -> {
                }).enqueue();
                queue.dispatch();
                textures.reload();
            }
            assertEquals(8, jobs.size());
            var demand = textures.retain(key(images.emissive()), images.emissive(), () -> {
            });
            assertTrue(demand.enqueue());
            queue.dispatch();
            assertEquals(8, jobs.size());
            jobs.remove().run();
            queue.dispatch();
            assertEquals(8, jobs.size());
            while (!jobs.isEmpty())
                jobs.remove().run();
            textures.harvest();
            assertFalse(demand.ready());
            queue.dispatch();
            assertEquals(1, jobs.size());
            textures.close();
            jobs.remove().run();
        }
    }

    private static EffectImages images(AtomicInteger opens) throws IOException {
        ImageSource input = () -> {
            var attempt = opens.incrementAndGet();
            if (attempt == 2)
                throw new CancellationException();
            if (attempt > 2)
                throw new IOException("decode failed");
            var bytes = SharedNativeBuffer.adopt(NativeBuffer.move(ByteBuffer.allocateDirect(4)));
            return new Image(Image.Format.RGBA, 1, 1, bytes);
        };
        return EffectImages.bind(EffectPlan.EMPTY, new PBRImageSources(input, null, null, input, Map.of()));
    }
}
