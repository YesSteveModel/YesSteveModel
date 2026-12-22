package com.elfmcys.ysm.expression.inventory;

import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;

/** Selects local program sources before the default animation subset is borrowed. */
public enum ExpressionSet {
    MAIN("main"), FP_ARM("fp_arm");

    private final String id;

    ExpressionSet(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    public ModelDataProto select(ModelDataProto source) {
        var result = ModelDataProto.newBuilder().putAllAnimationControllers(source.animationControllers());
        if (this == MAIN) {
            result.putAllPhysics(source.physics());
            if (source.hasEffects())
                result.setEffects(source.effectsUnsafe());
        }
        source.animationFiles().forEach((name, file) -> {
            if (name.equals("fp_arm") == (this == FP_ARM))
                result.putAnimationFiles(name, file);
        });
        return result.build();
    }
}
