package com.elfmcys.ysm.model.service;

import com.elfmcys.ysm.mixin.ChunkMapAccessor;
import com.elfmcys.ysm.mixin.TrackedEntityAccessor;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;

/** Borrows the current host tracking relation without retaining a parallel index. */
public interface GameTrackingView {
    List<ServerPlayer> observers(Entity subject);

    boolean isTracking(ServerPlayer observer, Entity subject);

    void forEachTracked(ServerPlayer observer, Consumer<Entity> action);

    static GameTrackingView live() {
        return new GameTrackingView() {
            @Override
            public List<ServerPlayer> observers(Entity subject) {
                var tracked = tracked(subject);
                if (tracked == null)
                    return List.of();
                return tracked.ysm$getSeenBy().stream().map(connection -> connection.getPlayer()).toList();
            }

            @Override
            public boolean isTracking(ServerPlayer observer, Entity subject) {
                var tracked = tracked(subject);
                return tracked != null && tracked.ysm$getSeenBy().contains(observer.connection);
            }

            @Override
            public void forEachTracked(ServerPlayer observer, Consumer<Entity> action) {
                var level = observer.serverLevel();
                for (var entry : chunkMap(level).ysm$getEntityMap().int2ObjectEntrySet()) {
                    var tracked = (TrackedEntityAccessor)entry.getValue();
                    if (tracked.ysm$getSeenBy().contains(observer.connection)) {
                        var entity = level.getEntity(entry.getIntKey());
                        if (entity != null)
                            action.accept(entity);
                    }
                }
            }

            private TrackedEntityAccessor tracked(Entity subject) {
                return (TrackedEntityAccessor)chunkMap((ServerLevel)subject.level()).ysm$getEntityMap()
                    .get(subject.getId());
            }

            private ChunkMapAccessor chunkMap(ServerLevel level) {
                return (ChunkMapAccessor)level.getChunkSource().chunkMap;
            }
        };
    }
}
