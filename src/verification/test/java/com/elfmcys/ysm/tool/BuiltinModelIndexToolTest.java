package com.elfmcys.ysm.tool;

import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.catalog.builtin.BuiltinModelIndex;
import com.elfmcys.ysm.model.catalog.content.DefaultAnimationKey;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.expression.inventory.ModelProgramInventory;
import com.elfmcys.ysm.expression.inventory.ProgramRole;
import dev.semaweave.ProgramId;
import dev.semaweave.ProgramKey;
import dev.semaweave.compilation.StatementWarning;
import dev.semaweave.compilation.SemanticFailureReason;
import dev.semaweave.program.ReadOnlyBytes;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BuiltinModelIndexToolTest {
    private static final ModelPath DEFAULT_PATH = new ModelPath("default");

    @Test
    void defaultContractContainsOnlyTheDefaultModelAndCurrentAnimationHashes() throws Exception {
        var key = new DefaultAnimationKey("player/main", "idle");
        var current = Hash256.parse(hash(2).toString().substring(5));

        var contract = BuiltinModelIndexTool.createDefaultContract(hash(1), Map.of(key, current));

        assertEquals(List.of(DEFAULT_PATH), contract.entries().stream().map(BuiltinModelIndex.Entry::path).toList());
        assertEquals(List.of(current), contract.animationEntries().get(0).acceptedPayloadHashes());
    }

    @Test
    void indexGenerationMergesHistoryWithoutWeakeningTheDefaultProof() throws Exception {
        var key = new DefaultAnimationKey("player/main", "idle");
        var defaultHash = hash(1);
        var current = Hash256.parse(hash(2).toString().substring(5));
        var historical = Hash256.parse(hash(3).toString().substring(5));
        var contract = BuiltinModelIndexTool.createDefaultContract(defaultHash, Map.of(key, current));

        var index =
            BuiltinModelIndexTool.createIndex(Map.of(DEFAULT_PATH, defaultHash, new ModelPath("misc/example"), hash(4)),
                contract, Map.of(key, Set.of(historical)));

        assertTrue(index.accepts(key, current));
        assertTrue(index.accepts(key, historical));
        assertDoesNotThrow(() -> BuiltinModelIndexTool.validateDefaultContract(index, contract));
        assertThrows(IOException.class,
            () -> BuiltinModelIndexTool.createIndex(Map.of(DEFAULT_PATH, hash(5)), contract, Map.of()));
    }

    @Test
    void rejectsAContractWithExtraModelsOrHistoricalAnimationHashes() throws Exception {
        var key = new DefaultAnimationKey("player/main", "idle");
        var defaultHash = hash(1);
        var current = Hash256.parse(hash(2).toString().substring(5));
        var historical = Hash256.parse(hash(3).toString().substring(5));
        var modelHashes = Map.of(DEFAULT_PATH, defaultHash);
        var extraModelContract =
            BuiltinModelIndex.of(Map.of(DEFAULT_PATH, defaultHash, new ModelPath("misc/example"), hash(4)));
        var historicalContract =
            BuiltinModelIndex.of(modelHashes, Map.of(key, current), Map.of(key, Set.of(historical)));

        assertThrows(IOException.class,
            () -> BuiltinModelIndexTool.createIndex(modelHashes, extraModelContract, Map.of()));
        assertThrows(IOException.class,
            () -> BuiltinModelIndexTool.createIndex(modelHashes, historicalContract, Map.of()));
    }

    @Test
    void writesDeterministicVerificationReceipt() {
        assertEquals("""
            {
              "formatVersion": 3,
              "builtinIndexHash": "%s",
              "verifiedModelCount": 27
            }
            """.formatted(Hash256.parse(hash(9).toString().substring(5))),
            BuiltinModelIndexTool.verificationReceipt(Hash256.parse(hash(9).toString().substring(5)), 27));
        assertThrows(IllegalArgumentException.class,
            () -> BuiltinModelIndexTool.verificationReceipt(Hash256.parse(hash(9).toString().substring(5)), 0));
    }

    @Test
    void builtinReportRetainsEveryStatementLocation() {
        var key = new ProgramKey(ReadOnlyBytes.copyOf(new byte[] {1}));
        var source = new dev.semaweave.compilation.DiagnosticLocation("player/clip/blend-weight");
        var warning = new StatementWarning(new ProgramId(0), key, source, "r1/2", SemanticFailureReason.TYPE_MISMATCH,
            "incompatible assignment");
        assertEquals(List.of("player/clip/blend-weight node=r1/2 reason=TYPE_MISMATCH detail=incompatible assignment"),
            BuiltinModelIndexTool.statementDescriptions(List.of(warning)));
    }

    private static ModelId hash(int marker) {
        var bytes = new byte[Hash256.SIZE];
        bytes[bytes.length - 1] = (byte)marker;
        return ModelId.fromHash(new Hash256(bytes));
    }
}
