package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.client.renderer.effects.EffectResources;
import com.elfmcys.ysm.model.resource.client.ModelTextureLimit;
import com.elfmcys.ysm.natives.render.GeometryBakeOptions;
import com.elfmcys.ysm.model.storage.ShaderSourceStore;
import java.util.List;
import com.elfmcys.ysm.model.resource.client.work.ClientResourceScheduler;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.model.resource.client.BakeProfile;
import com.elfmcys.ysm.model.resource.client.ModelResourceFailures;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.client.model.locator.PlayerLocator;
import com.elfmcys.ysm.client.model.locator.VehicleLocator;
import com.elfmcys.ysm.model.resource.client.PlayerModelVariant;
import com.elfmcys.ysm.model.resource.client.ResourceFailure;
import com.elfmcys.ysm.expression.aot.RenderTargetExpressionModuleFactory;
import com.elfmcys.ysm.expression.host.ExpressionBinding;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.expression.inventory.RoamingFieldsClosure;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import com.elfmcys.ysm.model.resource.client.data.CommonAssetData;
import com.elfmcys.ysm.model.resource.client.SoundSource;
import com.elfmcys.ysm.model.resource.client.TargetSoundResources;
import com.elfmcys.ysm.model.resource.client.data.ModelRenderTargetBuildInput;
import com.elfmcys.ysm.model.resource.client.data.PlayerModelData;
import com.elfmcys.ysm.model.resource.client.data.ProjectileModelData;
import com.elfmcys.ysm.model.resource.client.data.RenderTargetData;
import com.elfmcys.ysm.model.resource.client.data.VehicleModelData;
import com.elfmcys.ysm.diagnostics.ResourceTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.schema.file.AssetFileConstant;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.format.schema.file.PBRImageSources;
import com.elfmcys.ysm.format.schema.model.ModelFileView;
import com.elfmcys.ysm.format.schema.model.views.RenderTargetView;
import com.elfmcys.ysm.geckolib3.file.AnimationControllerFile;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoModel;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.domain.ModelRepresentation;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.catalog.content.DefaultAnimationKey;
import com.elfmcys.ysm.format.schema.model.ModelManifestLookup;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.common.ImageProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.PBRTextureSetProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind;
import com.elfmcys.ysm.util.FifoHashMap;
import com.elfmcys.ysm.util.ResourceTransaction;
import com.elfmcys.ysm.util.ProtoUtil;
import us.hebi.quickbuf.ProtoSource;

import java.io.IOException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import net.minecraft.client.player.AbstractClientPlayer;
import org.jetbrains.annotations.Nullable;

/**
 * Builds the current Java model render target from a model container view.
 */
public final class ModelRenderTargetLoader implements AutoCloseable {
    private final DefaultBuildStage buildStage;
    private final ConsumerStage consumerStage;
    private final BakeProfile bakeProfile;
    private final RenderTargetExpressionModuleFactory expressionModules;
    private final boolean pbrTexturesSupported;
    private final @Nullable Executor renderOwner;

    public ModelRenderTargetLoader(BakedModelCache bakedModels, RenderTargetExpressionModuleFactory expressionModules,
        ClientResourceScheduler scheduler, DefaultAnimationRuntime defaultAnimations) {
        this(bakedModels, expressionModules, scheduler, defaultAnimations, false);
    }

    public ModelRenderTargetLoader(BakedModelCache bakedModels, RenderTargetExpressionModuleFactory expressionModules,
        ClientResourceScheduler scheduler, DefaultAnimationRuntime defaultAnimations, boolean pbrTexturesSupported) {
        this(null, bakedModels, expressionModules, scheduler, defaultAnimations, pbrTexturesSupported, null);
    }

    public ModelRenderTargetLoader(RegionalBakeStores regions, ClientResourceScheduler scheduler,
        DefaultAnimationRuntime defaultAnimations) {
        this(regions, scheduler, defaultAnimations, false, null);
    }

    /** Offline preparation has no render owner. A live client supplies its host queue before starting required work. */
    public ModelRenderTargetLoader(RegionalBakeStores regions, ClientResourceScheduler scheduler,
        DefaultAnimationRuntime defaultAnimations, boolean pbrTexturesSupported, @Nullable Executor renderOwner) {
        this(regions, regions.local().models(), regions.local().modules(), scheduler, defaultAnimations,
            pbrTexturesSupported, renderOwner);
    }

    private ModelRenderTargetLoader(RegionalBakeStores regions, BakedModelCache bakedModels,
        RenderTargetExpressionModuleFactory expressionModules, ClientResourceScheduler scheduler,
        DefaultAnimationRuntime defaultAnimations, boolean pbrTexturesSupported, @Nullable Executor renderOwner) {
        this.renderOwner = renderOwner;
        this.expressionModules = java.util.Objects.requireNonNull(expressionModules, "expressionModules");
        this.pbrTexturesSupported = pbrTexturesSupported;
        this.buildStage = new DefaultBuildStage(regions, bakedModels, expressionModules, scheduler, defaultAnimations);
        this.consumerStage = buildStage::build;
        this.bakeProfile = new BakeProfile(bakedModels.profileKey() + "/" + BakedAnimationCache.profileKey());
    }

    public BakeProfile bakeProfile() {
        return bakeProfile;
    }

    public ExpressionBinding expressionBinding() {
        return expressionModules.expressionBinding();
    }

    public ExpressionBinding expressionBinding(Class<?> subjectType) {
        return expressionBinding(false, subjectType);
    }

    public ExpressionBinding expressionBinding(boolean defaultModel) {
        return expressionModules.expressionBinding(defaultModel);
    }

    public ExpressionBinding expressionBinding(boolean defaultModel, Class<?> subjectType) {
        if (subjectType == AbstractClientPlayer.class)
            return buildStage.playerBinding(defaultModel);
        return subjectType == null ? expressionBinding(defaultModel)
            : expressionModules.expressionBinding(defaultModel, subjectType);
    }

    public ExpressionBinding linkInterpreterBinding(boolean defaultModel, Class<?> subjectType) {
        return expressionModules.forDefaultModel(defaultModel)
            .linkInterpreterBinding(expressionBinding(defaultModel, subjectType));
    }

    public TextureSelection selectTexture(ModelFileView view, RenderTargetKey key) {
        var manifest = view.getManifest();
        var target = ModelManifestLookup.target(manifest, key.targetId());
        var name = ModelManifestLookup.chooseTexture(manifest, target, key.selectedTexture());
        var declared = target.textures().get(name);
        var components = pbrTexturesSupported || !hasPbr(declared) ? declared
            : declared.toBuilder().clearNormal().clearSpecular().build();
        return new TextureSelection(name, declared, components);
    }

    /** The declared texture controls geometry. The selected components control every texture read. */
    public record TextureSelection(String name, PBRTextureSetProto declared, PBRTextureSetProto components) {
    }

    /** A completed candidate transfers directly to the receiver, including when its Flight has already retired. */
    public Runnable load(BooleanSupplier cancelled, ClientResourceScheduler.Dispatch dispatch, ModelContent content,
        RenderTargetKey key, boolean defaultModel, Object workOwner, Object detached, ModelResourceFailures failures,
        BiConsumer<LoadResult, Throwable> completion) {
        return load(cancelled, dispatch, content, key, null, defaultModel, workOwner, detached, failures,
            content.sourcePath(), completion);
    }

    /** A remote caller supplies the same selection it used to prepare this content's chunks. */
    public Runnable load(BooleanSupplier cancelled, ClientResourceScheduler.Dispatch dispatch, ModelContent content,
        RenderTargetKey key, @Nullable TextureSelection selection, boolean defaultModel, Object workOwner,
        Object detached, ModelResourceFailures failures, String modelPath, BiConsumer<LoadResult, Throwable> receiver) {
        var trace = ResourceTrace.current();
        BiConsumer<LoadResult, Throwable> completion = (result, error) -> {
            if (result instanceof LoadResult.Failed failed
                && !(failed.failure().cause() instanceof CancellationException))
                trace.error(TraceCategory.RESOURCE, "Failed to prepare " + modelPath + " (" + key.targetId()
                    + ", texture " + key.selectedTexture() + ")", failed.failure().cause());
            receiver.accept(result, error);
        };
        try {
            requireActive(cancelled);
            var inputs = content.retainPreparationInputs();
            try {
                var retained = inputs.content();
                var representation = retained.representation();
                var view = representation.view();
                var target = view.requireRenderTarget(key.targetId());
                var texture = selection == null ? selectTexture(view, key) : selection;
                var images = view.getFileView().textureSources(retained.chunks(), texture.components());
                var request = new LoadRequest(representation, view, target, texture.declared(), images, key.targetId(),
                    texture.name(), key.expressionBinding(), key.purpose(), defaultModel, failures, key.stateKey(),
                    retained, trace, modelPath);
                var build = new CandidateBuild(request, inputs, dispatch, cancelled, completion);
                var interest = buildStage.prepare(request, retained, workOwner, detached, dispatch, build::prepared);
                return () -> {
                    build.cancel();
                    interest.run();
                };
            } catch (Throwable rejected) {
                inputs.close();
                throw rejected;
            }
        } catch (Throwable rejected) {
            completeFailure(completion, rejected);
            return () -> {
            };
        }
    }

    /** Only the pending step can be withdrawn. A claimed step owns the inputs until it hands off or exits. */
    private final class CandidateBuild {
        private final LoadRequest request;
        private final ModelContent.PreparationInputs inputs;
        private final ClientResourceScheduler.Dispatch dispatch;
        private final BooleanSupplier inactive;
        private final BiConsumer<LoadResult, Throwable> completion;
        private final AtomicReference<Step> pending = new AtomicReference<>();
        private volatile boolean stopped;
        private PreparedTargetCache<PreparationKey, PreparedTarget>.Pin pin;
        private PBRImageSources sources;
        private ModelRenderTarget.Effects effects;

        CandidateBuild(LoadRequest request, ModelContent.PreparationInputs inputs,
            ClientResourceScheduler.Dispatch dispatch, BooleanSupplier cancelled,
            BiConsumer<LoadResult, Throwable> completion) {
            this.request = request;
            this.inputs = inputs;
            this.dispatch = dispatch;
            this.inactive = () -> stopped || cancelled.getAsBoolean();
            this.completion = completion;
        }

        void prepared(PreparedTargetCache<PreparationKey, PreparedTarget>.Pin pin, Throwable failure) {
            if (failure != null) {
                reject(failure);
                return;
            }
            this.pin = pin;
            handoff(dispatch, this::admit);
        }

        private void admit() throws IOException {
            var view = request.target();
            sources = view.admitEffectImages(inactive, request.content().chunks(), request.textureSources());
            var parameters = pin.value().main().effects();
            int edge = request.view().largestTexture().longestEdge();
            if (request.purpose().isGui()) {
                effects = ModelRenderTarget.Effects.EMPTY;
                build();
                return;
            }
            var images = EffectImages.bind(parameters.plan(), sources);
            if (renderOwner == null) {
                effects = new ModelRenderTarget.Effects(parameters, images, edge, null);
                build();
                return;
            }
            var storage = request.content().storageBinding();
            var container = request.representation().containerId();
            var source = storage == null ? null : new ShaderSourceStore.Source(storage.region(), container,
                request.representation().modelId().toString());
            var resources = new EffectResources(parameters.plan(), images, container, request.defaultModel(),
                view.kind() == RenderTargetKind.PLAYER, source, edge);
            effects = new ModelRenderTarget.Effects(parameters, images, edge, resources);
            // Do not retain decoded base/PBR pixels while waiting on the driver.
            handoff(renderOwner, () -> {
                if (!ModelTextureLimit.allows(edge))
                    throw new CancellationException("Texture limit changed during model preparation");
                handoff(resources::start, () -> handoff(dispatch, this::build));
            });
        }

        private void build() throws IOException {
            var candidate = consumerStage.build(inactive, request, pin, sources, effects);
            pin = null;
            effects = null;
            try {
                inputs.close();
                requireActive(inactive);
            } catch (Throwable failure) {
                try (candidate) {
                    throw failure;
                }
            }
            completion.accept(new LoadResult.Ready(candidate), null);
        }

        private void handoff(Executor executor, Action action) {
            var step = new Step(action);
            pending.set(step);
            try {
                requireActive(inactive);
                if (executor == dispatch)
                    step.queued = dispatch.enqueue(step);
                else
                    executor.execute(step);
            } catch (Throwable failure) {
                if (pending.compareAndSet(step, null)) {
                    // A failed dispatch or device registration says nothing about the converted asset.
                    reject(failure instanceof RuntimeException && !(failure instanceof CancellationException)
                        ? AssetLoadException.access("Failed to hand off model preparation", failure) : failure);
                }
            }
        }

        void cancel() {
            stopped = true;
            var step = pending.getAndSet(null);
            if (step != null) {
                var queued = step.queued;
                if (queued != null)
                    queued.withdraw();
                reject(new CancellationException("Target build withdrawn"));
            }
        }

        private void reject(Throwable failure) {
            try {
                closeResources(effects == null ? null : effects.resources(), pin, inputs);
            } catch (Throwable cleanup) {
                if (failure != cleanup)
                    failure.addSuppressed(cleanup);
            }
            completeFailure(completion, failure);
        }

        @FunctionalInterface
        private interface Action {
            void run() throws IOException;
        }

        private final class Step implements Runnable {
            private final Action action;
            private volatile ClientResourceScheduler.QueuedTask queued;

            Step(Action action) {
                this.action = action;
            }

            @Override
            public void run() {
                if (!pending.compareAndSet(this, null))
                    return;
                try (var ignored = StorageTrace.use(request.trace())) {
                    requireActive(inactive);
                    action.run();
                } catch (Throwable failure) {
                    reject(failure);
                }
            }
        }
    }

    private static void completeFailure(BiConsumer<LoadResult, Throwable> completion, Throwable cause) {
        if (cause instanceof Error) {
            completion.accept(null, cause);
            return;
        }
        if (cause instanceof RejectedExecutionException)
            cause = AssetLoadException.access("Model render target worker admission failed", cause);
        else if (!(cause instanceof AssetLoadException) && !(cause instanceof CancellationException))
            cause = AssetLoadException.content("Failed to prepare model render target", cause);
        completion.accept(failure(cause), null);
    }

    public static LoadResult.Failed failure(Throwable cause) {
        final ResourceFailure.Kind kind;
        if (cause instanceof CancellationException) {
            kind = ResourceFailure.Kind.TRANSIENT;
        } else if (cause instanceof AssetLoadException asset) {
            kind = asset.reason() == AssetLoadException.Reason.CONTENT ? ResourceFailure.Kind.DETERMINISTIC
                : ResourceFailure.Kind.TRANSIENT;
        } else {
            throw new IllegalArgumentException("Unclassified asset failure", cause);
        }
        return new LoadResult.Failed(new ResourceFailure(kind, cause));
    }

    private static void requireActive(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            throw new CancellationException("Model render target load was cancelled");
        }
    }

    static <T extends AutoCloseable> T publishCandidate(BooleanSupplier cancelled, ResourceTransaction resources,
        T candidate) {
        resources.commit();
        try {
            requireActive(cancelled);
            return candidate;
        } catch (RuntimeException | Error error) {
            try {
                candidate.close();
            } catch (Exception closeError) {
                error.addSuppressed(closeError);
            }
            throw error;
        }
    }

    @Override
    public void close() {
        buildStage.prepared.close();
    }

    private static void closeResources(AutoCloseable... resources) {
        Throwable failure = null;
        for (var resource : resources) {
            if (resource == null)
                continue;
            try {
                resource.close();
            } catch (Throwable cleanup) {
                if (failure == null)
                    failure = cleanup;
                else if (failure != cleanup)
                    failure.addSuppressed(cleanup);
            }
        }
        if (failure instanceof RuntimeException error)
            throw error;
        if (failure instanceof Error error)
            throw error;
        if (failure != null)
            throw new IllegalStateException("Failed to close render-target resources", failure);
    }

    public sealed interface LoadResult {
        enum Missing implements LoadResult {
            INSTANCE
        }

        record Ready(ModelCandidate candidate) implements LoadResult {
            public Ready {
                java.util.Objects.requireNonNull(candidate, "candidate");
            }
        }

        record Failed(ResourceFailure failure) implements LoadResult {
            public Failed {
                java.util.Objects.requireNonNull(failure, "failure");
            }
        }
    }

    record LoadRequest(ModelRepresentation representation, ModelFileView view, RenderTargetView target,
        PBRTextureSetProto textureProto, PBRImageSources textureSources, String targetId, String selectedTexture,
        ExpressionBinding expressionBinding, ModelResourcePurpose purpose, boolean defaultModel,
        ModelResourceFailures resourceFailures, RenderTargetKey.StateKey stateKey, ModelContent content,
        TraceContext trace, String modelPath) {
    }

    private record PreparationKey(Hash256 containerId, RenderTargetKey.StateKey stateKey, Object region) {
        @Override
        public String toString() {
            return containerId + "/" + stateKey.targetId() + "/" + stateKey.purpose() + "/" + stateKey.role();
        }
    }

    @FunctionalInterface
    private interface ConsumerStage {
        ModelCandidate build(BooleanSupplier cancelled, LoadRequest request,
            PreparedTargetCache<PreparationKey, PreparedTarget>.Pin pin, PBRImageSources sources,
            ModelRenderTarget.Effects effects) throws IOException;
    }

    private record PreparedSet(AnimationStore animationStore, DefaultAnimationRuntime.Source defaultSource,
        @Nullable PreparedPhysics physics, EffectParameterPlan effects) implements AutoCloseable {
        @Override
        public void close() {
            closeResources(physics, animationStore);
        }
    }

    private record PreparedTarget(ModelDataProto definition, List<GeometryBakeOptions.EffectBone> bones,
        PreparedSet main, PreparedSet arm, Map<String, DefaultAnimationRuntime.Source> defaultSources,
        TargetSoundResources sounds, Object identityToken) implements AutoCloseable {
        @Override
        public void close() {
            closeResources(arm, main, sounds);
        }
    }

    private static final class DefaultBuildStage {
        private final BakedModelCache bakedModels;
        private final RegionalBakeStores regions;

        private RenderTargetExpressionModuleFactory modules(ModelContent content) {
            return regions == null ? expressionModules : regions.forRegion(content.storageBinding().region()).modules();
        }

        private BakedModelCache models(ModelContent content) {
            return regions == null ? bakedModels : regions.forRegion(content.storageBinding().region()).models();
        }

        private final RenderTargetExpressionModuleFactory expressionModules;
        private final DefaultAnimationRuntime defaultAnimations;
        private final PreparedTargetCache<PreparationKey, PreparedTarget> prepared;
        private ExpressionBinding playerBinding;
        private ExpressionBinding defaultPlayerBinding;

        private DefaultBuildStage(RegionalBakeStores regions, BakedModelCache bakedModels,
            RenderTargetExpressionModuleFactory expressionModules, ClientResourceScheduler scheduler,
            DefaultAnimationRuntime defaultAnimations) {
            this.regions = regions;
            this.bakedModels = bakedModels;
            this.expressionModules = expressionModules;
            this.defaultAnimations = defaultAnimations;
            prepared = new PreparedTargetCache<>(scheduler);
        }

        private synchronized ExpressionBinding playerBinding(boolean defaultModel) {
            if (defaultModel) {
                if (defaultPlayerBinding == null)
                    defaultPlayerBinding = expressionModules.expressionBinding(true, AbstractClientPlayer.class);
                return defaultPlayerBinding;
            }
            if (playerBinding == null)
                playerBinding = expressionModules.expressionBinding(AbstractClientPlayer.class);
            return playerBinding;
        }

        private Runnable prepare(LoadRequest request, ModelContent content, Object workOwner, Object detached,
            ClientResourceScheduler.Dispatch dispatch,
            BiConsumer<PreparedTargetCache<PreparationKey, PreparedTarget>.Pin, Throwable> completion) {
            var key = new PreparationKey(request.representation().containerId(), request.stateKey(), models(content));
            return prepared.acquire(key, workOwner, detached, dispatch, () -> {
                var retained = content.retainPreparationInputs();
                return new PreparedTargetCache.Producer<PreparedTarget>() {
                    @Override
                    public PreparedTarget produce(BooleanSupplier cancelled) throws Exception {
                        try (var resources = new ResourceTransaction()) {
                            final RenderTargetView.AdmittedDefinition admitted;
                            final StringDataProto strings;
                            final TargetSoundResources sounds;
                            requireActive(cancelled);
                            try (var phase = retained.content().chunks().openReadPhase()) {
                                admitted = request.target().readDefinitionWithBindPose(cancelled, phase);
                                strings = request.view().getCommon().readStringDataIfPresent(cancelled, phase);
                                // GUI binds lazily, so it cannot rely on FULL's checked compilation or cache hit.
                                if (request.purpose().isGui())
                                    RoamingFieldsClosure.requireSelf(request.targetId(),
                                        request.target().roamingFields(), admitted.definition(), strings,
                                        request.view().getMetadata().getSettings());
                                sounds = resources
                                    .own(TargetSoundResources.prepare(cancelled, request.representation().identity(),
                                        request.view().getCommon().sounds(), phase, request.stateKey().role()));
                            }
                            var result = prepareNow(cancelled, request, admitted, strings, sounds);
                            resources.commit();
                            return result;
                        }
                    }

                    @Override
                    public void close() {
                        retained.close();
                    }
                };
            }, completion);
        }

        private ModelCandidate build(BooleanSupplier cancelled, LoadRequest request,
            PreparedTargetCache<PreparationKey, PreparedTarget>.Pin pin, PBRImageSources sources,
            ModelRenderTarget.Effects effects) throws IOException {
            return buildNow(models(request.content()), cancelled, request.representation(), request.view(),
                request.target(), request.textureProto(), sources, request.targetId(), request.selectedTexture(),
                pin.value(), pin, request.defaultModel(), effects, request.resourceFailures(), request.modelPath(),
                new ModelRenderTarget.StateIdentity(request.representation().identity(), request.stateKey(),
                    pin.value().identityToken()));
        }

        private PreparedTarget prepareNow(BooleanSupplier cancelled, LoadRequest request,
            RenderTargetView.AdmittedDefinition admitted, StringDataProto strings, TargetSoundResources sounds)
            throws IOException {
            var definition = admitted.definition();
            try (var resources = new ResourceTransaction()) {
                var main = resources.own(prepareSet(cancelled, request, admitted, strings, ExpressionSet.MAIN));
                var arm =
                    request.target().kind() == RenderTargetKind.PLAYER && request.purpose() == ModelResourcePurpose.FULL
                        ? resources.own(prepareSet(cancelled, request, admitted, strings, ExpressionSet.FP_ARM)) : null;
                if (arm == null && request.purpose() == ModelResourcePurpose.FULL)
                    RoamingFieldsClosure.requireDeclaration(request.targetId(),
                        RoamingFieldsClosure.armOnly(request.targetId(), definition));
                var sources = new LinkedHashMap<String, DefaultAnimationRuntime.Source>();
                if (request.defaultModel()) {
                    sources.put(DefaultAnimationKey.domain(request.target().descriptor(), "main"),
                        main.defaultSource());
                    if (arm != null)
                        sources.put(DefaultAnimationKey.domain(request.target().descriptor(), "fp_arm"),
                            arm.defaultSource());
                }
                return publishCandidate(cancelled, resources,
                    new PreparedTarget(
                        definition.hasEffects() ? definition.toBuilder().clearEffects().build() : definition,
                        admitted.effects().bones(), main, arm, Map.copyOf(sources), sounds, new Object()));
            }
        }

        private PreparedSet prepareSet(BooleanSupplier cancelled, LoadRequest request,
            RenderTargetView.AdmittedDefinition admitted, StringDataProto strings, ExpressionSet set)
            throws IOException {
            try (var resources = new ResourceTransaction()) {
                var local = set.select(admitted.definition());
                var domain = DefaultAnimationKey.domain(request.target().descriptor(), set.id());
                var defaults = request.defaultModel() ? null : defaultAnimations.borrowedSource(domain);
                if (!request.defaultModel() && defaults == null)
                    throw AssetLoadException.access("Default animation source is unavailable: " + domain);
                var settings = request.view().getMetadata().getSettings();
                var roaming = set == ExpressionSet.MAIN && request.purpose() == ModelResourcePurpose.FULL
                    ? new RenderTargetExpressionModuleFactory.MainRoaming(request.target().roamingFields(),
                        request.defaultModel() ? request.target().roamingFields()
                            : defaultAnimations.effectiveMain(
                                com.elfmcys.ysm.model.domain.PublishedModelId.model(request.content().modelId()),
                                request.target()))
                    : null;
                var factory = modules(request.content()).forDefaultModel(request.defaultModel());
                var store = resources.own(factory.createStore(cancelled, request.representation().containerId(),
                    request.targetId(), set, request.expressionBinding(), local, strings, settings,
                    ProtoUtil.serializeToArray(settings), request.purpose(),
                    request.view().getMetadata().expressionOptions(), roaming, defaults, request.modelPath()));
                DefaultAnimationRuntime.Source source;
                PreparedPhysics physics;
                EffectParameterPlan effects;
                try (var preparation = store.prepare()) {
                    var binder = preparation.programBinder();
                    effects = set == ExpressionSet.MAIN && request.purpose() == ModelResourcePurpose.FULL
                        ? EffectParameterPlan.bind(admitted.effects(), binder) : EffectParameterPlan.EMPTY;
                    if (set == ExpressionSet.MAIN && request.purpose() == ModelResourcePurpose.FULL
                        && admitted.physicsBindPose() != null) {
                        var chunk = request.view().getFileView().blobChunkInfo(request.target().descriptor().blobId());
                        physics = new PreparedPhysics(local.physics().get("main"), admitted.physicsBindPose(), binder,
                            HexFormat.of().formatHex(chunk.hash()));
                    } else {
                        physics = null;
                    }
                    var fallback = defaults == null ? null
                        : preparation.borrowedAnimations(defaults.source().animations(), defaults.namespace());
                    var animations =
                        request.defaultModel()
                            ? BakedAnimationCache.bindResident(local.animationFiles().object2ObjectEntrySet(), binder,
                                (animation, bound) -> defaultAnimations.requireCurrent(request.target().descriptor(),
                                    set.id(), animation),
                                domain)
                            : preparation.animations(local.animationFiles().keySet());
                    var controllers = controllerFiles(local, binder);
                    var localEvents = new java.util.HashSet<String>();
                    if (strings != null)
                        strings.userFunctions().forEach(function -> localEvents.add(function.name()));
                    preparation.initialize(animations, fallback, controllers, strings, localEvents);
                    source = request.defaultModel()
                        ? new DefaultAnimationRuntime.Source(request.representation().containerId(), request.targetId(),
                            set, local, strings, preparation.animationInputs())
                        : null;
                }
                var result = new PreparedSet(store, source, physics, effects);
                resources.commit();
                return result;
            }
        }

        private ModelCandidate buildNow(BakedModelCache bakedModels, BooleanSupplier cancelled,
            ModelRepresentation representation, ModelFileView view, RenderTargetView target,
            PBRTextureSetProto textureProto, PBRImageSources textureSources, String targetId, String selectedTexture,
            PreparedTarget prepared, AutoCloseable preparedOwner, boolean defaultModel,
            ModelRenderTarget.Effects effects, ModelResourceFailures resourceFailures, String modelPath,
            ModelRenderTarget.StateIdentity stateIdentity) throws IOException {
            try (var resources = new ResourceTransaction()) {
                try (var mainUse = prepared.main().animationStore().prepare();
                    var armUse = prepared.arm() == null ? null : prepared.arm().animationStore().prepare()) {
                    var definition = prepared.definition();
                    var soundResources = resources.own(prepared.sounds().acquire());
                    var textureResource = targetId + "/" + selectedTexture + "/";
                    var textures = resources.own(new PreparedTextureSet(textureSources, textureResource,
                        resourceFailures, modelPath, view.largestTexture().longestEdge()));
                    var textureHash = textureHash(view, textureProto.uv());
                    var options =
                        GeometryBakeOptions.forModel(view.getMetadata(), target.descriptor(), textureProto, modelPath);
                    var mainOptions = options.withEffects(textureProto.hasEmissive(), prepared.bones());
                    var store = prepared.main().animationStore();
                    final RenderTargetData targetData;
                    ModelRenderTarget.Physics physics = null;
                    switch (target.kind()) {
                        case PLAYER -> {
                            var main = resources.own(bakeModel(bakedModels, modelPath, representation,
                                targetId + "/" + selectedTexture + "/main", textureHash, geoModel(definition, "main"),
                                textures, target, mainOptions, defaultModel));
                            if (prepared.main().physics() != null)
                                physics = prepared.main().physics().borrow(main);
                            var arm = prepared.arm() == null ? null
                                : resources.own(bakeModel(bakedModels, modelPath, representation,
                                    targetId + "/" + selectedTexture + "/arm", textureHash, geoModel(definition, "arm"),
                                    textures, target, options, defaultModel));
                            var animations = store.view(name -> resourceFailures.animation(targetId + "/main/" + name));
                            var firstPersonAnimations =
                                prepared.arm() == null ? AnimationStore.emptyView() : prepared.arm().animationStore()
                                    .view(name -> resourceFailures.animation(targetId + "/fp_arm/" + name));
                            var variants = new FifoHashMap<>(new String[] {selectedTexture},
                                new PlayerModelVariant[] {new PlayerModelVariant(main, arm)});
                            targetData = new PlayerModelData(variants, animations, firstPersonAnimations);
                        }
                        case PROJECTILE, VEHICLE -> {
                            var baked = resources.own(bakeModel(bakedModels, modelPath, representation,
                                targetId + "/" + selectedTexture, textureHash, geoModel(definition, "main"), textures,
                                target, mainOptions, defaultModel));
                            var animations = store.view(name -> resourceFailures.animation(targetId + "/main/" + name));
                            targetData =
                                target.kind() == com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind.PROJECTILE
                                    ? new ProjectileModelData(baked, animations)
                                    : new VehicleModelData(baked, animations);
                        }
                        default -> throw AssetLoadException.content("Unsupported render target kind: " + target.kind());
                    }

                    var common = commonAssets(view, soundResources);
                    var armCommon = prepared.arm() == null ? null : commonAssets(view, soundResources);
                    var data = new ModelRenderTargetBuildInput(targetId, targetData, common, store, view.getMetadata(),
                        armCommon, prepared.arm() == null ? null : prepared.arm().animationStore(), preparedOwner,
                        prepared.defaultSources(), stateIdentity, physics, effects);
                    textures.prepare(cancelled);
                    final ModelRenderTarget targetResult;
                    try {
                        targetResult = resources.own(ModelRenderTargetAssembler.build(representation.modelId(), data));
                    } catch (java.io.UncheckedIOException error) {
                        throw AssetLoadException.access("Failed to close animation read phase: " + targetId,
                            error.getCause());
                    } catch (IllegalArgumentException error) {
                        throw AssetLoadException.content("Invalid assembled model render target: " + targetId, error);
                    }
                    var candidate = new ModelCandidate(targetResult, textures);
                    resources.commit();
                    return candidate;
                }
            }
        }

        private static CommonAssetData commonAssets(ModelFileView view, TargetSoundResources soundResources)
            throws IOException {
            var sounds = new LinkedHashMap<String, SoundSource>();
            for (var entry : view.getCommon().sounds().entrySet()) {
                sounds.put(entry.getKey(), soundResources.bind(entry.getValue()));
            }
            return new CommonAssetData(sounds, soundResources);
        }

        private static Map<String, AnimationControllerFile> controllerFiles(ModelDataProto source,
            AnimationProtoMapper.ProgramBinder programBinder) throws IOException {
            var result = new LinkedHashMap<String, AnimationControllerFile>();
            if (!source.animationControllers().isEmpty()) {
                for (var entry : source.animationControllers().object2ObjectEntrySet()) {
                    try {
                        result.put(entry.getKey(),
                            AnimationProtoMapper.controllerFile(entry.getValue(), entry.getKey(), programBinder));
                    } catch (RuntimeException error) {
                        throw AssetLoadException.content("Invalid animation controller: " + entry.getKey(), error);
                    }
                }
            }
            return result;
        }

        private GeoModel bakeModel(BakedModelCache bakedModels, String modelPath, ModelRepresentation representation,
            String resourceName, byte[] textureHash, GeoModelProto geo,
            BakedModelCache.TexturePixelsSupplier texturePixels, RenderTargetView target, GeometryBakeOptions options,
            boolean defaultModel) throws IOException {
            var locators = target.kind() == RenderTargetKind.VEHICLE ? VehicleLocator.get() : PlayerLocator.get();
            if (defaultModel) {
                return BakedModelCache.bakeResident(representation.containerId(), resourceName, textureHash, geo,
                    texturePixels, options, locators);
            }
            return bakedModels.loadOrBake(modelPath, representation.containerId(), resourceName, textureHash, geo,
                texturePixels, options, locators);
        }

    }

    static GeoModelProto geoModel(ModelDataProto source, String name) throws IOException {
        for (var entry : source.geoModels().object2ObjectEntrySet()) {
            if (entry.getKey().equals(name)) {
                try {
                    return GeoModelProto.parseFrom(ProtoSource.newInstance(entry.getValue()));
                } catch (IOException error) {
                    throw AssetLoadException.content("Invalid geo model named " + name, error);
                }
            }
        }
        throw AssetLoadException.content("Model data contains no geo model named " + name);
    }

    private static byte[] textureHash(ModelFileView view, ImageProto image) throws IOException {
        var chunk =
            view.getFileView().getAssetView().getChunkInfo(AssetFileConstant.BLOB_CHUNK_PREFIX + image.blobId());
        if (chunk == null || chunk.hash() == null || chunk.hash().length != Hash256.SIZE) {
            throw AssetLoadException.content("Texture chunk contains no content hash");
        }
        return chunk.hash();
    }

    private static boolean hasPbr(PBRTextureSetProto texture) {
        return texture.hasNormal() || texture.hasSpecular();
    }

    public static final class ModelCandidate implements AutoCloseable {
        private final ModelRenderTarget target;
        private final PreparedTextureSet textures;
        private final AtomicBoolean closed = new AtomicBoolean();
        private boolean published;

        ModelCandidate(ModelRenderTarget target, PreparedTextureSet textures) {
            this.target = java.util.Objects.requireNonNull(target, "target");
            this.textures = textures;
        }

        static ModelCandidate testing(ModelRenderTarget target) {
            return new ModelCandidate(target, null);
        }

        @Nullable
        boolean publishesTextures() {
            return textures != null;
        }

        EffectResources resources() {
            return textures == null ? null : target.effectResources().resources();
        }

        public ModelRenderTarget publish() throws Exception {
            return publish(HostTexturePublisher.production());
        }

        ModelRenderTarget publish(HostTexturePublisher publisher) throws Exception {
            if (closed.get() || published) {
                throw new IllegalStateException("Model candidate is no longer publishable");
            }
            if (textures == null) {
                published = true;
                return target;
            }
            var binding = publisher.publish(textures);
            try {
                target.adoptTexture(binding.base(), binding, binding::capture);
            } catch (Throwable error) {
                binding.close();
                throw error;
            }
            published = true;
            return target;
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            closeResources(textures, target);
        }

        void reject(java.util.function.Consumer<ModelRenderTarget> rejectedTargetCloser) {
            if (textures == null) {
                if (closed.compareAndSet(false, true)) {
                    rejectedTargetCloser.accept(target);
                }
            } else {
                close();
            }
        }
    }
}
