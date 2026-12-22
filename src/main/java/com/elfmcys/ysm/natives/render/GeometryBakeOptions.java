package com.elfmcys.ysm.natives.render;

import com.elfmcys.ysm.format.schema.model.views.ModelInfoView;
import com.elfmcys.ysm.model.catalog.builtin.BuiltinPlayerSkin;
import com.elfmcys.ysm.proto.mixel.manifest.asset.PBRTextureSetProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetProto;
import java.util.List;

/**
 * Shared by native validation, geometry production and cache identity. An empty effect table means ordinary bones in
 * group 1. A nonempty table covers the entire geometry in baked preorder, including bones without cubes.
 */
public record GeometryBakeOptions(int originVersion, boolean forceCulling, boolean forceTranslucent, boolean hasPbr,
    boolean hasEmissive, List<EffectBone> effectBones) {

    /** Source indices are unsigned. Group zero is reserved for an ungrouped effect-only bone. */
    public record EffectBone(int originalIndex, int groupId, boolean hideBase, boolean slotOne) {
        public EffectBone {
            if (originalIndex < 0 || originalIndex > 0xffff || groupId < (hideBase ? 0 : 1) || groupId > 255)
                throw new IllegalArgumentException("Invalid effect bone");
        }

        public int packed() {
            return originalIndex | groupId << 16 | (hideBase ? 1 << 24 : 0) | (slotOne ? 1 << 25 : 0);
        }
    }

    public GeometryBakeOptions {
        if (originVersion < 0 || originVersion > 0xffff)
            throw new IllegalArgumentException("Invalid origin version");
        if (effectBones.size() > 0x10000)
            throw new IllegalArgumentException("Too many effect bones");
        effectBones = List.copyOf(effectBones);
    }

    public GeometryBakeOptions(int originVersion, boolean forceCulling, boolean forceTranslucent, boolean hasPbr) {
        this(originVersion, forceCulling, forceTranslucent, hasPbr, false, List.of());
    }

    public GeometryBakeOptions withEffects(boolean hasEmissive, List<EffectBone> bones) {
        return new GeometryBakeOptions(originVersion, forceCulling, forceTranslucent, hasPbr, hasEmissive, bones);
    }

    public static GeometryBakeOptions forModel(ModelInfoView info, boolean forceCulling, boolean hasPbr) {
        return new GeometryBakeOptions(info.originVer(), forceCulling, false, hasPbr);
    }

    public static GeometryBakeOptions forModel(ModelInfoView info, RenderTargetProto target, PBRTextureSetProto skin,
        String path) {
        var dynamic = target.kind() == RenderTargetKind.PLAYER && BuiltinPlayerSkin.select(path) != null;
        var pbr = skin.hasNormal() || skin.hasSpecular();
        var cull = target.settings().forceCulling();
        return dynamic ? new GeometryBakeOptions(info.originVer(), cull, true, pbr) : forModel(info, cull, pbr);
    }

    public long packed() {
        return originVersion | (forceCulling ? 1L << 16 : 0) | (forceTranslucent ? 1L << 17 : 0)
            | (hasPbr ? 1L << 18 : 0) | (hasEmissive ? 1L << 19 : 0);
    }

    int[] packedBones() {
        var packed = new int[effectBones.size()];
        for (int i = 0; i < packed.length; i++)
            packed[i] = effectBones.get(i).packed();
        return packed;
    }
}
