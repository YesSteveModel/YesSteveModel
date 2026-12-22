package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.model.domain.CatalogRootIdentity;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StorageDependencyTest {
    private static final List<String> UPPER_PACKAGES =
        List.of("model/catalog/", "model/session/", "model/resource/", "model/service/", "model/selection/",
            "expression/aot/", "expression/host/", "client/", "capability/", "network/");

    @org.junit.jupiter.api.io.TempDir
    Path temp;

    @Test
    void preferencePersistencePruningAndUsageRunWithoutLoadingUpperLayers() throws Exception {
        var arguments = temp.resolve("probe.args");
        var log = temp.resolve("probe.log");
        var classpath = System.getProperty("java.class.path").replace('\\', '/');
        // Keep JVM class records separate from mixed-encoding native and console diagnostics.
        Files.write(arguments, List.of("-Xlog:class+load=info:file=classes.log", "-cp", "\"" + classpath + "\"", Probe.class.getName(),
            "\"" + temp.toString().replace('\\', '/') + "\""));
        var process =
            new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "@" + arguments)
                .directory(temp.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS));
            if (process.exitValue() != 0)
                fail("Storage probe exited with " + process.exitValue() + ": "
                    + new String(Files.readAllBytes(log), StandardCharsets.UTF_8));
            var lines = Files.readAllLines(temp.resolve("classes.log"));
            assertTrue(lines.stream()
                .anyMatch(line -> line.contains("[class,load] com.elfmcys.ysm.model.storage.CachePruner ")));
            for (var prefix : UPPER_PACKAGES)
                assertFalse(lines.stream().anyMatch(
                    line -> line.contains("[class,load] com.elfmcys.ysm." + prefix.replace('/', '.'))), prefix);
        } finally {
            process.destroyForcibly();
        }
    }

    public static class Probe {
        public static void main(String[] args) throws Exception {
            com.elfmcys.ysm.natives.NativeRuntime.load(System.getenv("YSM_NATIVE_PATH"));
            com.elfmcys.ysm.natives.NativeRuntime.initialize(
                com.elfmcys.ysm.natives.NativeRuntime.JavaConfig.fromLog4j(org.apache.logging.log4j.Level.INFO));
            var root = Path.of(args[0]);
            var paths = com.elfmcys.ysm.AssetPaths.localOnly(root, root.resolve("config"), root.resolve("builtin"));
            try (var storage = ModelStorageInfra.open(paths)) {
                var target = com.elfmcys.ysm.model.domain.PublishedModelId.INTRINSIC_DEFAULT;
                var write = storage.preferences().clearRoaming(java.util.UUID.randomUUID(), target);
                var container = new com.elfmcys.ysm.model.domain.Hash256(new byte[32]);
                storage.remote().delivered(container, 19);
                storage.tick(java.util.concurrent.TimeUnit.SECONDS.toNanos(1));
                assertTrue(PreferenceTestDriver.await(storage.preferences(), write).committed());
                storage.databaseWork().awaitIdle();
                var rootId = new CatalogRootIdentity(CatalogRootKind.MODELS, paths.modelsRoot());
                var roots = List.of(rootId);
                assertTrue(
                    storage.finishStartupScan(roots, roots).get(storage.local()).reclaimed().orElseThrow().completed());
                var value =
                    storage.remote().cache().remoteIndex().execute((db, token) -> db.readUsage(container, token));
                assertEquals(List.of(19L), value.rows());
            }
        }
    }

    @Test
    void storageBytecodeHasNoUpperLayerReferences() throws Exception {
        var root = Path.of(ModelStorageInfra.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var storage = root.resolve("com/elfmcys/ysm/model/storage");
        var violations = new ArrayList<String>();
        try (var entries = Files.walk(storage)) {
            var units = entries.filter(file -> file.toString().endsWith(".class")).toList();
            assertFalse(units.isEmpty());
            for (var file : units) {
                // Class constants, descriptors, generic signatures and bootstrap handles all use JVM internal names.
                var constants = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
                for (var prefix : UPPER_PACKAGES)
                    if (constants.contains("com/elfmcys/ysm/" + prefix))
                        violations.add(root.relativize(file) + " -> " + prefix);
            }
        }
        assertTrue(violations.isEmpty(), violations.toString());
    }
}
