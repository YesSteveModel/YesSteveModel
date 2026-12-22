package com.elfmcys.ysm.format.schema.model.views;

import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.schema.model.effects.EffectPlan;
import com.elfmcys.ysm.format.schema.file.AssetFileView;
import com.elfmcys.ysm.format.schema.file.ChunkDataSource;
import com.elfmcys.ysm.format.schema.file.PBRImageSources;
import com.elfmcys.ysm.format.schema.file.ChunkImageSource;
import com.elfmcys.ysm.natives.image.ImageSource;
import com.elfmcys.ysm.format.schema.model.physics.PhysicsBindPose;
import com.elfmcys.ysm.format.schema.model.physics.PhysicsDefinitionValidator;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.PBRTextureSetProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind;
import org.jetbrains.annotations.Nullable;
import us.hebi.quickbuf.ProtoSource;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Read-only access to one independently distributable render target. */
public final class RenderTargetView {
    private final AssetFileView fileView;
    private final RenderTargetProto descriptor;
    private final Map<String, PBRTextureSetProto> textures;
    private final List<String> roamingFields;

    public RenderTargetView(AssetFileView fileView, RenderTargetProto descriptor) {
        this.fileView = fileView;
        this.descriptor = descriptor;
        this.roamingFields = List.copyOf(descriptor.roamingFields());
        var values = new LinkedHashMap<String, PBRTextureSetProto>();
        if (!descriptor.textures().isEmpty()) {
            descriptor.textures().forEach(values::put);
        }
        this.textures = Map.copyOf(values);
    }

    public String id() {
        return descriptor.targetId();
    }

    public RenderTargetKind kind() {
        return descriptor.kind();
    }

    public List<String> roamingFields() {
        return roamingFields;
    }

    public List<String> matches() {
        var values = new ArrayList<String>();
        if (!descriptor.match().isEmpty()) {
            descriptor.match().forEach(values::add);
        }
        return List.copyOf(values);
    }

    public Set<String> getTextureNames() {
        return textures.keySet();
    }

    public PBRTextureSetProto textureDescriptor(String name) throws FileNotFoundException {
        var value = textures.get(name);
        if (value == null) {
            throw new FileNotFoundException("Render target " + id() + " contains no texture named " + name);
        }
        return value;
    }

    public ModelDataProto readDefinition(BooleanSupplier cancelled, ChunkDataSource source) throws IOException {
        return admit(cancelled, source, false).definition();
    }

    /** Keeps the same binding pose that was used to admit the definition available to asset compilation. */
    public record AdmittedDefinition(ModelDataProto definition, @Nullable PhysicsBindPose physicsBindPose,
        EffectPlan effects) {
    }

    public AdmittedDefinition readDefinitionWithBindPose(BooleanSupplier cancelled, ChunkDataSource source)
        throws IOException {
        return admit(cancelled, source, true);
    }

    private AdmittedDefinition admit(BooleanSupplier cancelled, ChunkDataSource source, boolean prepare)
        throws IOException {
        var definition = fileView.readProtoBlob(cancelled, source, descriptor.blobId(), ModelDataProto::parseFrom);
        if (definition.physics().isEmpty()) {
            return new AdmittedDefinition(definition, null, EffectPlan.admit(descriptor, definition, null, prepare));
        }
        if (kind() != RenderTargetKind.PLAYER) {
            throw AssetLoadException.content("Physics is only allowed on the player target: " + id());
        }
        var physics = definition.physics().get("main");
        if (physics == null || definition.physics().size() != 1) {
            throw AssetLoadException.content("Player physics only supports the main key");
        }
        var main = definition.geoModels().get("main");
        if (main == null) {
            throw AssetLoadException.content("Player physics requires main geometry");
        }
        final PhysicsBindPose pose;
        try {
            pose = PhysicsBindPose.from(GeoModelProto.parseFrom(ProtoSource.newInstance(main)));
            var admitted = PhysicsDefinitionValidator.validate(physics, pose).definition();
            if (admitted != physics)
                definition = definition.toBuilder().putPhysics("main", admitted).build();
        } catch (IOException failure) {
            throw AssetLoadException.content("Invalid physics definition for target " + id(), failure);
        }
        return new AdmittedDefinition(definition, pose, EffectPlan.admit(descriptor, definition, pose, prepare));
    }

    public PBRImageSources textureSources(ChunkDataSource source, String textureName) throws IOException {
        return fileView.textureSources(source, textureDescriptor(textureName));
    }

    public PBRImageSources textureSources(BooleanSupplier cancelled, ChunkDataSource source, String textureName)
        throws IOException {
        return fileView.textureSources(cancelled, source, textureDescriptor(textureName));
    }

    /** Export also consumes components outside the current skin and device's PBR selection. */
    public void validateTextureImages(BooleanSupplier cancelled, ChunkDataSource source) throws IOException {
        for (var texture : textures.values()) {
            ChunkImageSource.admitStatic(fileView.imageBlobSource(cancelled, source, texture.uv()));
            if (texture.hasNormal())
                ChunkImageSource.admitStatic(fileView.imageBlobSource(cancelled, source, texture.normalUnsafe()));
            if (texture.hasSpecular())
                ChunkImageSource.admitStatic(fileView.imageBlobSource(cancelled, source, texture.specularUnsafe()));
        }
        validateEffectImages(cancelled, source);
    }

    /** Checks all skins for whole-target verification, including targets with no selectable skin. */
    public void validateEffectImages(BooleanSupplier cancelled, ChunkDataSource source) throws IOException {
        for (var texture : textures.values()) {
            if (texture.hasEmissive())
                ChunkImageSource.admitStatic(fileView.imageBlobSource(cancelled, source, texture.emissiveUnsafe()));
        }
        for (var image : descriptor.effectTextures().values())
            ChunkImageSource.admitStatic(fileView.imageBlobSource(cancelled, source, image));
    }

    /**
     * During worker preparation, admits the selected skin's emission and this target's independent images. These
     * sources remain readable after content retirement. The base and PBR sources retain their prior lifetime.
     */
    public PBRImageSources admitEffectImages(BooleanSupplier cancelled, ChunkDataSource source,
        PBRImageSources selected) throws IOException {
        if (selected.emissive() == null && descriptor.effectTextures().isEmpty())
            return selected;
        var emissive = selected.emissive() == null ? null : ChunkImageSource.admitStatic(selected.emissive());
        var images = new LinkedHashMap<String, ImageSource>();
        for (var entry : descriptor.effectTextures().object2ObjectEntrySet()) {
            var image = fileView.imageBlobSource(cancelled, source, entry.getValue());
            images.put(entry.getKey(), ChunkImageSource.admitStatic(image));
        }
        return new PBRImageSources(selected.uv(), selected.normal(), selected.specular(), emissive, images);
    }

    public RenderTargetProto descriptor() {
        return descriptor;
    }
}
