package com.elfmcys.ysm.expression.aot;

import com.elfmcys.ysm.compatibility.AbiVersion;
import com.elfmcys.ysm.diagnostics.MolangTrace;
import com.elfmcys.ysm.diagnostics.ResourceTrace;
import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;

import com.elfmcys.ysm.model.resource.client.BakeProfile;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.render.AnimationInputStore;
import com.elfmcys.ysm.model.resource.client.render.DefaultAnimationRuntime;
import com.elfmcys.ysm.expression.host.ExpressionHost;
import com.elfmcys.ysm.expression.host.ExpressionIdentityHash;
import com.elfmcys.ysm.network.protocol.ProtocolLimits;
import com.elfmcys.ysm.expression.host.MolangContext;
import com.elfmcys.ysm.expression.host.HostLinkage;
import com.elfmcys.ysm.expression.host.ExpressionBinding;
import com.elfmcys.ysm.expression.inventory.ModelProgramInventory;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.expression.inventory.MolangEventCatalog;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.SettingsProto;
import dev.semaweave.CompiledModuleResource;
import dev.semaweave.EntryResult;
import dev.semaweave.ProgramKey;
import dev.semaweave.ProgramShape;
import dev.semaweave.TopLevelEntrySignature;
import dev.semaweave.backend.janino.JaninoJavaCompilerBackend;
import dev.semaweave.compilation.BackendException;
import dev.semaweave.compilation.CompilationUnit;
import dev.semaweave.compilation.CompilerOptions;
import dev.semaweave.compilation.DefaultExpressionAotCompiler;
import dev.semaweave.compilation.DiagnosticLocation;
import dev.semaweave.compilation.ModuleLimitException;
import dev.semaweave.compilation.ModuleLoaders;
import dev.semaweave.compilation.ModuleLoader;
import dev.semaweave.compilation.ModuleLinkageException;
import dev.semaweave.compilation.ModuleLoadFailureKind;
import dev.semaweave.compilation.ProgramSource;
import dev.semaweave.compilation.SemanticCompilationException;
import dev.semaweave.program.EncodedProgram;
import dev.semaweave.program.PortableProgramCodecs;
import dev.semaweave.program.PortablePrograms;
import dev.semaweave.program.ProgramNode;
import dev.semaweave.program.ProgramStructuralException;
import dev.semaweave.program.ReadOnlyBytes;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Complete off-thread compile/cache/verify/load/bind pipeline for one target candidate. */
public final class RenderTargetExpressionModuleFactory {
    private static final int MAX_FAILURES = 64;

    private final ExpressionArtifactStore artifacts;
    private final AnimationInputStore animationInputs;
    private final ExpressionHost host;
    private final MolangEventCatalog eventCatalog;
    private final HostLinkage productionLinkage;
    private final ExpressionEngineMetrics metrics;
    private final JaninoJavaCompilerBackend backend = new JaninoJavaCompilerBackend();
    private final DefaultExpressionAotCompiler<MolangContext> compiler;
    private final ModuleLoader<MolangContext> loader;
    private final RenderTargetExpressionModuleFactory builtinOnly;
    private final LinkedHashMap<FailureKey, AssetLoadException> deterministicFailures =
        new LinkedHashMap<>(16, 0.75f, true);

    public RenderTargetExpressionModuleFactory(ExpressionArtifactStore artifacts, AnimationInputStore animationInputs,
        ExpressionHost host, ExpressionEngineMetrics metrics) {
        this(artifacts, animationInputs, host, MolangEventCatalog.production(), HostLinkage.production(host), metrics);
    }

    public RenderTargetExpressionModuleFactory(ExpressionArtifactStore artifacts, AnimationInputStore animationInputs,
        ExpressionHost host, MolangEventCatalog eventCatalog, HostLinkage productionLinkage,
        ExpressionEngineMetrics metrics) {
        this(artifacts, animationInputs, host, eventCatalog, productionLinkage, metrics,
            ModuleLoaders.standard(metrics));
    }

    RenderTargetExpressionModuleFactory(ExpressionArtifactStore artifacts, AnimationInputStore animationInputs,
        ExpressionHost host, MolangEventCatalog eventCatalog, HostLinkage productionLinkage,
        ExpressionEngineMetrics metrics, ModuleLoader<MolangContext> loader) {
        this.artifacts = Objects.requireNonNull(artifacts, "artifacts");
        this.animationInputs = Objects.requireNonNull(animationInputs, "animationInputs");
        this.host = Objects.requireNonNull(host, "host");
        this.eventCatalog = Objects.requireNonNull(eventCatalog, "eventCatalog");
        this.productionLinkage = Objects.requireNonNull(productionLinkage, "productionLinkage");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        compiler = new DefaultExpressionAotCompiler<>(backend, metrics);
        this.loader = Objects.requireNonNull(loader);
        productionLinkage.requireCompatible(host);
        builtinOnly = host.builtinOnly() == host ? this : new RenderTargetExpressionModuleFactory(artifacts,
            animationInputs, host.builtinOnly(), eventCatalog, HostLinkage.production(host.builtinOnly()), metrics);
    }

    public RenderTargetExpressionModuleFactory forDefaultModel(boolean defaultModel) {
        return defaultModel ? builtinOnly : this;
    }

    public ExpressionBinding expressionBinding(boolean defaultModel) {
        return forDefaultModel(defaultModel).expressionBinding();
    }

    public ExpressionBinding expressionBinding(boolean defaultModel, Class<?> subjectType) {
        return forDefaultModel(defaultModel).expressionBinding(subjectType);
    }

    public ExpressionBinding expressionBinding() {
        return host.expressionBinding();
    }

    public ExpressionBinding expressionBinding(Class<?> subjectType) {
        return host.expressionBinding(subjectType);
    }

    public ExpressionBinding linkInterpreterBinding(ExpressionBinding binding) {
        return host.linkInterpreterBinding(binding);
    }

    public RenderTargetExpressionModule create(BooleanSupplier cancelled, ModelFileIdentity model, String targetId,
        String selectedTexture, BakeProfile bakeProfile, boolean defaultModel, ModelDataProto definition,
        StringDataProto strings, SettingsProto settings, byte[] configBytes) throws IOException {
        return create(cancelled, model, targetId, selectedTexture, bakeProfile, expressionBinding(defaultModel),
            defaultModel, definition, strings, settings, configBytes);
    }

    public RenderTargetExpressionModule create(BooleanSupplier cancelled, ModelFileIdentity model, String targetId,
        String selectedTexture, BakeProfile bakeProfile, ExpressionBinding expressionBinding, boolean defaultModel,
        ModelDataProto definition, StringDataProto strings, SettingsProto settings, byte[] configBytes)
        throws IOException {
        return forDefaultModel(defaultModel).createSet(cancelled, model.containerId(), targetId, ExpressionSet.MAIN,
            expressionBinding, ExpressionSet.MAIN.select(definition), strings, settings, configBytes);
    }

    public com.elfmcys.ysm.model.resource.client.AnimationStore createStore(BooleanSupplier cancelled,
        Hash256 containerId, String targetId, ExpressionSet set, ExpressionBinding expressionBinding,
        ModelDataProto definition, StringDataProto strings, SettingsProto settings, byte[] configBytes)
        throws IOException {
        return createStore(cancelled, containerId, targetId, set, expressionBinding, definition, strings, settings,
            configBytes, ModelResourcePurpose.FULL, CompilerOptions.DEFAULT);
    }

    public com.elfmcys.ysm.model.resource.client.AnimationStore createStore(BooleanSupplier cancelled,
        Hash256 containerId, String targetId, ExpressionSet set, ExpressionBinding expressionBinding,
        ModelDataProto definition, StringDataProto strings, SettingsProto settings, byte[] configBytes,
        ModelResourcePurpose purpose, CompilerOptions options) throws IOException {
        return createStore(cancelled, containerId, targetId, set, expressionBinding, definition, strings, settings,
            configBytes, purpose, options, null, null);
    }

    public record MainRoaming(List<String> declared, List<String> effective) {
        public MainRoaming {
            declared = List.copyOf(declared);
            effective = List.copyOf(effective);
        }
    }

    public com.elfmcys.ysm.model.resource.client.AnimationStore createStore(BooleanSupplier cancelled,
        Hash256 containerId, String targetId, ExpressionSet set, ExpressionBinding expressionBinding,
        ModelDataProto definition, StringDataProto strings, SettingsProto settings, byte[] configBytes,
        ModelResourcePurpose purpose, CompilerOptions options, MainRoaming roaming,
        DefaultAnimationRuntime.BorrowedSource defaults) throws IOException {
        var module = createSet(cancelled, containerId, targetId, set, expressionBinding, definition, strings, settings,
            configBytes, purpose, options, roaming, defaults);
        try {
            return new com.elfmcys.ysm.model.resource.client.AnimationStore(module, purpose);
        } catch (Throwable failure) {
            try {
                module.close();
            } catch (Throwable cleanup) {
                if (cleanup != failure)
                    failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    public RenderTargetExpressionModule createSet(BooleanSupplier cancelled, Hash256 containerId, String targetId,
        ExpressionSet set, ExpressionBinding expressionBinding, ModelDataProto definition, StringDataProto strings,
        SettingsProto settings, byte[] configBytes) throws IOException {
        return createSet(cancelled, containerId, targetId, set, expressionBinding, definition, strings, settings,
            configBytes, ModelResourcePurpose.FULL, CompilerOptions.DEFAULT);
    }

    public RenderTargetExpressionModule createSet(BooleanSupplier cancelled, Hash256 containerId, String targetId,
        ExpressionSet set, ExpressionBinding expressionBinding, ModelDataProto definition, StringDataProto strings,
        SettingsProto settings, byte[] configBytes, ModelResourcePurpose purpose, CompilerOptions options)
        throws IOException {
        return createSet(cancelled, containerId, targetId, set, expressionBinding, definition, strings, settings,
            configBytes, purpose, options, null, null);
    }

    RenderTargetExpressionModule createSet(BooleanSupplier cancelled, Hash256 containerId, String targetId,
        ExpressionSet set, ExpressionBinding expressionBinding, ModelDataProto definition, StringDataProto strings,
        SettingsProto settings, byte[] configBytes, ModelResourcePurpose purpose, CompilerOptions options,
        MainRoaming roaming, DefaultAnimationRuntime.BorrowedSource defaults) throws IOException {
        Objects.requireNonNull(cancelled, "cancelled");
        Objects.requireNonNull(containerId, "containerId");
        Objects.requireNonNull(set, "set");
        Objects.requireNonNull(expressionBinding, "expressionBinding");
        Objects.requireNonNull(definition, "definition");
        Objects.requireNonNull(configBytes, "configBytes");
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(options, "options");
        if (expressionBinding.environment() != host.declarationEnvironment()) {
            throw new IllegalArgumentException("expressionBinding belongs to another frozen host environment");
        }
        if (purpose.isGui())
            return createInterpreted(cancelled, containerId, targetId, set, expressionBinding, definition, strings,
                settings, configBytes, options, defaults);
        requireActive(cancelled);
        var trace = ResourceTrace.current();
        var lookup =
            ExpressionArtifactLookup.create(containerId, targetId, set, defaults == null ? null : defaults.source(),
                expressionBinding, configBytes, host, eventCatalog, productionLinkage, options, backend.descriptor());
        var failureKey = new FailureKey(lookup.key(), expressionBinding);
        var previous = previousFailure(failureKey);
        if (previous != null)
            throw AssetLoadException.content("Expression target candidate previously failed deterministically",
                previous);
        try {
            var inputs =
                animationInputs.acquire(AnimationInputStore.prepare(containerId, targetId, set, definition), cancelled);
            var loaded = loadAotResource(trace, cancelled, lookup, roaming, () -> {
                try {
                    var prepared = ModelProgramInventory.prepare(targetId, set, definition, strings, settings,
                        eventCatalog, defaults);
                    return compileCold(cancelled, lookup, prepared, roaming);
                } catch (ModelProgramInventory.InventoryException invalid) {
                    throw AssetLoadException.content("Invalid expression target candidate: " + targetId, invalid);
                }
            });
            var stored = loaded.stored();
            try {
                requireActive(cancelled);
                var module = new RenderTargetExpressionModule(stored.identity(), loaded.resource(), host,
                    stored.artifact().report(), stored.source(), eventCatalog, productionLinkage, expressionBinding,
                    inputs.animations());
                artifacts.accept(lookup, stored);
                if (!module.statementWarnings().isEmpty() || !module.localRecoveries().isEmpty()) {
                    var scope = RuntimeTrace.client();
                    if (!module.statementWarnings().isEmpty())
                        ExpressionWarning.reportGlobal(scope, containerId, targetId, set, module.statementWarnings());
                    if (!module.localRecoveries().isEmpty())
                        ExpressionWarning.reportGlobalRecoveries(scope, containerId, targetId, set,
                            module.localRecoveries());
                }
                MolangResourceTrace.result(trace, "aot-bind", containerId, targetId, set, stored.source());
                return module;
            } catch (RuntimeException | Error failure) {
                loaded.resource().close();
                throw failure;
            }
        } catch (CancellationException failure) {
            throw failure;
        } catch (AssetLoadException failure) {
            if (failure.reason() == AssetLoadException.Reason.CONTENT) {
                rememberFailure(failureKey, failure);
            }
            throw failure;
        } catch (IOException failure) {
            throw AssetLoadException.access("Failed to access expression target: " + targetId, failure);
        } catch (RuntimeException failure) {
            throw AssetLoadException.access("Failed to verify or load expression target: " + targetId, failure);
        }
    }

    private record Loaded(ExpressionArtifactStore.Result stored, CompiledModuleResource<MolangContext> resource) {
    }

    private Loaded loadAotResource(TraceContext trace, BooleanSupplier cancelled, ExpressionArtifactLookup lookup,
        MainRoaming roaming, ExpressionArtifactStore.ArtifactProducer producer) throws IOException {
        var hit = artifacts.find(lookup);
        while (hit != null) {
            requireActive(cancelled);
            try {
                artifacts.read(lookup, hit);
                return loadChecked(trace, lookup, hit, roaming);
            } catch (ExpressionArtifactStore.CorruptHit failure) {
                requireActive(cancelled);
                MolangResourceTrace.failure(trace, "aot-cache-load", lookup.containerId(), lookup.targetId(),
                    lookup.set(), failure);
                artifacts.retireCorruptHit(lookup, hit);
                // A different instance may already have replaced this hit while its class loader was running.
                hit = artifacts.find(lookup);
            }
        }
        requireActive(cancelled);
        var cold = artifacts.compile(lookup, producer);
        requireActive(cancelled);
        return loadChecked(trace, lookup, cold, roaming);
    }

    private Loaded loadChecked(TraceContext trace, ExpressionArtifactLookup lookup,
        ExpressionArtifactStore.Result stored, MainRoaming roaming) throws IOException {
        final CompiledModuleResource<MolangContext> resource;
        try {
            resource = loader.load(stored.artifact(), lookup.expected(), host.registry(),
                host.registry().visibilityRoot(), ExpressionIdentityHash.SHA_256);
        } catch (ModuleLinkageException failure) {
            if (failure.kind() == ModuleLoadFailureKind.CORRUPT_ARTIFACT)
                throw new ExpressionArtifactStore.CorruptHit(failure);
            throw failure;
        }
        if (roaming != null && !resource.roamingFieldNames().equals(roaming.effective())) {
            var actual = resource.roamingFieldNames();
            resource.close();
            throw new ExpressionArtifactStore.CorruptHit(new IOException("MAIN Roaming layout differs for "
                + lookup.targetId() + ": expected " + roaming.effective() + ", actual " + actual));
        }
        MolangResourceTrace.result(trace, "aot-load", lookup.containerId(), lookup.targetId(), lookup.set(),
            stored.source());
        return new Loaded(stored, resource);
    }

    private RenderTargetExpressionModule createInterpreted(BooleanSupplier cancelled, Hash256 containerId,
        String targetId, ExpressionSet set, ExpressionBinding binding, ModelDataProto definition,
        StringDataProto strings, SettingsProto settings, byte[] configBytes, CompilerOptions options,
        DefaultAnimationRuntime.BorrowedSource defaults) throws IOException {
        requireActive(cancelled);
        var trace = ResourceTrace.current();
        var input =
            animationInputs.acquire(AnimationInputStore.prepare(containerId, targetId, set, definition), cancelled);
        requireActive(cancelled);
        try {
            var configFingerprint = dev.semaweave.identity.Fingerprint.compute(ExpressionIdentityHash.SHA_256,
                ReadOnlyBytes.copyOf(configBytes));
            var module = new RenderTargetExpressionModule(input.identity(), input.animations(), host, binding, strings,
                settings, options, defaults, eventCatalog, productionLinkage, configFingerprint,
                ExpressionArtifactStore.Source.valueOf(input.source().name()));
            MolangResourceTrace.result(trace, "interpreter-input", containerId, targetId, set, input.source());
            return module;
        } catch (RuntimeException | Error failure) {
            MolangResourceTrace.failure(trace, "interpreter-input", containerId, targetId, set, failure);
            throw failure;
        }
    }

    ExpressionArtifactStore.Produced compileCold(BooleanSupplier cancelled, ExpressionArtifactLookup lookup,
        ModelProgramInventory.Prepared prepared, MainRoaming roaming) throws IOException {
        requireActive(cancelled);
        try {
            metrics.recordPortableProgramDecodeInventory();
            var builder = CompilationUnit
                .builder(host.compilationPolicy(), PortableProgramCodecs.v1(), ExpressionIdentityHash.SHA_256)
                .verifiedSourceFingerprint(lookup.expected().identity().input().compilationUnitFingerprint());
            var fields = prepared.addDecodedTo(builder);
            if (roaming != null && !roaming.declared().equals(fields.local()))
                throw AssetLoadException
                    .content("Roaming declaration does not match MAIN programs for " + lookup.targetId());
            requireWireCompatibleRoamingLayout(fields.all());
            if (prepared.size() == 0)
                addEmptyTargetProgram(builder, lookup.targetId());
            var artifact =
                compile(cancelled, builder.build(), lookup, lookup.expressionBinding(), lookup.expected().options());
            return new ExpressionArtifactStore.Produced(ExpressionArtifactIdentity.create(lookup), artifact);
        } catch (ModelProgramInventory.InventoryException | ProgramStructuralException
            | IllegalArgumentException failure) {
            throw AssetLoadException.content("Invalid expression cold-compilation input: " + lookup.targetId(),
                failure);
        }
    }

    private static void requireWireCompatibleRoamingLayout(List<String> fields) {
        if (fields.size() > ProtocolLimits.MAX_ROAMING_VARIABLES)
            throw new IllegalArgumentException("roaming layout exceeds wire field capacity");
        for (var name : fields)
            if (name.getBytes(StandardCharsets.UTF_8).length > ProtocolLimits.MAX_ROAMING_VARIABLE_NAME_BYTES)
                throw new IllegalArgumentException("roaming field name exceeds wire capacity: " + name);
    }

    private dev.semaweave.compilation.CompiledArtifact compile(BooleanSupplier cancelled, CompilationUnit unit,
        ExpressionArtifactLookup lookup, ExpressionBinding expressionBinding, CompilerOptions options)
        throws IOException {
        try {
            return compiler.compile(cancelled::getAsBoolean, unit, host.hostAbi(), host.registry(), options,
                expressionBinding.bindingPlan(), ExpressionIdentityHash.SHA_256);
        } catch (SemanticCompilationException failure) {
            MolangTrace.compileFailure(RuntimeTrace.clientIfStarted(), lookup.containerId(), lookup.targetId(),
                lookup.set(), semanticDetail(unit, failure), failure);
            throw AssetLoadException.content("Expression cold compilation failed", failure);
        } catch (ModuleLimitException failure) {
            MolangTrace.compileFailure(RuntimeTrace.clientIfStarted(), lookup.containerId(), lookup.targetId(),
                lookup.set(), " reason=" + failure.getMessage(), failure);
            throw AssetLoadException.access("Expression representation capacity exceeded: " + failure.limitKind()
                + " (limit=" + failure.maximum() + ", phase=" + failure.phase() + ")", failure);
        } catch (BackendException failure) {
            MolangTrace.compileFailure(RuntimeTrace.clientIfStarted(), lookup.containerId(), lookup.targetId(),
                lookup.set(), backendDetail(failure), failure);
            throw AssetLoadException.access("Expression backend compilation failed", failure);
        }
    }

    private static String semanticDetail(CompilationUnit unit, SemanticCompilationException failure) {
        var program = failure.programId().value();
        var location = program < unit.programs().size() ? unit.programs().get(program).location().value()
            : "program#" + program;
        return " reason=" + failure.reason() + " program=" + location + " node=" + failure.nodePath();
    }

    private static String backendDetail(BackendException failure) {
        var first = failure.diagnostics().isEmpty() ? "" : " first=" + failure.diagnostics().get(0).code() + ':'
            + failure.diagnostics().get(0).message();
        return " reason=" + failure.failureKind() + " diagnostics=" + failure.totalDiagnosticCount() + first;
    }

    private static void addEmptyTargetProgram(CompilationUnit.Builder builder, String targetId)
        throws ProgramStructuralException {
        var decoded = PortablePrograms.ofRoots(List.of(new ProgramNode.Unset()));
        EncodedProgram noOp = PortableProgramCodecs.v1().encode(decoded);
        var key = new ProgramKey(ReadOnlyBytes.copyOf(
            (("ysm:empty-target:" + AbiVersion.CACHE_ANIMATION + "\0") + targetId).getBytes(StandardCharsets.UTF_8)));
        var source = new ProgramSource(key, noOp,
            new TopLevelEntrySignature(ProgramShape.VOID, new EntryResult.Void(), java.util.List.of(),
                java.util.List.of()),
            Optional.empty(), new DiagnosticLocation(targetId + "/internal/empty-target"),
            dev.semaweave.EntryPermissions.CONTEXT);
        builder.addDecodedProgram(source, decoded);
    }

    private static void requireActive(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            throw new CancellationException("Expression target build was cancelled");
        }
    }

    private synchronized AssetLoadException previousFailure(FailureKey key) {
        return deterministicFailures.get(key);
    }

    private synchronized void rememberFailure(FailureKey key, AssetLoadException failure) {
        deterministicFailures.putIfAbsent(key, failure);
        while (deterministicFailures.size() > MAX_FAILURES) {
            var iterator = deterministicFailures.entrySet().iterator();
            iterator.next();
            iterator.remove();
        }
    }

    private record FailureKey(String artifactKey, ExpressionBinding expressionBinding) {
    }
}
