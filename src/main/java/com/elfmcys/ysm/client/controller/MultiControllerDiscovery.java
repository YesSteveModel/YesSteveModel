package com.elfmcys.ysm.client.controller;

import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.expression.inventory.MolangEventCatalog;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.geckolib3.core.controller.IAnimationController;
import it.unimi.dsi.fastutil.objects.Object2ReferenceMaps;
import it.unimi.dsi.fastutil.objects.ObjectRBTreeSet;

import java.util.HashSet;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.regex.Pattern;

public class MultiControllerDiscovery<T extends AnimatableEntity<?>, TModel> implements ControllerDiscovery<T, TModel> {
    private final Predicate<String> controllerNamePattern;
    private final ResourceAdapter<TModel> resourceAdapter;
    private final BiFunction<String, T, IAnimationController<T>> controllerFunc;

    public MultiControllerDiscovery(String category, String pattern, ResourceAdapter<TModel> resourceAdapter,
        BiFunction<String, T, IAnimationController<T>> controllerFunc) {
        this.controllerNamePattern =
            Pattern.compile(Pattern.quote(category + ".") + pattern + "(_.+)?").asMatchPredicate();
        this.resourceAdapter = resourceAdapter;
        this.controllerFunc = controllerFunc;
    }

    @Override
    public ControllerFactory<T> process(TModel model, AnimationStore.View animations) {
        var names = new ObjectRBTreeSet<String>();
        var boundEvents = new HashSet<String>();
        Object2ReferenceMaps.fastForEach(resourceAdapter.getControllers(model), entry -> {
            if (controllerNamePattern.test(entry.getKey())) {
                names.add(entry.getKey());
                boundEvents.add(MolangEventCatalog.controllerEventName(entry.getKey()));
            }
        });
        Object2ReferenceMaps.fastForEach(animations.eventHandlers(), entry -> {
            // Case folding and separator aliases can hide the original Bedrock name.
            if (boundEvents.contains(entry.getKey()))
                return;
            var controllerName = MolangEventCatalog.controllerName(entry.getKey());
            if (controllerNamePattern.test(controllerName)) {
                names.add(controllerName);
            }
        });
        return (animatable, consumer) -> {
            for (String name : names) {
                consumer.accept(controllerFunc.apply(name, animatable));
            }
        };
    }
}
