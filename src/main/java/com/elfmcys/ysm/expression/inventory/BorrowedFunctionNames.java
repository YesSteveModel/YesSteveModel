package com.elfmcys.ysm.expression.inventory;

import com.elfmcys.ysm.expression.frontend.MolangNames;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** Calls within a borrowed file resolve its private declarations before the receiving model's declarations. */
public final class BorrowedFunctionNames {
    private BorrowedFunctionNames() {}

    public static String namespace(Hash256 containerId, String targetId, ExpressionSet set) {
        // Indexed projectile and vehicle targets contain slashes. Keep their identity in one source-path segment.
        return "fallback/" + containerId + '/' + URLEncoder.encode(targetId, StandardCharsets.UTF_8) + '/' + set.id()
            + '/';
    }

    public static String project(String namespace, String authorName) {
        // The borrowed closure exposes callable entries only, including declarations that also serve as events.
        return namespace + ProgramSourcePath.segment(authorName).replace("@", "%40");
    }

    public static Map<String, String> index(String namespace, StringDataProto strings) {
        if (strings == null)
            return Map.of();
        var result = new HashMap<String, String>();
        for (var function : strings.userFunctions()) {
            var projected = function.name();
            var name = projected.substring(namespace.length());
            var event = name.indexOf("%40");
            var callable = ProgramSourcePath.decodeSegment(event < 0 ? name : name.substring(0, event));
            result.put(MolangNames.userFunctionSymbol(callable), MolangNames.borrowedUserFunctionSymbol(projected));
        }
        return Map.copyOf(result);
    }
}
