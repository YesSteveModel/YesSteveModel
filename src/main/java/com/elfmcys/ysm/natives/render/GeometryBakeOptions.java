package com.elfmcys.ysm.natives.render;

import com.elfmcys.ysm.format.schema.model.views.ModelInfoView;

/** Shared by native validation, geometry production and cache identity. */
public record GeometryBakeOptions(int originVersion, boolean forceCulling, boolean forceTranslucent, boolean hasPbr) {

    public GeometryBakeOptions {
        if (originVersion < 0 || originVersion > 0xffff)
            throw new IllegalArgumentException("Invalid origin version");
    }

    public static GeometryBakeOptions forModel(ModelInfoView info, boolean forceCulling, boolean hasPbr) {
        return new GeometryBakeOptions(info.originVer(), forceCulling, false, hasPbr);
    }

    public long packed() {
        return originVersion | (forceCulling ? 1L << 16 : 0) | (forceTranslucent ? 1L << 17 : 0)
            | (hasPbr ? 1L << 18 : 0);
    }
}
