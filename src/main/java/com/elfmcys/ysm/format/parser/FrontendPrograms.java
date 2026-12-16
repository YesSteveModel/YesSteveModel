package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.frontend.MolangFrontendException;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

public final class FrontendPrograms {
    private FrontendPrograms() {}

    public static ProgramProto compile(MolangFrontend frontend, String source, MolangFrontend.SourceMode mode,
        String location, Consumer<MolangFrontend.SourceFailure> diagnostics) {
        try {
            return EncodedProgramMapper.toProto(frontend
                .compileModelSource(source, mode, new MolangFrontend.SourceLocation(location), diagnostics).program());
        } catch (MolangFrontendException failure) {
            throw new IllegalStateException("Cannot lower Molang source: " + failure.getMessage(), failure);
        }
    }

    public static List<ProgramProto> compileInstructions(MolangFrontend frontend, List<String> sources,
        boolean historical, String location, Consumer<MolangFrontend.SourceFailure> diagnostics) {
        if (sources.isEmpty()) {
            return List.of();
        }
        var sourceLocation = new MolangFrontend.SourceLocation(location);
        try {
            if (!historical) {
                return List.of(EncodedProgramMapper
                    .toProto(frontend.compileModelInstructions(sources, sourceLocation, diagnostics).program()));
            }
            var programs = new ArrayList<ProgramProto>(sources.size());
            var segmentIndex = 0;
            for (var source : sources) {
                programs.add(EncodedProgramMapper.toProto(frontend
                    .compileHistoricalInstruction(source, sourceLocation, segmentIndex++, diagnostics).program()));
            }
            return programs;
        } catch (MolangFrontendException failure) {
            throw new IllegalStateException("Cannot lower Molang instructions: " + failure.getMessage(), failure);
        }
    }
}
