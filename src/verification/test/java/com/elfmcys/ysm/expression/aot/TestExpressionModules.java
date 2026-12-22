package com.elfmcys.ysm.expression.aot;

import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.expression.host.HostAvailability;
import com.elfmcys.ysm.expression.host.ExpressionHost;
import com.elfmcys.ysm.expression.host.MolangContext;
import com.elfmcys.ysm.expression.host.HostLinkage;
import com.elfmcys.ysm.expression.host.TestComponentHolders;
import com.elfmcys.ysm.expression.inventory.MolangEventCatalog;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.proto.mixel.manifest.info.SettingsProto;
import dev.semaweave.CompiledModuleInstance;
import dev.semaweave.CompiledModuleResource;
import dev.semaweave.ResourceLease;
import dev.semaweave.RuntimeLinkage;
import dev.semaweave.RegistryRuntimeLinkage;
import dev.semaweave.RuntimeDiagnostics;
import dev.semaweave.RuntimeSymbolTable;
import dev.semaweave.backend.janino.JaninoJavaCompilerBackend;
import dev.semaweave.compilation.CompilerOptions;
import dev.semaweave.compilation.ProgramCatalog;
import dev.semaweave.compilation.ResourceGenerationToken;
import dev.semaweave.compilation.TransientAccessException;
import dev.semaweave.compilation.TransientAccessRequest;
import dev.semaweave.compilation.TransientLayout;

import java.util.Map;
import java.util.Set;
import java.util.List;

/** Test-only target resource that keeps unrelated lifecycle tests on the real target interface. */
public final class TestExpressionModules {
    static final ExpressionArtifactIdentity IDENTITY = identity(1);

    private TestExpressionModules() {}

    static dev.semaweave.compilation.ProgramRef reference(int id, dev.semaweave.ProgramShape shape) {
        try {
            var constructor = dev.semaweave.compilation.ProgramRef.class.getDeclaredConstructor(int.class, int.class,
                dev.semaweave.ProgramShape.class, boolean.class);
            constructor.setAccessible(true);
            return constructor.newInstance(id, id, shape, true);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    public static ModelId consumerId() {
        var bytes = new byte[32];
        bytes[0] = 1;
        return ModelId.fromHash(new Hash256(bytes));
    }

    public static RenderTargetExpressionModule create() {
        return create(Set.of());
    }

    public static RenderTargetExpressionModule create(Set<String> roamingNames) {
        return create(IDENTITY, roamingNames, Map.of());
    }

    /** For already bound inputs, return the given sequence from executeFloat. Other entry types stay inert. */
    public static RenderTargetExpressionModule withFloatResults(AnimationStore prepared, float... results) {
        var identity = prepared.diagnostics().identity();
        return create(identity, new Resource(identity, Set.of(), Map.of(),
            (ResourceGenerationToken)prepared.metadata().executionGeneration(), results));
    }

    public static void replace(EntityExpressionRuntime runtime, RenderTargetExpressionModule module,
        Map<String, ? extends List<? extends EventProgram>> handlers) {
        runtime.replace(store(module, handlers), linkage(module));
    }

    public static void replace(EntityExpressionRuntime runtime, RenderTargetExpressionModule module,
        Map<String, ? extends List<? extends EventProgram>> handlers, dev.semaweave.RoamingRole role) {
        runtime.replace(store(module, handlers), linkage(module), role);
    }

    public static com.elfmcys.ysm.model.resource.client.AnimationStore store(RenderTargetExpressionModule module,
        Map<String, ? extends List<? extends EventProgram>> handlers) {
        return store(module, handlers, com.elfmcys.ysm.model.resource.client.AnimationStore.Index.eager(Map.of()));
    }

    public static com.elfmcys.ysm.model.resource.client.AnimationStore store(RenderTargetExpressionModule module,
        Map<String, ? extends List<? extends EventProgram>> handlers,
        com.elfmcys.ysm.model.resource.client.AnimationStore.Index index) {
        return store(module, handlers, index, null);
    }

    public static com.elfmcys.ysm.model.resource.client.AnimationStore store(RenderTargetExpressionModule module,
        Map<String, ? extends List<? extends EventProgram>> handlers,
        com.elfmcys.ysm.model.resource.client.AnimationStore.Index index,
        com.elfmcys.ysm.model.resource.client.AnimationStore.Index fallback) {
        var store = new com.elfmcys.ysm.model.resource.client.AnimationStore(module,
            module.interpreted() ? com.elfmcys.ysm.model.resource.client.ModelResourcePurpose.GUI
                : com.elfmcys.ysm.model.resource.client.ModelResourcePurpose.FULL);
        try (var preparation = store.prepare()) {
            preparation.initialize(index, fallback, Map.of(), Map.of(), handlers);
        }
        return store;
    }

    static RuntimeLinkage<MolangContext> linkage(RenderTargetExpressionModule module) {
        var host = module.host();
        var registry = RegistryRuntimeLinkage.<MolangContext>create(
            TestComponentHolders.providers(host, module.expressionBinding().bindingPlan()), RuntimeSymbolTable.empty());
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

    public static RenderTargetExpressionModule createLocalVariant(int localSalt, int syncProgramId) {
        return createLocalVariant(localSalt, syncProgramId, defaultSettings());
    }

    public static RenderTargetExpressionModule createLocalVariant(int localSalt, int syncProgramId,
        SettingsProto settings) {
        if (localSalt < 0 || localSalt > 255 || syncProgramId < 0) {
            throw new IllegalArgumentException("local test identities must be non-negative bytes/ids");
        }
        var identity = identity(localSalt, settings);
        var location = new com.elfmcys.ysm.expression.inventory.ModelProgramInventory.SemanticLocation("test",
            "function/@sync", com.elfmcys.ysm.expression.inventory.ProgramRole.EVENT_SYNC, "sync:0");
        var program = reference(syncProgramId, com.elfmcys.ysm.expression.inventory.ProgramRole.EVENT_SYNC.shape());
        return create(identity, Set.of(), Map.of(location, program));
    }

    private static RenderTargetExpressionModule create(ExpressionArtifactIdentity identity, Set<String> roamingNames,
        Map<com.elfmcys.ysm.expression.inventory.ModelProgramInventory.SemanticLocation,
            dev.semaweave.compilation.ProgramRef> programs) {
        return create(identity, new Resource(identity, roamingNames, programs, null, null));
    }

    private static RenderTargetExpressionModule create(ExpressionArtifactIdentity identity, Resource resource) {
        var host = ExpressionHost.create(HostAvailability.none());
        return new RenderTargetExpressionModule(identity, resource, host, emptyReport(),
            ExpressionArtifactStore.Source.COLD, MolangEventCatalog.production(), HostLinkage.production(host),
            identity.expressionBinding(), com.elfmcys.ysm.format.schema.baked.asset.BakedAnimationSet.empty(),
            "test/model");
    }

    static dev.semaweave.compilation.CompilationReport emptyReport() {
        return dev.semaweave.compilation.ReportTestFixtures.emptyReport();
    }

    private static ExpressionArtifactIdentity identity(int localSalt) {
        return identity(localSalt, defaultSettings());
    }

    private static ExpressionArtifactIdentity identity(int localSalt, SettingsProto settings) {
        try {
            var host = ExpressionHost.create(HostAvailability.none());
            var bytes = new byte[Hash256.SIZE];
            bytes[0] = 1;
            var backend = new JaninoJavaCompilerBackend().descriptor();
            var localBackend = new dev.semaweave.compilation.BackendDescriptor(backend.stableId(),
                backend.implementationVersion() + "-" + localSalt, backend.abiVersion(), backend.canonicalOptions());
            var lookup = ExpressionArtifactLookup.create(new Hash256(bytes), "test",
                com.elfmcys.ysm.expression.inventory.ExpressionSet.MAIN, null, host.expressionBinding(),
                com.elfmcys.ysm.util.ProtoUtil.serializeToArray(settings), host, MolangEventCatalog.production(),
                HostLinkage.production(host), CompilerOptions.DEFAULT, localBackend);
            return ExpressionArtifactIdentity.create(lookup);
        } catch (Exception failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    private static SettingsProto defaultSettings() {
        return SettingsProto.newBuilder().setDefaultTexture("").setPreviewAnimation("").setDisablePreviewRotation(false)
            .build();
    }

    private static final class Resource implements CompiledModuleResource<MolangContext> {
        private final ExpressionArtifactIdentity identity;
        private final List<String> roamingFields;
        private final ResourceGenerationToken generation;
        private final float[] results;

        private final Map<dev.semaweave.ProgramKey, dev.semaweave.compilation.ProgramRef> bindings =
            new java.util.HashMap<>();

        private Resource(ExpressionArtifactIdentity identity, Set<String> roamingNames,
            Map<com.elfmcys.ysm.expression.inventory.ModelProgramInventory.SemanticLocation,
                dev.semaweave.compilation.ProgramRef> programs,
            ResourceGenerationToken generation, float[] results) {
            programs.forEach((location, ref) -> bindings.put(location.key(), ref));
            this.identity = identity;
            this.generation = generation;
            this.results = results;
            this.roamingFields = roamingNames.stream().sorted().toList();
        }

        @Override
        public dev.semaweave.compilation.CompiledArtifactIdentity identity() {
            return identity.expected().identity();
        }

        @Override
        public dev.semaweave.SubjectBinding bindSubject(Object subject) {
            return new dev.semaweave.SubjectBinding() {};
        }

        @Override
        public dev.semaweave.compilation.ProgramRef bindProgram(dev.semaweave.ProgramId source,
            dev.semaweave.ProgramShape shape) {
            return reference(source.value(), shape);
        }

        @Override
        public dev.semaweave.compilation.ProgramRef bindProgram(dev.semaweave.ProgramKey key,
            dev.semaweave.ProgramShape shape) {
            var ref = bindings.get(key);
            if (ref == null || ref.shape() != shape)
                throw new IllegalArgumentException("Unknown test program");
            return ref;
        }

        @Override
        public ProgramCatalog programs() {
            return null;
        }

        @Override
        public ResourceGenerationToken generation() {
            return generation;
        }

        @Override
        public TransientLayout<MolangContext> createTransientLayout(TransientAccessRequest request)
            throws TransientAccessException {
            throw new UnsupportedOperationException();
        }

        @Override
        public ResourceLease<MolangContext> retain() {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<String> roamingFieldNames() {
            return roamingFields;
        }

        @Override
        public dev.semaweave.CompiledRoamingState newRoamingState(dev.semaweave.RoamingRole role) {
            return com.elfmcys.ysm.expression.TestRoamingStates.create(generation(), role, roamingFields);
        }

        @Override
        public CompiledModuleInstance<MolangContext> newInstance(RuntimeLinkage<MolangContext> linkage) {
            return instance();
        }

        @Override
        public CompiledModuleInstance<MolangContext> newInstance(RuntimeLinkage<MolangContext> linkage,
            dev.semaweave.CompiledRoamingState roamingState) {
            return instance();
        }

        @Override
        public void close() {}

        private CompiledModuleInstance<MolangContext> instance() {
            return new CompiledModuleInstance<>() {
                private int nextResult;

                @Override
                public dev.semaweave.compilation.ProgramRef bindProgram(dev.semaweave.ProgramId source,
                    dev.semaweave.ProgramShape shape) {
                    return Resource.this.bindProgram(source, shape);
                }

                @Override
                public dev.semaweave.SubjectBinding bindSubject(Object subject) {
                    return Resource.this.bindSubject(subject);
                }

                @Override
                public dev.semaweave.compilation.CompiledArtifactIdentity identity() {
                    return Resource.this.identity();
                }

                @Override
                public dev.semaweave.compilation.TransientExecutionAccess<MolangContext> openTransientAccess(
                    TransientLayout<MolangContext> layout,
                    dev.semaweave.compilation.TransientDynamicAccess dynamicAccess) throws TransientAccessException {
                    throw new UnsupportedOperationException();
                }

                @Override
                public Object executeValue(dev.semaweave.compilation.ProgramRef id, MolangContext context,
                    dev.semaweave.SubjectBinding subjectBinding, dev.semaweave.ExecutionFrame frame,
                    dev.semaweave.ProgramArguments arguments) {
                    return dev.semaweave.ExpressionValues.UNSET;
                }

                @Override
                public float executeFloat(dev.semaweave.compilation.ProgramRef id, MolangContext context,
                    dev.semaweave.SubjectBinding subjectBinding, dev.semaweave.ExecutionFrame frame,
                    dev.semaweave.ProgramArguments arguments) {
                    return results == null ? 0 : results[nextResult++];
                }

                @Override
                public boolean executeBoolean(dev.semaweave.compilation.ProgramRef id, MolangContext context,
                    dev.semaweave.SubjectBinding subjectBinding, dev.semaweave.ExecutionFrame frame,
                    dev.semaweave.ProgramArguments arguments) {
                    return false;
                }

                @Override
                public void executeVoid(dev.semaweave.compilation.ProgramRef id, MolangContext context,
                    dev.semaweave.SubjectBinding subjectBinding, dev.semaweave.ExecutionFrame frame,
                    dev.semaweave.ProgramArguments arguments) {}

                @Override
                public void close() {}
            };
        }
    }
}
