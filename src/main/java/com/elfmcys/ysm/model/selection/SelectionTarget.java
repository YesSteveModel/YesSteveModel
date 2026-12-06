package com.elfmcys.ysm.model.selection;

import com.elfmcys.ysm.model.catalog.snapshot.CatalogRecord;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import java.util.Objects;
import org.jetbrains.annotations.Nullable;

public record SelectionTarget(@Nullable ModelId modelId, String texture) {
    public SelectionTarget {
        texture = Objects.requireNonNullElse(texture, "");
    }

    public PublishedModelId identity() {
        return modelId == null ? PublishedModelId.INTRINSIC_DEFAULT : PublishedModelId.model(modelId);
    }

    /** An empty override lets the replacement resolve its own default texture. */
    public static SelectionTarget recovered(CatalogRecord record, String savedTexture) {
        var texture = savedTexture;
        if (!texture.isEmpty()) {
            var player = record.binding().content().modelFile().getPlayer();
            if (player == null || !player.getTextureNames().contains(texture))
                texture = "";
        }
        return new SelectionTarget(record.entry().modelId(), texture);
    }
}
