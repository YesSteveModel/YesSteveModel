package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.format.parser.pojo.manifest.settings.ModelProperties;
import com.google.gson.Gson;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class ForceCullingPropertiesTest {
    @ParameterizedTest
    @CsvSource({"'{\"force_culling\":true}',true", "'{\"all_cutout\":true}',true", "'{}',false"})
    void acceptsHistoricalSpellingAndWritesOnlyForceCulling(String json, boolean expected) {
        var gson = new Gson();
        var properties = gson.fromJson(json, ModelProperties.class);
        assertEquals(expected, ModelInfoBuilder.modelSettings(properties).forceCulling());
        var output = gson.toJsonTree(properties).getAsJsonObject();
        assertEquals(expected, output.get("force_culling").getAsBoolean());
        assertFalse(output.has("all_cutout"));
    }
}
