package com.elfmcys.ysm.capability;

import com.elfmcys.ysm.config.ServerConfig;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot.SelectionResolution;
import com.elfmcys.ysm.model.catalog.source.ModelSelector;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.selection.SelectionTarget;
import com.elfmcys.ysm.network.protocol.PlayerStateValidator;
import java.util.Set;

/** Applies the initial selection and saved-selection rules at the server's explicit write entry points. */
public final class ModelSelectionService {
    private ModelSelectionService() {}

    public static boolean initialize(ModelInfoCapability capability, CatalogSnapshot catalog, Set<ModelId> grants) {
        if (capability.selection() != null)
            return false;
        var id =
            ModelSelector.resolve(ServerConfig.DEFAULT_MODEL_PATH.get(), catalog.byLocation()).found().orElse(null);
        var record = id instanceof PublishedModelId.Model ordinary ? catalog.byModelId().get(ordinary.hash())
            : id == PublishedModelId.INTRINSIC_DEFAULT ? catalog.intrinsicDefault() : null;
        if (record == null || !record.selectableWith(grants)) {
            var builtin = catalog.byLocation().get(CatalogLocation.BUILTIN_DEFAULT);
            id = builtin == null ? PublishedModelId.INTRINSIC_DEFAULT : PublishedModelId.model(builtin);
            record = builtin == null ? catalog.intrinsicDefault() : catalog.byModelId().get(builtin);
        }
        var texture = "";
        if (record != null) {
            var view = record.binding().content().modelFile();
            var player = view.getPlayer();
            if (player != null) {
                var textures = player.getTextureNames();
                var configured = ServerConfig.DEFAULT_MODEL_TEXTURE.get();
                var requested = textures.contains(configured) && PlayerStateValidator.validTextureId(configured)
                    ? configured : view.getMetadata().getSettings().defaultTexture().orElse("");
                texture = textures.contains(requested) && PlayerStateValidator.validTextureId(requested) ? requested
                    : textures.stream().filter(PlayerStateValidator::validTextureId).sorted().findFirst().orElse("");
            }
        }
        capability.commitSelection(CommittedSelection.appearance(id, texture),
            record == null ? null : record.location());
        return true;
    }

    public static boolean recover(ModelInfoCapability capability, CatalogSnapshot catalog, Set<ModelId> grants) {
        if (!(capability.getModelId() instanceof PublishedModelId.Model ordinary))
            return false;
        var result = catalog.resolveSelection(ordinary.hash(), capability.selectionLocation());
        if (result == SelectionResolution.Missing.UNOBSERVED
            || result instanceof SelectionResolution.Current current && current.record().selectableWith(grants))
            return false;
        if (result instanceof SelectionResolution.Replacement replacement
            && replacement.record().selectableWith(grants)) {
            var target = SelectionTarget.recovered(replacement.record(), capability.getSelectTexture());
            capability.commitSelection(CommittedSelection.appearance(target.identity(), target.texture()),
                replacement.record().location());
        } else {
            capability.forceIntrinsicDefault();
        }
        return true;
    }
}
