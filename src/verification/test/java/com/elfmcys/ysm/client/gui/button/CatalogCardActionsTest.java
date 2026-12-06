package com.elfmcys.ysm.client.gui.button;

import com.elfmcys.ysm.model.catalog.content.CatalogContentBinding;

import com.elfmcys.ysm.model.session.client.ClientCatalogSnapshot;

import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.catalog.client.entry.ClientCatalogEntry;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.catalog.snapshot.*;
import com.elfmcys.ysm.model.catalog.source.*;
import com.elfmcys.ysm.model.domain.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class CatalogCardActionsTest {
    @TempDir
    Path temp;

    @Test
    void shortcutsConsumeTheClickAndUseOnlyPublicationOrLogicalSourceProof() throws Exception {
        var physical = Files.createDirectory(temp.resolve("PHYSICAL_SECRET"));
        Files.writeString(physical.resolve("ysm.json"), "{}");
        var root = Files.createDirectory(temp.resolve("custom"));
        var logical = Files.createSymbolicLink(root.resolve("alias"), physical);
        var key = new ModelSourceKey(new CatalogRootIdentity(CatalogRoot.GLOBAL, root), new ModelPath("alias"),
            ModelSourceKind.CURRENT_RAW_DIRECTORY);
        var entry = entry("global:alias", ModelSourceDiscovery.observe(key, logical));
        var copied = new ArrayList<String>();
        var opened = new ArrayList<Path>();
        assertTrue(CatalogCardActions.click(true, 1, "global:alias", entry, false, copied::add, opened::add));
        assertEquals(java.util.List.of("global:alias"), copied);
        assertTrue(opened.isEmpty());
        assertTrue(CatalogCardActions.click(true, 0, entry.displayPath(), entry, true, copied::add, opened::add));
        assertEquals(java.util.List.of(logical), opened);
        assertTrue(CatalogCardActions.click(true, 0, entry.displayPath(), entry, false, copied::add, opened::add));
        assertEquals(1, opened.size());
        assertTrue(CatalogCardActions.click(true, 1, "local:pending.mxc", null, false, copied::add, opened::add));
        assertEquals("local:pending.mxc", copied.get(1));
        assertFalse(CatalogCardActions.click(false, 0, entry.displayPath(), entry, true, copied::add, opened::add));
        assertEquals(1, opened.size());
    }

    @Test
    void fileModelsOpenTheLogicalParentAndBuiltinHasNoHostCapability() throws Exception {
        var root = Files.createDirectory(temp.resolve("custom"));
        var file = Files.write(root.resolve("model.zip"), new byte[] {1});
        var key = new ModelSourceKey(new CatalogRootIdentity(CatalogRoot.GLOBAL, root), new ModelPath("model.zip"),
            ModelSourceKind.CURRENT_RAW_ARCHIVE);
        var entry = entry("global:model.zip", ModelSourceDiscovery.observe(key, file));
        var opened = new ArrayList<Path>();
        CatalogCardActions.click(true, 0, entry.displayPath(), entry, true, ignored -> fail(), opened::add);
        assertEquals(java.util.List.of(root), opened);
        CatalogCardActions.click(true, 0, "default", entry("builtin:default", null), true, ignored -> fail(),
            opened::add);
        assertEquals(1, opened.size());
    }

    private static ClientCatalogEntry entry(String address, SourceObservation source) {
        var id = ModelId.fromHash(new Hash256(new byte[32]));
        var content = new ModelContent() {
            @Override
            public ModelId modelId() {
                return id;
            }

            @Override
            public ModelRepresentation representation() {
                return null;
            }

            @Override
            public com.elfmcys.ysm.format.schema.file.ChunkDataSource chunks() {
                return null;
            }

        };
        var record = new CatalogRecord(
            new CatalogEntry(id, new HierarchyPath(address), CatalogAccess.AUTHORIZED,
                CatalogPresentation.empty("alias")),
            CatalogLocation.parse(address), new CatalogContentBinding(id, content), source);
        return new ClientCatalogSnapshot(
            new CatalogSnapshot(java.util.Map.of(id, record), java.util.List.of(), ModelScanReport.empty())).find(id)
            .orElseThrow();
    }
}
