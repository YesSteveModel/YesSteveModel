package com.elfmcys.ysm.natives.storage;

import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.proto.storage.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import static com.elfmcys.ysm.natives.storage.CacheStorageTypes.*;

final class BakeWire {
    private BakeWire() {}

    static CacheLocationProto toProto(Location location) {
        return CacheLocationProto.newBuilder().setFileId(location.fileId()).setInstance(location.instance().toString())
            .build();
    }

    static CacheLocationsProto locations(List<Location> values) {
        StorageWire.checkBatch(values.size());
        var message = CacheLocationsProto.newBuilder();
        for (var value : values)
            message.addRows(toProto(value));
        return message.build();
    }

    static ExactPublicationsProto publications(NativeArtifactIndex.ExactKind kind, Map<String, ExactFile> files) {
        StorageWire.checkBatch(files.size());
        var message = ExactPublicationsProto.newBuilder();
        files.forEach((key, file) -> {
            if ((kind == NativeArtifactIndex.ExactKind.PREVIEW) != file.contentHash().isPresent())
                throw new IllegalArgumentException("Only previews require a content hash");
            var location = CacheLocationProto.newBuilder().setFileId(file.fileId())
                .setInstance(file.location().instance().toString());
            file.contentHash().ifPresent(hash -> location.setContentHash(hash.toString()));
            message.addRows(
                ExactPublicationProto.newBuilder().setKey(StorageWire.key(key)).setFile(location.build()).build());
        });
        return message.build();
    }

    static BakePartitionProto toProto(Partition partition) {
        return BakePartitionProto.newBuilder().setKind(StorageBakeKind.valueOf(partition.kind().name()))
            .setCacheVersion(partition.cacheVersion()).setContainer(partition.container().toString())
            .setBinding(partition.binding()).setPurpose(partition.purpose()).build();
    }

    static BakeKeyProto toProto(BakeKey key) {
        return BakeKeyProto.newBuilder().setPartition(toProto(key.partition())).setExact(key.exact()).setAbi(key.abi())
            .setCapability(key.capability()).setEnginePackage(key.enginePackage()).setCompilation(key.compilation())
            .setFrozen(key.frozen()).build();
    }

    static BakeObjectProto toProto(BakeObject object) {
        return BakeObjectProto.newBuilder().setLocation(toProto(object.location())).setKey(toProto(object.key()))
            .build();
    }

    private static Location location(CacheLocationProto row) {
        return new Location(row.fileId(), UUID.fromString(row.instance()));
    }

    private static ExactFile exactFile(CacheLocationProto row) {
        return new ExactFile(location(row),
            row.contentHash().isEmpty() ? Optional.empty() : Optional.of(Hash256.parse(row.contentHash())));
    }

    static List<ExactFile> exactFiles(StorageReplyProto result) {
        try {
            return result.locations().stream().map(BakeWire::exactFile).toList();
        } catch (IllegalArgumentException invalid) {
            throw StorageWire.invalidValue(invalid);
        }
    }

    static List<Optional<ExactFile>> matches(StorageReplyProto result, int expected) {
        if (result.matches().size() != expected)
            throw new IllegalStateException("Incomplete cache matches");
        try {
            return result.matches().stream().map(row -> row.file().map(BakeWire::exactFile)).toList();
        } catch (IllegalArgumentException invalid) {
            throw StorageWire.invalidValue(invalid);
        }
    }

    static List<Location> locations(StorageReplyProto result) {
        if (result.count().orElseThrow() == 0)
            return List.of();
        var rows = result.locations();
        try {
            var locations = new ArrayList<Location>(rows.size());
            for (var row : rows)
                locations.add(location(row));
            return locations;
        } catch (IllegalArgumentException invalid) {
            throw StorageWire.invalidValue(invalid);
        }
    }

    static List<BakeObject> objects(StorageReplyProto result) {
        if (result.count().orElseThrow() == 0)
            return List.of();
        var rows = result.bakeObjects();
        try {
            var objects = new ArrayList<BakeObject>(rows.size());
            for (var row : rows) {
                var key = row.key();
                var part = key.partition();
                var partition = new Partition(BakeKind.valueOf(part.kind().name()), part.cacheVersion(),
                    Hash256.parse(part.container()), part.binding(), part.purpose());
                var identity = new BakeKey(partition, key.exact(), key.abi(), key.capability(), key.enginePackage(),
                    key.compilation(), key.frozen());
                objects.add(new BakeObject(location(row.location()), identity, row.retired()));
            }
            return objects;
        } catch (IllegalArgumentException invalid) {
            throw StorageWire.invalidValue(invalid);
        }
    }
}
