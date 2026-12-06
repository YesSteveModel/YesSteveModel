package com.elfmcys.ysm.geckolib3.core.keyframe.bone;

import com.elfmcys.ysm.geckolib3.core.keyframe.bone.BoneKeyFrameProcessor.Frames;
import com.google.gson.JsonElement;

public interface EasingType {
    EasingType LINEAR = EasingType::buildLinearKeyFrame;
    EasingType CATMULLROM = EasingType::buildCatmullRomKeyFrame;

    static EasingType fromJson(JsonElement json) {
        if (json == null || json.isJsonNull() || !json.isJsonPrimitive()) {
            return LINEAR;
        }
        var primitive = json.getAsJsonPrimitive();
        if (!primitive.isString()) {
            return LINEAR;
        }
        var value = primitive.getAsString();
        if ("linear".equalsIgnoreCase(value)) {
            return LINEAR;
        }
        if ("catmullrom".equalsIgnoreCase(value)) {
            return CATMULLROM;
        }
        return LINEAR;
    }

    BoneKeyFrame buildKeyFrame(Frames frames, int index);

    static TransitionKeyFrame buildTransitionKeyFrame(Frames frames) {
        return new TransitionKeyFrame(frames.tick(0), frames.pre(0), frames.post(0));
    }

    static BoneKeyFrame buildLinearKeyFrame(Frames frames, int index) {
        var start = frames.tick(index - 1);
        return new LinearKeyFrame(start, frames.tick(index) - start, frames.post(index - 1), frames.pre(index),
            frames.post(index));
    }

    static BoneKeyFrame buildCatmullRomKeyFrame(Frames frames, int index) {
        var start = frames.tick(index - 1);
        return new CatmullRomKeyFrame(start, frames.tick(index) - start, frames.post(Math.max(0, index - 2)),
            frames.post(index - 1), frames.pre(index), frames.pre(Math.min(frames.size() - 1, index + 1)),
            frames.post(index));
    }
}
