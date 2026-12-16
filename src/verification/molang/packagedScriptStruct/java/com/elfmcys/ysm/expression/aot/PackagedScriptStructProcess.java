package com.elfmcys.ysm.expression.aot;

import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import net.minecraft.world.entity.Entity;
import java.nio.file.Path;

public final class PackagedScriptStructProcess {
    private PackagedScriptStructProcess() {}

    public static void main(String[] args) throws Exception {
        NativeLibraryExtension.loadNativeLibrary();
        ScriptStructFixture.verify(Path.of(args[0]), ExpressionArtifactStore.Source.valueOf(args[1]),
            () -> new AnimatableEntity<>(new Entity()));
    }
}
