package com.elfmcys.ysm.client.physics.recording;

import com.elfmcys.ysm.client.command.sub.PhysicsCommand;
import com.elfmcys.ysm.client.physics.debug.PhysicsObservation.*;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot.Vec3;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.CommandDispatcher;
import java.io.IOException;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import net.minecraft.commands.CommandSourceStack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(NativeLibraryExtension.class)
public class PhysicsRecordingTest {
    private static final String NAME = "引号\"\\\n\t";
    private static final Header HEADER = new Header(PublishedModelId.Role.MODEL, "hash:" + "1".repeat(64), "main",
        "f".repeat(64), List.of(new Bone(NAME, -1, new Vec3(0, 1, 2))), List.of(), List.of(), List.of(), List.of());

    @TempDir
    Path root;

    @Test
    void countRequiresAnExplicitTarget() {
        var dispatcher = new CommandDispatcher<CommandSourceStack>();
        dispatcher.register(PhysicsCommand.get());
        for (var suffix : List.of("", " 120", " @s 1", " \"123\" 1200", " @s", " 20 40")) {
            var parsed = dispatcher.parse("physics record start" + suffix, (CommandSourceStack)null);
            assertFalse(parsed.getReader().canRead(), suffix);
            assertNotNull(parsed.getContext().getCommand());
            if (suffix.equals(" 120"))
                assertEquals("120", parsed.getContext().getArguments().get("target").getResult());
        }
        for (var suffix : List.of("0", "1201", "-1", "1.2", "1 2")) {
            var parsed = dispatcher.parse("physics record start @s " + suffix, (CommandSourceStack)null);
            assertTrue(parsed.getReader().canRead(), suffix);
        }
    }

    @Test
    void fullQueuePreservesTerminalEventAndNeverResumesAfterBacklog() throws Exception {
        for (boolean terminal : List.of(false, true)) {
            var recording = new Recording(root, 1);
            for (int i = 0; i < 16; i++)
                assertTrue(recording.accept(event(recording, i, Reason.INVALID_INPUT)));
            assertFalse(recording.accept(event(recording, 16, terminal ? Reason.SOLVER_FAULT : Reason.INVALID_INPUT)));
            recording.ended(recording.id, End.RETIRED);
            assertFalse(recording.accept(event(recording, 17, Reason.INVALID_INPUT)));
            var lines = publish(recording, HEADER);
            assertEquals(NAME, lines.get(0).getAsJsonArray("bones").get(0).getAsJsonObject().get("name").getAsString());
            int count = terminal ? 17 : 16;
            assertEquals(count + 2, lines.size());
            for (int i = 0; i < count; i++)
                assertEquals(i, lines.get(i + 1).get("frame").getAsInt());
            var end = lines.get(count + 1);
            assertEquals(terminal ? "SOLVER_FAULT" : "BACKLOG", end.get("reason").getAsString());
            assertEquals(count, end.get("events").getAsInt());
            assertTrue(end.getAsJsonObject("touching_peak").get("index").isJsonNull());
        }
    }

    @Test
    void eventLimitStopsAt128AndDoesNotConsumeSampleNumbers() throws Exception {
        var recording = new Recording(root, 1);
        // Feed the next event only after the previous line is written, without relying on scheduler timing.
        var out = new StringWriter() {
            int next;

            @Override
            public void write(int c) {
                super.write(c);
                if (c == '\n' && next < 128) {
                    int frame = next++;
                    assertEquals(next < 128, recording.accept(event(recording, frame, Reason.INVALID_INPUT)));
                }
            }
        };
        recording.write(HEADER, out);
        var end = JsonParser.parseString(out.toString().lines().skip(129).findFirst().orElseThrow()).getAsJsonObject();
        assertEquals("EVENT_LIMIT", end.get("reason").getAsString());
        assertEquals(0, end.get("samples").getAsInt());
        assertEquals(128, end.get("events").getAsInt());
    }

    @Test
    void staleCallbacksAndDuplicateStopsCannotOverwriteReason() throws Exception {
        var recording = new Recording(root, 1);
        recording.ended(UUID.randomUUID(), End.LEFT_WORLD);
        assertTrue(recording.stop("MANUAL"));
        assertFalse(recording.stop("DEBUG_OFF"));
        var lines = publish(recording, HEADER);
        assertEquals(2, lines.size());
        assertEquals("MANUAL", lines.get(1).get("reason").getAsString());
    }

    @Test
    void neitherStagingNorPublicationCanReplaceAnotherFile() throws Exception {
        for (boolean conflictOnClose : List.of(true, false)) {
            var recording = new Recording(root, 1);
            var part = root.resolve(recording.id + ".part");
            var occupied = conflictOnClose ? recording.file : part;
            Files.writeString(occupied, "previous");
            recording.stop("MANUAL");
            recording.start(HEADER);
            recording.awaitExit();
            var status = recording.status();
            assertNull(status.file());
            assertNotNull(status.error());
            assertEquals("MANUAL", status.reason());
            assertEquals("previous", Files.readString(occupied));
            assertFalse(Files.exists(conflictOnClose ? part : recording.file));
        }
    }

    @Test
    void unavailableDirectoryFailsEvenWithoutFurtherSamples() throws Exception {
        var recording = new Recording(Files.createFile(root.resolve("blocked")), 1);
        recording.start(HEADER);
        recording.awaitExit();
        assertTrue(recording.failed());
        assertNull(recording.status().file());
    }

    @Test
    void controlledShutdownWakesIdleWriterAndRemovesUnpublishedFile() throws Exception {
        var recording = new Recording(root, 1);
        recording.start(HEADER);
        recording.cancelAndJoin();
        assertFalse(recording.running());
        assertNull(recording.status().file());
        try (var files = Files.list(root)) {
            assertEquals(0, files.count());
        }
    }

    @Test
    void brokenOutputFailsBeforeEnd() {
        var recording = new Recording(root, 1);
        recording.accept(event(recording, 0, Reason.WORLD_CREATION));
        var broken = new Writer() {
            @Override
            public void write(char[] data, int offset, int count) throws IOException {
                if (count == 1 && data[offset] == '\n')
                    throw new IOException("disk full");
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        assertThrows(IOException.class, () -> recording.write(HEADER, broken));
    }

    private static Update event(Recording recording, int frame, Reason reason) {
        return new Update(recording.id, frame, frame * .02, new Failure(reason, null));
    }

    private static List<JsonObject> publish(Recording recording, Header header) throws IOException {
        recording.start(header);
        recording.awaitExit();
        var status = recording.status();
        assertNull(status.error());
        assertFalse(status.writing());
        var lines =
            Files.readAllLines(status.file()).stream().map(s -> JsonParser.parseString(s).getAsJsonObject()).toList();
        var end = lines.get(lines.size() - 1);
        assertEquals("end", end.get("type").getAsString());
        assertEquals(status.reason(), end.get("reason").getAsString());
        assertEquals(status.samples(), end.get("samples").getAsInt());
        assertEquals(status.events(), end.get("events").getAsInt());
        assertEquals(status.id().toString(), lines.get(0).get("id").getAsString());
        return lines;
    }

    /** Replay detached handoffs from the installation suite after the underlying world has moved on. */
    public static void verify(Path root, Header header, List<Update> updates, String reason) throws IOException {
        var job = new Recording(root, 600);
        for (var u : updates) {
            var result = u.result();
            boolean terminal = result instanceof Failure failure && failure.terminal();
            assertEquals(!terminal, job.accept(new Update(job.id, u.frame(), u.timeSeconds(), result)));
        }
        if (reason.equals("INCOMPLETE"))
            job.ended(job.id, End.INCOMPLETE);
        else
            job.stop("MANUAL");
        var lines = publish(job, header);
        assertEquals(updates.size() + 2, lines.size());
        assertEquals(reason, job.status().reason());
        int index = 0;
        for (int i = 0; i < updates.size(); i++) {
            var u = updates.get(i);
            var line = lines.get(i + 1);
            assertEquals(u.frame(), line.get("frame").getAsLong());
            assertEquals(u.timeSeconds(), line.get("time_s").getAsDouble());
            if (u.result() instanceof Failure event) {
                assertEquals(event.reason().name(), line.get("reason").getAsString());
                assertFalse(line.has("index"));
                continue;
            }
            var sample = (Sample)u.result();
            assertEquals(index++, line.get("index").getAsInt());
            assertEquals(sample.action().name(), line.get("action").getAsString());
            assertEquals(sample.displacement() == null, line.getAsJsonObject("root").get("displacement").isJsonNull());
            assertEquals(sample.animations() == null, line.get("animations").isJsonNull());
            assertEquals(header.bones().size(), line.getAsJsonArray("pose").size());
            assertEquals(1, line.getAsJsonArray("delta").size());
            assertEquals(.04,
                line.getAsJsonArray("bodies").get(1).getAsJsonObject().getAsJsonArray("size").get(0).getAsDouble(),
                1e-6);
            assertEquals(-25, line.getAsJsonArray("joints").get(0).getAsJsonObject().get("twist_min").getAsDouble(),
                1e-4);
        }
        assertEquals(index, job.status().samples());
    }
}
