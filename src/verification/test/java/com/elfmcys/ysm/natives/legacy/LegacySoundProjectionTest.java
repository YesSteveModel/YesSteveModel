package com.elfmcys.ysm.natives.legacy;

import com.elfmcys.ysm.proto.mixel.common.SoundProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.CommonProto;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LegacySoundProjectionTest {
    @Test
    void requiresAnExactOrderedMatchBetweenManifestAndSoundChunks() {
        var records = List.of(record(NativeLegacyProtocol.PayloadKind.MANIFEST, 0),
            record(NativeLegacyProtocol.PayloadKind.STRING_DATA, 1),
            record(NativeLegacyProtocol.PayloadKind.SOUND_CHUNK, 2),
            record(NativeLegacyProtocol.PayloadKind.SOUND_CHUNK, 3),
            record(NativeLegacyProtocol.PayloadKind.SOUND_CHUNK, 4));

        assertDoesNotThrow(
            () -> LegacyModelImporter.validateSoundChunks(common(sound("first", 2, 3), sound("second", 4)), records));
        for (var invalid : List.of(common(sound("first", 3, 2), sound("second", 4)),
            common(sound("first", 2, 2), sound("second", 4)), common(sound("first", 1, 3), sound("second", 4)),
            common(sound("first", 2, 3)), common(sound("first", 2, 3), sound("second", 4, 5)),
            common(sound("first")))) {
            assertThrows(NativeLegacyProtocol.ProtocolException.class,
                () -> LegacyModelImporter.validateSoundChunks(invalid, records));
        }
    }

    private static NativeLegacyProtocol.PayloadRecord record(NativeLegacyProtocol.PayloadKind kind, int id) {
        return new NativeLegacyProtocol.PayloadRecord(kind, NativeLegacyProtocol.PayloadEncoding.DIRECT, id, "", 0, 0,
            0, 1);
    }

    private static SoundProto sound(String name, int... ids) {
        var sound = SoundProto.newBuilder().setName(name);
        for (int id : ids) {
            sound.addChunkIds(id);
        }
        return sound.build();
    }

    private static CommonProto common(SoundProto... sounds) {
        var common = CommonProto.newBuilder().setStringsBlobId(1);
        for (var sound : sounds) {
            common.addSounds(sound);
        }
        return common.build();
    }
}
