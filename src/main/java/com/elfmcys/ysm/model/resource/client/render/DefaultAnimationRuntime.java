package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.expression.inventory.BorrowedFunctionNames;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.expression.inventory.RoamingFieldsClosure;
import com.elfmcys.ysm.format.schema.baked.asset.BakedAnimationSet;
import com.elfmcys.ysm.format.schema.model.views.RenderTargetView;
import com.elfmcys.ysm.model.catalog.builtin.BuiltinModelIndex;
import com.elfmcys.ysm.model.catalog.content.DefaultAnimationKey;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetProto;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** Published only after a default target has fully bound its animations. */
public final class DefaultAnimationRuntime {
    private static final String PLAYER_MAIN = "player/main";
    private static final Snapshot EMPTY = new Snapshot(Map.of(), List.of());
    private volatile Snapshot published = EMPTY;
    private final CurrentAnimationValidator validator;

    public DefaultAnimationRuntime(BuiltinModelIndex contract) {
        this.validator = contract::requireCurrent;
    }

    DefaultAnimationRuntime() {
        validator = (target, animationSet, animation) -> {
        };
    }

    public synchronized void publishSources(Map<String, Source> additions, List<String> defaultSelfPlayerMain) {
        var next = new LinkedHashMap<>(published.sources());
        additions.forEach((domain, source) -> {
            var previous = next.get(domain);
            if (previous == null) {
                next.put(domain, source.borrowed());
            } else if (!previous.source().sameInput(source)) {
                throw new IllegalStateException("Conflicting default source domain: " + domain);
            }
        });
        published = new Snapshot(Map.copyOf(next), List.copyOf(defaultSelfPlayerMain));
    }

    public Source source(String domain) {
        var source = borrowedSource(domain);
        return source == null ? null : source.source();
    }

    BorrowedSource borrowedSource(String domain) {
        return published.sources().get(domain);
    }

    public List<String> borrowedRoamingFields(String domain) {
        var source = borrowedSource(domain);
        return source == null ? List.of() : source.roamingFields();
    }

    public List<String> defaultBorrowedPlayerMain() {
        return borrowedRoamingFields(PLAYER_MAIN);
    }

    public List<String> defaultSelfPlayerMain() {
        return published.selfPlayerMain();
    }

    public List<String> effectiveMain(PublishedModelId model, RenderTargetView target) {
        if (model.isIntrinsicDefault())
            return target.kind() == RenderTargetKind.PLAYER ? defaultSelfPlayerMain() : target.roamingFields();
        var borrowed = borrowedRoamingFields(DefaultAnimationKey.domain(target.descriptor(), ExpressionSet.MAIN.id()));
        if (borrowed.isEmpty())
            return target.roamingFields();
        var fields = new TreeSet<>(target.roamingFields());
        fields.addAll(borrowed);
        return List.copyOf(fields);
    }

    public void requireCurrent(RenderTargetProto target, String animationSet, AnimationProto animation)
        throws IOException {
        validator.requireCurrent(target, animationSet, animation);
    }

    public synchronized void clear() {
        published = EMPTY;
    }

    public record Source(Hash256 containerId, String targetId, ExpressionSet set, ModelDataProto definition,
        StringDataProto strings, BakedAnimationSet animations) {
        public Source(Hash256 containerId, String targetId, ExpressionSet set, ModelDataProto definition,
            StringDataProto strings) throws IOException {
            this(containerId, targetId, set, definition, strings, BakedAnimationSet.resident(definition));
        }

        private boolean sameInput(Source other) {
            return containerId.equals(other.containerId) && targetId.equals(other.targetId) && set == other.set;
        }

        public BorrowedSource borrowed() {
            var prefix = BorrowedFunctionNames.namespace(containerId, targetId, set);
            var model = ModelDataProto.newBuilder();
            definition.animationFiles().forEach(model::putAnimationFiles);
            var animationDefinition = model.build();
            StringDataProto functions = null;
            if (strings != null) {
                var builder = StringDataProto.newBuilder();
                var names = new HashSet<String>();
                for (var function : strings.userFunctions()) {
                    var separator = function.name().indexOf('@');
                    if (separator == 0)
                        continue;
                    var name = separator < 0 ? function.name() : function.name().substring(0, separator);
                    if (names.add(name))
                        builder.addUserFunctions(function.toBuilder()
                            .setName(BorrowedFunctionNames.project(prefix, function.name())).build());
                }
                functions = builder.build();
            }
            try {
                var fields = RoamingFieldsClosure.fields(targetId, set, animationDefinition, functions, null);
                return new BorrowedSource(this, prefix, animationDefinition, functions, fields);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
    }

    public record BorrowedSource(Source source, String namespace, ModelDataProto animationDefinition,
        StringDataProto functions, List<String> roamingFields) {
        public Map<String, String> functionNames() {
            return BorrowedFunctionNames.index(namespace, functions);
        }
    }

    private record Snapshot(Map<String, BorrowedSource> sources, List<String> selfPlayerMain) {
    }

    @FunctionalInterface
    private interface CurrentAnimationValidator {
        void requireCurrent(RenderTargetProto target, String animationSet, AnimationProto animation) throws IOException;
    }
}
