package com.elfmcys.ysm.model.service;

import com.elfmcys.ysm.model.catalog.ReloadResult;
import com.elfmcys.ysm.model.catalog.ReloadStatus;
import com.elfmcys.ysm.model.catalog.ReloadableModelCatalog;
import com.elfmcys.ysm.model.resource.server.ServerResourceRuntime;
import java.util.concurrent.CompletableFuture;

/** Holds one manual reload until the issuing server adopts it or stops. */
final class ServerCatalogReload {
    private final ReloadableModelCatalog catalog;
    private final ServerResourceRuntime resources;
    private Pending pending;

    ServerCatalogReload(ReloadableModelCatalog catalog, ServerResourceRuntime resources) {
        this.catalog = catalog;
        this.resources = resources;
    }

    CompletableFuture<ReloadResult> start() {
        if (pending != null) {
            return CompletableFuture
                .completedFuture(new ReloadResult(ReloadStatus.BUSY, 0, 0, "Catalog scan is already in progress"));
        }
        var scan = catalog.reload();
        var result = scan.getNow(null);
        if (result != null && result.status() != ReloadStatus.COMMITTED) {
            return scan;
        }
        var reply = new CompletableFuture<ReloadResult>();
        pending = new Pending(scan, reply);
        return reply;
    }

    void tick() {
        var request = pending;
        if (request == null) {
            return;
        }
        var result = request.scan().getNow(null);
        if (result == null) {
            return;
        }
        pending = null;
        // The integrated client's tick can complete the scan. Preview adoption belongs to this server's tick.
        if (result.status() == ReloadStatus.COMMITTED) {
            resources.invalidatePreviews();
        }
        request.reply().complete(result);
    }

    void close() {
        var request = pending;
        pending = null;
        if (request != null) {
            request.reply().complete(new ReloadResult(ReloadStatus.FAILED, 0, 0, "Server model service is closed"));
        }
    }

    private record Pending(CompletableFuture<ReloadResult> scan, CompletableFuture<ReloadResult> reply) {
    }
}
