package com.elfmcys.ysm.capability;

import com.elfmcys.ysm.model.domain.CatalogLocation;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import net.minecraft.nbt.CompoundTag;
import org.jetbrains.annotations.Nullable;

final class SelectionLocationNbt {
    private static final String KEY = "model_location";

    private SelectionLocationNbt() {}

    static void write(CompoundTag tag, @Nullable CatalogLocation location) {
        // NBT's modified UTF string representation caps addresses at 65535 bytes.
        if (location != null)
            tag.putByteArray(KEY, location.value().getBytes(StandardCharsets.UTF_8));
    }

    static @Nullable CatalogLocation read(CompoundTag tag) {
        var bytes = tag.getByteArray(KEY);
        if (bytes.length == 0)
            return null;
        try {
            return CatalogLocation.parse(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
        } catch (CharacterCodingException | IllegalArgumentException invalid) {
            return null;
        }
    }
}
