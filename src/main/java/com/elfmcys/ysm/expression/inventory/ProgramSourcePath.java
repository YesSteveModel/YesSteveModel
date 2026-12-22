package com.elfmcys.ysm.expression.inventory;

import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectPhase;

/** Encodes an author name before it is joined to the fixed structure of a source path. */
public final class ProgramSourcePath {
    private ProgramSourcePath() {}

    public static String effectActive(int index) {
        return "effects/" + index + "/active";
    }

    public static String effectParameter(int index, int parameter, EffectPhase phase) {
        return "effects/" + index + "/" + phase.name() + "/" + parameter;
    }

    public static String physics(int sourceIndex) {
        return "physics/source/" + sourceIndex;
    }

    public static String animationFile(String namespace, String file) {
        return "animation/" + namespace + segment(file);
    }

    public static String animation(String filePath, String animation) {
        return filePath + '/' + segment(animation);
    }

    public static String bone(String animationPath, String bone) {
        return animationPath + "/bone/" + segment(bone);
    }

    public static String controllerFile(String file) {
        return "controller/" + segment(file);
    }

    public static String controller(String filePath, String controller) {
        return filePath + '/' + segment(controller);
    }

    public static String state(String controllerPath, String state) {
        return controllerPath + "/state/" + segment(state);
    }

    public static String function(String name) {
        return "function/" + segment(name);
    }

    public static String borrowedFunction(String projectedName) {
        return "function/" + projectedName;
    }

    public static String functionName(String path, boolean borrowed) {
        var name = path.substring("function/".length());
        return borrowed ? name : decodeSegment(name);
    }

    public static String configForm(String button, int index) {
        return "config/" + segment(button) + '/' + index;
    }

    public static String configLabels(String formPath) {
        return formPath + "/label";
    }

    public static String configLabel(String formPath, String name, int index) {
        return configLabels(formPath) + '/' + indexedName(name, index);
    }

    public static String indexedName(String name, int index) {
        return segment(name) + ':' + index;
    }

    public static String segment(String name) {
        return name.replace("%", "%25").replace("/", "%2F");
    }

    static String decodeSegment(String name) {
        return name.replace("%2F", "/").replace("%25", "%");
    }
}
