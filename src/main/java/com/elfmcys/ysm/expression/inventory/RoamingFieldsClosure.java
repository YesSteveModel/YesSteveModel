package com.elfmcys.ysm.expression.inventory;

import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.network.protocol.ProtocolLimits;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.SettingsProto;

import java.util.Collection;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Computes Manifest roaming declarations from the formal expression inventory. */
public final class RoamingFieldsClosure {
    private static final Pattern NAME = Pattern.compile("[a-z_][a-z0-9_]{0,31}");

    private RoamingFieldsClosure() {}

    public static void requireDeclaration(String targetId, List<String> fields) throws AssetLoadException {
        if (fields.size() > ProtocolLimits.MAX_ROAMING_VARIABLES)
            throw AssetLoadException.content("Roaming declaration exceeds " + ProtocolLimits.MAX_ROAMING_VARIABLES
                + " fields for " + targetId);
        var previous = "";
        for (var name : fields) {
            if (previous.compareTo(name) >= 0 || !NAME.matcher(name).matches())
                throw AssetLoadException
                    .content("Invalid or unordered roaming declaration for " + targetId + ": " + name);
            previous = name;
        }
    }

    public static List<String> selfMain(String targetId, ModelDataProto definition, StringDataProto strings,
        SettingsProto settings) throws AssetLoadException {
        var main = fields(targetId, ExpressionSet.MAIN, ExpressionSet.MAIN.select(definition), strings, settings);
        var arm = definition.animationFiles().containsKey("fp_arm")
            ? fields(targetId, ExpressionSet.FP_ARM, ExpressionSet.FP_ARM.select(definition), strings, settings)
            : List.<String>of();
        return checkedSelf(targetId, main, arm);
    }

    public static void requireSelf(String targetId, List<String> declaredMain, ModelDataProto definition,
        StringDataProto strings, SettingsProto settings) throws AssetLoadException {
        requireMatch(targetId, declaredMain, selfMain(targetId, definition, strings, settings));
    }

    public static void requireSelf(String targetId, List<String> declaredMain, Collection<String> main,
        Collection<String> arm) throws AssetLoadException {
        requireMatch(targetId, declaredMain, checkedSelf(targetId, main, arm));
    }

    public static List<String> fields(String targetId, ExpressionSet set, ModelDataProto selected,
        StringDataProto strings, SettingsProto settings) throws AssetLoadException {
        try {
            return ModelProgramInventory
                .prepare(targetId, set, selected, strings, settings, MolangEventCatalog.production()).roamingFields();
        } catch (ModelProgramInventory.InventoryException | IllegalArgumentException failure) {
            throw AssetLoadException.content("Invalid persistent-program inventory for " + targetId, failure);
        }
    }

    private static List<String> checkedSelf(String targetId, Collection<String> main, Collection<String> arm)
        throws AssetLoadException {
        var sortedMain = new TreeSet<>(main);
        var all = new TreeSet<>(sortedMain);
        all.addAll(arm);
        requireDeclaration(targetId, List.copyOf(all));
        return List.copyOf(sortedMain);
    }

    private static void requireMatch(String targetId, List<String> declared, List<String> actual)
        throws AssetLoadException {
        if (!declared.equals(actual))
            throw AssetLoadException.content("Roaming declaration does not match MAIN programs for " + targetId);
    }
}
