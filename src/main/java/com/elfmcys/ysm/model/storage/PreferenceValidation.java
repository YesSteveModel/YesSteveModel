package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.model.domain.TextureId;
import com.google.common.base.Utf8;

final class PreferenceValidation {
    private PreferenceValidation() {}

    static NamedRoamingSnapshot snapshot(NamedRoamingSnapshot payload) {
        if (payload.names() == null || payload.values() == null || payload.names().length != payload.values().length)
            throw new IllegalArgumentException("Roaming arrays must have equal lengths");
        var names = new java.util.HashSet<String>();
        for (int index = 0; index < payload.names().length; index++) {
            var name = payload.names()[index];
            if (name == null)
                throw new IllegalArgumentException("Invalid roaming field");
            if (name.isEmpty() || name.indexOf('\0') >= 0 || Utf8.encodedLength(name) > 32 || !names.add(name))
                throw new IllegalArgumentException("Invalid roaming field");
            if (!Float.isFinite(payload.values()[index]))
                throw new IllegalArgumentException("Roaming values must be finite");
        }
        return payload;
    }

    static void texture(String value) {
        if (value.isBlank() || value.indexOf('\0') >= 0 || Utf8.encodedLength(value) > TextureId.MAX_SELECTION_BYTES)
            throw new IllegalArgumentException("Invalid texture preference");
    }
}
