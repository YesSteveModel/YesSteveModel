package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.model.resource.client.work.ClientResourceScheduler;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.resource.client.RenderTargetResources;
import com.elfmcys.ysm.model.resource.client.CommonAsset;
import com.elfmcys.ysm.model.resource.client.TargetSoundResources;
import com.elfmcys.ysm.expression.aot.TestExpressionModules;
import com.elfmcys.ysm.format.schema.model.views.ModelInfoView;
import com.elfmcys.ysm.util.UnsafeUtil;
import java.util.Map;

/** A controllable completion source for cache tests, including sources that ignore cancellation. */
public final class FlightTestLoads {
    private FlightTestLoads() {}

    public static ModelRenderTargetLoader.LoadResult.Ready candidate(ModelContent content) {
        try {
            var target = new ModelRenderTarget(content.modelId(), "test", new RenderTargetResources() {},
                new CommonAsset(Map.of(), TargetSoundResources.empty(content.representation().identity())),
                TestExpressionModules.store(TestExpressionModules.create(), Map.of()),
                (ModelInfoView)UnsafeUtil.getUnsafe().allocateInstance(ModelInfoView.class));
            return new ModelRenderTargetLoader.LoadResult.Ready(ModelRenderTargetLoader.ModelCandidate.testing(target));
        } catch (InstantiationException failure) {
            throw new AssertionError(failure);
        }
    }

    static ModelRenderTargetCache.Loader pending(BiFunction<BooleanSupplier, ClientResourceScheduler.Dispatch,
        CompletableFuture<ModelRenderTargetLoader.LoadResult>> start) {
        return (work, done) -> {
            var result = start.apply(work.cancelled(), work.dispatch());
            result.whenComplete(done);
            work.onCancel(() -> {
                if (!result.isDone())
                    result.cancel(false);
            });
        };
    }
}
