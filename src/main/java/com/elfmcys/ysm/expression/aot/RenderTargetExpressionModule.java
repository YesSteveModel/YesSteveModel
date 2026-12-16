package com.elfmcys.ysm.expression.aot;

import com.elfmcys.ysm.diagnostics.ResourceTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.expression.host.BuiltinDeclarations;
import com.elfmcys.ysm.expression.host.ComponentScope;
import com.elfmcys.ysm.expression.host.ExpressionBinding;
import com.elfmcys.ysm.expression.host.ExpressionHost;
import com.elfmcys.ysm.expression.host.MolangContext;
import com.elfmcys.ysm.expression.host.HostLinkage;
import com.elfmcys.ysm.expression.inventory.ModelProgramInventory;
import com.elfmcys.ysm.expression.inventory.ProgramRole;
import com.elfmcys.ysm.expression.inventory.SharedExpressionSemantics;
import com.elfmcys.ysm.expression.inventory.MolangEventCatalog;
import com.elfmcys.ysm.format.schema.baked.asset.BakedAnimationSet;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.model.resource.client.render.DefaultAnimationRuntime;

import dev.semaweave.CompiledModuleInstance;
import dev.semaweave.CompiledModuleResource;
import dev.semaweave.CompiledRoamingState;
import dev.semaweave.ProgramKey;
import dev.semaweave.RegistryRuntimeLinkage;
import dev.semaweave.ResourceLease;
import dev.semaweave.RoamingRole;
import dev.semaweave.RuntimeDiagnostics;
import dev.semaweave.RuntimeLinkage;
import dev.semaweave.RuntimeSymbolTable;

import dev.semaweave.compilation.CompilationReport;
import dev.semaweave.compilation.ProgramRef;
import dev.semaweave.compilation.TransientAccessRequest;
import dev.semaweave.compilation.TransientLayout;

import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.SettingsProto;
import dev.semaweave.compilation.CompilerOptions;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/** Execution backend owned by one AnimationStore after assembly. */
public final class RenderTargetExpressionModule implements AutoCloseable {
    private final TraceContext trace = ResourceTrace.current();
    private static final AtomicLong NEXT_GENERATION_ID = new AtomicLong();

    private final BakedAnimationSet animations;
    private final InterpretedExpressionPrograms interpretedPrograms;
    private final com.elfmcys.ysm.model.domain.Hash256 containerId;
    private final String targetId;
    private final String modelPath;
    private final com.elfmcys.ysm.expression.inventory.ExpressionSet set;
    private final dev.semaweave.identity.Fingerprint configFingerprint;
    private final ExpressionArtifactIdentity identity;
    private final CompiledModuleResource<MolangContext> resource;
    private final ExpressionHost host;
    private final CompilationReport compilationReport;
    private final java.util.List<ExpressionWarning> aotWarnings;
    private final java.util.List<dev.semaweave.compilation.LocalCallRecovery> localRecoveries;
    private final ExpressionBinding expressionBinding;
    private final ExpressionArtifactStore.Source source;
    private final MolangEventCatalog eventCatalog;
    private final java.util.List<String> roamingFields;
    private final HostLinkage productionLinkage;
    private final long generationId;
    private boolean closed;

    RenderTargetExpressionModule(ExpressionArtifactIdentity identity, CompiledModuleResource<MolangContext> resource,
        ExpressionHost host, CompilationReport compilationReport, ExpressionArtifactStore.Source source,
        MolangEventCatalog eventCatalog, HostLinkage productionLinkage, ExpressionBinding expressionBinding,
        BakedAnimationSet animations, String modelPath) {
        this.modelPath = modelPath;
        this.animations = Objects.requireNonNull(animations, "animations");
        this.interpretedPrograms = null;
        this.identity = Objects.requireNonNull(identity, "identity");
        this.containerId = identity.containerId();
        this.targetId = identity.targetId();
        this.set = identity.set();
        this.configFingerprint = identity.configFingerprint();
        this.resource = Objects.requireNonNull(resource, "resource");
        this.host = Objects.requireNonNull(host, "host");
        this.compilationReport = Objects.requireNonNull(compilationReport, "compilationReport");
        this.aotWarnings = compilationReport.statementWarnings().isEmpty() ? java.util.List.of()
            : compilationReport.statementWarnings().stream().map(ExpressionWarning::from).toList();
        this.localRecoveries = compilationReport.localRecoveries().isEmpty() ? java.util.List.of()
            : java.util.List.copyOf(compilationReport.localRecoveries());
        this.expressionBinding = Objects.requireNonNull(expressionBinding, "expressionBinding");
        this.source = Objects.requireNonNull(source, "source");
        this.eventCatalog = Objects.requireNonNull(eventCatalog, "eventCatalog");
        this.roamingFields = resource.roamingFieldNames();
        this.productionLinkage = Objects.requireNonNull(productionLinkage, "productionLinkage");
        this.generationId = NEXT_GENERATION_ID.incrementAndGet();
    }

    RenderTargetExpressionModule(com.elfmcys.ysm.model.resource.client.render.AnimationInputIdentity inputIdentity,
        BakedAnimationSet animations, ExpressionHost host, ExpressionBinding binding, StringDataProto strings,
        SettingsProto settings, CompilerOptions options, DefaultAnimationRuntime.BorrowedSource defaults,
        MolangEventCatalog eventCatalog, HostLinkage linkage, dev.semaweave.identity.Fingerprint configFingerprint,
        ExpressionArtifactStore.Source source, String modelPath) {
        this.modelPath = modelPath;
        this.identity = null;
        this.resource = null;
        this.animations = animations;
        this.host = host;
        this.containerId = inputIdentity.containerId();
        this.targetId = inputIdentity.targetId();
        this.set = inputIdentity.set();
        this.configFingerprint = configFingerprint;
        this.compilationReport = null;
        this.expressionBinding = binding;
        this.aotWarnings = java.util.List.of();
        this.localRecoveries = java.util.List.of();
        this.source = source;
        this.eventCatalog = eventCatalog;
        this.productionLinkage = linkage;
        this.roamingFields = java.util.List.of();
        this.generationId = NEXT_GENERATION_ID.incrementAndGet();
        this.interpretedPrograms = new InterpretedExpressionPrograms(host, binding, targetId, set, strings, settings,
            options, defaults, modelPath);
    }

    public boolean interpreted() {
        return interpretedPrograms != null;
    }

    public Object executionGeneration() {
        return interpreted() ? interpretedPrograms.generation() : generation();
    }

    public String modelPath() {
        return modelPath;
    }

    public String targetId() {
        return targetId;
    }

    public com.elfmcys.ysm.model.domain.Hash256 containerId() {
        return containerId;
    }

    public com.elfmcys.ysm.expression.inventory.ExpressionSet set() {
        return set;
    }

    public int boundInterpreterProgramCount() {
        return interpreted() ? interpretedPrograms.boundProgramCount() : 0;
    }

    public InterpreterRuntimeUse openInterpreter(ComponentScope components, RoamingRole role) {
        requireOpen();
        return interpretedPrograms.open(components, role);
    }

    public java.util.List<String> publishedSymbols() {
        return host.declarations().stream().flatMap(d -> d.members().stream()).map(m -> m.schema().symbol()).distinct()
            .sorted().toList();
    }

    public ExpressionArtifactIdentity identity() {
        requireAot();
        return identity;
    }

    public ExpressionArtifactStore.Source source() {
        return source;
    }

    public MolangEventCatalog eventCatalog() {
        return eventCatalog;
    }

    public SharedExpressionSemantics sharedSemantics(ModelId consumerModelId) {
        return SharedExpressionSemantics.create(consumerModelId, targetId, configFingerprint,
            eventCatalog.fingerprint());
    }

    public java.util.List<String> roamingFields() {
        return roamingFields;
    }

    public HostLinkage productionLinkage() {
        return productionLinkage;
    }

    public CompilationReport compilationReport() {
        requireAot();
        return compilationReport;
    }

    public ExpressionBinding expressionBinding() {
        return expressionBinding;
    }

    public ComponentScope prepareComponents(com.elfmcys.ysm.client.entity.AnimatableEntity<?> owner,
        ComponentScope existing) {
        requireOpen();
        Objects.requireNonNull(owner, "owner");
        if (existing == null)
            return BuiltinDeclarations.createComponents(owner, host);
        if (existing.owner() != owner)
            throw new IllegalArgumentException("component holder belongs to another owner");
        return existing;
    }

    public dev.semaweave.ExecutionLimits executionLimits() {
        return host.executionLimits();
    }

    public int programCount() {
        return interpreted() ? interpretedPrograms.referenceCount() : resource.programs().size();
    }

    public java.util.List<ExpressionWarning> statementWarnings() {
        return interpreted() ? interpretedPrograms.warnings() : aotWarnings;
    }

    /** Calls the installed AOT backend replaced without degrading their containing statement. */
    public java.util.List<dev.semaweave.compilation.LocalCallRecovery> localRecoveries() {
        return localRecoveries;
    }

    public BakedAnimationSet animationInputs() {
        return animations;
    }

    public ProgramRef requireProgram(ModelProgramInventory.SemanticLocation location) {
        requireAot();
        return resource.bindProgram(location.key(), location.role().shape());
    }

    public ProgramRef requireProgram(String location, ProgramRole role, String discriminator) {
        return requireProgram(new ModelProgramInventory.SemanticLocation(targetId, set, location, role, discriminator));
    }

    java.util.Collection<ProgramKey> transientUserFunctions() {
        requireOpen();
        return resource.programs().descriptors().stream().filter(d -> d.userFunction().isPresent())
            .map(dev.semaweave.compilation.ProgramDescriptor::key).toList();
    }

    public synchronized ResourceLease<MolangContext> retain() {
        requireOpen();
        return resource.retain();
    }

    public synchronized CompiledModuleInstance<MolangContext> newInstance(RuntimeLinkage<MolangContext> linkage) {
        requireOpen();
        return resource.newInstance(Objects.requireNonNull(linkage, "linkage"));
    }

    public synchronized CompiledRoamingState newRoamingState(RoamingRole role) {
        requireOpen();
        return resource.newRoamingState(Objects.requireNonNull(role, "role"));
    }

    public synchronized CompiledModuleInstance<MolangContext> newInstance(RuntimeLinkage<MolangContext> linkage,
        CompiledRoamingState roamingState) {
        requireOpen();
        return resource.newInstance(Objects.requireNonNull(linkage, "linkage"),
            Objects.requireNonNull(roamingState, "roamingState"));
    }

    synchronized TransientLayout<MolangContext> createTransientLayout(TransientAccessRequest request) {
        requireOpen();
        return resource.createTransientLayout(Objects.requireNonNull(request, "request"));
    }

    ExpressionHost host() {
        return host;
    }

    /** Creates one entity-owned instance from the holder admitted with this target. */
    public synchronized CompiledModuleInstance<MolangContext> newInstance(ComponentScope components) {
        requireOpen();
        return resource.newInstance(runtimeLinkage(components));
    }

    public synchronized CompiledModuleInstance<MolangContext> newInstance() {
        requireOpen();
        throw new IllegalStateException("entity-owned instances require a component holder");
    }

    public synchronized CompiledModuleInstance<MolangContext> newInstance(ComponentScope components,
        CompiledRoamingState roamingState) {
        requireOpen();
        return resource.newInstance(runtimeLinkage(components), Objects.requireNonNull(roamingState, "roamingState"));
    }

    private RuntimeLinkage<MolangContext> runtimeLinkage(ComponentScope components) {
        Objects.requireNonNull(components, "components");
        RegistryRuntimeLinkage<MolangContext> registry = RegistryRuntimeLinkage
            .create(components.providers(host, expressionBinding.bindingPlan()), RuntimeSymbolTable.empty());
        return new RuntimeLinkage<>() {
            @Override
            public RegistryRuntimeLinkage<MolangContext> registry() {
                return registry;
            }

            @Override
            public RuntimeDiagnostics diagnostics() {
                return RuntimeDiagnostics.none();
            }

        };
    }

    public AnimationStore.Index animationIndex(Iterable<String> files) {
        requireOpen();
        return animations.bind(files, this);
    }

    public TransientExpressionSession.CompilationInputs
        prepareTransientInputs(TransientExpressionSession.Privilege privilege) {
        requireOpen();
        requireAot();
        return TransientExpressionSession.prepare(this, privilege);
    }

    public Diagnostics diagnostics() {
        return new Diagnostics(identity, source, compilationReport, programCount(), publishedSymbols());
    }

    public record Diagnostics(ExpressionArtifactIdentity identity, ExpressionArtifactStore.Source source,
        CompilationReport compilationReport, int programCount, java.util.List<String> publishedSymbols) {
    }

    public FloatExpression.Program requireFloatProgram(ModelProgramInventory.SemanticLocation location) {
        return requireFloatProgram(location, null);
    }

    public FloatExpression.Program requireFloatProgram(ModelProgramInventory.SemanticLocation location,
        ProgramProto proto) {
        return new FloatExpression.Program(location, binding(location, proto));
    }

    public BooleanProgram requireBooleanProgram(ModelProgramInventory.SemanticLocation location) {
        return requireBooleanProgram(location, null);
    }

    public BooleanProgram requireBooleanProgram(ModelProgramInventory.SemanticLocation location, ProgramProto proto) {
        return new BooleanProgram(location, binding(location, proto));
    }

    public VoidProgram requireVoidProgram(ModelProgramInventory.SemanticLocation location) {
        return requireVoidProgram(location, null);
    }

    public VoidProgram requireVoidProgram(ModelProgramInventory.SemanticLocation location, ProgramProto proto) {
        return new VoidProgram(location, binding(location, proto));
    }

    public EventProgram requireEventProgram(ModelProgramInventory.SemanticLocation location) {
        return location.role().shape() == dev.semaweave.ProgramShape.F32 ? requireFloatProgram(location)
            : requireVoidProgram(location);
    }

    public UserFunctionProgram requireUserFunctionProgram(ModelProgramInventory.SemanticLocation location) {
        requireOpen();
        if (interpreted()) {
            var source = interpretedPrograms.reference(location, null);
            return new UserFunctionProgram(location, source.programId(), source.executionGeneration());
        }
        var catalog = resource.programs();
        var source = catalog.descriptor(catalog.requireId(location.key()));
        if (source.userFunction().isEmpty())
            throw new IllegalArgumentException("Expected a user function declaration at " + location);
        return new UserFunctionProgram(location, source.id().value(), generation());
    }

    private ProgramBinding binding(ModelProgramInventory.SemanticLocation location, ProgramProto proto) {
        requireOpen();
        return interpreted() ? interpretedPrograms.reference(location, proto)
            : new ProgramBinding.Aot(requireProgram(location), generation());
    }

    public dev.semaweave.compilation.ResourceGenerationToken generation() {
        requireAot();
        return resource.generation();
    }

    /** Process-local diagnostic identity shared by every entity instance of this target. */
    public long generationId() {
        return generationId;
    }

    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("Render-target expression module is closed");
        }
    }

    private void requireAot() {
        if (interpreted())
            throw new IllegalStateException("Interpreter module has no AOT artifact or resource");
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
        }
        var action = interpreted() ? "interpreter-retire" : "aot-retire";
        try {
            if (interpreted())
                interpretedPrograms.close();
            else
                resource.close();
        } catch (RuntimeException | Error failure) {
            MolangResourceTrace.failure(trace, "Could not release Molang resources", modelPath, targetId, set, failure);
            throw failure;
        }
        MolangResourceTrace.result(trace, action, containerId, targetId, set, "closed");
    }
}
