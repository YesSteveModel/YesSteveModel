package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.format.parser.PhysicsRawParser.Json;
import com.elfmcys.ysm.format.schema.model.effects.EffectPreset.Field;
import com.elfmcys.ysm.format.schema.model.effects.EffectPreset.Kind;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BuiltinContourSpecProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BuiltinDissolveSpecProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BuiltinDistortionSpecProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BuiltinFresnelSpecProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BuiltinMatcapSpecProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BuiltinStarSpecProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.CustomGeometrySpecProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.CustomScreenSpecProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectBlend;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectBoneGroupProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectColorSpace;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectContourStyle;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectCullMode;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectDefinitionProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectDissolveMode;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectFilter;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectParameterProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectParameterType;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectPhase;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectRoute;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectStarPointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectStarShape;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectTextureProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectWrap;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectsModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ShaderEntry;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ShaderSnippetProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.TempResolution;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Resolves one target against the same VFS traversal during capture and compilation. */
final class EffectsRawParser {
    @FunctionalInterface
    interface TextureReader {
        void read(String key, String path) throws IOException;
    }

    private record Snippet(String file, ShaderEntry entry) {
    }

    private final RawModelSource source;
    private final MolangFrontend frontend;
    private final Consumer<MolangFrontend.SourceFailure> diagnostics;
    private final boolean dryRun;
    private final EffectsModelProto.Builder model = EffectsModelProto.newBuilder();
    private final Map<Snippet, Integer> indices = new HashMap<>();
    private final Map<String, Boolean> hideBase = new LinkedHashMap<>();

    EffectsRawParser(RawModelSource source, MolangFrontend frontend, Consumer<MolangFrontend.SourceFailure> diagnostics,
        boolean dryRun) {
        this.source = source;
        this.frontend = frontend;
        this.diagnostics = diagnostics;
        this.dryRun = dryRun;
    }

    EffectsModelProto parse(String file, TextureReader textures) throws IOException {
        var bytes = source.readFile(file, "effects", true).orElseThrow();
        final Json root;
        // Nested reads may immediately overwrite the borrowed archive buffer.
        var text = StandardCharsets.UTF_8.newDecoder().decode(bytes.nio()).toString();
        try (var reader = new JsonReader(new StringReader(text))) {
            root = new Json(readValue(reader, 0), file);
            if (reader.peek() != JsonToken.END_DOCUMENT)
                throw root.invalid("trailing input");
        }
        root.fields("textures", "bone_groups", "effects");
        if (root.has("textures")) {
            var table = root.require("textures");
            for (var key : keys(table)) {
                if (key.isEmpty())
                    throw table.invalid("empty texture key");
                textures.read(key, table.require(key).string());
            }
        }
        if (root.has("bone_groups")) {
            var table = root.require("bone_groups");
            for (var bone : keys(table))
                model.addBoneGroups(
                    EffectBoneGroupProto.newBuilder().setBone(bone).setGroupId(table.require(bone).integer()).build());
        }
        for (var item : root.list("effects"))
            model.addEffects(effect(item));
        hideBase.forEach((bone, hidden) -> {
            if (hidden)
                model.addHideBaseBones(bone);
        });
        return model.build();
    }

    private static Iterable<String> keys(Json table) throws IOException {
        if (!table.value().isJsonObject())
            throw table.invalid("expected an object");
        return table.value().getAsJsonObject().keySet();
    }

    // Gson's tree adapter silently replaces duplicate group IDs, blends and parameter bindings.
    private static JsonElement readValue(JsonReader reader, int depth) throws IOException {
        // The deepest legal leaf is effects[i].geometry.parameters[j].dynamic[k].
        if (depth > 7)
            throw new IOException(reader.getPath() + ": unexpected nesting");
        if (reader.peek() == JsonToken.BEGIN_OBJECT) {
            var object = new JsonObject();
            reader.beginObject();
            while (reader.hasNext()) {
                var key = reader.nextName();
                if (object.has(key))
                    throw new IOException(reader.getPath() + ": duplicate field");
                object.add(key, readValue(reader, depth + 1));
            }
            reader.endObject();
            return object;
        }
        if (reader.peek() == JsonToken.BEGIN_ARRAY) {
            var array = new JsonArray();
            reader.beginArray();
            while (reader.hasNext())
                array.add(readValue(reader, depth + 1));
            reader.endArray();
            return array;
        }
        return JsonParser.parseReader(reader);
    }

    private EffectDefinitionProto effect(Json item) throws IOException {
        item.fields("name", "active", "distortion", "geometry", "screen", "fresnel", "matcap", "dissolve", "star",
            "contour");
        var result = EffectDefinitionProto.newBuilder().setName(item.require("name").string());
        if (item.value().getAsJsonObject().keySet().stream().filter(key -> !key.equals("name") && !key.equals("active"))
            .count() != 1)
            throw item.invalid("expected exactly one effect body");
        if (item.has("active"))
            program(item.require("active"), result::setActive);
        if (item.has("fresnel")) {
            var body = item.require("fresnel");
            var spec = BuiltinFresnelSpecProto.newBuilder().addAllParameters(surface(body, Kind.FRESNEL))
                .addAllBones(bones(body));
            if (body.has("cull_mode"))
                spec.setCullMode(body.require("cull_mode").choice(EffectCullMode.class));
            result.setFresnel(spec.build());
        } else if (item.has("matcap")) {
            var body = item.require("matcap");
            var spec =
                BuiltinMatcapSpecProto.newBuilder().addAllParameters(surface(body, Kind.MATCAP, "matcap_texture_key"))
                    .addAllBones(bones(body)).setMatcapTextureKey(body.require("matcap_texture_key").string());
            if (body.has("cull_mode"))
                spec.setCullMode(body.require("cull_mode").choice(EffectCullMode.class));
            result.setMatcap(spec.build());
        } else if (item.has("dissolve")) {
            var body = item.require("dissolve");
            if (!body.value().isJsonObject())
                throw body.invalid("expected an object");
            var spec = BuiltinDissolveSpecProto.newBuilder();
            var mode = EffectDissolveMode.SCAN;
            if (body.has("mode")) {
                mode = body.require("mode").choice(EffectDissolveMode.class);
                spec.setMode(mode);
            }
            spec.addAllParameters(surface(body, Kind.dissolve(mode), "noise_texture_key", "mode"))
                .addAllBones(bones(body)).setNoiseTextureKey(body.require("noise_texture_key").string());
            if (body.has("cull_mode"))
                spec.setCullMode(body.require("cull_mode").choice(EffectCullMode.class));
            result.setDissolve(spec.build());
        } else if (item.has("star")) {
            var body = item.require("star");
            var spec = BuiltinStarSpecProto.newBuilder()
                .addAllParameters(preset(body, Kind.STAR, new ArrayList<>(List.of("points", "shape"))));
            if (body.has("shape"))
                spec.setShape(body.require("shape").choice(EffectStarShape.class));
            for (var point : body.require("points").array()) {
                point.fields("bone", "offset");
                var binding = EffectStarPointProto.newBuilder().setBone(point.require("bone").string());
                if (point.has("offset")) {
                    var offset = point.require("offset").array();
                    if (offset.size() != 3)
                        throw point.invalid("expected three offset components");
                    for (var axis : offset)
                        binding.addOffset(axis.number());
                }
                spec.addPoints(binding.build());
            }
            result.setStar(spec.build());
        } else if (item.has("contour")) {
            var body = item.require("contour");
            if (!body.value().isJsonObject())
                throw body.invalid("expected an object");
            var spec = BuiltinContourSpecProto.newBuilder();
            var style = EffectContourStyle.OUTLINE;
            if (body.has("style")) {
                style = body.require("style").choice(EffectContourStyle.class);
                spec.setStyle(style);
            }
            spec.addAllParameters(preset(body, Kind.contour(style), new ArrayList<>(List.of("groups", "style"))));
            if (body.has("groups")) {
                var groups = body.require("groups").array();
                // An empty repeated field means all groups on the wire.
                if (groups.isEmpty())
                    throw body.invalid("expected at least one contour group");
                for (var group : groups)
                    spec.addGroups(group.integer());
            }
            result.setContour(spec.build());
        } else if (item.has("distortion")) {
            var body = item.require("distortion");
            body.fields("bones", "flow_texture_key", "effect_scale", "hide_base", "cull_mode");
            var spec = BuiltinDistortionSpecProto.newBuilder().addAllBones(bones(body))
                .setFlowTextureKey(body.require("flow_texture_key").string())
                .setEffectScale(body.require("effect_scale").number());
            if (body.has("cull_mode"))
                spec.setCullMode(body.require("cull_mode").choice(EffectCullMode.class));
            result.setDistortion(spec.build());
        } else if (item.has("geometry")) {
            var body = item.require("geometry");
            body.fields("bones", "route", "blend", "hide_base", "cull_mode", "uses_scene_color", "uses_depth", "vertex",
                "fragment", "textures", "parameters");
            var spec = CustomGeometrySpecProto.newBuilder().addAllBones(bones(body))
                .setRoute(body.require("route").choice(EffectRoute.class))
                .setUsesSceneColor(body.optionalBoolean("uses_scene_color").orElse(false))
                .setUsesDepth(body.optionalBoolean("uses_depth").orElse(false));
            if (body.has("blend"))
                spec.setBlend(body.require("blend").choice(EffectBlend.class));
            if (body.has("cull_mode"))
                spec.setCullMode(body.require("cull_mode").choice(EffectCullMode.class));
            if (body.has("vertex"))
                spec.setVertex(snippet(body.require("vertex"), ShaderEntry.VERTEX));
            spec.setFragment(snippet(body.require("fragment"), ShaderEntry.FRAGMENT));
            bindings(body, spec::addTextures, spec::addParameters);
            result.setGeometry(spec.build());
        } else {
            var body = item.require("screen");
            body.fields("uses_depth", "uses_player_mask", "temp", "resolution", "temp2", "resolution2", "composite",
                "textures", "parameters");
            var spec = CustomScreenSpecProto.newBuilder().setUsesDepth(body.optionalBoolean("uses_depth").orElse(false))
                .setUsesPlayerMask(body.optionalBoolean("uses_player_mask").orElse(false));
            if (body.has("temp"))
                spec.setTemp(snippet(body.require("temp"), ShaderEntry.TEMP));
            if (body.has("resolution"))
                spec.setResolution(body.require("resolution").choice(TempResolution.class));
            if (body.has("temp2"))
                spec.setTemp2(snippet(body.require("temp2"), ShaderEntry.TEMP));
            if (body.has("resolution2"))
                spec.setResolution2(body.require("resolution2").choice(TempResolution.class));
            spec.setComposite(snippet(body.require("composite"), ShaderEntry.COMPOSITE));
            bindings(body, spec::addTextures, spec::addParameters);
            result.setScreen(spec.build());
        }
        return result.build();
    }

    private List<EffectParameterProto> surface(Json body, Kind kind, String... options) throws IOException {
        var allowed = new ArrayList<>(List.of("bones", "hide_base", "cull_mode"));
        allowed.addAll(List.of(options));
        return preset(body, kind, allowed);
    }

    private List<EffectParameterProto> preset(Json body, Kind kind, List<String> allowed) throws IOException {
        for (var field : kind.fields())
            allowed.add(field.name());
        body.fields(allowed.toArray(String[]::new));
        var parameters = new ArrayList<EffectParameterProto>();
        for (var field : kind.fields()) {
            var result = EffectParameterProto.newBuilder().setName(field.name()).setType(field.type());
            var value = body.has(field.name()) ? body.require(field.name()) : null;
            if (value != null && value.value().isJsonObject()) {
                value.fields("default", "startup", "dynamic");
                if (value.has("startup") == value.has("dynamic"))
                    throw value.invalid("expected exactly one of startup or dynamic");
                boolean startup = value.has("startup");
                result.setPhase(startup ? EffectPhase.STARTUP : EffectPhase.DYNAMIC);
                for (var component : presetComponents(field, value.require(startup ? "startup" : "dynamic")))
                    program(component, result::addPrograms);
                value = value.has("default") ? value.require("default") : null;
            }
            if (value == null) {
                for (int i = 0; i < field.components(); i++)
                    result.addFloatDefault(field.fallback());
            } else {
                for (var component : presetComponents(field, value)) {
                    component.range(field.min(), field.max());
                    result.addFloatDefault(component.number());
                }
            }
            parameters.add(result.build());
        }
        return parameters;
    }

    private static List<Json> presetComponents(Field field, Json item) throws IOException {
        var values = components(field.type(), item);
        if (values.size() != field.components())
            throw item.invalid("expected " + field.components() + " components");
        return values;
    }

    private List<String> bones(Json body) throws IOException {
        var names = new ArrayList<String>();
        var hidden = body.optionalBoolean("hide_base");
        for (var bone : body.require("bones").array()) {
            var name = bone.string();
            names.add(name);
            if (hidden.isPresent()) {
                var previous = hideBase.putIfAbsent(name, hidden.get());
                if (previous != null && !previous.equals(hidden.get()))
                    throw bone.invalid("conflicting hide_base for " + name);
            }
        }
        return names;
    }

    private int snippet(Json field, ShaderEntry entry) throws IOException {
        var file = field.string();
        var key = new Snippet(file, entry);
        var previous = indices.get(key);
        if (previous != null)
            return previous;
        if (indices.size() == 32)
            throw field.invalid("more than 32 shader snippets");
        var bytes = source.readFile(file, "effects/shader", true).orElseThrow();
        if (bytes.size() > 65536)
            throw new RawSourceFailure(file, "Shader exceeds 64 KiB: " + file, null);
        if (!dryRun)
            model.addShaderSnippets(
                ShaderSnippetProto.newBuilder().setPath(file).setEntry(entry).setSource(bytes.nio()).build());
        var index = indices.size();
        indices.put(key, index);
        return index;
    }

    private void bindings(Json body, Consumer<EffectTextureProto> textures, Consumer<EffectParameterProto> parameters)
        throws IOException {
        for (var texture : body.list("textures")) {
            texture.fields("slot", "key", "wrap", "filter", "color_space");
            textures.accept(EffectTextureProto.newBuilder().setSlot(texture.require("slot").integer())
                .setKey(texture.require("key").string()).setWrap(texture.require("wrap").choice(EffectWrap.class))
                .setFilter(texture.require("filter").choice(EffectFilter.class))
                .setColorSpace(texture.require("color_space").choice(EffectColorSpace.class)).build());
        }
        for (var parameter : body.list("parameters"))
            parameters.accept(parameter(parameter));
    }

    private EffectParameterProto parameter(Json item) throws IOException {
        item.fields("name", "type", "default", "startup", "dynamic");
        var type = item.require("type").choice(EffectParameterType.class);
        var result = EffectParameterProto.newBuilder().setName(item.require("name").string()).setType(type);
        if (item.has("default")) {
            var value = item.require("default");
            switch (type) {
                case BOOL -> result.setBoolDefault(value.bool());
                case INT -> result.setIntDefault(value.integer());
                default -> {
                    for (var component : components(type, value))
                        result.addFloatDefault(component.number());
                }
            }
        }
        if (item.has("startup") && item.has("dynamic"))
            throw item.invalid("choose either startup or dynamic");
        if (item.has("startup") || item.has("dynamic")) {
            var startup = item.has("startup");
            result.setPhase(startup ? EffectPhase.STARTUP : EffectPhase.DYNAMIC);
            for (var component : components(type, item.require(startup ? "startup" : "dynamic")))
                program(component, result::addPrograms);
        }
        return result.build();
    }

    private static List<Json> components(EffectParameterType type, Json item) throws IOException {
        return switch (type) {
            case VEC2, VEC3, VEC4 -> {
                var values = item.array();
                if (values.isEmpty())
                    throw item.invalid("expected vector components");
                yield values;
            }
            default -> List.of(item);
        };
    }

    private void program(Json item, Consumer<ProgramProto> sink) throws IOException {
        var text = item.string();
        if (!dryRun)
            sink.accept(FrontendPrograms.compile(frontend, text, MolangFrontend.SourceMode.EXPRESSION, item.path(),
                diagnostics));
    }
}
