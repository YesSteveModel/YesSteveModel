package com.elfmcys.ysm.expression.aot;

import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.frontend.MolangNames;
import com.elfmcys.ysm.expression.host.ComponentScope;
import com.elfmcys.ysm.expression.host.ExpressionBinding;
import com.elfmcys.ysm.expression.host.ExpressionHost;
import com.elfmcys.ysm.expression.host.MolangContext;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.expression.inventory.ModelProgramInventory.SemanticLocation;
import com.elfmcys.ysm.expression.inventory.ProgramRole;
import com.elfmcys.ysm.expression.inventory.ProgramSourcePath;
import com.elfmcys.ysm.info.roulette.forms.ConfigActionRoute;
import com.elfmcys.ysm.model.resource.client.render.DefaultAnimationRuntime;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.SettingsProto;
import dev.semaweave.ProgramKey;
import dev.semaweave.ProgramShape;
import dev.semaweave.RoamingRole;
import dev.semaweave.SymbolKey;
import dev.semaweave.compilation.CompilerOptions;
import dev.semaweave.compilation.DiagnosticLocation;
import dev.semaweave.interpreter.*;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** One installation's lazy source references and prepared programs, shared by its private instances. */
final class InterpretedExpressionPrograms implements AutoCloseable {
    private final ExpressionHost host;
    private final String modelPath;
    private final ExpressionBinding binding;
    private final Object generation = new Object();
    private final InterpreterEnvironment<MolangContext> environment;
    private final Map<SemanticLocation, Entry> entries = new ConcurrentHashMap<>();
    private final Map<Integer, Entry> ids = new ConcurrentHashMap<>();
    private final Map<FunctionSource, ProgramProto> bodies = new HashMap<>();
    private final Map<SymbolKey, SemanticLocation> declarations = new HashMap<>();
    private final Map<ProgramKey, Entry> functions = new ConcurrentHashMap<>();
    private final Map<String, String> borrowedNames;
    private final SettingsProto settings;
    private final AtomicInteger nextId = new AtomicInteger();
    private final AtomicInteger prepared = new AtomicInteger();
    private volatile List<ExpressionWarning> warnings = List.of();

    InterpretedExpressionPrograms(ExpressionHost host, ExpressionBinding binding, String targetId, ExpressionSet set,
        StringDataProto strings, SettingsProto settings, CompilerOptions options,
        DefaultAnimationRuntime.BorrowedSource defaults, String modelPath) {
        this.modelPath = modelPath;
        this.host = host;
        this.binding = binding;
        this.settings = settings;
        borrowedNames = defaults == null ? Map.of() : defaults.functionNames();
        indexFunctions(targetId, set, strings, false);
        if (defaults != null) {
            indexFunctions(targetId, set, defaults.functions(), true);
        }
        environment = new InterpreterEnvironment<>(host.registry(), binding.bindingPlan(), options,
            host.compilationPolicy().numericPolicy().nonFinite(), binding.interpreterBindings(),
            new InterpreterFunctions() {
                @Override
                public Reference bind(ProgramKey caller, SymbolKey name, int argumentCount) {
                    var location = declarations.get(name);
                    if (location == null)
                        return new Missing();
                    var entry = entry(location, null);
                    functions.putIfAbsent(entry.key, entry);
                    return new Known(entry.key, entry.diagnostic, Optional.empty());
                }

                @Override
                public Result acquire(Known reference) throws Exception {
                    return new Available(program(functions.get(reference.key()).id));
                }
            });
    }

    private void indexFunctions(String targetId, ExpressionSet set, StringDataProto strings, boolean borrowed) {
        if (strings == null)
            return;
        for (var function : strings.userFunctions()) {
            var name = function.name();
            var path = borrowed ? ProgramSourcePath.borrowedFunction(name) : ProgramSourcePath.function(name);
            bodies.put(new FunctionSource(path, borrowed), function.body());
            var symbol = callableSymbol(name, borrowed);
            if (symbol != null) {
                declarations.put(new SymbolKey(symbol),
                    new SemanticLocation(targetId, set, path, ProgramRole.USER_FUNCTION, "callable", borrowed));
            }
        }
    }

    private static String callableSymbol(String name, boolean borrowed) {
        if (borrowed)
            return MolangNames.borrowedUserFunctionSymbol(name);
        var separator = name.indexOf('@');
        return separator == 0 ? null
            : MolangNames.userFunctionSymbol(separator < 0 ? name : name.substring(0, separator));
    }

    Object generation() {
        return generation;
    }

    int boundProgramCount() {
        return prepared.get();
    }

    int referenceCount() {
        return entries.size();
    }

    List<ExpressionWarning> warnings() {
        return warnings;
    }

    ProgramBinding.Interpreted reference(SemanticLocation location, ProgramProto source) {
        var entry = entry(location, source);
        return new ProgramBinding.Interpreted(generation, entry.id, location.role().shape());
    }

    private Entry entry(SemanticLocation location, ProgramProto supplied) {
        return entries.computeIfAbsent(location, key -> {
            var proto = supplied == null ? lookup(key) : supplied;
            if (proto == null)
                throw new IllegalArgumentException("Unknown interpreter input at " + key);
            var entry = new Entry(nextId.getAndIncrement(), key, proto);
            ids.put(entry.id, entry);
            return entry;
        });
    }

    private ProgramProto lookup(SemanticLocation location) {
        String path = location.location();
        if (path.startsWith("function/"))
            return bodies.get(new FunctionSource(path, location.borrowed()));
        if (settings == null || !path.startsWith("config/"))
            return null;
        for (var button : settings.extraAnimationButtons()) {
            for (int i = 0; i < button.configForms().size(); i++) {
                var route = new ConfigActionRoute(button.id(), i);
                var form = button.configForms().get(i);
                if (path.equals(route.location())) {
                    if (location.discriminator().equals("read"))
                        return form.readProgram();
                    if (location.discriminator().equals("write"))
                        return form.writeProgram();
                } else if (path.equals(route.labelLocation())) {
                    for (int j = 0; j < form.labels().size(); j++) {
                        var label = form.labels().get(j);
                        if (location.discriminator().equals(route.labelDiscriminator(label.name(), j)))
                            return label.actionProgram();
                    }
                }
            }
        }
        return null;
    }

    private record FunctionSource(String path, boolean borrowed) {
    }

    private static final class Entry {
        final int id;
        final SemanticLocation location;
        final ProgramKey key;
        final DiagnosticLocation diagnostic;
        final ProgramProto proto;
        volatile InterpreterProgram program;

        Entry(int id, SemanticLocation location, ProgramProto proto) {
            this.id = id;
            this.location = location;
            this.key = location.key();
            this.diagnostic = new DiagnosticLocation(location.diagnostic());
            this.proto = proto;
        }
    }

    private record SourceMapping(ProgramRole role, Map<String, String> names) implements InterpreterSourceMapping {
        @Override
        public String functionName(String name) {
            return names.getOrDefault(name, name);
        }

        @Override
        public String roamingName(String variable) {
            return com.elfmcys.ysm.api.molang.MolangNames.isReservedRoamingSlot(variable)
                ? com.elfmcys.ysm.api.molang.MolangNames.roamingMember(variable) : null;
        }

        @Override
        public ParameterAccess parameterAccess(String local) {
            if (!role.isEvent() || !local.equals("args"))
                return ParameterAccess.ORDINARY;
            return switch (role) {
                case EVENT_PLAYER_UPDATE -> ParameterAccess.READ_ONLY_INDEXED_SCALAR;
                case EVENT_SYNC -> ParameterAccess.READ_ONLY_INDEXED_LIST;
                default -> ParameterAccess.READ_ONLY;
            };
        }

        @Override
        public boolean discardReturnValue() {
            return role.isEvent() && role.shape() == ProgramShape.VOID;
        }
    }

    private InterpreterProgram program(int id) throws Exception {
        var entry = ids.get(id);
        var ready = entry.program;
        if (ready != null)
            return ready;
        synchronized (entry) {
            if (entry.program != null)
                return entry.program;
            var owner = EntityExpressionRuntime.preparationOwner();
            long start = owner == null ? 0 : System.nanoTime();
            Throwable failure = null;
            try {
                var location = entry.location;
                var role = location.role();
                var callable = role == ProgramRole.USER_FUNCTION
                    ? callableSymbol(ProgramSourcePath.functionName(location.location(), location.borrowed()),
                        location.borrowed())
                    : null;
                var mapping = new SourceMapping(role, location.borrowed() ? borrowedNames : Map.of());
                var source = new InterpreterSource(entry.key, EncodedProgramMapper.envelope(entry.proto),
                    role.signature(callable, List.of()), entry.diagnostic, role.entryPermissions(), Map.of());
                var result = environment.prepare(source, mapping, () -> false);
                if (!result.warnings().isEmpty())
                    addWarnings(entry, result.warnings());
                prepared.incrementAndGet();
                entry.program = result;
                return result;
            } catch (Exception | Error cause) {
                failure = cause;
                throw cause;
            } finally {
                if (owner != null)
                    owner.prepared(modelPath, entry.location, System.nanoTime() - start, failure);
            }
        }
    }

    private void addWarnings(Entry entry, List<InterpreterWarning> additions) {
        var added = additions.stream().map(warning -> ExpressionWarning.from(entry.key, warning)).toList();
        synchronized (this) {
            var next = new ArrayList<>(warnings);
            next.addAll(added);
            warnings = List.copyOf(next);
        }
        ExpressionWarning.report(RuntimeTrace.clientIfStarted(), modelPath, entry.location.set(), added, List.of());
    }

    InterpreterRuntimeUse open(ComponentScope components, RoamingRole role) {
        var roaming = environment.newRoamingState(role);
        var use = new Use(this, roaming);
        use.instance = environment.newInstance(components.providers(host, binding.bindingPlan()), roaming,
            InterpreterDiagnostics.NONE);
        return use;
    }

    private static final class Use implements InterpreterRuntimeUse {
        private InterpretedExpressionPrograms source;
        private InterpreterInstance<MolangContext> instance;
        private InterpreterRoamingState roaming;

        private Use(InterpretedExpressionPrograms source, InterpreterRoamingState roaming) {
            this.source = source;
            this.roaming = roaming;
        }

        @Override
        public InterpreterInstance<MolangContext> instance() {
            return Objects.requireNonNull(instance, "Interpreter use is closed");
        }

        @Override
        public InterpreterEnvironment<MolangContext> environment() {
            return Objects.requireNonNull(source, "Interpreter use is closed").environment;
        }

        @Override
        public InterpreterProgram program(int sourceId) throws Exception {
            return Objects.requireNonNull(source, "Interpreter use is closed").program(sourceId);
        }

        @Override
        public InterpreterRoamingState roamingState() {
            return Objects.requireNonNull(roaming, "Interpreter use is closed");
        }

        @Override
        public void close() {
            if (instance == null)
                return;
            try {
                instance.close();
            } finally {
                instance = null;
                source = null;
                roaming = null;
            }
        }
    }

    @Override
    public void close() {
        entries.clear();
        ids.clear();
        functions.clear();
        environment.close();
    }
}
