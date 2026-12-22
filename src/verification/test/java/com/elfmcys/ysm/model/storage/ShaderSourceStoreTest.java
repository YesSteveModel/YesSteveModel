package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.compatibility.AbiVersion;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceTestScope;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.storage.ShaderSourceStore.*;
import com.elfmcys.ysm.natives.NativeCancellation;
import com.elfmcys.ysm.natives.NativeShaderValidator;
import com.elfmcys.ysm.natives.NativeShaderValidator.*;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.BakeKey;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.BakeKind;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.BakeObject;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.Location;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.Partition;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.Pool;
import com.elfmcys.ysm.natives.storage.NativeBakeIndex;
import com.elfmcys.ysm.natives.storage.NativeCacheCatalog;
import com.elfmcys.ysm.natives.storage.NativeCacheRemote;
import com.elfmcys.ysm.testutil.SqliteProcess;
import com.elfmcys.ysm.testutil.StorageFiles;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ShaderSourceStoreTest {
    static final Hash256 CID = Hash256.parse("ab".repeat(32));

    @TempDir
    Path root;

    static Program program(Variant variant) {
        var text = "void ysm_fragment(out vec4 c, out vec3 e) { c = vec4(1); e = vec3(1); }";
        var shader = new Snippet("effect.glsl", text.getBytes(StandardCharsets.UTF_8));
        var request = new Request("main", "dual", Variant.WBOIT_3ATT, Inputs.EMPTY, null, shader);
        return NativeShaderValidator.prepare(List.of(request)).get(0).program(variant);
    }

    @Test
    void identitySeparatesBindingsAndActualOutput() {
        try (var region = new CacheRegion(root)) {
            var store = new ShaderSourceStore(region);
            var source = new Source(region, CID, "local");
            var direct = program(Variant.DIRECT_DUAL);
            var entry = store.entry(source, direct);
            var key = entry.key();
            assertEquals(new Partition(BakeKind.SHADER_PROGRAM, ShaderSourceStore.SHADER_SOURCE_CACHE_VERSION, CID,
                "local", "gl-program-source"), key.partition());
            assertEquals(key.partition().cacheVersion(), key.abi());
            assertEquals(CachePruner.AbiSupport.SUPPORTED, CachePruner.abiSupport(BakeKind.SHADER_PROGRAM, key.abi()));
            assertNotEquals(AbiVersion.CACHE_ANIMATION, key.abi());
            assertFalse(key.enginePackage().isBlank());
            assertFalse(key.compilation().isBlank());
            assertEquals(direct.digest, key.frozen());
            assertEquals(entry, store.entry(source, program(Variant.DIRECT_DUAL)));
            assertNotEquals(key.exact(), store.entry(new Source(region, CID, "remote"), direct).key().exact());
            var weighted = store.entry(source, program(Variant.WBOIT_2ATT)).key();
            var dual = store.entry(source, program(Variant.WBOIT_3ATT)).key();
            assertEquals(3, Set.of(key.exact(), weighted.exact(), dual.exact()).size());
            assertEquals(3, Set.of(key.frozen(), weighted.frozen(), dual.frozen()).size());
        }
    }

    @Test
    void samePathAndBindingCannotMaskChangesToEffectiveCodeOrLayout() throws Exception {
        try (var region = new CacheRegion(root)) {
            var store = new ShaderSourceStore(region);
            var source = new Source(region, CID, "local");
            var text = """
                #if __VERSION__ == 410
                #define VALUE 0.25
                #else
                #define VALUE 0.5
                #endif
                vec4 ysm_composite(vec2 uv) { return vec4(VALUE); }
                """;
            var shader = new Snippet("screen.glsl", text.getBytes(StandardCharsets.UTF_8));
            var changed = new Snippet("screen.glsl", text.replace("410", "420").getBytes(StandardCharsets.UTF_8));
            var layout = new Inputs(false, false, false, 0, List.of(), List.of(new Parameter(Type.FLOAT, "gain")));
            var programs = NativeShaderValidator
                .prepare(List.of(new Request("main", "a", Variant.COMPOSITE, Inputs.EMPTY, null, shader),
                    new Request("main", "b", Variant.COMPOSITE, Inputs.EMPTY, null, changed),
                    new Request("main", "c", Variant.COMPOSITE, layout, null, shader)));
            var initial = programs.get(0).program(Variant.COMPOSITE);
            var stages = initial.assembleVariant();
            var entry = store.entry(source, initial);
            publish(region, entry, stages);
            for (var index : List.of(1, 2)) {
                var other = store.entry(source, programs.get(index).program(Variant.COMPOSITE));
                assertNotEquals(entry.key().exact(), other.key().exact());
                assertNull(other.read());
            }
            check(entry, stages);
        }
    }

    @Test
    void oneLookupAndFileOpenValidateTheEntireRecord() throws Exception {
        try (var region = new CacheRegion(root)) {
            var store = new ShaderSourceStore(region);
            var program = program(Variant.WBOIT_2ATT);
            var stages = program.assembleVariant();
            var entry = store.entry(new Source(region, CID, "local"), program);
            assertNull(entry.read());
            assertFalse(Files.exists(region.cache().layoutRoot().resolve(StorageFiles.BAKE)));
            publish(region, entry, stages);
            try (var trace = new TraceTestScope(); var ignored = StorageTrace.batch(trace.client().context())) {
                trace.client().set(TraceCategory.STORAGE, true);
                check(entry, stages);
                trace.flush();
                assertEquals(1, trace.count(Level.INFO, "db-found"));
                assertEquals(1, trace.count(Level.INFO, "f-open"));
            }
            var location = region.cache().bakeIndex().find(entry.key()).orElseThrow();
            var path = region.cache().path(Pool.BAKE, location.fileId());
            var bytes = Files.readAllBytes(path);
            var buffer = ByteBuffer.wrap(bytes);
            assertEquals(0x59534753, buffer.getInt());
            assertEquals(1, buffer.getInt());
            assertEquals(program.vertexBytes, buffer.getInt());
            assertEquals(program.fragmentBytes, buffer.getInt());
            assertEquals(entry.key().exact(), new Hash256(bytes, 16, 32).toString());
            assertArrayEquals(stages.vertex(), Arrays.copyOfRange(bytes, 48, 48 + program.vertexBytes));
            assertArrayEquals(stages.fragment(),
                Arrays.copyOfRange(bytes, 48 + program.vertexBytes, bytes.length - 32));
            assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(Arrays.copyOf(bytes, bytes.length - 32)),
                Arrays.copyOfRange(bytes, bytes.length - 32, bytes.length));
            for (int at : new int[] {0, 4, 8, 12, 16, 48, bytes.length - 1}) {
                var corrupt = bytes.clone();
                corrupt[at] ^= 1;
                Files.write(path, corrupt);
                assertNull(entry.read());
                assertArrayEquals(corrupt, Files.readAllBytes(path));
            }
            for (int at : new int[] {4, 16, 48, 48 + program.vertexBytes}) {
                var forged = bytes.clone();
                forged[at] ^= 1;
                resign(path, forged);
                assertNull(entry.read());
            }
            var stale = bytes.clone();
            String fragment = new String(stages.fragment(), StandardCharsets.UTF_8);
            int weight = fragment.indexOf("0.125 * ysm_priv_a");
            assertTrue(weight >= 0);
            stale[48 + program.vertexBytes + weight] = '1';
            resign(path, stale);
            assertNull(entry.read());
            var missing = bytes.clone();
            ByteBuffer.wrap(missing).putInt(8, program.vertexBytes + program.fragmentBytes).putInt(12, 0);
            resign(path, missing);
            assertNull(entry.read());
            var binary = bytes.clone();
            ByteBuffer.wrap(binary).putInt(0x5953474c).putInt(1).putInt(0x81234567)
                .putInt(program.vertexBytes + program.fragmentBytes);
            resign(path, binary);
            assertNull(entry.read());
            for (int length : new int[] {3, bytes.length - 1, bytes.length + 1}) {
                Files.write(path, Arrays.copyOf(bytes, length));
                assertNull(entry.read());
            }
            var hidden = Files.move(path, path.resolveSibling("held"));
            try {
                Files.createDirectory(path);
                assertNull(entry.read());
                assertEquals(location, region.cache().bakeIndex().find(entry.key()).orElseThrow());
            } finally {
                Files.delete(path);
                Files.move(hidden, path);
            }
            Files.write(path, bytes);
            check(entry, stages);
            publish(region, entry, stages);
            region.cache().bakeIndex().revoke(location);
            check(entry, stages);
            assertArrayEquals(bytes, Files.readAllBytes(path));
        }
    }

    static void resign(Path path, byte[] bytes) throws Exception {
        var digest = MessageDigest.getInstance("SHA-256");
        digest.update(bytes, 0, bytes.length - 32);
        System.arraycopy(digest.digest(), 0, bytes, bytes.length - 32, 32);
        Files.write(path, bytes);
    }

    @Test
    void rejectionCancellationAndIndexRollbackPreserveLastCommit() throws Exception {
        var work = new DerivedStorageWork(2);
        try (var region = new CacheRegion(root, null, work)) {
            var store = new ShaderSourceStore(region);
            var descriptor = NativeShaderValidator.builtin(Variant.UBER);
            var stages = descriptor.assembleVariant();
            var entry = store.entry(store.builtin(), descriptor);
            publish(region, entry, stages);
            var hold = new CountDownLatch(1);
            var entered = new CountDownLatch(1);
            work.submit(gate -> {
                entered.countDown();
                try {
                    hold.await();
                } catch (InterruptedException error) {
                    throw new IOException(error);
                }
            });
            var replacement = descriptor.assembleVariant();
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                var queued = entry.write(replacement);
                assertNotNull(queued);
                assertNull(entry.write(replacement));
                assertTrue(queued.cancel());
                check(entry, stages);
            } finally {
                hold.countDown();
            }
            work.awaitIdle();
            try (var sql = new SqliteProcess(region.cache().layoutRoot().resolve(StorageFiles.BAKE))) {
                sql.execute("CREATE TRIGGER reject BEFORE INSERT ON objects BEGIN SELECT RAISE(ABORT,'stop'); END");
                var job = entry.write(replacement);
                work.awaitIdle();
                assertEquals(DerivedStorageWork.Outcome.FAILED, job.outcome());
                check(entry, stages);
            }
        }
    }

    @Test
    void acceptedWriteKeepsOriginalDestinationAfterRegionSwitch() throws Exception {
        var work = new DerivedStorageWork(2);
        try (var local = new CacheRegion(root.resolve("local"), null, work);
            var global = new CacheRegion(root.resolve("global"))) {
            var store = new ShaderSourceStore(local);
            var program = program(Variant.DIRECT_DUAL);
            var stages = program.assembleVariant();
            var hold = new CountDownLatch(1);
            work.submit(gate -> {
                try {
                    hold.await();
                } catch (InterruptedException error) {
                    throw new IOException(error);
                }
            });
            var original = store.entry(new Source(local, CID, "source"), program);
            var current = original;
            DerivedStorageWork.Job job;
            try {
                job = current.write(stages);
                assertNotNull(job);
                current = store.entry(new Source(global, CID, "source"), program);
                assertNull(original.read());
            } finally {
                hold.countDown();
            }
            work.awaitIdle();
            assertEquals(DerivedStorageWork.Outcome.SUCCEEDED, job.outcome());
            assertNull(current.read());
            check(original, stages);
        }
    }

    @Test
    void onlyCurrentLocalBuiltinSurvivesWithoutReferences() throws Exception {
        try (var region = new CacheRegion(root)) {
            var store = new ShaderSourceStore(region);
            var entry = store.entry(store.builtin(), NativeShaderValidator.builtin(Variant.BLOOM_DOWN));
            var key = entry.key();
            var base = key.partition();
            var layout = Files.createDirectories(region.cache().layoutRoot());
            try (var token = NativeCancellation.create(); var db = NativeBakeIndex.open(layout, token);
                var catalog = NativeCacheCatalog.open(layout, token);
                var remote = NativeCacheRemote.open(layout, token)) {
                assertTrue(catalog.setReferencesComplete(true, token).committed());
                assertTrue(remote.setReferencesComplete(true, token).committed());
                var partitions = List.of(base, base,
                    new Partition(BakeKind.GEOMETRY, AbiVersion.CACHE_GEOMETRY, base.container(), base.binding(),
                        base.purpose()),
                    new Partition(base.kind(), "1.1.0-unstable", base.container(), base.binding(), "gl-program-binary"),
                    new Partition(base.kind(), base.cacheVersion(), base.container(), "another", base.purpose()),
                    new Partition(base.kind(), base.cacheVersion(), base.container(), base.binding(), "other"),
                    new Partition(base.kind(), base.cacheVersion(), Hash256.parse("cc".repeat(32)), base.binding(),
                        base.purpose()),
                    new Partition(BakeKind.GEOMETRY, AbiVersion.CACHE_GEOMETRY, CID, "model", "mesh"),
                    new Partition(BakeKind.ANIMATION, AbiVersion.CACHE_ANIMATION, CID, "model", "animation"),
                    new Partition(base.kind(), base.cacheVersion(), CID, "model", base.purpose()),
                    new Partition(base.kind(), "1.1.0-unstable", CID, "model", "gl-program-binary"),
                    new Partition(base.kind(), "2.1.0-unstable", CID, "model", base.purpose()),
                    new Partition(base.kind(), "2.1.0-unstable", base.container(), base.binding(), base.purpose()));
                var identity = new ModelFileIdentity(ModelId.fromHash(CID), CID);
                var source = new CacheStorageTypes.Source("current", identity, Optional.empty(), Optional.empty(),
                    List.of(), Optional.empty());
                assertTrue(catalog.publishSource("observed", source, token).committed());
                assertTrue(catalog.setScopeComplete("observed", true, token).committed());
                Files.createDirectories(Pool.BAKE.path(root));
                for (int i = 0; i < partitions.size(); i++) {
                    var p = partitions.get(i);
                    var other = new BakeKey(p, key.exact(), p.cacheVersion(), key.capability(), key.enginePackage(),
                        key.compilation(), key.frozen());
                    var object = new BakeObject(new Location(i + 1, UUID.randomUUID()), other);
                    Files.write(region.cache().path(Pool.BAKE, i + 1), new byte[] {1});
                    assertTrue(db.publish(object, token).committed());
                }
            }
            assertEquals(9, prune(region, CachePruner.Scope.LOCAL));
            for (int id : new int[] {8, 9, 10})
                assertTrue(Files.exists(region.cache().path(Pool.BAKE, id)));
            for (int id : new int[] {11, 12, 13})
                assertFalse(Files.exists(region.cache().path(Pool.BAKE, id)));
            assertTrue(Files.exists(region.cache().path(Pool.BAKE, 2)));
            assertEquals(1, prune(region, CachePruner.Scope.GLOBAL_ALL));
            assertFalse(Files.exists(region.cache().path(Pool.BAKE, 2)));
        }
    }

    static long prune(CacheRegion region, CachePruner.Scope scope) throws IOException {
        var result = region.consumers().cleanup(() -> region.pruner().prune(Set.of("observed"), scope), null);
        assertTrue(result.completed(), result.toString());
        return result.bakeReclaimed();
    }

    static void round(Path localRoot, Path globalRoot, String phase) throws Exception {
        try (var local = new CacheRegion(localRoot); var global = new CacheRegion(globalRoot)) {
            var store = new ShaderSourceStore(local);
            if (phase.equals("cold")) {
                for (var region : List.of(local, global))
                    assertTrue(region.consumers().cleanup(region.pruner()::initializeReferences, false));
            }
            if (phase.equals("prune")) {
                assertEquals(1, prune(local, CachePruner.Scope.LOCAL));
                assertEquals(1, prune(global, CachePruner.Scope.GLOBAL));
            }
            var pass = program(Variant.DIRECT_DUAL);
            var shared = NativeShaderValidator.builtin(Variant.UBER);
            var builtin = store.entry(store.builtin(), shared);
            var a = store.entry(new Source(local, CID, "source"), pass);
            var b = store.entry(new Source(global, CID, "source"), pass);
            assertEquals(a.key(), b.key());
            assertNotEquals(a, b);
            if (phase.equals("cold")) {
                assertNull(builtin.read());
                assertNull(a.read());
                var stages = pass.assembleVariant();
                publish(local, a, stages);
                assertNull(b.read());
                publish(global, b, stages);
                publish(local, builtin, shared.assembleVariant());
                assertEquals(0, prune(local, CachePruner.Scope.LOCAL));
                assertEquals(0, prune(global, CachePruner.Scope.GLOBAL));
            }
            assertNotNull(builtin.read());
            if (phase.equals("prune")) {
                assertNull(a.read());
                assertNull(b.read());
            } else {
                var stages = a.read();
                assertNotNull(stages);
                assertTrue(new String(stages.fragment(), StandardCharsets.UTF_8).contains("#line 1 2\n"));
                check(b, stages);
            }
        }
    }

    static void publish(CacheRegion region, Entry entry, Sources stages) throws InterruptedException {
        var job = entry.write(stages);
        assertNotNull(job);
        region.cache().derivedWork().awaitIdle();
        assertEquals(DerivedStorageWork.Outcome.SUCCEEDED, job.outcome(), () -> String.valueOf(job.failure()));
    }

    static void check(Entry entry, Sources expected) {
        var actual = entry.read();
        assertNotNull(actual);
        assertArrayEquals(expected.vertex(), actual.vertex());
        assertArrayEquals(expected.fragment(), actual.fragment());
    }
}
