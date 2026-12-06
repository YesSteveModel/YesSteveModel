package com.elfmcys.ysm.expression.aot;

import com.elfmcys.ysm.expression.inventory.ModelProgramInventory;
import com.elfmcys.ysm.expression.inventory.ProgramRole;
import java.util.Objects;

/** Catalog source identity for calls resolved inside a script or an admitted transient layout. */
public record UserFunctionProgram(ModelProgramInventory.SemanticLocation location, int sourceId, Object generation) {
    public UserFunctionProgram {
        Objects.requireNonNull(location, "location");
        Objects.requireNonNull(generation, "generation");
        if (location.role() != ProgramRole.USER_FUNCTION || sourceId < 0)
            throw new IllegalArgumentException("Invalid user function declaration at " + location);
    }
}
