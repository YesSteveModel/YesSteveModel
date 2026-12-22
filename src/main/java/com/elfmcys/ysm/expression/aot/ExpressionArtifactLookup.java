package com.elfmcys.ysm.expression.aot;

import com.elfmcys.ysm.util.ProtoUtil;
import com.elfmcys.ysm.expression.inventory.ProgramRole;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectsModelProto;
import com.elfmcys.ysm.compatibility.AbiVersion;
import com.elfmcys.ysm.expression.host.ExpressionBinding;
import com.elfmcys.ysm.expression.host.ExpressionHost;
import com.elfmcys.ysm.expression.host.ExpressionIdentityHash;
import com.elfmcys.ysm.expression.host.HostLinkage;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.expression.inventory.ModelProgramInventory;
import com.elfmcys.ysm.expression.inventory.MolangEventCatalog;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.resource.client.render.DefaultAnimationRuntime;
import dev.semaweave.compilation.BackendDescriptor;
import dev.semaweave.compilation.CompilerOptions;
import dev.semaweave.compilation.ExpectedArtifactIdentity;
import dev.semaweave.identity.Fingerprint;
import dev.semaweave.program.ReadOnlyBytes;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;

/** Trusted set input identity, computed before accepting any cached artifact metadata. */
public record ExpressionArtifactLookup(Hash256 containerId, String targetId, ExpressionSet set,
    ExpectedArtifactIdentity expected, ExpressionBinding expressionBinding, Fingerprint configFingerprint,
    Fingerprint eventCatalogFingerprint, Fingerprint productionLinkageFingerprint) {

    private static final String DOMAIN = "ysm:aot-only-lookup-v2:" + AbiVersion.CACHE_ANIMATION;

    public ExpressionArtifactLookup {
        Objects.requireNonNull(containerId, "containerId");
        Objects.requireNonNull(set, "set");
        Objects.requireNonNull(expected, "expected");
        if (Objects.requireNonNull(targetId, "targetId").isBlank()) {
            throw new IllegalArgumentException("targetId must not be blank");
        }
        Objects.requireNonNull(expressionBinding, "expressionBinding");
        Objects.requireNonNull(configFingerprint, "configFingerprint");
        Objects.requireNonNull(eventCatalogFingerprint, "eventCatalogFingerprint");
        Objects.requireNonNull(productionLinkageFingerprint, "productionLinkageFingerprint");
    }

    public static ExpressionArtifactLookup create(Hash256 containerId, String targetId, ExpressionSet set,
        DefaultAnimationRuntime.Source defaultSource, ExpressionBinding binding, byte[] configBytes,
        ExpressionHost host, MolangEventCatalog events, HostLinkage linkage, CompilerOptions options,
        BackendDescriptor backend) {
        return create(containerId, targetId, set, defaultSource, binding, configBytes, host, events, linkage, options,
            backend, null, null);
    }

    static ExpressionArtifactLookup create(Hash256 containerId, String targetId, ExpressionSet set,
        DefaultAnimationRuntime.Source defaultSource, ExpressionBinding binding, byte[] configBytes,
        ExpressionHost host, MolangEventCatalog events, HostLinkage linkage, CompilerOptions options,
        BackendDescriptor backend, List<String> declaredMain, EffectsModelProto effects) {
        var hash = ExpressionIdentityHash.SHA_256;
        var config = Fingerprint.compute(hash, ReadOnlyBytes.copyOf(configBytes));
        try {
            var bytes = new ByteArrayOutputStream();
            try (var output = new DataOutputStream(bytes)) {
                text(output, DOMAIN);
                field(output, containerId.bytes());
                text(output, targetId);
                text(output, set.id());
                output.writeBoolean(defaultSource != null);
                if (defaultSource != null) {
                    field(output, defaultSource.containerId().bytes());
                    text(output, defaultSource.targetId());
                    text(output, defaultSource.set().id());
                }
                text(output, ModelProgramInventory.LOWERING_ABI);
                // A structural path alone cannot distinguish a reordered or retyped parameter at that position.
                output.writeBoolean(effects != null);
                if (effects != null) {
                    field(output, ProtoUtil.serializeToArray(effects));
                    for (var role : List.of(ProgramRole.EFFECT_CONDITION, ProgramRole.EFFECT_BOOL,
                        ProgramRole.EFFECT_VALUE)) {
                        text(output, role.name());
                        text(output, role.shape().name());
                        output.writeBoolean(role.entryPermissions().actionAllowed());
                    }
                }
                // A merged dictionary cannot prove local declarations when defaults use the same names.
                output.writeInt(declaredMain == null ? -1 : declaredMain.size());
                if (declaredMain != null)
                    for (var name : declaredMain)
                        text(output, name);
                field(output, config.value().bytes().toByteArray());
                field(output, binding.fingerprint().value().bytes().toByteArray());
                field(output, events.fingerprint().value().bytes().toByteArray());
                output.writeInt(linkage.abiVersion());
                field(output, linkage.fingerprint().value().bytes().toByteArray());
                text(output, host.compilationPolicy().toString());
                output.writeInt(Runtime.version().feature());
            }
            var source = Fingerprint.compute(hash, ReadOnlyBytes.copyOf(bytes.toByteArray()));
            // The engine owns the canonical registry, binding plan, options, backend and JVM target identity.
            var expected = ExpectedArtifactIdentity.fromVerifiedSource(source, host.hostAbi(), host.registry(), options,
                binding.bindingPlan(), backend, hash);
            return new ExpressionArtifactLookup(containerId, targetId, set, expected, binding, config,
                events.fingerprint(), linkage.fingerprint());
        } catch (IOException impossible) {
            throw new AssertionError(impossible);
        }
    }

    public Fingerprint fingerprint() {
        return expected.identity().artifactFingerprint();
    }

    public String key() {
        return fingerprint().value().toString();
    }

    private static void text(DataOutputStream output, String value) throws IOException {
        field(output, Objects.requireNonNull(value, "value").getBytes(StandardCharsets.UTF_8));
    }

    private static void field(DataOutputStream output, byte[] value) throws IOException {
        output.writeInt(value.length);
        output.write(value);
    }
}
