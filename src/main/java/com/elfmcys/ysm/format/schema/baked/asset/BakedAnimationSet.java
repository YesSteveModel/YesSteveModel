package com.elfmcys.ysm.format.schema.baked.asset;

import com.elfmcys.ysm.expression.aot.RenderTargetExpressionModule;
import com.elfmcys.ysm.expression.inventory.ProgramSourcePath;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.schema.file.ReadPhaseSet;
import com.elfmcys.ysm.geckolib3.core.builder.Animation;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.model.resource.client.render.AnimationProtoMapper;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Immutable local animation names and self-contained payloads, independent of their eventual receiver. */
public record BakedAnimationSet(Map<String, List<String>> files, Source source) {
    public BakedAnimationSet {
        var immutable = new LinkedHashMap<String, List<String>>();
        files.forEach((file, names) -> immutable.put(file, List.copyOf(names)));
        files = Collections.unmodifiableMap(immutable);
        Objects.requireNonNull(source);
    }

    public static BakedAnimationSet empty() {
        return new BakedAnimationSet(Map.of(), (file, name) -> null);
    }

    public static BakedAnimationSet resident(ModelDataProto definition) throws IOException {
        var names = new LinkedHashMap<String, List<String>>();
        var payloads = new LinkedHashMap<Key, AnimationProto>();
        for (var file : definition.animationFiles().entrySet()) {
            var ordered = new java.util.LinkedHashSet<String>();
            for (var animation : file.getValue().animations()) {
                if (animation.name().isBlank())
                    throw AssetLoadException.content("Empty animation name in " + file.getKey());
                ordered.add(animation.name());
                payloads.put(new Key(file.getKey(), animation.name()), animation);
            }
            if (!ordered.isEmpty())
                names.put(file.getKey(), List.copyOf(ordered));
        }
        return new BakedAnimationSet(names, (file, name) -> payloads.get(new Key(file, name)));
    }

    public AnimationStore.Index bind(Iterable<String> selectedFiles, RenderTargetExpressionModule module) {
        return bind(selectedFiles, "", module, false);
    }

    public AnimationStore.Index bindBorrowed(String namespace, RenderTargetExpressionModule module) {
        return bind(files.keySet(), namespace, module, true);
    }

    private AnimationStore.Index bind(Iterable<String> selectedFiles, String namespace,
        RenderTargetExpressionModule module, boolean borrowed) {
        var index = new LinkedHashMap<String, String>();
        for (var file : selectedFiles) {
            var names = files.get(file);
            if (names != null)
                names.forEach(name -> index.put(name, file));
        }
        if (index.isEmpty())
            return AnimationStore.Index.eager(Map.of());
        var binder = AnimationProtoMapper.programBinder(module, borrowed);
        var indexed = module.interpreted();
        return AnimationStore.Index.lazy(index.keySet(), new AnimationStore.AnimationLoader() {
            @Override
            public Animation load(String name) throws IOException {
                return bind(source, name);
            }

            @Override
            public AnimationStore.AnimationLoader inReadPhase(ReadPhaseSet phases) throws IOException {
                var reader = phases.acquire(source, source::openReadPhase);
                return name -> bind(reader, name);
            }

            private Animation bind(Source reader, String name) throws IOException {
                var file = index.get(name);
                var animation = reader.load(file, name);
                return animation == null ? null : AnimationProtoMapper.animation(animation,
                    ProgramSourcePath.animationFile(namespace, file), binder, indexed);
            }
        });
    }

    record Key(String file, String name) {
    }

    @FunctionalInterface
    public interface Source {
        AnimationProto load(String file, String name) throws IOException;

        default ReadSource openReadPhase() throws IOException {
            return this::load;
        }
    }

    public interface ReadSource extends Source, AutoCloseable {
        @Override
        default void close() throws IOException {}
    }
}
