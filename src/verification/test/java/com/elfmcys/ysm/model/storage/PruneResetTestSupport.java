package com.elfmcys.ysm.model.storage;

import java.util.List;
import java.util.concurrent.TimeUnit;

final class PruneResetTestSupport {
    private PruneResetTestSupport() {}

    static List<ModelStorageInfra.PruneReset> awaitReset(ModelStorageInfra.PruneResetLease lease)
        throws InterruptedException {
        try (lease) {
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            do {
                var results = lease.poll();
                if (results != null)
                    return results;
                Thread.sleep(5);
            } while (System.nanoTime() < deadline);
            throw new AssertionError("Cache prune reset timed out");
        }
    }
}
