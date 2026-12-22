package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.model.storage.StorageFileChannel;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.RenderTargetIds;
import com.elfmcys.ysm.buffer.NativeStorage;
import com.elfmcys.ysm.format.schema.model.ModelOriginVersion;
import com.elfmcys.ysm.format.schema.model.effects.EffectPlan;
import com.google.gson.JsonElement;
import com.elfmcys.ysm.format.parser.pojo.animation.AnimationFile;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.inventory.RoamingFieldsClosure;
import com.elfmcys.ysm.format.parser.pojo.controller.AnimationControllerFile;
import com.elfmcys.ysm.format.parser.pojo.manifest.ModelManifest;
import com.elfmcys.ysm.format.parser.pojo.manifest.models.PBRTextureSet;
import com.elfmcys.ysm.format.parser.pojo.manifest.models.PlayerModelFiles;
import com.elfmcys.ysm.format.parser.pojo.manifest.models.ReplacedModelFiles;
import com.elfmcys.ysm.format.parser.pojo.manifest.settings.ModelProperties;
import com.elfmcys.ysm.format.media.SoundMediaGeneration;
import com.elfmcys.ysm.format.media.SupportedAudioProbe;
import com.elfmcys.ysm.format.parser.pojo.model.GeoModel;
import com.elfmcys.ysm.format.schema.model.ModelFileConstant;
import com.elfmcys.ysm.format.schema.model.ModelFileWriter;
import com.elfmcys.ysm.format.schema.model.TextureDimensions;
import com.elfmcys.ysm.format.schema.model.physics.PhysicsBindPose;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.storage.ModelHashing;
import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.natives.image.Image;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationControllerFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.data.UserFunctionProto;
import com.elfmcys.ysm.proto.mixel.common.ImageProto;
import com.elfmcys.ysm.proto.mixel.common.SoundProto;
import com.elfmcys.ysm.proto.mixel.common.StringPairProto;
import com.elfmcys.ysm.proto.mixel.manifest.ManifestProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.CommonProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.PBRTextureSetProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.InfoProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.LanguageFileProto;
import com.elfmcys.ysm.util.Closeable;
import com.elfmcys.ysm.util.ProtoUtil;
import com.elfmcys.ysm.util.ResourceTransaction;
import com.google.gson.Gson;
import com.google.gson.JsonParser;
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.WritableByteChannel;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.function.Consumer;

final class RawModelAssembler implements Closeable {
    private static final String MANIFEST_FILE_NAME = "ysm.json";

    static final String[] PLAYER_MAIN_ANIMATION_TYPES = {"main", "arm", "fp_arm", "extra", "tac", "carryon", "parcool",
        "swem", "slashblade", "tlm", "immersive_melodies", "irons_spell_books"};

    private final Gson gson = new Gson();
    private final MolangFrontend frontend;
    private final RawModelSource source;
    private final boolean dryRun;
    private final DefaultAnimationFilter defaultAnimationFilter;
    private final boolean recompressImages;
    @Nullable
    private final Path dstDir;
    @Nullable
    private final WritableByteChannel memoryOutput;
    @Nullable
    private final ModelFileWriter writer;
    private final RawImageCompressor imageCompressor = new RawImageCompressor();
    private final List<RawModelDiagnostic> diagnostics = new ArrayList<>();

    private ModelProperties activeProperties;
    private String originVer = ModelOriginVersion.CURRENT_RELEASE;
    private boolean historicalInstructions;
    private boolean discoverEmissive;
    private final LinkedHashMap<String, ImageProto> effectImages = new LinkedHashMap<>();

    void originVer(String version) {
        originVer = Objects.requireNonNull(version, "originVer");
    }

    RawModelAssembler(RawModelSource source, @Nullable Path dstDir, boolean dryRun,
        DefaultAnimationFilter defaultAnimationFilter, boolean recompressImages) {
        this(source, dstDir, dryRun, defaultAnimationFilter, recompressImages, new MolangFrontend());
    }

    RawModelAssembler(RawModelSource source, @Nullable Path dstDir, boolean dryRun,
        DefaultAnimationFilter defaultAnimationFilter, boolean recompressImages, MolangFrontend frontend) {
        this.source = Objects.requireNonNull(source, "source");
        this.frontend = Objects.requireNonNull(frontend, "frontend");
        this.dryRun = dryRun;
        this.defaultAnimationFilter = Objects.requireNonNull(defaultAnimationFilter, "defaultAnimationFilter");
        this.recompressImages = recompressImages;
        this.dstDir = dryRun ? null : Objects.requireNonNull(dstDir, "dstDir");
        this.memoryOutput = null;
        this.writer = dryRun ? null : new ModelFileWriter();
    }

    RawModelAssembler(RawModelSource source, WritableByteChannel memoryOutput,
        DefaultAnimationFilter defaultAnimationFilter, boolean recompressImages, MolangFrontend frontend) {
        this.source = Objects.requireNonNull(source, "source");
        this.frontend = Objects.requireNonNull(frontend, "frontend");
        this.dryRun = false;
        this.defaultAnimationFilter = Objects.requireNonNull(defaultAnimationFilter, "defaultAnimationFilter");
        this.recompressImages = recompressImages;
        this.dstDir = null;
        this.memoryOutput = Objects.requireNonNull(memoryOutput, "memoryOutput");
        this.writer = new ModelFileWriter();
    }

    Result parse() {
        try {
            var sourceManifest = readManifest();
            activeProperties = sourceManifest.properties;
            if (activeProperties.originVer != null && !activeProperties.originVer.isBlank()) {
                originVer = activeProperties.originVer;
            }
            historicalInstructions = ModelOriginVersion.hasMajorVersionBelow3(originVer);
            discoverEmissive = ModelOriginVersion.discoversEmissiveTextures(originVer);

            var manifest = dryRun ? null : ManifestProto.newBuilder();
            var targets = new ArrayList<TargetPayload>();
            writePlayerModel(targets, sourceManifest.files.player, sourceManifest.properties);
            final InfoProto.Builder info;
            try {
                info = ModelInfoBuilder.buildInfo(!dryRun, sourceManifest, this::readImageBlob, frontend,
                    this::reportMolangSyntax);
            } catch (RuntimeException failure) {
                throw RawModelSource.at("manifest", MANIFEST_FILE_NAME, failure);
            }
            writeReplacedModels(targets, sourceManifest);
            try (var common = writeCommonAssets(info, sourceManifest)) {
                writeContainerImages(info, sourceManifest.properties);

                var declared = sourceManifest.declaredModelId();
                var modelHash = declared == null ? ModelId.fromHash(new Hash256(source.aggregateHash())) : declared;
                if (dryRun) {
                    return new Result(modelHash, null, List.copyOf(diagnostics), originVer);
                }
                var hashId = ModelHashing.blake3(modelHash.bytes()).toString();
                ModelInfoBuilder.setProperties(Objects.requireNonNull(info, "info"), sourceManifest.properties,
                    originVer, modelHash);
                var modelInfo = info.build();
                Objects.requireNonNull(manifest, "manifest").setInfo(modelInfo);
                // Process complete targets here so the VFS read order still defines the same source identity.
                for (var target : targets) {
                    var fields = RoamingFieldsClosure.selfMain(target.id(), target.definition(), common.strings(),
                        modelInfo.settings());
                    var descriptor = target.descriptor().addAllRoamingFields(fields).build();
                    if (target.definition().hasEffects())
                        EffectPlan.validate(descriptor, target.definition());
                    manifest.addRenderTargets(descriptor);
                }
                installSounds(manifest, common);
                writer().setManifest(manifest.build());
                if (memoryOutput != null) {
                    writer().write(memoryOutput);
                    return new Result(modelHash, null, List.copyOf(diagnostics), originVer);
                }
                Files.createDirectories(Objects.requireNonNull(dstDir, "dstDir"));
                var output = dstDir.resolve(hashId + ".mxc");
                try (var channel = StorageFileChannel.open(output, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                    writer().write(channel);
                }
                return new Result(modelHash, output, List.copyOf(diagnostics), originVer);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private ModelManifest readManifest() throws IOException {
        var manifest =
            source.readJson(MANIFEST_FILE_NAME, "manifest", gson, ModelManifest.class, false).orElseGet(() -> {
                try {
                    return LegacyManifestBuilder.build(source, gson);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        try {
            manifest.normalize();
            manifest.declaredModelId();
        } catch (RuntimeException failure) {
            throw RawModelSource.at("manifest", MANIFEST_FILE_NAME, failure);
        }
        return manifest;
    }

    private void writePlayerModel(List<TargetPayload> targets, PlayerModelFiles files, ModelProperties properties)
        throws IOException {
        if (files == null) {
            throw new IOException("ysm.json#files.player is missing");
        }
        var main = readPlayerGeometry(files, "main");
        var arm = readPlayerGeometry(files, "arm");
        var playerData = dryRun ? null : ModelDataProto.newBuilder();

        if (files.physics != null) {
            var physics =
                source.readFile(requiredPath(files.physics, "files.player.physics"), "physics", true).orElseThrow();
            if (!dryRun) {
                final PhysicsBindPose pose;
                try {
                    pose = PhysicsBindPose.from(Objects.requireNonNull(main, "main").model);
                } catch (IOException failure) {
                    var geometry = files.model.get("main");
                    throw new RawSourceFailure(geometry,
                        "Cannot bind " + files.physics + " to " + geometry + ": " + failure.getMessage(), failure);
                }
                try {
                    var admitted = PhysicsRawParser.parse(files.physics, RawModelSource.readUtf8(physics), pose,
                        main.model, frontend, this::reportMolangSyntax);
                    Objects.requireNonNull(playerData, "playerData").putPhysics("main", admitted.definition());
                    for (var missing : admitted.unanchoredMode2Bodies()) {
                        var bone = admitted.definition().rigidBodies().get(missing.bodyIndex()).boneUnsafe();
                        diagnostics.add(RawModelDiagnostic.unanchoredMode2(files.physics, pose.bone(pose.indexOf(bone)),
                            missing.ancestorBone() < 0 ? null : pose.bone(missing.ancestorBone()),
                            missing.mirroredX()));
                    }
                } catch (IOException failure) {
                    throw new RawSourceFailure(files.physics,
                        "Invalid physics file " + files.physics + ": " + failure.getMessage(), failure);
                } catch (RuntimeException failure) {
                    throw RawModelSource.at("physics", files.physics, failure);
                }
            }
        }

        if (!dryRun) {
            Objects.requireNonNull(playerData, "playerData").putGeoModels("main",
                ByteBuffer.wrap(ProtoUtil.serializeToArray(Objects.requireNonNull(main, "main").model)));
            playerData.putGeoModels("arm",
                ByteBuffer.wrap(ProtoUtil.serializeToArray(Objects.requireNonNull(arm, "arm").model)));

            if (properties.heightScale == 0.7f && main.heightScale != 0.7f) {
                properties.heightScale = main.heightScale;
            }
            if (properties.widthScale == 0.7f && main.widthScale != 0.7f) {
                properties.widthScale = main.widthScale;
            }
        }

        var defaultTexture = properties.defaultTexture;

        for (var animationType : PLAYER_MAIN_ANIMATION_TYPES) {
            var path = files.animation.get(animationType);
            if (path != null) {
                requiredPath(path, "files.player.animation." + animationType);
                var animation = readAnimation(path, true).orElse(null);
                if (!dryRun) {
                    if (animation == null)
                        throw new IllegalArgumentException(new RawSourceFailure(path, "Empty animation " + path, null));
                    animation =
                        filterAnimations(path, com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind.PLAYER,
                            List.of(), animationType, animation);
                    if (animation.animations().isEmpty()) {
                        continue;
                    }
                    Objects.requireNonNull(playerData, "playerData").putAnimationFiles(animationType,
                        Objects.requireNonNull(animation, "animation"));
                }
            }
        }

        for (int index = 0; index < files.animationControllers.size(); index++) {
            var controllerFile = requiredPath(files.animationControllers.get(index),
                "files.player.animation_controllers[" + index + "]");
            var controller = readAnimationController(controllerFile);
            if (!dryRun) {
                var name = fileNameWithoutExtension(controllerFile);
                Objects.requireNonNull(playerData, "playerData").putAnimationControllers(name,
                    Objects.requireNonNull(controller, "controller"));
            }
        }
        var player = dryRun ? null : RenderTargetProto.newBuilder().setTargetId("player")
            .setKind(com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind.PLAYER);
        readEffects(files.effects, "files.player.effects", player, playerData);
        for (int index = 0; index < files.texture.size(); index++) {
            var texture = files.texture.get(index);
            var textureSet = readTextureSet(texture, "files.player.texture[" + index + "]");
            if (!dryRun) {
                var textureName = textureName(texture.uv);
                if (Objects.requireNonNull(defaultTexture, "ysm.json#properties.default_texture").isEmpty()) {
                    defaultTexture = textureName;
                    properties.defaultTexture = textureName;
                }
                Objects.requireNonNull(player, "player").putTextures(textureName,
                    Objects.requireNonNull(textureSet, "textureSet"));
            }
        }

        if (!dryRun) {
            var definition = Objects.requireNonNull(playerData, "playerData").build();
            Objects.requireNonNull(player, "player").setSettings(ModelInfoBuilder.modelSettings(properties))
                .setStats(Objects.requireNonNull(main, "main").stats.toProto())
                .setBlobId(writer().addProtoBlob(definition, 16));
            targets.add(new TargetPayload(RenderTargetIds.PLAYER, player, definition));
        }
    }

    @SuppressWarnings("deprecation")
    private void writeReplacedModels(List<TargetPayload> targets, ModelManifest sourceManifest) throws IOException {
        var projectileIndex = 0;
        for (var model : sourceManifest.files.projectiles.list) {
            writeReplacedModel(targets, model, "files.projectiles[" + projectileIndex + "]",
                "projectile/%04d".formatted(projectileIndex++),
                com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind.PROJECTILE);
        }
        if (sourceManifest.files.arrow != null) {
            writeReplacedModel(targets, sourceManifest.files.arrow, "files.arrow",
                "projectile/%04d".formatted(projectileIndex),
                com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind.PROJECTILE);
        }
        var vehicleIndex = 0;
        for (var model : sourceManifest.files.vehicles.list) {
            writeReplacedModel(targets, model, "files.vehicles[" + vehicleIndex + "]",
                "vehicle/%04d".formatted(vehicleIndex++),
                com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind.VEHICLE);
        }
    }

    private void writeReplacedModel(List<TargetPayload> targets, ReplacedModelFiles files, String field,
        String targetId, com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind kind) throws IOException {
        if (files == null || files.match == null || files.match.isEmpty()) {
            return;
        }
        var geo = readGeoModel(requiredPath(files.model, field + ".model"));
        AnimationFileProto animation = null;
        if (!StringUtils.isBlank(files.animation)) {
            animation = readAnimation(files.animation, true).orElse(null);
        }
        AnimationControllerFileProto controller = null;
        if (!StringUtils.isBlank(files.controller)) {
            controller = readAnimationController(files.controller);
        }

        var replaced = dryRun ? null : RenderTargetProto.newBuilder().setTargetId(targetId).setKind(kind);
        var data = dryRun ? null : ModelDataProto.newBuilder();
        readEffects(files.effects, field + ".effects", replaced, data);
        ModelDataProto definition = null;
        if (!dryRun) {
            for (var match : files.match) {
                replaced.addMatch(match);
            }
            Objects.requireNonNull(data).putGeoModels("main",
                ByteBuffer.wrap(ProtoUtil.serializeToArray(Objects.requireNonNull(geo, "geo").model)));
            if (animation != null) {
                animation = filterAnimations(files.animation, kind, files.match, "main", animation);
            }
            if (animation != null && !animation.animations().isEmpty()) {
                data.putAnimationFiles("main", animation);
            }
            if (controller != null) {
                data.putAnimationControllers("main", controller);
            }

            definition = data.build();
            replaced.setBlobId(writer().addProtoBlob(definition, 16))
                .setSettings(ModelInfoBuilder.modelSettings(activeProperties)).setStats(geo.stats.toProto());
        }

        var texture = readTextureSet(files.texture, field + ".texture");
        if (dryRun) {
            return;
        }
        Objects.requireNonNull(replaced, "replaced").putTextures("default", Objects.requireNonNull(texture, "texture"));
        targets.add(new TargetPayload(targetId, replaced, Objects.requireNonNull(definition, "definition")));
    }

    private AnimationFileProto filterAnimations(String file,
        com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind kind, List<String> matches, String animationSet,
        AnimationFileProto animations) throws IOException {
        try {
            return defaultAnimationFilter.apply(kind, matches, animationSet, animations);
        } catch (IOException failure) {
            throw new RawSourceFailure(file, "Cannot filter animations in " + file + ": " + failure.getMessage(),
                failure);
        } catch (RuntimeException failure) {
            throw RawModelSource.at("animation", file, failure);
        }
    }

    @SuppressWarnings("deprecation")
    private PendingCommon writeCommonAssets(@Nullable InfoProto.Builder info, ModelManifest sourceManifest)
        throws IOException {
        var files = sourceManifest.files;
        final List<RawSoundGroup> sounds;
        if (!StringUtils.isBlank(files.soundPath)) {
            sounds = collectSounds(files.soundPath);
        } else if (files.player != null && !StringUtils.isBlank(files.player.soundPath)) {
            sounds = collectSounds(files.player.soundPath);
        } else {
            sounds = collectSounds("sounds");
        }

        try (var resources = new ResourceTransaction()) {
            sounds.forEach(resources::own);
            var strings = dryRun ? null : StringDataProto.newBuilder();
            writeFunctions(strings, StringUtils.isBlank(files.functionPath) ? "functions" : files.functionPath);
            writeLanguageFiles(info, StringUtils.isBlank(files.languagePath) ? "lang" : files.languagePath);
            var stringData = dryRun ? null : Objects.requireNonNull(strings, "strings").build();
            var common =
                dryRun ? null : CommonProto.newBuilder().setStringsBlobId(writer().addProtoBlob(stringData, 16));
            var pending = new PendingCommon(common, stringData, sounds);
            resources.commit();
            return pending;
        }
    }

    private void writeContainerImages(@Nullable InfoProto.Builder info, ModelProperties properties) throws IOException {
        if (readImage(properties.icon, "icon", false, RawImageCompressor.MODEL_ICON, dryRun ? null : writer()::setIcon)
            && !dryRun) {
            Objects.requireNonNull(info, "info")
                .setIconSource(com.elfmcys.ysm.proto.mixel.manifest.info.PreviewSource.RAW);
        }
        if (readImage(properties.thumbnail, "thumbnail", false, RawImageCompressor.MODEL_THUMBNAIL,
            dryRun ? null : writer()::setThumbnail) && !dryRun) {
            Objects.requireNonNull(info, "info")
                .setThumbnailSource(com.elfmcys.ysm.proto.mixel.manifest.info.PreviewSource.RAW);
        }
    }

    private @Nullable GeoBuilder.Result readPlayerGeometry(PlayerModelFiles files, String key) throws IOException {
        var file = files.model.get(key);
        if (file == null)
            throw new IllegalArgumentException(
                new RawSourceFailure(MANIFEST_FILE_NAME, "ysm.json#files.player.model." + key + " is missing", null));
        return readGeoModel(requiredPath(file, "files.player.model." + key));
    }

    private static String requiredPath(String path, String field) throws IOException {
        if (StringUtils.isBlank(path)) {
            throw new RawSourceFailure("ysm.json", "ysm.json#" + field + " is missing", null);
        }
        return path;
    }

    private @Nullable GeoBuilder.Result readGeoModel(String fileName) throws IOException {
        if (dryRun) {
            source.readFile(fileName, "model", true);
            return null;
        }
        var geometry = source.readJson(fileName, "model", gson, GeoModel.class, true).orElseThrow(
            () -> new IllegalArgumentException(new RawSourceFailure(fileName, "Empty geometry " + fileName, null)));
        try {
            return GeoBuilder.build(geometry);
        } catch (IOException failure) {
            throw new IllegalStateException(
                new RawSourceFailure(fileName, "geometry " + fileName + ": " + failure.getMessage(), failure));
        } catch (RuntimeException failure) {
            throw RawModelSource.at("geometry", fileName, failure);
        }
    }

    @SuppressWarnings("SameParameterValue")
    Optional<AnimationFileProto> readAnimation(String fileName, boolean required) throws IOException {
        if (dryRun) {
            source.readFile(fileName, "animation", required);
            return Optional.empty();
        }
        return source.readJson(fileName, "animation", AnimationFile.createGson(activeProperties.mergeMultilineExpr),
            AnimationFile.class, required).map(value -> {
                try {
                    return AnimationBuilder.build(value, frontend, fileName, historicalInstructions,
                        this::reportMolangSyntax);
                } catch (RuntimeException failure) {
                    throw RawModelSource.at("animation", fileName, failure);
                }
            });
    }

    @Nullable
    private AnimationControllerFileProto readAnimationController(String fileName) throws IOException {
        if (dryRun) {
            source.readFile(fileName, "controller", true);
            return null;
        }
        var controller = source.readJson(fileName, "controller", gson, AnimationControllerFile.class, true)
            .orElseThrow(() -> new IllegalArgumentException(
                new RawSourceFailure(fileName, "Empty animation controller " + fileName, null)));
        try {
            return AnimationControllerBuilder.build(controller, frontend, fileName, historicalInstructions,
                activeProperties.mergeMultilineExpr, this::reportMolangSyntax);
        } catch (RuntimeException failure) {
            throw RawModelSource.at("controller", fileName, failure);
        }
    }

    @Nullable
    private PBRTextureSetProto readTextureSet(PBRTextureSet src, String field) throws IOException {
        if (src == null || StringUtils.isBlank(src.uv)) {
            throw new RawSourceFailure("ysm.json", "ysm.json#" + field + ".uv is missing", null);
        }
        var dst = dryRun ? null : PBRTextureSetProto.newBuilder();
        readImageBlob(src.uv, "texture", RawImageCompressor.LOSSLESS_TEXTURE, dst == null ? null : dst::setUv);
        if (!StringUtils.isBlank(src.normal)) {
            readImageBlob(src.normal, "texture/normal", RawImageCompressor.LOSSLESS_TEXTURE,
                dst == null ? null : dst::setNormal);
        }
        if (!StringUtils.isBlank(src.specular)) {
            readImageBlob(src.specular, "texture/specular", RawImageCompressor.LOSSLESS_TEXTURE,
                dst == null ? null : dst::setSpecular);
        }
        var emissive = src.emissive;
        if (StringUtils.isEmpty(emissive) && discoverEmissive) {
            var dot = src.uv.lastIndexOf('.');
            if (dot > src.uv.lastIndexOf('/') + 1 && dot < src.uv.length() - 1) {
                var candidate = src.uv.substring(0, dot) + "_e" + src.uv.substring(dot);
                if (source.hasFile(candidate))
                    emissive = candidate;
            }
        }
        if (!StringUtils.isEmpty(emissive)) {
            var image = effectImage(emissive, "texture/emissive");
            if (dst != null)
                dst.setEmissive(image);
        }
        return dst == null ? null : dst.build();
    }

    private void readEffects(@Nullable JsonElement declaration, String field,
        @Nullable RenderTargetProto.Builder target, @Nullable ModelDataProto.Builder data) throws IOException {
        if (declaration == null)
            return;
        if (!declaration.isJsonPrimitive() || !declaration.getAsJsonPrimitive().isString())
            throw new RawSourceFailure(MANIFEST_FILE_NAME, field + ": expected effects path", null);
        var path = requiredPath(declaration.getAsString(), field);
        try {
            var parser = new EffectsRawParser(source, frontend, this::reportMolangSyntax, dryRun);
            var effects = parser.parse(path, (key, file) -> {
                var image = effectImage(file, "effects/texture");
                if (target != null)
                    target.putEffectTextures(key, image);
            });
            if (data != null)
                data.setEffects(effects);
        } catch (RawSourceFailure failure) {
            throw failure;
        } catch (IOException failure) {
            throw new RawSourceFailure(path, "Invalid effects file " + path + ": " + failure.getMessage(), failure);
        } catch (RuntimeException failure) {
            throw RawModelSource.at("effects", path, failure);
        }
    }

    private ImageProto effectImage(String path, String role) throws IOException {
        // Hash every role even when two references share a payload.
        var bytes = source.readFile(path, role, true).orElseThrow();
        if (dryRun)
            return null;
        var previous = effectImages.get(path);
        if (previous != null)
            return previous;
        try (var image = prepareImage(bytes, RawImageCompressor.EFFECT_TEXTURE, role, path)) {
            var result = writeImageBlob(image);
            effectImages.put(path, result);
            return result;
        }
    }

    private ImageProto writeImageBlob(Image image) {
        return ImageProto.newBuilder().setBlobId(writer().addImageBlob(image)).setFormat(image.format().name())
            .setWidth(image.width()).setHeight(image.height()).setFrameCount(1).build();
    }

    void readImageBlob(String path, String hashType, RawImageCompressor.Policy policy,
        @Nullable Consumer<ImageProto> consumer) throws IOException {
        readImage(path, hashType, true, policy,
            image -> Objects.requireNonNull(consumer, "consumer").accept(writeImageBlob(image)));
    }

    boolean readImage(String path, String type, boolean required, RawImageCompressor.Policy policy,
        @Nullable Consumer<Image> consumer) throws IOException {
        var data = source.readFile(path, type, required);
        if (data.isEmpty()) {
            return false;
        }
        if (dryRun) {
            return true;
        }
        try (var stored = prepareImage(data.orElseThrow(), policy, type, path)) {
            Objects.requireNonNull(consumer, "consumer").accept(stored);
        }
        return true;
    }

    private Image prepareImage(NativeBuffer data, RawImageCompressor.Policy policy, String type, String path)
        throws IOException {
        try {
            return imageCompressor.prepare(data, policy, recompressImages, path, diagnostics::add);
        } catch (IOException | TextureDimensions.Invalid failure) {
            throw new RawSourceFailure(path, "Invalid " + type + " image " + path + ": " + failure.getMessage(),
                failure);
        } catch (RuntimeException failure) {
            throw RawModelSource.at(type + " image", path, failure);
        }
    }

    private List<RawSoundGroup> collectSounds(String path) throws IOException {
        try (var resources = new ResourceTransaction()) {
            var sounds = new LinkedHashMap<Hash256, RawSoundGroup>();
            var names = new LinkedHashMap<String, String>();
            var failure = new IOException[1];
            source.collectFiles(path, "", "sound", true, (name, file, data) -> {
                if (failure[0] != null) {
                    return;
                }
                var inspection = SupportedAudioProbe.inspect(data.nio());
                if (inspection.disposition() == SupportedAudioProbe.Disposition.UNKNOWN) {
                    diagnostics.add(
                        new RawModelDiagnostic(RawModelDiagnostic.Kind.UNKNOWN_AUDIO, file, inspection.diagnostic()));
                    return;
                }
                if (!inspection.playable()) {
                    failure[0] =
                        new RawSourceFailure(file, "Invalid raw sound " + file + ": " + inspection.diagnostic(), null);
                    return;
                }
                var first = names.putIfAbsent(name, file);
                if (first != null) {
                    failure[0] = new RawSourceFailure(file,
                        "Duplicate raw sound name " + name + " in " + first + " and " + file, null);
                    return;
                }
                if (dryRun) {
                    return;
                }
                var identity = ModelHashing.blake3(data);
                var group = sounds.get(identity);
                if (group == null) {
                    group = resources.own(new RawSoundGroup(identity, file, data.copy(), new ArrayList<>()));
                    sounds.put(identity, group);
                }
                group.names().add(name);
            });
            if (failure[0] != null) {
                throw failure[0];
            }
            var result = List.copyOf(sounds.values());
            resources.commit();
            return result;
        }
    }

    private void installSounds(ManifestProto.Builder manifest, PendingCommon pending) throws IOException {
        var common = Objects.requireNonNull(pending.common(), "common");
        var selected = new ArrayList<SoundProto>();
        for (var group : pending.sounds()) {
            var serial = ByteBuffer.wrap(group.identity().bytes()).getInt();
            try (var generated = SoundMediaGeneration.normalize(group.source(), serial, candidate -> {
                int firstChunkId = writer().nextBlobId();
                var candidateSounds = new ArrayList<>(selected);
                for (var name : group.names()) {
                    candidateSounds.add(candidate.sound(name, firstChunkId));
                }
                var candidateManifest = manifestWithSounds(manifest, common, candidateSounds);
                return writer().serializedLength(candidateManifest, candidate.chunks());
            })) {
                var candidate = generated.candidate();
                int firstChunkId = writer().nextBlobId();
                var ids = writer().addSoundChunks(candidate.chunks());
                if (ids.length == 0 || ids[0] != firstChunkId) {
                    throw new IOException("Sound chunk numbering is not canonical");
                }
                for (var name : group.names()) {
                    selected.add(candidate.sound(name, firstChunkId));
                }
            } catch (IOException failure) {
                throw new RawSourceFailure(group.path(),
                    "Cannot convert sound " + group.path() + ": " + failure.getMessage(), failure);
            } catch (RuntimeException failure) {
                throw RawModelSource.at("sound conversion", group.path(), failure);
            }
        }
        selected.stream().sorted(java.util.Comparator.comparing(SoundProto::name)).forEach(common::addSounds);
        manifest.setCommonAssets(common.build());
    }

    private static ManifestProto manifestWithSounds(ManifestProto.Builder manifest, CommonProto.Builder common,
        List<SoundProto> sounds) {
        var candidateCommon = CommonProto.newBuilder(common.build());
        sounds.stream().sorted(java.util.Comparator.comparing(SoundProto::name)).forEach(candidateCommon::addSounds);
        return manifest.setCommonAssets(candidateCommon.build()).build();
    }

    private record TargetPayload(String id, RenderTargetProto.Builder descriptor, ModelDataProto definition) {
    }

    private record PendingCommon(@Nullable CommonProto.Builder common, @Nullable StringDataProto strings,
        List<RawSoundGroup> sounds) implements Closeable {
        @Override
        public void close() {
            sounds.forEach(RawSoundGroup::close);
        }
    }

    private record RawSoundGroup(Hash256 identity, String path, NativeStorage source,
        List<String> names) implements Closeable {
        @Override
        public void close() {
            source.close();
        }
    }

    private void writeFunctions(@Nullable StringDataProto.Builder strings, String path) {
        source.collectFiles(path, ".molang", "molang-func", true, (name, file, buf) -> {
            if (!dryRun) {
                Objects.requireNonNull(strings, "strings")
                    .addUserFunctions(UserFunctionProto.newBuilder().setName(name)
                        .setBody(FrontendPrograms.compile(frontend, RawModelSource.readUtf8(buf),
                            MolangFrontend.SourceMode.USER_FUNCTION, file, this::reportMolangSyntax))
                        .build());
            }
        });
    }

    private void reportMolangSyntax(MolangFrontend.SourceFailure failure) {
        diagnostics.add(RawModelDiagnostic.molangSyntax(failure));
    }

    private void writeLanguageFiles(@Nullable InfoProto.Builder info, String path) {
        source.collectFiles(path, ".json", "language", true, (name, file, buf) -> {
            if (!dryRun) {
                var object = JsonParser.parseString(RawModelSource.readUtf8(buf)).getAsJsonObject();
                var language = LanguageFileProto.newBuilder().setLocale(name);
                for (var entry : object.entrySet()) {
                    if (entry.getValue().isJsonPrimitive() && entry.getValue().getAsJsonPrimitive().isString()) {
                        language.putEntries(entry.getKey(), entry.getValue().getAsString());
                    }
                }
                Objects.requireNonNull(info, "info").addLanguageFiles(language.build());
            }
        });
    }

    private ModelFileWriter writer() {
        return Objects.requireNonNull(writer, "writer");
    }

    private static StringPairProto stringPair(String key, String value) {
        return StringPairProto.newBuilder().setKey(key).setValue(value).build();
    }

    private static String normalizePath(String path) {
        if (path == null) {
            return "";
        }
        var normalized = path.replace('\\', '/');
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        while (normalized.endsWith("/") && normalized.length() > 1) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private static String joinPath(String dir, String name) {
        if (StringUtils.isBlank(dir)) {
            return name;
        }
        return dir + "/" + name;
    }

    private static String textureName(String path) {
        return removeExtension(baseName(path));
    }

    private static String fileNameWithoutExtension(String path) {
        return removeExtension(baseName(path));
    }

    private static String baseName(String path) {
        var normalized = normalizePath(path);
        var index = normalized.lastIndexOf('/');
        return index >= 0 ? normalized.substring(index + 1) : normalized;
    }

    private static String removeExtension(String path) {
        var index = path.lastIndexOf('.');
        return index >= 0 ? path.substring(0, index) : path;
    }

    @Override
    public void close() {
        if (writer != null) {
            writer.close();
        }
    }

    record Result(ModelId modelHash, @Nullable Path output, List<RawModelDiagnostic> diagnostics, String originVer) {
    }
}
