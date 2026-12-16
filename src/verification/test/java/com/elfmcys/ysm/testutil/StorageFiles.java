package com.elfmcys.ysm.testutil;

/** Independent on-disk contract used by SQLite fixture and corruption tests. */
public final class StorageFiles {
    private StorageFiles() {}

    public static final String PREFERENCES = "preferences-c4.sqlite";
    public static final String ADMISSION = "admission.sqlite";
    public static final String CONSUMERS = "consumers.sqlite";
    public static final String CATALOG = "catalog-c1/index.sqlite";
    public static final String REMOTE = "remote-c1/index.sqlite";
    public static final String BAKE = "bake-c1/index.sqlite";
}
