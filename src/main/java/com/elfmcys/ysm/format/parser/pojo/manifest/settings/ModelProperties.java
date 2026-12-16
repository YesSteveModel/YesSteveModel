package com.elfmcys.ysm.format.parser.pojo.manifest.settings;

import com.google.gson.JsonSyntaxException;
import com.google.gson.TypeAdapter;
import com.google.gson.annotations.JsonAdapter;
import com.google.gson.annotations.SerializedName;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;

public class ModelProperties {
    @SerializedName("height_scale")
    public float heightScale = 0.7f;

    @SerializedName("width_scale")
    public float widthScale = 0.7f;

    @SerializedName("extra_animation")
    public LinkedHashMap<String, String> extraAnimation = new LinkedHashMap<>();

    @SerializedName("extra_animation_buttons")
    public ArrayList<ExtraAnimationButton> extraAnimationButtons = new ArrayList<>();

    @SerializedName("extra_animation_classify")
    public ArrayList<ExtraAnimationClassify> extraAnimationClassify = new ArrayList<>();

    @SerializedName("default_texture")
    public String defaultTexture = "";

    @SerializedName("preview_animation")
    public String previewAnimation = "";

    @SerializedName("render_layers_first")
    public boolean renderLayersFirst = false;

    public boolean free = false;

    @SerializedName(value = "origin_ver", alternate = {"originVer"})
    public String originVer;

    @SerializedName("individual_extra_player_update")
    @JsonAdapter(value = StrictBoolean.class, nullSafe = false)
    public @Nullable Boolean individualExtraPlayerUpdate;

    @SerializedName("individual_shadow_player_update")
    @JsonAdapter(value = StrictBoolean.class, nullSafe = false)
    public @Nullable Boolean individualShadowPlayerUpdate;

    @SerializedName(value = "force_culling", alternate = {"all_cutout"})
    public boolean forceCulling = false;

    @SerializedName("disable_preview_rotation")
    public boolean disablePreviewRotation = false;

    @SerializedName("gui_no_lighting")
    public boolean guiNoLighting = false;

    @SerializedName("merge_multiline_expr")
    public boolean mergeMultilineExpr = false;

    @SerializedName("gui_foreground")
    public String guiForeground;

    @SerializedName("gui_background")
    public String guiBackground;

    @SerializedName("icon")
    public String icon;

    @SerializedName("thumbnail")
    public String thumbnail;

    // Gson's default adapter accepts strings and collapses explicit null into absence.
    private static final class StrictBoolean extends TypeAdapter<Boolean> {
        @Override
        public Boolean read(JsonReader reader) throws IOException {
            if (reader.peek() != JsonToken.BOOLEAN) {
                throw new JsonSyntaxException(reader.getPath() + ": expected a boolean");
            }
            return reader.nextBoolean();
        }

        @Override
        public void write(JsonWriter writer, Boolean value) throws IOException {
            writer.value(value);
        }
    }
}
