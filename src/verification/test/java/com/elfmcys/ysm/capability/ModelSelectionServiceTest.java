package com.elfmcys.ysm.capability;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.elfmcys.ysm.config.ServerConfig;
import com.elfmcys.ysm.format.parser.ModelParser;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogEntry;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogRecord;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.testutil.SelectionCatalogFixture;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class ModelSelectionServiceTest {
    private static final CatalogLocation SAVED = CatalogLocation.parse("local:folder/same.ysm");
    private static ManagedContainer content;
    private static CatalogRecord required;

    @BeforeAll
    static void prepare() throws Exception {
        ServerConfig.init().setConfig(CommentedConfig.inMemory());
        var source =
            Path.of(ModelSelectionServiceTest.class.getResource("/assets/ysm/builtin/default/ysm.json").toURI())
                .getParent();
        try (var directory = new Directory(source)) {
            content = ManagedContainer.openResidentDefault(ModelParser.parseBuiltinDefaultMemory(directory).bytes(),
                CatalogLocation.BUILTIN_DEFAULT);
        }
        required = SelectionCatalogFixture.record(content, CatalogLocation.BUILTIN_DEFAULT);
    }

    @BeforeEach
    void defaults() {
        ServerConfig.DEFAULT_MODEL_PATH.set("builtin:default");
        ServerConfig.DEFAULT_MODEL_TEXTURE.set("default");
    }

    @AfterAll
    static void close() {
        content.representation().close();
    }

    @Test
    void initialAndInvalidConfigurationSelectOrdinaryDefault() {
        var complete = snapshot(true, required);
        for (var path : List.of("builtin:default", "missing", "invalid:address")) {
            ServerConfig.DEFAULT_MODEL_PATH.set(path);
            var capability = new ModelInfoCapability();
            assertTrue(ModelSelectionService.initialize(capability, complete, Set.of()));
            assertEquals(PublishedModelId.model(content.modelId()), capability.getModelId());
            assertEquals(CatalogLocation.BUILTIN_DEFAULT, capability.selectionLocation());
        }
    }

    @Test
    void explicitIntrinsicAndSavedOrdinaryKeepTheirRoles() {
        var complete = snapshot(true, required);
        ServerConfig.DEFAULT_MODEL_PATH.set("default");
        var intrinsic = new ModelInfoCapability();
        assertTrue(ModelSelectionService.initialize(intrinsic, complete, Set.of()));
        assertEquals(PublishedModelId.INTRINSIC_DEFAULT, intrinsic.getModelId());
        var ordinary = saved("default");
        assertFalse(ModelSelectionService.initialize(ordinary, complete, Set.of()));
        assertFalse(ModelSelectionService.recover(ordinary, complete, Set.of()));
        assertEquals(PublishedModelId.model(content.modelId()), ordinary.getModelId());
        assertEquals(SAVED, ordinary.selectionLocation());
    }

    @Test
    void reloadedChoiceSurvivesUnobservedAbsenceButAConfirmedDefaultNeverResumesIt(@TempDir Path output)
        throws Exception {
        var capability = restore(saved("default").serializeNBT());
        assertFalse(ModelSelectionService.initialize(capability, snapshot(false), Set.of()));
        assertFalse(ModelSelectionService.recover(capability, snapshot(false), Set.of()));
        assertEquals(SAVED, capability.selectionLocation());
        assertFalse(capability.consumeDirty());

        assertTrue(ModelSelectionService.recover(capability, snapshot(true), Set.of()));
        assertEquals(PublishedModelId.INTRINSIC_DEFAULT, capability.getModelId());
        assertNull(capability.selectionLocation());
        assertTrue(capability.isMandatory());
        assertTrue(capability.consumeDirty());
        var replacement = SelectionCatalogFixture.openModel(output, SAVED);
        try (var ignored = replacement.representation()) {
            var next = snapshot(true, SelectionCatalogFixture.record(replacement, SAVED));
            for (var subject : List.of(capability, restore(capability.serializeNBT()))) {
                assertFalse(ModelSelectionService.recover(subject, next, Set.of()));
                assertEquals(PublishedModelId.INTRINSIC_DEFAULT, subject.getModelId());
                assertFalse(subject.consumeDirty());
            }
        }
    }

    @Test
    void originalIdWinsEvenAfterMoveAndReplacementChecksItsOwnTextureAndGrant(@TempDir Path output) throws Exception {
        var replacement = SelectionCatalogFixture.openModel(output, SAVED);
        try (var ignored = replacement.representation()) {
            var moved = SelectionCatalogFixture.record(content, CatalogLocation.parse("local:folder/moved.ysm"));
            var ordinary = SelectionCatalogFixture.record(replacement, SAVED);
            var entry = ordinary.entry();
            var restricted = new CatalogRecord(
                new CatalogEntry(entry.modelId(), entry.path(), CatalogAccess.AUTHORIZED, entry.presentation()), SAVED,
                ordinary.binding());
            var original = restore(saved("old-only").serializeNBT());
            assertFalse(ModelSelectionService.recover(original, snapshot(false, moved, restricted), Set.of()));
            assertEquals(PublishedModelId.model(content.modelId()), original.getModelId());
            assertEquals(SAVED, original.selectionLocation());
            var otherRoot =
                SelectionCatalogFixture.record(replacement, CatalogLocation.parse("global:folder/same.ysm"));
            assertFalse(ModelSelectionService.recover(original, snapshot(false, otherRoot), Set.of()));

            var replacementOnly = snapshot(false, restricted);
            assertTrue(ModelSelectionService.recover(original, replacementOnly, Set.of(replacement.modelId())));
            assertEquals(PublishedModelId.model(replacement.modelId()), original.getModelId());
            assertEquals("", original.getSelectTexture());
            assertEquals(SAVED, original.selectionLocation());
            assertTrue(original.isMandatory());
            assertEquals(0, original.selection().intentId());
            assertFalse(ModelSelectionService.recover(original, replacementOnly, Set.of(replacement.modelId())));

            var keepTexture = restore(saved("gsl").serializeNBT());
            assertTrue(ModelSelectionService.recover(keepTexture, replacementOnly, Set.of(replacement.modelId())));
            assertEquals("gsl", keepTexture.getSelectTexture());
            var rejected = restore(saved("default").serializeNBT());
            assertTrue(ModelSelectionService.recover(rejected, replacementOnly, Set.of(content.modelId())));
            assertEquals(PublishedModelId.INTRINSIC_DEFAULT, rejected.getModelId());
            assertNull(rejected.selectionLocation());
        }
    }

    private static CatalogSnapshot snapshot(boolean observed, CatalogRecord... ordinary) {
        var records = SelectionCatalogFixture.snapshot(ordinary);
        return new CatalogSnapshot(records.byModelId(), required, List.of(), records.report(), observed);
    }

    private static ModelInfoCapability saved(String texture) {
        var capability = new ModelInfoCapability();
        capability.setCommandSelection(PublishedModelId.model(content.modelId()), texture, SAVED);
        return capability;
    }

    private static ModelInfoCapability restore(CompoundTag nbt) {
        var capability = new ModelInfoCapability();
        capability.deserializeNBT(nbt);
        return capability;
    }
}
