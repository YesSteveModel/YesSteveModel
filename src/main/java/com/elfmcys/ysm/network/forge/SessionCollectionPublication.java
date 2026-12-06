package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.model.ModelRuntime;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogRecord;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.HierarchyPath;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelPackDescriptor;
import com.elfmcys.ysm.model.session.client.RemoteCatalogPublication;
import com.elfmcys.ysm.model.session.client.RemoteCatalogPublication.Change;
import com.elfmcys.ysm.model.session.client.state.PublicationEntry;
import com.elfmcys.ysm.model.session.client.state.RemotePublicationSnapshot;
import com.elfmcys.ysm.model.session.server.ServerModelSession;
import com.elfmcys.ysm.network.ProtocolBuffer;
import com.elfmcys.ysm.network.frame.FrameCodec;
import com.elfmcys.ysm.network.protocol.ProtocolMessages;
import com.elfmcys.ysm.proto.network.CatalogCollectionOperationProto;
import com.elfmcys.ysm.proto.network.CatalogPublicationProto;
import com.elfmcys.ysm.proto.network.CollectionOperationType;
import com.elfmcys.ysm.proto.network.DefaultAnimationProto;
import com.elfmcys.ysm.proto.network.DefaultAnimationCollectionOperationProto;
import com.elfmcys.ysm.proto.network.GrantCollectionOperationProto;
import com.elfmcys.ysm.proto.network.PackPresentationProto;
import com.elfmcys.ysm.proto.network.PackPresentationCollectionOperationProto;
import com.elfmcys.ysm.proto.network.PackTranslationProto;
import com.elfmcys.ysm.proto.network.SessionDeltaFragmentProto;
import com.elfmcys.ysm.proto.network.SessionFullFragmentProto;
import com.elfmcys.ysm.util.ProtoBytes;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import org.jetbrains.annotations.Nullable;
import us.hebi.quickbuf.ProtoMessage;
import us.hebi.quickbuf.ProtoSink;

/** Encodes and assembles model-session collection transfers. */
final class SessionCollectionPublication {
    static final Limits PROTOCOL_LIMITS = new Limits(65_536, 128L * 1024 * 1024, 16_384, 16_384, 4_096, 4_096);

    private SessionCollectionPublication() {}

    static RemotePublicationSnapshot view(ServerModelSession.AuthoritySnapshot authority,
        Map<String, Hash256> animations) {
        var entries = authority.catalog().byModelId().values().stream().map(value -> entry(value, authority)).toList();
        var packs = authority.catalog().packs().stream().map(SessionCollectionPublication::wirePack).sorted().toList();
        return new RemotePublicationSnapshot(entries, authority.grants(), packs, animations);
    }

    static List<SessionFullFragmentProto> fullFragments(ServerModelSession.AuthoritySnapshot authority,
        long transferId) {
        return fullFragments(authority, transferId, defaultAnimations());
    }

    static List<SessionFullFragmentProto> fullFragments(ServerModelSession.AuthoritySnapshot authority, long transferId,
        Map<String, Hash256> animations) {
        return fullFragments(view(authority, animations), transferId);
    }

    static List<SessionFullFragmentProto> fullFragments(RemotePublicationSnapshot view, long transferId) {
        return fullParts(view, transferId, true).fragments();
    }

    private static PublicationParts<SessionFullFragmentProto> fullParts(RemotePublicationSnapshot view, long transferId,
        boolean retain) {
        var parts =
            new PublicationParts<>(transferId, ProtocolMessages.SESSION_FULL_FRAGMENT_ID, Part::fullFragment, retain);
        view.entries().values().stream().sorted(Comparator.comparing(PublicationEntry::modelId))
            .forEach(value -> parts.add(catalogEntry(full(), value)));
        if (view.entries().isEmpty())
            parts.add(Part.catalog(CatalogCollectionOperationProto.newBuilder().setOpType(full()).build()));
        view.grants().stream().sorted().forEach(id -> parts.add(grant(full(), id)));
        if (view.grants().isEmpty())
            parts.add(Part.grants(GrantCollectionOperationProto.newBuilder().setOpType(full()).build()));
        view.packs().stream().sorted().forEach(value -> parts.add(packEntry(full(), value)));
        if (view.packs().isEmpty())
            parts.add(Part.packs(PackPresentationCollectionOperationProto.newBuilder().setOpType(full()).build()));
        view.defaultAnimations().entrySet().stream().sorted((left, right) -> compareUtf8(left.getKey(), right.getKey()))
            .forEach(
                animation -> parts
                    .add(Part.animations(DefaultAnimationCollectionOperationProto
                        .newBuilder().setOpType(full()).addEntries(DefaultAnimationProto.newBuilder()
                            .setName(animation.getKey()).setHash(ProtoBytes.wrap(animation.getValue())).build())
                        .build())));
        if (view.defaultAnimations().isEmpty())
            parts.add(Part.animations(DefaultAnimationCollectionOperationProto.newBuilder().setOpType(full()).build()));
        parts.finish();
        return parts;
    }

    static List<? extends ProtoMessage<?>> activeFragments(ServerModelSession.CatalogTransition transition,
        long transferId) {
        var animations = defaultAnimations();
        return activeFragments(view(transition.previous(), animations), view(transition.current(), animations),
            transferId);
    }

    static List<? extends ProtoMessage<?>> activeFragments(RemotePublicationSnapshot previous,
        RemotePublicationSnapshot current, long transferId) {
        return activeParts(previous, current, transferId, true).fragments();
    }

    /** Applies the same capacity checks without retaining the encoded sequence. */
    static boolean deliverableChange(RemotePublicationSnapshot previous, RemotePublicationSnapshot current,
        long transferId) {
        return activeParts(previous, current, transferId, false).hasParts();
    }

    private static PublicationParts<?> activeParts(RemotePublicationSnapshot previous,
        RemotePublicationSnapshot current, long transferId, boolean retain) {
        try {
            return deltaParts(previous, current, transferId, retain);
        } catch (PublicationCapacityExceeded exceeded) {
            return fullParts(current, transferId, retain);
        }
    }

    static List<SessionDeltaFragmentProto> deltaFragments(ServerModelSession.CatalogTransition transition,
        long transferId) {
        return deltaFragments(view(transition.previous(), Map.of()), view(transition.current(), Map.of()), transferId);
    }

    static List<SessionDeltaFragmentProto> deltaFragments(RemotePublicationSnapshot previous,
        RemotePublicationSnapshot current, long transferId) {
        return deltaParts(previous, current, transferId, true).fragments();
    }

    private static PublicationParts<SessionDeltaFragmentProto> deltaParts(RemotePublicationSnapshot previous,
        RemotePublicationSnapshot current, long transferId, boolean retain) {
        var parts =
            new PublicationParts<>(transferId, ProtocolMessages.SESSION_DELTA_FRAGMENT_ID, Part::deltaFragment, retain);
        previous.entries().keySet().stream().filter(id -> !current.entries().containsKey(id)).sorted()
            .forEach(id -> parts.add(catalogRemoval(id)));
        current.entries().values().stream().filter(value -> !value.equals(previous.entries().get(value.modelId())))
            .sorted(Comparator.comparing(PublicationEntry::modelId))
            .forEach(value -> parts.add(catalogEntry(add(), value)));
        previous.grants().stream().filter(id -> !current.grants().contains(id)).sorted()
            .forEach(id -> parts.add(grant(remove(), id)));
        current.grants().stream().filter(id -> !previous.grants().contains(id)).sorted()
            .forEach(id -> parts.add(grant(add(), id)));
        var beforePacks = packsByHierarchy(previous.packs());
        var currentPacks = packsByHierarchy(current.packs());
        beforePacks.keySet().stream().filter(path -> !currentPacks.containsKey(path))
            .sorted(SessionCollectionPublication::compareUtf8).forEach(path -> parts.add(packRemoval(path)));
        currentPacks.values().stream().filter(value -> !value.equals(beforePacks.get(value.hierarchy()))).sorted()
            .forEach(value -> parts.add(packEntry(add(), value)));
        if (!previous.defaultAnimations().equals(current.defaultAnimations()))
            throw new IllegalArgumentException("Default animation contract changed within an ACTIVE session");
        parts.finish();
        return parts;
    }

    static List<SessionDeltaFragmentProto> authorityDeltaFragments(ServerModelSession.AuthoritySnapshot authority,
        long transferId) {
        var parts =
            new PublicationParts<>(transferId, ProtocolMessages.SESSION_DELTA_FRAGMENT_ID, Part::deltaFragment, true);
        authority.catalog().byModelId().entrySet().stream().sorted(Map.Entry.comparingByKey())
            .forEach(value -> parts.add(catalogEntry(add(), entry(value.getValue(), authority))));
        parts.add(Part.grants(GrantCollectionOperationProto.newBuilder().setOpType(clear()).build()));
        authority.grants().stream().sorted().forEach(id -> parts.add(grant(add(), id)));
        parts.finish();
        return parts.fragments();
    }

    private static Part catalogEntry(CollectionOperationType operation, PublicationEntry value) {
        return Part.catalog(
            CatalogCollectionOperationProto.newBuilder().setOpType(operation).addEntries(publication(value)).build());
    }

    private static Part catalogRemoval(ModelId id) {
        return Part.catalog(
            CatalogCollectionOperationProto.newBuilder().setOpType(remove()).addModelIds(id.toString()).build());
    }

    private static Part grant(CollectionOperationType operation, ModelId id) {
        return Part
            .grants(GrantCollectionOperationProto.newBuilder().setOpType(operation).addModelIds(id.toString()).build());
    }

    private static Part packEntry(CollectionOperationType operation, ModelPackDescriptor value) {
        return Part.packs(
            PackPresentationCollectionOperationProto.newBuilder().setOpType(operation).addEntries(pack(value)).build());
    }

    private static Part packRemoval(String path) {
        return Part.packs(
            PackPresentationCollectionOperationProto.newBuilder().setOpType(remove()).addHierarchyPaths(path).build());
    }

    static Map<String, Hash256> defaultAnimations() {
        return ModelRuntime.system().builtinContract().animationPayloadHashes();
    }

    static final class Receiver {
        private final Limits limits;
        private long highWater;
        private Transfer active;

        Receiver() {
            this(PROTOCOL_LIMITS);
        }

        Receiver(Limits limits) {
            this.limits = Objects.requireNonNull(limits, "limits");
        }

        Result acceptFull(SessionFullFragmentProto message) {
            try {
                return accept(true, message.transferId(), message.sequence(), message.finalFragment(),
                    message.getSerializedSize(), parseFull(message));
            } catch (IOException | RuntimeException invalid) {
                active = null;
                return Result.invalidWire(invalid);
            }
        }

        Result acceptDelta(SessionDeltaFragmentProto message) {
            try {
                return accept(false, message.transferId(), message.sequence(), message.finalFragment(),
                    message.getSerializedSize(), parseDelta(message));
            } catch (IOException | RuntimeException invalid) {
                active = null;
                return Result.invalidWire(invalid);
            }
        }

        private Result accept(boolean fullTransfer, long transferId, int sequence, boolean finalFragment,
            int decodedBytes, Operation operation) throws IOException {
            requireTransferId(transferId);
            if (sequence < 0 || sequence >= limits.fragments()) {
                throw new IOException("Publication sequence cannot have bounded coverage");
            }
            if (active == null) {
                if (highWater == 0) {
                    if (!fullTransfer || transferId != 1) {
                        throw new IOException("First publication must be full transfer 1");
                    }
                } else if (Long.compareUnsigned(transferId, highWater) <= 0) {
                    throw new IOException("Publication ID is not strictly increasing");
                }
                active = new Transfer(transferId, fullTransfer, limits);
                highWater = transferId;
            } else if (active.transferId != transferId || active.fullTransfer != fullTransfer) {
                throw new IOException("Publication transfer overlaps another owner");
            }
            var completed = active.accept(sequence, finalFragment, decodedBytes, operation);
            if (!completed) {
                return Result.pending();
            }
            var transfer = active;
            active = null;
            var operations = transfer.orderedOperations();
            validateCanonical(operations, fullTransfer);
            return Result.complete(
                new RemoteCatalogPublication(fullTransfer, operations.stream().map(Operation::value).toList()));
        }
    }

    private static Operation parseFull(SessionFullFragmentProto fragment) throws IOException {
        if (fragment.hasCatalog()) {
            return parseCatalog(fragment.catalog(), true);
        } else if (fragment.hasGrants()) {
            return parseGrants(fragment.grants(), true);
        } else if (fragment.hasPackPresentations()) {
            return parsePacks(fragment.packPresentations(), true);
        } else if (fragment.hasDefaultAnimations()) {
            return parseAnimations(fragment.defaultAnimations(), true);
        }
        throw new IOException("Session full fragment has no collection part");
    }

    private static Operation parseDelta(SessionDeltaFragmentProto fragment) throws IOException {
        if (fragment.hasCatalog()) {
            return parseCatalog(fragment.catalog(), false);
        } else if (fragment.hasGrants()) {
            return parseGrants(fragment.grants(), false);
        } else if (fragment.hasPackPresentations()) {
            return parsePacks(fragment.packPresentations(), false);
        } else if (fragment.hasDefaultAnimations()) {
            return parseAnimations(fragment.defaultAnimations(), false);
        }
        throw new IOException("Session delta fragment has no collection part");
    }

    private static Operation parseCatalog(CatalogCollectionOperationProto source, boolean fullTransfer)
        throws IOException {
        var change = change(source.opType(), fullTransfer);
        requirePayload(change, source.entries().size(), source.modelIds().size());
        var entries = new ArrayList<PublicationEntry>(source.entries().size());
        for (var value : source.entries()) {
            entries.add(readPublication(value));
        }
        var hashes = new ArrayList<ModelId>(source.modelIds().size());
        for (var value : source.modelIds()) {
            hashes.add(modelId(value));
        }
        var keys =
            change == Change.REMOVE ? List.copyOf(hashes) : entries.stream().map(PublicationEntry::modelId).toList();
        requireStrictOrder(keys, ModelId::compareTo, "catalog model ids");
        return new Operation(CollectionKind.CATALOG, keys,
            new RemoteCatalogPublication.Catalog(change, entries, hashes));
    }

    private static Operation parseGrants(GrantCollectionOperationProto source, boolean fullTransfer)
        throws IOException {
        var change = change(source.opType(), fullTransfer);
        var count = source.modelIds().size();
        requirePayload(change, change == Change.REMOVE ? 0 : count, change == Change.REMOVE ? count : 0);
        var hashes = new ArrayList<ModelId>(source.modelIds().size());
        for (var value : source.modelIds()) {
            hashes.add(modelId(value));
        }
        requireStrictOrder(hashes, ModelId::compareTo, "grant model ids");
        var grants = new RemoteCatalogPublication.Grants(change, hashes);
        return new Operation(CollectionKind.GRANTS, grants.ids(), grants);
    }

    private static Operation parsePacks(PackPresentationCollectionOperationProto source, boolean fullTransfer)
        throws IOException {
        var change = change(source.opType(), fullTransfer);
        requirePayload(change, source.entries().size(), source.hierarchyPaths().size());
        var entries = new ArrayList<ModelPackDescriptor>(source.entries().size());
        for (var value : source.entries()) {
            entries.add(readPack(value));
        }
        var paths = new ArrayList<String>(source.hierarchyPaths().size());
        for (var value : source.hierarchyPaths()) {
            paths.add(normalizedPackHierarchy(value));
        }
        var keys = change == Change.REMOVE ? List.copyOf(paths)
            : entries.stream().map(ModelPackDescriptor::hierarchy).toList();
        requireStrictOrder(keys, SessionCollectionPublication::compareUtf8, "pack hierarchy paths");
        return new Operation(CollectionKind.PACKS, keys, new RemoteCatalogPublication.Packs(change, entries, paths));
    }

    private static Operation parseAnimations(DefaultAnimationCollectionOperationProto source, boolean fullTransfer)
        throws IOException {
        var change = change(source.opType(), fullTransfer);
        requirePayload(change, source.entries().size(), source.names().size());
        var entries = new ArrayList<RemoteCatalogPublication.Animation>(source.entries().size());
        for (var value : source.entries()) {
            if (value.name().isEmpty()) {
                throw new IOException("Default animation name is empty");
            }
            entries.add(
                new RemoteCatalogPublication.Animation(value.name(), hash(value.hash(), "default animation hash")));
        }
        var names = new ArrayList<String>(source.names().size());
        for (var value : source.names()) {
            if (value.isEmpty()) {
                throw new IOException("Default animation name is empty");
            }
            names.add(value);
        }
        var keys = change == Change.REMOVE ? List.copyOf(names)
            : entries.stream().map(RemoteCatalogPublication.Animation::name).toList();
        requireStrictOrder(keys, SessionCollectionPublication::compareUtf8, "default animation names");
        return new Operation(CollectionKind.ANIMATIONS, keys,
            new RemoteCatalogPublication.Animations(change, entries, names));
    }

    private static Change change(CollectionOperationType type, boolean fullTransfer) throws IOException {
        if (fullTransfer) {
            if (type != full()) {
                throw new IOException("Full publication contains a non-full operation");
            }
            return Change.FULL;
        }
        return switch (type) {
            case ADD -> Change.ADD;
            case REMOVE -> Change.REMOVE;
            case CLEAR -> Change.CLEAR;
            default -> throw new IOException("Delta publication contains an invalid operation");
        };
    }

    private static void requirePayload(Change change, int entryCount, int removeCount) throws IOException {
        switch (change) {
            case FULL -> {
                if (removeCount != 0) {
                    throw new IOException("Full operation contains remove keys");
                }
            }
            case ADD -> {
                if (entryCount == 0 || removeCount != 0) {
                    throw new IOException("Add operation has an invalid payload");
                }
            }
            case REMOVE -> {
                if (entryCount != 0 || removeCount == 0) {
                    throw new IOException("Remove operation has an invalid payload");
                }
            }
            case CLEAR -> {
                if (entryCount != 0 || removeCount != 0) {
                    throw new IOException("Clear operation has an invalid payload");
                }
            }
        }
    }

    private static void validateCanonical(List<Operation> operations, boolean fullTransfer) throws IOException {
        if (operations.isEmpty()) {
            throw new IOException("Session publication is empty");
        }
        var lastCollection = -1;
        var seenCollections = new boolean[CollectionKind.values().length];
        var emptyFull = new boolean[CollectionKind.values().length];
        var nonEmptyFull = new boolean[CollectionKind.values().length];
        var lastChange = new int[CollectionKind.values().length];
        Arrays.fill(lastChange, -1);
        var lastKey = new HashMap<Group, Object>();
        var addKeys = new HashMap<CollectionKind, Set<Object>>();
        var removeKeys = new HashMap<CollectionKind, Set<Object>>();
        var clearSeen = new boolean[CollectionKind.values().length];

        for (var operation : operations) {
            var collection = operation.collection();
            var collectionIndex = collection.ordinal();
            if (collectionIndex < lastCollection) {
                throw new IOException("Collection operations are not canonical");
            }
            lastCollection = collectionIndex;
            seenCollections[collectionIndex] = true;
            if (fullTransfer) {
                if (operation.change() != Change.FULL) {
                    throw new IOException("Full publication contains a delta operation");
                }
                if (operation.keys().isEmpty()) {
                    if (emptyFull[collectionIndex] || nonEmptyFull[collectionIndex]) {
                        throw new IOException("Empty full collection is not singular");
                    }
                    emptyFull[collectionIndex] = true;
                } else {
                    if (emptyFull[collectionIndex]) {
                        throw new IOException("Non-empty full collection has an empty packet");
                    }
                    nonEmptyFull[collectionIndex] = true;
                }
            } else {
                var changeOrder = operation.change().ordinal();
                if (changeOrder < lastChange[collectionIndex]) {
                    throw new IOException("Delta operations are not canonical");
                }
                lastChange[collectionIndex] = changeOrder;
                if (operation.change() == Change.CLEAR) {
                    if (clearSeen[collectionIndex]) {
                        throw new IOException("Delta collection has more than one clear");
                    }
                    clearSeen[collectionIndex] = true;
                } else if (operation.change() == Change.REMOVE && clearSeen[collectionIndex]) {
                    throw new IOException("Clear and remove cannot target the same collection");
                }
                var target =
                    operation.change() == Change.ADD ? addKeys.computeIfAbsent(collection, ignored -> new HashSet<>())
                        : operation.change() == Change.REMOVE
                            ? removeKeys.computeIfAbsent(collection, ignored -> new HashSet<>()) : null;
                if (target != null) {
                    for (var key : operation.keys()) {
                        if (!target.add(key)) {
                            throw new IOException("Delta repeats a natural key");
                        }
                    }
                }
            }
            if (!operation.keys().isEmpty()) {
                var group = new Group(collection, operation.change());
                var previous = lastKey.put(group, operation.keys().get(operation.keys().size() - 1));
                if (previous != null && compareKey(collection, previous, operation.keys().get(0)) >= 0) {
                    throw new IOException("Natural keys are not strictly ascending");
                }
            }
        }
        if (fullTransfer) {
            for (var seen : seenCollections) {
                if (!seen) {
                    throw new IOException("Full publication does not cover every collection");
                }
            }
        } else {
            for (var collection : CollectionKind.values()) {
                var adds = addKeys.getOrDefault(collection, Set.of());
                var removes = removeKeys.getOrDefault(collection, Set.of());
                for (var key : adds) {
                    if (removes.contains(key)) {
                        throw new IOException("Delta adds and removes the same natural key");
                    }
                }
            }
        }
    }

    private static <T> void requireStrictOrder(List<T> values, Comparator<T> comparator, String description)
        throws IOException {
        for (var index = 1; index < values.size(); index++) {
            if (comparator.compare(values.get(index - 1), values.get(index)) >= 0) {
                throw new IOException("Non-canonical " + description);
            }
        }
    }

    private static int compareKey(CollectionKind collection, Object left, Object right) {
        return switch (collection) {
            case CATALOG, GRANTS -> ((ModelId)left).compareTo((ModelId)right);
            case PACKS, ANIMATIONS -> compareUtf8((String)left, (String)right);
        };
    }

    private static int compareUtf8(String left, String right) {
        return Arrays.compareUnsigned(left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8));
    }

    private static void requireTransferId(long transferId) {
        if (transferId == 0) {
            throw new IllegalArgumentException("Publication ID must be unsigned-positive");
        }
    }

    private static CollectionOperationType full() {
        return CollectionOperationType.FULL;
    }

    private static CollectionOperationType add() {
        return CollectionOperationType.ADD;
    }

    private static CollectionOperationType remove() {
        return CollectionOperationType.REMOVE;
    }

    private static CollectionOperationType clear() {
        return CollectionOperationType.CLEAR;
    }

    static Map<String, ModelPackDescriptor> packsByHierarchy(List<ModelPackDescriptor> packs) {
        var result = new HashMap<String, ModelPackDescriptor>();
        packs.forEach(pack -> result.put(pack.hierarchy(), pack));
        return result;
    }

    private static ModelPackDescriptor wirePack(ModelPackDescriptor value) {
        return new ModelPackDescriptor(CatalogRootKind.MODELS, value.hierarchy(), value.name(), value.description(),
            value.translations(), value.coverHash(), value.coverFormat(), value.coverSize());
    }

    private static CatalogPublicationProto publication(PublicationEntry entry) {
        return CatalogPublicationProto.newBuilder().setModelId(entry.modelId().toString())
            .setContainerId(ProtoBytes.wrap(entry.containerId())).setHierarchyPath(entry.path().value())
            .setAccess(entry.access() == CatalogAccess.PUBLIC ? com.elfmcys.ysm.proto.network.CatalogAccess.PUBLIC
                : com.elfmcys.ysm.proto.network.CatalogAccess.AUTHORIZED)
            .setRuntimeContentAllowed(entry.runtimeContentAllowed()).build();
    }

    private static PublicationEntry entry(CatalogRecord record, ServerModelSession.AuthoritySnapshot authority) {
        var content = record.binding().content();
        return new PublicationEntry(
            new ModelFileIdentity(record.entry().modelId(), content.representation().containerId()),
            record.entry().path(), record.entry().access(), authority.runtimeContentAllowed(record.entry().modelId()));
    }

    private static PublicationEntry readPublication(CatalogPublicationProto value) throws IOException {
        var modelId = modelId(value.modelId());
        var containerId = hash(value.containerId(), "catalog container id");
        final HierarchyPath path;
        try {
            path = new HierarchyPath(value.hierarchyPath());
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid catalog hierarchy path", invalid);
        }
        var access = switch (value.access()) {
            case PUBLIC -> CatalogAccess.PUBLIC;
            case AUTHORIZED -> CatalogAccess.AUTHORIZED;
            default -> throw new IOException("Catalog access is unspecified");
        };
        return new PublicationEntry(new ModelFileIdentity(modelId, containerId), path, access,
            value.runtimeContentAllowed());
    }

    private static PackPresentationProto pack(ModelPackDescriptor pack) {
        var encoded = PackPresentationProto.newBuilder().setHierarchyPath(pack.hierarchy()).setDisplayName(pack.name())
            .setDescription(pack.description())
            .setCoverHash(pack.coverHash() == null ? ByteBuffer.allocate(0) : ByteBuffer.wrap(pack.coverHash().bytes()))
            .setCoverFormat(pack.coverFormat()).setCoverSize(pack.coverSize());
        pack.translations().entrySet().stream()
            .sorted(Map.Entry.comparingByKey(SessionCollectionPublication::compareUtf8)).forEach(entry -> {
                var translation = PackTranslationProto.newBuilder().setLocale(entry.getKey());
                var text = entry.getValue();
                if (text.name() != null)
                    translation.setName(text.name());
                if (text.description() != null)
                    translation.setDescription(text.description());
                encoded.addTranslations(translation.build());
            });
        return encoded.build();
    }

    private static ModelPackDescriptor readPack(PackPresentationProto value) throws IOException {
        if (value.coverSize() < 0
            || value.coverHash().remaining() != 0 && value.coverHash().remaining() != Hash256.SIZE) {
            throw new IOException("Invalid pack cover descriptor");
        }
        var coverHash = value.coverHash().remaining() == 0 ? null : hash(value.coverHash(), "pack cover hash");
        var translations = new HashMap<String, ModelPackDescriptor.LocalizedText>();
        String previousLocale = null;
        for (var translation : value.translations()) {
            var locale = translation.locale();
            if (previousLocale != null && compareUtf8(previousLocale, locale) >= 0)
                throw new IOException("Pack translation locales are not strictly increasing");
            translations.put(locale, new ModelPackDescriptor.LocalizedText(translation.name().orElse(null),
                translation.description().orElse(null)));
            previousLocale = locale;
        }
        return new ModelPackDescriptor(CatalogRootKind.MODELS, normalizedPackHierarchy(value.hierarchyPath()),
            value.displayName(), value.description(), translations, coverHash, value.coverFormat(), value.coverSize());
    }

    private static String normalizedPackHierarchy(String value) throws IOException {
        try {
            var normalized =
                new ModelPackDescriptor(CatalogRootKind.MODELS, value, "", "", Map.of(), null, "", 0).hierarchy();
            if (!normalized.equals(value)) {
                throw new IOException("Pack hierarchy path is not canonical");
            }
            return normalized;
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid pack hierarchy path", invalid);
        }
    }

    private static ModelId modelId(String value) throws IOException {
        try {
            return ModelId.parse(value);
        } catch (IllegalArgumentException failure) {
            throw new IOException("Invalid model identity", failure);
        }
    }

    private static Hash256 hash(ByteBuffer bytes, String field) throws IOException {
        if (bytes.remaining() != Hash256.SIZE) {
            throw new IOException("Invalid " + field);
        }
        return new Hash256(ProtoBytes.copy(bytes));
    }

    record Limits(int fragments, long decodedBytes, int catalogRecords, int grantRecords, int packRecords,
        int animationRecords) {
        Limits {
            if (fragments <= 0 || decodedBytes <= 0 || catalogRecords <= 0 || grantRecords <= 0 || packRecords <= 0
                || animationRecords <= 0) {
                throw new IllegalArgumentException("Collection limits must be positive");
            }
        }
    }

    enum Status {
        PENDING, COMPLETE, INVALID_WIRE
    }

    record Result(Status status, RemoteCatalogPublication publication, Throwable cause) {
        private static Result pending() {
            return new Result(Status.PENDING, null, null);
        }

        private static Result complete(RemoteCatalogPublication publication) {
            return new Result(Status.COMPLETE, publication, null);
        }

        private static Result invalidWire(Throwable cause) {
            return new Result(Status.INVALID_WIRE, null, cause);
        }
    }

    private static final class Transfer {
        private final long transferId;
        private final boolean fullTransfer;
        private final Limits limits;
        private final NavigableMap<Integer, Fragment> fragments = new TreeMap<>();
        private final int[] recordCounts = new int[CollectionKind.values().length];
        private Integer finalSequence;
        private long decodedBytes;

        private Transfer(long transferId, boolean fullTransfer, Limits limits) {
            this.transferId = transferId;
            this.fullTransfer = fullTransfer;
            this.limits = limits;
        }

        private boolean accept(int sequence, boolean finalFragment, int fragmentBytes, Operation operation)
            throws IOException {
            var incoming = new Fragment(finalFragment, operation);
            var previous = fragments.get(sequence);
            if (previous != null) {
                if (!previous.equals(incoming)) {
                    throw new IOException("Conflicting publication sequence duplicate");
                }
                return complete();
            }
            if (finalSequence != null && sequence > finalSequence) {
                throw new IOException("Publication sequence is above its final sequence");
            }
            if (finalFragment) {
                if (finalSequence != null && finalSequence != sequence
                    || !fragments.isEmpty() && fragments.lastKey() > sequence) {
                    throw new IOException("Publication has conflicting final coverage");
                }
                finalSequence = sequence;
            }
            var nextBytes = Math.addExact(decodedBytes, fragmentBytes);
            if (nextBytes > limits.decodedBytes()) {
                throw new IOException("Publication exceeds decoded byte limit");
            }
            var collection = operation.collection().ordinal();
            var records = Math.max(1, operation.keys().size());
            var nextRecords = Math.addExact(recordCounts[collection], records);
            if (nextRecords > limitFor(operation.collection(), limits)) {
                throw new IOException("Publication collection exceeds record limit");
            }
            if (fragments.size() >= limits.fragments()) {
                throw new IOException("Publication exceeds fragment limit");
            }
            decodedBytes = nextBytes;
            recordCounts[collection] = nextRecords;
            fragments.put(sequence, incoming);
            return complete();
        }

        private boolean complete() {
            return finalSequence != null && fragments.size() == (long)finalSequence + 1 && fragments.firstKey() == 0
                && fragments.lastKey().equals(finalSequence);
        }

        private List<Operation> orderedOperations() {
            return fragments.values().stream().map(Fragment::operation).toList();
        }
    }

    private static int limitFor(CollectionKind collection, Limits limits) {
        return switch (collection) {
            case CATALOG -> limits.catalogRecords();
            case GRANTS -> limits.grantRecords();
            case PACKS -> limits.packRecords();
            case ANIMATIONS -> limits.animationRecords();
        };
    }

    private enum CollectionKind {
        CATALOG, GRANTS, PACKS, ANIMATIONS
    }

    private record Operation(CollectionKind collection, List<?> keys, RemoteCatalogPublication.Operation value) {
        Change change() {
            return value.change();
        }
    }

    private record Fragment(boolean finalFragment, Operation operation) {
    }

    private record Group(CollectionKind collection, Change change) {
    }

    @FunctionalInterface
    private interface FragmentFactory<M extends ProtoMessage<M>> {
        M build(Part part, long transferId, int sequence, boolean terminal);
    }

    static final class PublicationCapacityExceeded extends IllegalArgumentException {
        PublicationCapacityExceeded(String message) {
            super(message);
        }
    }

    /** With one record per fragment, the sum is independent of the order of the collection operations. */
    static final class PublicationBudget {
        private static final int TERMINAL_BYTES = ProtoSink.computeBoolSize(3, true);
        private final long transferId;
        private final int[] records;
        private int count;
        private long decodedBytes;

        PublicationBudget(long transferId) {
            requireTransferId(transferId);
            this.transferId = transferId;
            records = new int[CollectionKind.values().length];
        }

        PublicationBudget(PublicationBudget source) {
            transferId = source.transferId;
            records = source.records.clone();
            count = source.count;
            decodedBytes = source.decodedBytes;
        }

        void changeMember(ModelId id, @Nullable PublicationEntry before, @Nullable PublicationEntry after,
            boolean grantedBefore, boolean grantedAfter) {
            if (!Objects.equals(before, after))
                addDelta(after == null ? catalogRemoval(id) : catalogEntry(add(), after));
            if (grantedBefore != grantedAfter)
                addDelta(grant(grantedAfter ? add() : remove(), id));
        }

        void changePack(String path, @Nullable ModelPackDescriptor after) {
            addDelta(after == null ? packRemoval(path) : packEntry(add(), after));
        }

        private void addDelta(Part part) {
            account(part.kind(), part.deltaFragment(transferId, count, false).getSerializedSize());
        }

        private void account(CollectionKind kind, int size) {
            if (count >= PROTOCOL_LIMITS.fragments())
                throw new PublicationCapacityExceeded("Model-session publication exceeds fragment limit");
            if (records[kind.ordinal()] >= limitFor(kind, PROTOCOL_LIMITS))
                throw new PublicationCapacityExceeded("Model-session publication exceeds record limit for " + kind);
            if (size > FrameCodec.MAX_DECODED_PROTO_BYTES)
                throw new PublicationCapacityExceeded("Model-session publication fragment exceeds decoded byte limit");
            if (decodedBytes + size + TERMINAL_BYTES > PROTOCOL_LIMITS.decodedBytes())
                throw new PublicationCapacityExceeded("Model-session publication exceeds decoded byte limit");
            decodedBytes += size;
            records[kind.ordinal()]++;
            count++;
        }
    }

    private static final class PublicationParts<M extends ProtoMessage<M>> {
        private final long transferId;
        private final int messageId;
        private final FragmentFactory<M> factory;
        private final PublicationBudget budget;
        private final @Nullable List<M> fragments;
        private @Nullable Part lastPart;
        private @Nullable M lastFragment;

        private PublicationParts(long transferId, int messageId, FragmentFactory<M> factory, boolean retain) {
            this.transferId = transferId;
            this.messageId = messageId;
            this.factory = factory;
            budget = new PublicationBudget(transferId);
            fragments = retain ? new ArrayList<>() : null;
        }

        private void add(Part part) {
            var fragment = factory.build(part, transferId, budget.count, false);
            budget.account(part.kind(), fragment.getSerializedSize());
            if (lastFragment != null)
                checkFrame(lastFragment);
            if (fragments != null)
                fragments.add(fragment);
            lastPart = part;
            lastFragment = fragment;
        }

        private void finish() {
            if (lastPart == null)
                return;
            var terminal = factory.build(lastPart, transferId, budget.count - 1, true);
            checkFrame(terminal);
            if (fragments != null)
                fragments.set(budget.count - 1, terminal);
        }

        private boolean hasParts() {
            return budget.count != 0;
        }

        private List<M> fragments() {
            return List.copyOf(Objects.requireNonNull(fragments));
        }

        private void checkFrame(M fragment) {
            int size = fragment.getSerializedSize();
            if (size > FrameCodec.MAX_DECODED_PROTO_BYTES)
                throw new PublicationCapacityExceeded("Model-session publication fragment exceeds decoded byte limit");
            if (size < FrameCodec.MAX_BODY_BYTES)
                return;
            // A long record may fit a compressed frame. The dispatch worker will encode accepted packets again.
            try (var protobuf = ProtocolBuffer.serialize(fragment); var attachment = ArrayBuffer.allocate(0)) {
                try (var ignored = FrameCodec.encode(messageId, protobuf, attachment)) {
                    // Closing the probe releases the physical frame.
                } catch (IllegalArgumentException exceeded) {
                    throw new PublicationCapacityExceeded(
                        "Model-session publication fragment exceeds frame body limit");
                }
            }
        }
    }

    private record Part(CatalogCollectionOperationProto catalog, GrantCollectionOperationProto grants,
        PackPresentationCollectionOperationProto packs, DefaultAnimationCollectionOperationProto animations) {
        private static Part catalog(CatalogCollectionOperationProto value) {
            return new Part(value, null, null, null);
        }

        private static Part grants(GrantCollectionOperationProto value) {
            return new Part(null, value, null, null);
        }

        private static Part packs(PackPresentationCollectionOperationProto value) {
            return new Part(null, null, value, null);
        }

        private static Part animations(DefaultAnimationCollectionOperationProto value) {
            return new Part(null, null, null, value);
        }

        private SessionFullFragmentProto fullFragment(long transferId, int sequence, boolean terminal) {
            var result = SessionFullFragmentProto.newBuilder().setTransferId(transferId).setSequence(sequence)
                .setFinalFragment(terminal);
            if (catalog != null)
                return result.setCatalog(catalog).build();
            if (grants != null)
                return result.setGrants(grants).build();
            if (packs != null)
                return result.setPackPresentations(packs).build();
            return result.setDefaultAnimations(animations).build();
        }

        private CollectionKind kind() {
            if (catalog != null)
                return CollectionKind.CATALOG;
            if (grants != null)
                return CollectionKind.GRANTS;
            if (packs != null)
                return CollectionKind.PACKS;
            return CollectionKind.ANIMATIONS;
        }

        private SessionDeltaFragmentProto deltaFragment(long transferId, int sequence, boolean terminal) {
            var result = SessionDeltaFragmentProto.newBuilder().setTransferId(transferId).setSequence(sequence)
                .setFinalFragment(terminal);
            if (catalog != null)
                return result.setCatalog(catalog).build();
            if (grants != null)
                return result.setGrants(grants).build();
            return packs != null ? result.setPackPresentations(packs).build()
                : result.setDefaultAnimations(animations).build();
        }
    }
}
