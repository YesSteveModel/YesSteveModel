package com.elfmcys.ysm.testutil;

import com.elfmcys.ysm.format.parser.DefaultAnimationFilter;
import com.elfmcys.ysm.format.parser.ModelParser;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.catalog.content.CatalogContentBinding;
import com.elfmcys.ysm.model.catalog.content.ContentBinding;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogEntry;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogPresentation;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogRecord;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.HierarchyPath;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.ModelScanReport;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;

public final class SelectionCatalogFixture {
    private SelectionCatalogFixture() {}

    public static CatalogSnapshot snapshot(CatalogRecord... records) {
        var byModel = new LinkedHashMap<ModelId, CatalogRecord>();
        for (var record : records)
            byModel.put(record.entry().modelId(), record);
        return new CatalogSnapshot(byModel, List.of(), ModelScanReport.empty());
    }

    public static CatalogRecord record(ModelId identity, CatalogLocation location) {
        var binding = new ContentBinding() {
            @Override
            public ModelId modelId() {
                return identity;
            }

            @Override
            public ModelContent content() {
                throw new AssertionError("This catalog member only supplies identity and location");
            }
        };
        var entry = new CatalogEntry(identity, new HierarchyPath(location.value()), CatalogAccess.PUBLIC,
            CatalogPresentation.empty(identity.toString()));
        return new CatalogRecord(entry, location, binding);
    }

    public static ManagedContainer openModel(Path output, CatalogLocation location) throws Exception {
        var manifest = Objects
            .requireNonNull(SelectionCatalogFixture.class.getResource("/assets/ysm/builtin/misc/1_alex/ysm.json"));
        try (var raw = new Directory(Path.of(manifest.toURI()).getParent())) {
            var file = ModelParser.parse(raw, Files.createDirectories(output), DefaultAnimationFilter.keepAll());
            return ManagedContainer.openDirect(file, location);
        }
    }

    public static Path writeModel(Path root, String name, int width) throws Exception {
        var source = Path.of(Objects
            .requireNonNull(SelectionCatalogFixture.class.getResource("/assets/ysm/builtin/misc/1_alex/ysm.json"))
            .toURI()).getParent();
        var raw = root.resolve("source");
        try (var tree = Files.walk(source)) {
            for (var child : tree.toList()) {
                var destination = raw.resolve(source.relativize(child).toString());
                if (Files.isDirectory(child))
                    Files.createDirectories(destination);
                else
                    Files.copy(child, destination);
            }
        }
        if (name != null) {
            var file = raw.resolve("ysm.json");
            var manifest = com.google.gson.JsonParser.parseString(Files.readString(file)).getAsJsonObject();
            manifest.addProperty("owner", "fixture");
            manifest.addProperty("name", name);
            Files.writeString(file, manifest.toString());
        }
        var pixels = new java.awt.image.BufferedImage(width, 1, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        javax.imageio.ImageIO.write(pixels, "png", raw.resolve("textures/gsl.png").toFile());
        try (var directory = new Directory(raw)) {
            return ModelParser.parse(directory, Files.createDirectories(root.resolve("out")),
                DefaultAnimationFilter.keepAll());
        }
    }

    public static CatalogRecord record(ManagedContainer model, CatalogLocation location) {
        return new CatalogRecord(location, new CatalogContentBinding(model.modelId(), model));
    }
}
