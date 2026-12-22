package com.elfmcys.ysm.expression.inventory;

import com.elfmcys.ysm.format.schema.model.effects.EffectPlan;
import com.elfmcys.ysm.compatibility.AbiVersion;
import com.elfmcys.ysm.info.roulette.forms.ConfigActionRoute;

import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.frontend.MolangNames;
import com.elfmcys.ysm.model.resource.client.render.DefaultAnimationRuntime;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationControllerFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.SettingsProto;
import dev.semaweave.LocalName;
import dev.semaweave.ProgramEntrySignature;
import dev.semaweave.ProgramKey;
import dev.semaweave.ProgramShape;
import dev.semaweave.compilation.CompilationUnit;
import dev.semaweave.compilation.DiagnosticLocation;
import dev.semaweave.compilation.ProgramSource;
import dev.semaweave.compilation.TaskContext;
import dev.semaweave.program.EncodedProgram;
import dev.semaweave.program.PortableProgram;
import dev.semaweave.program.PortableProgramCodec;
import dev.semaweave.program.PortableProgramCodecs;
import dev.semaweave.program.PortablePrograms;
import dev.semaweave.program.ProgramNode;
import dev.semaweave.program.ProgramStructuralException;
import dev.semaweave.program.ReadOnlyBytes;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;

/** Deterministic, complete inventory of formal model programs for one render target. */
public final class ModelProgramInventory {
    public static final String LOWERING_ABI = AbiVersion.CACHE_ANIMATION + ":program-source-path-v5-effects";
    private static final byte[] KEY_DOMAIN =
        ("ysm:program-key:" + AbiVersion.CACHE_ANIMATION + "\0").getBytes(StandardCharsets.UTF_8);
    private static final PortableProgramCodec CODEC = PortableProgramCodecs.v1();
    private static final EncodedProgram FALLBACK_F32 = encode(ProgramNode.F32.of(0));
    private static final EncodedProgram FALLBACK_BOOL = encode(new ProgramNode.Bool(false));
    private static final EncodedProgram FALLBACK_UNSET = encode(new ProgramNode.Unset());

    private ModelProgramInventory() {}

    public static Result collect(String targetId, ModelDataProto model, StringDataProto strings, SettingsProto settings)
        throws InventoryException {
        return collect(targetId, model, strings, settings, MolangEventCatalog.production());
    }

    public static Result collect(String targetId, ModelDataProto model, StringDataProto strings, SettingsProto settings,
        MolangEventCatalog eventCatalog) throws InventoryException {
        return collect(targetId, ExpressionSet.MAIN, model, strings, settings, eventCatalog);
    }

    public static Result collect(String targetId, ExpressionSet set, ModelDataProto model, StringDataProto strings,
        SettingsProto settings, MolangEventCatalog eventCatalog) throws InventoryException {
        return prepare(targetId, set, model, strings, settings, eventCatalog).collect();
    }

    /** Traverses formal locations and keys without decoding executable entries. */
    public static List<LocatedProgram> locate(String targetId, ModelDataProto model, StringDataProto strings,
        SettingsProto settings) throws InventoryException {
        return locate(targetId, model, strings, settings, MolangEventCatalog.production());
    }

    public static List<LocatedProgram> locate(String targetId, ModelDataProto model, StringDataProto strings,
        SettingsProto settings, MolangEventCatalog eventCatalog) throws InventoryException {
        return locate(targetId, ExpressionSet.MAIN, model, strings, settings, eventCatalog);
    }

    public static List<LocatedProgram> locate(String targetId, ExpressionSet set, ModelDataProto model,
        StringDataProto strings, SettingsProto settings, MolangEventCatalog eventCatalog) throws InventoryException {
        return prepare(targetId, set, model, strings, settings, eventCatalog).locations();
    }

    /** Enumerates formal sources for cold compilation, manifest verification and offline tooling. */
    public static Prepared prepare(String targetId, ExpressionSet set, ModelDataProto model, StringDataProto strings,
        SettingsProto settings, MolangEventCatalog eventCatalog) throws InventoryException {
        return prepare(targetId, set, model, strings, settings, eventCatalog, null);
    }

    public static Prepared prepare(String targetId, ExpressionSet set, ModelDataProto model, StringDataProto strings,
        SettingsProto settings, MolangEventCatalog eventCatalog, DefaultAnimationRuntime.BorrowedSource borrowed)
        throws InventoryException {
        return prepare(TaskContext.NONE, targetId, set, model, strings, settings, eventCatalog, borrowed);
    }

    public static Prepared prepare(TaskContext task, String targetId, ExpressionSet set, ModelDataProto model,
        StringDataProto strings, SettingsProto settings, MolangEventCatalog eventCatalog,
        DefaultAnimationRuntime.BorrowedSource borrowed) throws InventoryException {
        Objects.requireNonNull(targetId, "targetId");
        Objects.requireNonNull(model, "model");
        task.checkCancelled();
        var collector = new Collector(targetId, set, eventCatalog);
        collector.model(task, model);
        if (strings != null) {
            collector.strings(strings);
        }
        if (borrowed != null) {
            collector.borrowed(task, borrowed);
        }
        if (settings != null && set == ExpressionSet.MAIN) {
            collector.settings(settings);
        }
        return collector.finish(task);
    }

    public static final class Prepared {
        private final Collector collector;
        private final List<LocatedCandidate> candidates;

        private Prepared(Collector collector, List<LocatedCandidate> candidates) {
            this.collector = collector;
            this.candidates = List.copyOf(candidates);
        }

        public List<LocatedProgram> locations() {
            return candidates.stream().map(LocatedCandidate::location).toList();
        }

        public int size() {
            return candidates.size();
        }

        /** Keeps encoded Roaming references even when static analysis later drops their statement. */
        public RoamingSlots addDecodedTo(TaskContext task, CompilationUnit.Builder builder) throws InventoryException {
            var local = new TreeMap<LocalName, String>(Comparator.comparing(LocalName::name));
            var all = new TreeMap<LocalName, String>(Comparator.comparing(LocalName::name));
            for (var entry : candidates) {
                task.checkCancelled();
                var candidate = entry.candidate();
                var facts = candidate.facts(candidate.borrowed() ? all : local);
                builder.addDecodedProgram(entry.source(facts), facts.decoded());
            }
            all.putAll(local);
            all.forEach(builder::addRoamingInstanceSlot);
            return new RoamingSlots(List.copyOf(local.values()), List.copyOf(all.values()));
        }

        public List<String> roamingFields() throws InventoryException {
            var slots = new TreeMap<LocalName, String>(Comparator.comparing(LocalName::name));
            for (var entry : candidates) {
                var candidate = entry.candidate();
                try {
                    var input = EncodedProgramMapper.decode(candidate.proto(), CODEC);
                    visit(candidate.lower(input.program()), node -> collectRoamingSlot(node, slots));
                } catch (ProgramStructuralException | IllegalArgumentException failure) {
                    throw candidate.invalidProgram(failure);
                }
            }
            return List.copyOf(new java.util.TreeSet<>(slots.values()));
        }

        public Result collect() throws InventoryException {
            var pending = new ArrayList<Pending>(candidates.size());
            var roamingSlots = new TreeMap<LocalName, String>(Comparator.comparing(LocalName::name));
            for (var entry : candidates) {
                var candidate = entry.candidate();
                var facts = candidate.facts(roamingSlots);
                var location = entry.location();
                var source = entry.source(facts);
                pending.add(new Pending(source, location.location(),
                    manifest(collector.targetId, candidate.role(), candidate.location(), candidate.discriminator(),
                        location.key(), facts.signature(), fallback(candidate.role()),
                        referencedSymbols(facts.decoded()), candidate.eventRoute(), candidate.eventOrder())));
            }
            return new Result(pending.stream().map(Pending::source).toList(),
                pending.stream().map(value -> new ProgramBinding(value.location(), value.source())).toList(),
                pending.stream().map(Pending::manifest).toList(), collector.rejectedSuffixes, roamingSlots,
                collector.eventCatalog.fingerprint(),
                new Counts(collector.literals + collector.sourceCandidates, pending.size(), collector.literals,
                    pending.size(), pending.size(), 0, collector.callableEntries, collector.eventEntries,
                    collector.rejectedSuffixes.size()));
        }
    }

    public record RoamingSlots(List<String> local, List<String> all) {
    }

    private record ProgramFacts(EncodedProgram encoded, PortableProgram decoded, ProgramEntrySignature signature) {
    }

    private record Candidate(ProgramProto proto, ProgramRole role, String location, String discriminator,
        String callable, MolangEventCatalog.Route eventRoute, int eventOrder, boolean borrowed,
        Map<String, String> functions) {
        private ProgramFacts facts(Map<LocalName, String> roaming) throws InventoryException {
            try {
                var input = EncodedProgramMapper.decode(proto, CODEC);
                var encoded = input.encoded();
                var program = lower(input.program());
                if (program != input.program()) {
                    encoded = CODEC.encode(program);
                }
                var locals = collectNames(program, roaming);
                return new ProgramFacts(encoded, program, role.signature(callable, locals));
            } catch (ProgramStructuralException | IllegalArgumentException failure) {
                throw invalidProgram(failure);
            }
        }

        private PortableProgram lower(PortableProgram program) throws InventoryException, ProgramStructuralException {
            try {
                return eventRoute == null && functions.isEmpty() ? program
                    : deriveProgram(program, eventRoute == null ? null : eventRoute.role(), functions);
            } catch (InventoryException failure) {
                throw invalidProgram(failure);
            }
        }

        private InventoryException invalidProgram(Exception failure) {
            return new InventoryException("Invalid Molang expression at " + location, failure);
        }
    }

    private record LocatedCandidate(Candidate candidate, LocatedProgram location) {
        ProgramSource source(ProgramFacts facts) {
            return new ProgramSource(location.key(), facts.encoded(), facts.signature(), Optional.empty(),
                new DiagnosticLocation(location.location().diagnostic()), candidate.role().entryPermissions());
        }
    }

    public record Counts(int candidates, int executables, int literals, int programs, int fallbacks, int failures,
        int callableEntries, int eventEntries, int rejectedSuffixes) {
    }

    public record ManifestEntry(String location, ProgramRole role, String classifier, String keyHex, String keySha256,
        String signature, String fallback, List<String> referencedSymbols, String loweringResult, String entryKind,
        String routeId, String payload, String result, int maximumArguments, String handlerSelection, int handlerOrder,
        String ordering, String fallbackPolicy, String effectPolicy, String diagnosticPolicy,
        String publicReachability) {
        public ManifestEntry {
            referencedSymbols = List.copyOf(referencedSymbols);
        }
    }

    public record Result(List<ProgramSource> programs, List<ProgramBinding> bindings, List<ManifestEntry> manifest,
        List<RejectedSuffix> rejectedSuffixes, SortedMap<LocalName, String> roamingSlots,
        dev.semaweave.identity.Fingerprint eventCatalogFingerprint, Counts counts) {
        public Result {
            programs = List.copyOf(programs);
            bindings = List.copyOf(bindings);
            manifest = List.copyOf(manifest);
            rejectedSuffixes = List.copyOf(rejectedSuffixes);
            var slots = new TreeMap<LocalName, String>(Comparator.comparing(LocalName::name));
            slots.putAll(roamingSlots);
            roamingSlots = java.util.Collections.unmodifiableSortedMap(slots);
            Objects.requireNonNull(eventCatalogFingerprint, "eventCatalogFingerprint");
        }
    }

    public record RejectedSuffix(String location, String suffix, String diagnostic) {
        public RejectedSuffix {
            Objects.requireNonNull(location, "location");
            Objects.requireNonNull(suffix, "suffix");
            Objects.requireNonNull(diagnostic, "diagnostic");
        }
    }

    public record SemanticLocation(String targetId, ExpressionSet set, String location, ProgramRole role,
        String discriminator, boolean borrowed) {
        public SemanticLocation(String targetId, String location, ProgramRole role, String discriminator) {
            this(targetId, ExpressionSet.MAIN, location, role, discriminator);
        }

        public SemanticLocation(String targetId, ExpressionSet set, String location, ProgramRole role,
            String discriminator) {
            this(targetId, set, location, role, discriminator, false);
        }

        public ProgramKey key() {
            return ModelProgramInventory.key(targetId, set, role, location, discriminator, borrowed);
        }

        public String diagnostic() {
            return ProgramSourcePath.segment(targetId) + '/' + sourcePath();
        }

        public String sourceInSet() {
            return set.id() + '/' + sourcePath();
        }

        private String sourcePath() {
            return (borrowed ? "default/" : "") + location + (discriminator.isEmpty() ? "" : "/" + discriminator);
        }

        public SemanticLocation {
            Objects.requireNonNull(set, "set");
            if (Objects.requireNonNull(targetId, "targetId").isBlank()) {
                throw new IllegalArgumentException("targetId must not be blank");
            }
            if (Objects.requireNonNull(location, "location").isBlank()) {
                throw new IllegalArgumentException("location must not be blank");
            }
            Objects.requireNonNull(role, "role");
            discriminator = Objects.requireNonNullElse(discriminator, "");
        }
    }

    public record ProgramBinding(SemanticLocation location, ProgramSource source) {
        public ProgramBinding {
            Objects.requireNonNull(location, "location");
            Objects.requireNonNull(source, "source");
        }
    }

    public record LocatedProgram(SemanticLocation location, ProgramKey key, ProgramShape shape) {
        public LocatedProgram {
            Objects.requireNonNull(location, "location");
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(shape, "shape");
        }
    }

    public static final class InventoryException extends Exception {
        public InventoryException(String message) {
            super(message);
        }

        public InventoryException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final class Collector {
        private final String targetId;
        private final ExpressionSet set;
        private final MolangEventCatalog eventCatalog;
        private final ArrayList<Candidate> candidates = new ArrayList<>();
        private final ArrayList<RejectedSuffix> rejectedSuffixes = new ArrayList<>();
        private final HashMap<String, Integer> eventOrders = new HashMap<>();
        private int literals;
        private int sourceCandidates;
        private int callableEntries;
        private int eventEntries;

        private Collector(String targetId, ExpressionSet set, MolangEventCatalog eventCatalog) {
            if (targetId.isBlank()) {
                throw new IllegalArgumentException("targetId must not be blank");
            }
            this.targetId = targetId;
            this.set = Objects.requireNonNull(set, "set");
            this.eventCatalog = Objects.requireNonNull(eventCatalog, "eventCatalog");
        }

        private void model(TaskContext task, ModelDataProto model) throws InventoryException {
            animationFiles(task, model, "", false, Map.of());
            var physics = model.physics().get("main");
            if (set == ExpressionSet.MAIN && physics != null) {
                var sources = physics.sources();
                for (int index = 0; index < sources.size(); index++) {
                    var source = sources.get(index);
                    add(source.program(), ProgramRole.physics(source.quantity()), ProgramSourcePath.physics(index), "",
                        null);
                }
            }
            if (set == ExpressionSet.MAIN && model.hasEffects()) {
                int index = 0;
                for (var effect : model.effectsUnsafe().effects()) {
                    task.checkCancelled();
                    if (effect.hasActive())
                        add(effect.activeUnsafe(), ProgramRole.EFFECT_CONDITION, ProgramSourcePath.effectActive(index),
                            "", null);
                    int field = 0;
                    for (var parameter : EffectPlan.parameters(effect)) {
                        if (!parameter.programs().isEmpty())
                            programs(parameter.programs(), ProgramRole.effectParameter(parameter.typeUnsafe()),
                                ProgramSourcePath.effectParameter(index, field, parameter.phaseUnsafe()));
                        field++;
                    }
                    index++;
                }
            }
            var controllerFiles = new ArrayList<>(model.animationControllers().object2ObjectEntrySet());
            controllerFiles.sort(Comparator.comparing(java.util.Map.Entry::getKey));
            for (var file : controllerFiles) {
                task.checkCancelled();
                controllers(file.getValue(), ProgramSourcePath.controllerFile(file.getKey()));
            }
        }

        private void borrowed(TaskContext task, DefaultAnimationRuntime.BorrowedSource source)
            throws InventoryException {
            var functions = source.functionNames();
            animationFiles(task, source.animationDefinition(), source.namespace(), true, functions);
            if (source.functions() == null)
                return;
            for (var function : source.functions().userFunctions()) {
                var name = function.name();
                sourceCandidates++;
                callableEntries++;
                add(function.body(), ProgramRole.USER_FUNCTION, ProgramSourcePath.borrowedFunction(name), "callable",
                    MolangNames.borrowedUserFunctionSymbol(name), null, -1, true, functions);
            }
        }

        private void animationFiles(TaskContext task, ModelDataProto model, String namespace, boolean borrowed,
            Map<String, String> functions) throws InventoryException {
            var files = new ArrayList<>(model.animationFiles().object2ObjectEntrySet());
            files.sort(Comparator.comparing(java.util.Map.Entry::getKey));
            for (var file : files) {
                animations(task, file.getValue(), ProgramSourcePath.animationFile(namespace, file.getKey()), borrowed,
                    functions);
            }
        }

        private void animations(TaskContext task, AnimationFileProto file, String filePath, boolean borrowed,
            Map<String, String> functions) throws InventoryException {
            for (var animation : file.animations()) {
                task.checkCancelled();
                try {
                    literals +=
                        AnimationPrograms.visit(animation, filePath, (program, role, location, discriminator) -> {
                            sourceCandidates++;
                            add(program, role, location, discriminator, null, null, -1, borrowed, functions);
                        });
                } catch (IllegalArgumentException failure) {
                    throw new InventoryException(
                        "Invalid animation input at " + ProgramSourcePath.animation(filePath, animation.name()),
                        failure);
                }
            }
        }

        private void controllers(AnimationControllerFileProto file, String filePath) throws InventoryException {
            for (var controller : file.controllers()) {
                var controllerPath = ProgramSourcePath.controller(filePath, controller.name());
                for (var state : controller.states()) {
                    var base = ProgramSourcePath.state(controllerPath, state.name());
                    for (var index = 0; index < state.animations().size(); index++) {
                        var value = state.animations().get(index);
                        add(value.condition(), ProgramRole.CONTROLLER_ANIMATION, base + "/animation",
                            ProgramSourcePath.indexedName(value.name(), index), null);
                    }
                    for (var index = 0; index < state.transitions().size(); index++) {
                        var value = state.transitions().get(index);
                        add(value.condition(), ProgramRole.CONTROLLER_TRANSITION, base + "/transition",
                            ProgramSourcePath.indexedName(value.dst(), index), null);
                    }
                    instructions(state.onEntry(), ProgramRole.CONTROLLER_ON_ENTRY, base + "/on-entry");
                    instructions(state.onExit(), ProgramRole.CONTROLLER_ON_EXIT, base + "/on-exit");
                }
            }
        }

        private void instructions(List<ProgramProto> programs, ProgramRole role, String location)
            throws InventoryException {
            for (var index = 0; index < programs.size(); index++) {
                add(programs.get(index), role, location, Integer.toString(index), null);
            }
        }

        private void strings(StringDataProto strings) throws InventoryException {
            for (var function : strings.userFunctions()) {
                var name = function.name();
                var path = ProgramSourcePath.function(name);
                var separator = name.indexOf('@');
                var before = candidates.size();
                sourceCandidates++;
                if (separator != 0) {
                    var callableName = separator < 0 ? name : name.substring(0, separator);
                    add(function.body(), ProgramRole.USER_FUNCTION, path, "callable",
                        MolangNames.userFunctionSymbol(callableName), null, -1, false, Map.of());
                    callableEntries++;
                }
                if (separator >= 0 && separator + 1 < name.length()) {
                    var suffix = name.substring(separator + 1);
                    var normalizedSuffix = MolangEventCatalog.normalizeSuffix(suffix);
                    var order = eventOrders.merge(normalizedSuffix, 1, Integer::sum) - 1;
                    var classification = eventCatalog.classify(normalizedSuffix, order);
                    if (classification instanceof MolangEventCatalog.Classification.Declared declared) {
                        var route = declared.route();
                        if (set == ExpressionSet.FP_ARM && route.role() != ProgramRole.EVENT_CODED_CONTROLLER)
                            continue;
                        add(function.body(), route.role(), path, ProgramSourcePath.indexedName(normalizedSuffix, order),
                            null, route, order, false, Map.of());
                        eventEntries++;
                    } else {
                        var rejected = (MolangEventCatalog.Classification.Rejected)classification;
                        rejectedSuffixes.add(new RejectedSuffix(ProgramSourcePath.segment(targetId) + '/' + path,
                            rejected.suffix(), rejected.diagnostic()));
                    }
                } else if (separator >= 0) {
                    rejectedSuffixes.add(new RejectedSuffix(ProgramSourcePath.segment(targetId) + '/' + path, "",
                        "unknown-event-suffix:v2:"));
                }
                // An unrecognized event without a callable name still carries a formal program.
                if (set == ExpressionSet.MAIN && candidates.size() == before) {
                    try {
                        EncodedProgramMapper.fromProto(function.body(), CODEC);
                    } catch (ProgramStructuralException failure) {
                        throw new InventoryException("Invalid Molang expression at " + path, failure);
                    }
                }
            }
        }

        private void settings(SettingsProto settings) throws InventoryException {
            for (var buttonIndex = 0; buttonIndex < settings.extraAnimationButtons().size(); buttonIndex++) {
                var button = settings.extraAnimationButtons().get(buttonIndex);
                for (var formIndex = 0; formIndex < button.configForms().size(); formIndex++) {
                    var form = button.configForms().get(formIndex);
                    var route = new ConfigActionRoute(button.id(), formIndex);
                    var base = route.location();
                    var bool = form.type().equals("checkbox");
                    var f32 = form.type().equals("range") || form.type().equals("radio");
                    if (!bool && !f32) {
                        throw new InventoryException("unknown config form type at " + base);
                    }
                    add(form.readProgram(), bool ? ProgramRole.CONFIG_READ_BOOL : ProgramRole.CONFIG_READ_F32, base,
                        "read", null);
                    add(form.writeProgram(), bool ? ProgramRole.CONFIG_WRITE_BOOL : ProgramRole.CONFIG_WRITE_F32, base,
                        "write", null);
                    for (var labelIndex = 0; labelIndex < form.labels().size(); labelIndex++) {
                        var label = form.labels().get(labelIndex);
                        add(label.actionProgram(), ProgramRole.CONFIG_LABEL_ACTION, route.labelLocation(),
                            route.labelDiscriminator(label.name(), labelIndex), null);
                    }
                }
            }
        }

        private void programs(Iterable<ProgramProto> programs, ProgramRole role, String location)
            throws InventoryException {
            var index = 0;
            for (var program : programs) {
                add(program, role, location, Integer.toString(index++), null);
            }
        }

        private void add(ProgramProto proto, ProgramRole role, String location, String discriminator, String callable)
            throws InventoryException {
            sourceCandidates++;
            add(proto, role, location, discriminator, callable, null, -1, false, Map.of());
        }

        private void add(ProgramProto proto, ProgramRole role, String location, String discriminator, String callable,
            MolangEventCatalog.Route eventRoute, int eventOrder, boolean borrowed, Map<String, String> functions) {
            candidates.add(new Candidate(proto, role, location, discriminator, callable, eventRoute, eventOrder,
                borrowed, functions));
        }

        private Prepared finish(TaskContext task) throws InventoryException {
            var located = new ArrayList<LocatedCandidate>(candidates.size());
            for (var candidate : candidates) {
                task.checkCancelled();
                var location = new SemanticLocation(targetId, set, candidate.location(), candidate.role(),
                    candidate.discriminator(), candidate.borrowed());
                located.add(new LocatedCandidate(candidate,
                    new LocatedProgram(location, location.key(), candidate.role().shape())));
            }
            located.sort(Comparator.comparing(value -> value.location().key()));
            task.checkCancelled();
            for (int i = 1; i < located.size(); i++) {
                var value = located.get(i);
                if (value.location().key().equals(located.get(i - 1).location().key()))
                    throw new InventoryException("Duplicate Molang expression at " + value.candidate().location());
            }
            return new Prepared(this, located);
        }

    }

    private record Pending(ProgramSource source, SemanticLocation location, ManifestEntry manifest) {
    }

    private static ManifestEntry manifest(String targetId, ProgramRole role, String location, String discriminator,
        ProgramKey key, ProgramEntrySignature signature, EncodedProgram fallback, List<String> referencedSymbols,
        MolangEventCatalog.Route eventRoute, int eventOrder) {
        var bytes = key.canonicalBytes().toByteArray();
        var callable = role == ProgramRole.USER_FUNCTION;
        return new ManifestEntry(targetId + '/' + location, role, role.fallbackClassifier(),
            HexFormat.of().formatHex(bytes), sha256Hex(bytes), signature.toString(),
            role.fallbackClassifier() + ":format=" + fallback.formatId(), referencedSymbols,
            eventRoute == null ? "encoded-program-v1" : "event-derived-program-v2",
            callable ? "CALLABLE" : eventRoute == null ? "PERSISTENT" : "EVENT",
            eventRoute == null ? "" : eventRoute.routeId(), eventRoute == null ? "" : eventRoute.payload(),
            eventRoute == null ? role.shape().name() : eventRoute.result(),
            eventRoute == null ? 0 : eventRoute.maximumArguments(),
            eventRoute == null ? "" : eventRoute.handlerSelection().name(), eventOrder,
            eventRoute == null ? "" : eventRoute.ordering(),
            eventRoute == null ? role.fallbackClassifier() : eventRoute.fallback(),
            eventRoute == null ? "ROLE_DECLARED" : eventRoute.effect(),
            eventRoute == null ? targetId + '/' + location : eventRoute.diagnostic(),
            callable ? "UNIT_LOCAL" : eventRoute == null ? "HOST_BOUND" : eventRoute.publicReachability().name());
    }

    private static PortableProgram deriveProgram(PortableProgram program, ProgramRole role,
        Map<String, String> functions) throws InventoryException, ProgramStructuralException {
        var roots = new ArrayList<ProgramNode>(program.roots().size());
        for (var root : program.roots()) {
            roots.add(eventNode(root, role, functions));
        }
        return PortablePrograms.ofRoots(roots);
    }

    private static ProgramNode eventNode(ProgramNode node, ProgramRole role, Map<String, String> functions)
        throws InventoryException {
        if (node instanceof ProgramNode.Index index && isArgs(index.target())) {
            var rewrittenIndex = eventNode(index.index(), role, functions);
            if (role == ProgramRole.EVENT_PLAYER_UPDATE) {
                return new ProgramNode.Conditional(
                    new ProgramNode.Binary(ProgramNode.BinaryOperator.EQ, rewrittenIndex, ProgramNode.F32.of(0)),
                    argsSymbol(), new ProgramNode.Unset());
            }
            if (role == ProgramRole.EVENT_SYNC) {
                return new ProgramNode.Index(argsSymbol(), rewrittenIndex);
            }
        }
        if (isArgs(node) && role == ProgramRole.EVENT_SYNC) {
            throw new InventoryException("event args list view cannot escape indexed access");
        }
        if (node instanceof ProgramNode.Symbol value) {
            var ref = value.ref();
            if (ref.domain() == ProgramNode.SymbolDomain.USER_FUNCTION && functions.containsKey(ref.name()))
                ref = new ProgramNode.SymbolRef(ref.domain(), functions.get(ref.name()));
            return new ProgramNode.Symbol(ref, value.accessForm(), mapEventNodes(value.arguments(), role, functions));
        }
        if (node instanceof ProgramNode.Member value) {
            return new ProgramNode.Member(eventNode(value.target(), role, functions), value.member());
        }
        if (node instanceof ProgramNode.Index value) {
            return new ProgramNode.Index(eventNode(value.target(), role, functions),
                eventNode(value.index(), role, functions));
        }
        if (node instanceof ProgramNode.Unary value) {
            return new ProgramNode.Unary(value.operator(), eventNode(value.operand(), role, functions));
        }
        if (node instanceof ProgramNode.Binary value) {
            return new ProgramNode.Binary(value.operator(), eventNode(value.left(), role, functions),
                eventNode(value.right(), role, functions));
        }
        if (node instanceof ProgramNode.Math value) {
            return new ProgramNode.Math(value.operator(), mapEventNodes(value.arguments(), role, functions));
        }
        if (node instanceof ProgramNode.Coalesce value) {
            return new ProgramNode.Coalesce(eventNode(value.left(), role, functions),
                eventNode(value.right(), role, functions));
        }
        if (node instanceof ProgramNode.Conditional value) {
            return new ProgramNode.Conditional(eventNode(value.condition(), role, functions),
                eventNode(value.ifTrue(), role, functions), eventNode(value.ifFalse(), role, functions));
        }
        if (node instanceof ProgramNode.Assignment value) {
            if (role != null && containsArgsView(value.target())) {
                throw new InventoryException("event args view is immutable");
            }
            return new ProgramNode.Assignment(eventNode(value.target(), role, functions),
                eventNode(value.value(), role, functions));
        }
        if (node instanceof ProgramNode.Block value) {
            return new ProgramNode.Block(mapEventNodes(value.children(), role, functions));
        }
        if (node instanceof ProgramNode.Control value) {
            if (value.operator() == ProgramNode.ControlOperator.RETURN && role != null
                && role.shape() == ProgramShape.VOID && value.value().isPresent()) {
                return new ProgramNode.Block(List.of(eventNode(value.value().orElseThrow(), role, functions),
                    new ProgramNode.Control(value.operator(), Optional.empty())));
            }
            return new ProgramNode.Control(value.operator(), value.value().isEmpty() ? Optional.empty()
                : Optional.of(eventNode(value.value().orElseThrow(), role, functions)));
        }
        if (node instanceof ProgramNode.Loop value) {
            return new ProgramNode.Loop(eventNode(value.count(), role, functions),
                eventNode(value.body(), role, functions));
        }
        if (node instanceof ProgramNode.ForEach value) {
            return new ProgramNode.ForEach(value.local(), eventNode(value.iterable(), role, functions),
                eventNode(value.body(), role, functions));
        }
        if (node instanceof ProgramNode.WithContext value) {
            return new ProgramNode.WithContext(eventNode(value.subject(), role, functions),
                eventNode(value.body(), role, functions));
        }
        return node;
    }

    private static List<ProgramNode> mapEventNodes(List<ProgramNode> nodes, ProgramRole role,
        Map<String, String> functions) throws InventoryException {
        var result = new ArrayList<ProgramNode>(nodes.size());
        for (var node : nodes) {
            result.add(eventNode(node, role, functions));
        }
        return List.copyOf(result);
    }

    private static boolean isArgs(ProgramNode node) {
        return node instanceof ProgramNode.Symbol symbol && symbol.ref().domain() == ProgramNode.SymbolDomain.LOCAL
            && symbol.ref().name().equals("args") && symbol.accessForm() == ProgramNode.AccessForm.READ;
    }

    private static boolean containsArgsView(ProgramNode node) {
        return isArgs(node) || node instanceof ProgramNode.Index index && isArgs(index.target());
    }

    private static ProgramNode.Symbol argsSymbol() {
        return new ProgramNode.Symbol(new ProgramNode.SymbolRef(ProgramNode.SymbolDomain.LOCAL, "args"),
            ProgramNode.AccessForm.READ, List.of());
    }

    private static ProgramKey key(String targetId, ExpressionSet set, ProgramRole role, String location,
        String discriminator, boolean borrowed) {
        var separator = location.indexOf('/');
        if (separator <= 0 || separator == location.length() - 1) {
            throw new IllegalArgumentException("program location must contain asset domain and structural locator");
        }
        var canonical = new ByteArrayOutputStream();
        canonical.writeBytes(KEY_DOMAIN);
        append(canonical, targetId);
        append(canonical, set.id());
        var domain = location.substring(0, separator);
        append(canonical, borrowed ? "borrowed-" + domain : domain);
        append(canonical, location.substring(separator + 1));
        append(canonical, role.name());
        append(canonical, discriminator);
        var bytes = canonical.toByteArray();
        return new ProgramKey(ReadOnlyBytes.copyOf(bytes));
    }

    private static void append(ByteArrayOutputStream output, String value) {
        var bytes = value.getBytes(StandardCharsets.UTF_8);
        output.write(bytes.length >>> 24);
        output.write(bytes.length >>> 16);
        output.write(bytes.length >>> 8);
        output.write(bytes.length);
        output.writeBytes(bytes);
    }

    private static EncodedProgram fallback(ProgramRole role) {
        return switch (role.shape()) {
            case F32 -> FALLBACK_F32;
            case BOOLEAN -> FALLBACK_BOOL;
            case USER_FUNCTION -> FALLBACK_F32;
            case VALUE, VOID -> FALLBACK_UNSET;
        };
    }

    private static EncodedProgram encode(ProgramNode node) {
        try {
            return CODEC.encode(PortablePrograms.ofRoots(List.of(node)));
        } catch (ProgramStructuralException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    private static List<LocalName> collectNames(PortableProgram program, Map<LocalName, String> roaming) {
        var names = new java.util.TreeSet<String>();
        visit(program, node -> {
            if (node instanceof ProgramNode.Symbol symbol && symbol.ref().domain() == ProgramNode.SymbolDomain.LOCAL) {
                names.add(symbol.ref().name());
            } else if (node instanceof ProgramNode.ForEach loop
                && loop.local().domain() == ProgramNode.SymbolDomain.LOCAL) {
                names.add(loop.local().name());
            } else {
                collectRoamingSlot(node, roaming);
            }
        });
        return names.stream().map(LocalName::new).toList();
    }

    private static void collectRoamingSlot(ProgramNode node, Map<LocalName, String> result) {
        if (node instanceof ProgramNode.Symbol symbol && symbol.ref().domain() == ProgramNode.SymbolDomain.INSTANCE
            && com.elfmcys.ysm.api.molang.MolangNames.isReservedRoamingSlot(symbol.ref().name())) {
            var member = com.elfmcys.ysm.api.molang.MolangNames.roamingMember(symbol.ref().name());
            result.putIfAbsent(new LocalName(symbol.ref().name()), member);
        }
    }

    private static List<String> referencedSymbols(PortableProgram program) {
        var values = new java.util.TreeSet<String>();
        visit(program, node -> {
            if (node instanceof ProgramNode.Symbol symbol) {
                values.add(symbol.ref().domain().name() + ':' + symbol.ref().name() + ':' + symbol.accessForm().name());
            }
        });
        return List.copyOf(values);
    }

    private static void visit(PortableProgram program, java.util.function.Consumer<ProgramNode> consumer) {
        var pending = new ArrayDeque<ProgramNode>();
        pending.addAll(program.roots());
        while (!pending.isEmpty()) {
            var node = pending.removeLast();
            consumer.accept(node);
            if (node instanceof ProgramNode.Symbol value)
                pending.addAll(value.arguments());
            else if (node instanceof ProgramNode.Member value)
                pending.add(value.target());
            else if (node instanceof ProgramNode.Index value) {
                pending.add(value.target());
                pending.add(value.index());
            } else if (node instanceof ProgramNode.Unary value)
                pending.add(value.operand());
            else if (node instanceof ProgramNode.Binary value) {
                pending.add(value.left());
                pending.add(value.right());
            } else if (node instanceof ProgramNode.Math value) {
                pending.addAll(value.arguments());
            } else if (node instanceof ProgramNode.Coalesce value) {
                pending.add(value.left());
                pending.add(value.right());
            } else if (node instanceof ProgramNode.Conditional value) {
                pending.add(value.condition());
                pending.add(value.ifTrue());
                pending.add(value.ifFalse());
            } else if (node instanceof ProgramNode.Assignment value) {
                pending.add(value.target());
                pending.add(value.value());
            } else if (node instanceof ProgramNode.Block value)
                pending.addAll(value.children());
            else if (node instanceof ProgramNode.Control value)
                value.value().ifPresent(pending::add);
            else if (node instanceof ProgramNode.Loop value) {
                pending.add(value.count());
                pending.add(value.body());
            } else if (node instanceof ProgramNode.ForEach value) {
                pending.add(value.iterable());
                pending.add(value.body());
            } else if (node instanceof ProgramNode.WithContext value) {
                pending.add(value.subject());
                pending.add(value.body());
            }
        }
    }

    private static String sha256Hex(byte[] bytes) {
        return HexFormat.of().formatHex(sha256().digest(bytes));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException failure) {
            throw new AssertionError(failure);
        }
    }
}
