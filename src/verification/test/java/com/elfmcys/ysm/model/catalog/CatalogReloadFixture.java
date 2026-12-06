package com.elfmcys.ysm.model.catalog;

import com.elfmcys.ysm.model.catalog.source.CatalogBuildException;
import java.util.concurrent.ThreadFactory;

public final class CatalogReloadFixture {
    private CatalogReloadFixture() {}

    public static ReloadableModelCatalog open(CatalogReconciler reconciler, ThreadFactory threads)
        throws CatalogBuildException {
        return new ReloadableModelCatalog(reconciler, reconciler.materializeBuiltins(), threads);
    }
}
