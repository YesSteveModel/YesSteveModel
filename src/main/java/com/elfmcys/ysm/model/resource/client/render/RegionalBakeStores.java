package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.expression.aot.ExpressionArtifactStore;
import com.elfmcys.ysm.expression.aot.ExpressionEngineMetrics;
import com.elfmcys.ysm.expression.aot.RenderTargetExpressionModuleFactory;
import com.elfmcys.ysm.expression.host.ExpressionHost;
import com.elfmcys.ysm.model.storage.CacheRegion;
import com.elfmcys.ysm.model.storage.ModelStorageInfra;
import com.elfmcys.ysm.model.storage.ShaderSourceStore;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Immutable regional routing while resource workers run. Its owner closes it after those workers have stopped. */
public final class RegionalBakeStores implements AutoCloseable {
    record Stores(BakedModelCache models, AnimationInputStore animations, ExpressionArtifactStore expressions,
        RenderTargetExpressionModuleFactory modules) {
    }

    private final CacheRegion local;
    private final ShaderSourceStore shaders;
    private Map<CacheRegion, Stores> stores;

    public RegionalBakeStores(ModelStorageInfra storage, ExpressionHost host, ExpressionEngineMetrics metrics) {
        local = storage.local();
        var regions = new HashMap<CacheRegion, Stores>();
        for (var region : storage.regions()) {
            var root = region.root();
            var cache = region.cache();
            var models = new BakedModelCache(root.resolve("bake"), cache);
            var animations = new AnimationInputStore(root, cache);
            var expressions = new ExpressionArtifactStore(root, cache);
            regions.put(region, new Stores(models, animations, expressions,
                new RenderTargetExpressionModuleFactory(expressions, animations, host, metrics)));
        }
        stores = Map.copyOf(regions);
        shaders = new ShaderSourceStore(local);
    }

    public ShaderSourceStore shaders() {
        return shaders;
    }

    Stores forRegion(CacheRegion region) {
        return Objects.requireNonNull(stores.get(region), "Unknown bake region");
    }

    Stores local() {
        return forRegion(local);
    }

    @Override
    public void close() {
        for (var group : stores.values()) {
            group.animations().clearMemory();
            group.expressions().clearMemory();
        }
        stores = Map.of();
    }
}
