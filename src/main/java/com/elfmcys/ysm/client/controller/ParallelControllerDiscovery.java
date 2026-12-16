package com.elfmcys.ysm.client.controller;

import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.expression.inventory.MolangEventCatalog;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.geckolib3.core.controller.IAnimationController;
import it.unimi.dsi.fastutil.objects.Object2ReferenceMaps;
import it.unimi.dsi.fastutil.objects.Object2ReferenceRBTreeMap;
import org.apache.commons.lang3.function.TriFunction;

import java.util.HashSet;
import java.util.function.Predicate;
import java.util.regex.Pattern;

public class ParallelControllerDiscovery<T extends AnimatableEntity<?>, TModel>
    implements ControllerDiscovery<T, TModel> {
    private final String category;
    private final String name;
    private final Predicate<String> controllerNamePattern;
    private final Predicate<String> animationNamePattern;
    private final ResourceAdapter<TModel> resourceAdapter;
    private final TriFunction<String, T, String, IAnimationController<T>> controllerFunc;

    public ParallelControllerDiscovery(String category, String name, boolean multi,
        ResourceAdapter<TModel> resourceAdapter,
        TriFunction<String, T, String, IAnimationController<T>> controllerFunc) {
        this.category = category;
        this.name = name;
        this.controllerNamePattern =
            Pattern.compile(Pattern.quote(category + "." + name + "_") + (multi ? ".+" : "[0-7]")).asMatchPredicate();
        this.animationNamePattern = Pattern.compile(String.format("^%s[0-7]$", name)).asMatchPredicate();
        this.resourceAdapter = resourceAdapter;
        this.controllerFunc = controllerFunc;
    }

    @Override
    public ControllerFactory<T> process(TModel model, AnimationStore.View animations) {
        var names = new Object2ReferenceRBTreeMap<String, String>();
        var boundEvents = new HashSet<String>();
        Object2ReferenceMaps.fastForEach(resourceAdapter.getControllers(model), entry -> {
            if (controllerNamePattern.test(entry.getKey())) {
                names.put(entry.getKey(), null);
                boundEvents.add(MolangEventCatalog.controllerEventName(entry.getKey()));
            }
        });
        Object2ReferenceMaps.fastForEach(animations.eventHandlers(), entry -> {
            var controllerName = MolangEventCatalog.controllerName(entry.getKey());
            if (boundEvents.contains(entry.getKey()) && !names.containsKey(controllerName))
                return;
            if (controllerNamePattern.test(controllerName)) {
                try {
                    var animationSuffix = controllerName.substring(category.length() + name.length() + 2);
                    var index = Integer.parseInt(animationSuffix);
                    if (index >= 0 && index <= 7) {
                        var animationName = name + animationSuffix;
                        if (animations.containsKey(animationName)) {
                            names.put(controllerName, animationName);
                            return;
                        }
                    }
                } catch (NumberFormatException ignored) {
                }
                names.put(controllerName, null);
            }
        });
        for (var animationName : animations.keySet()) {
            if (animationNamePattern.test(animationName)) {
                var animation = animations.get(animationName);
                if (animation != null && !animation.isEmpty()) {
                    var controllerName =
                        String.format("%s.%s_%s", category, name, animationName.substring(name.length()));
                    names.put(controllerName, animationName);
                }
            }
        }
        return ((animatable, consumer) -> {
            Object2ReferenceMaps.fastForEach(names, entry -> {
                consumer.accept(controllerFunc.apply(entry.getKey(), animatable, entry.getValue()));
            });
        });
    }
}
