package com.elfmcys.ysm.client.gui;

import com.elfmcys.ysm.client.lang.LanguageManager;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.session.client.ClientCatalogSnapshot;
import com.elfmcys.ysm.model.catalog.client.ModelPackInfo;
import com.elfmcys.ysm.model.catalog.client.entry.ClientFailedCatalogEntry;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.*;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CatalogBrowserStateTest {
    @Test
    void sourcePrefixesStayOutOfNavigationAndSameNamedDirectoriesRemainIndependent() {
        var browser = new CatalogBrowserState();
        var entries =
            List.of(failed(1, "global:top.mxc"), failed(2, "global:team/one.mxc"), failed(3, "local:team/two.mxc"));
        browser.rebuild(new ClientCatalogSnapshot(CatalogSnapshot.empty(), entries));
        browser.enterPack("");
        filter(browser, Set.of());
        assertEquals(List.of("global:top.mxc"),
            browser.failed().stream().map(ClientFailedCatalogEntry::displayPath).toList());
        assertEquals(List.of("global:team", "local:team"),
            browser.packs().stream().map(ModelPackInfo::hierarchy).toList());
        assertEquals(List.of("team", "team"), browser.packs().stream().map(ModelPackInfo::name).toList());
        browser.enterPack("local:team");
        filter(browser, Set.of());
        assertEquals(List.of("local:team/two.mxc"),
            browser.failed().stream().map(ClientFailedCatalogEntry::displayPath).toList());
        browser.backToParent();
        assertEquals("", browser.currentPack());
        filter(browser, Set.of("global:top.mxc"));
        assertTrue(browser.failed().isEmpty());
    }

    @Test
    void anExplicitRootManifestRemainsARealPackWithItsOwnMembers() {
        var browser = new CatalogBrowserState();
        var descriptor =
            new ModelPackDescriptor(CatalogRootKind.MODELS, "global:", "Root pack", "", Map.of(), null, "", 0);
        var snapshot = new CatalogSnapshot(Map.of(), List.of(descriptor), ModelScanReport.empty());
        browser.rebuild(new ClientCatalogSnapshot(snapshot,
            List.of(failed(1, "global:top.mxc"), failed(2, "global:team/one.mxc"))));
        browser.enterPack("");
        filter(browser, Set.of());
        assertEquals(List.of("global:"), browser.packs().stream().map(ModelPackInfo::hierarchy).toList());
        assertTrue(browser.failed().isEmpty());
        browser.enterPack("global:");
        filter(browser, Set.of());
        assertEquals(1, browser.failed().size());
        assertEquals(List.of("global:team"), browser.packs().stream().map(ModelPackInfo::hierarchy).toList());
        browser.backToParent();
        assertEquals("", browser.currentPack());
    }

    @Test
    void packSearchUsesTranslatedAndFallbackTextInEitherSearchMode() {
        var browser = new CatalogBrowserState();
        var descriptor = new ModelPackDescriptor(CatalogRootKind.MODELS, "local:team/collection", "", "Base summary",
            Map.of("fr_fr", new ModelPackDescriptor.LocalizedText("Translated title", null), "en_us",
                new ModelPackDescriptor.LocalizedText("English title", "English summary"), "de_de",
                new ModelPackDescriptor.LocalizedText(null, "")),
            null, "", 0);
        var snapshot = new CatalogSnapshot(Map.of(), List.of(descriptor), ModelScanReport.empty());
        browser.rebuild(new ClientCatalogSnapshot(snapshot, List.of()));
        browser.enterPack("");

        var pack = browser.pack(descriptor.hierarchy());
        assertEquals("collection", pack.name());
        assertEquals("Base summary", LanguageManager.getI18n(pack, "fr_fr", "description", pack.desc()));
        assertEquals("", LanguageManager.getI18n(pack, "de_de", "description", pack.desc()));
        assertEquals("English summary", LanguageManager.getI18n(pack, "zh_cn", "description", pack.desc()));

        for (var query : List.of("translated title", "#translated title", "base summary", "#base summary")) {
            browser.filter(query, "fr_fr", Set.of(), ignored -> false, ignored -> false);
            assertEquals(List.of(pack), browser.packs(), query);
        }
        browser.filter("english summary", "fr_fr", Set.of(), ignored -> false, ignored -> false);
        assertTrue(browser.packs().isEmpty());
    }

    private static void filter(CatalogBrowserState browser, Set<String> hidden) {
        browser.filter("", "en_us", hidden, ignored -> false, ignored -> false);
    }

    private static ClientFailedCatalogEntry failed(int marker, String address) {
        var bytes = new byte[32];
        bytes[0] = (byte)marker;
        return new ClientFailedCatalogEntry(ModelId.fromHash(new Hash256(bytes)), new HierarchyPath(address),
            CatalogAccess.PUBLIC, "Content validation failed");
    }
}
