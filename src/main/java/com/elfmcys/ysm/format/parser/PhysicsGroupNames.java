package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.format.parser.PhysicsRawParser.Json;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/** Aliases are local to one raw definition. Only numeric groups participate in policy assignment. */
final class PhysicsGroupNames {
    private final Map<String, Integer> names = new HashMap<>();

    void readTable(JsonReader reader, String path) throws IOException {
        // A JsonObject would silently replace duplicated names, including escaped aliases.
        if (reader.peek() == JsonToken.BEGIN_OBJECT) {
            reader.beginObject();
            while (reader.hasNext()) {
                var name = reader.nextName();
                var field = new Json(JsonParser.parseReader(reader), path + "." + name);
                register(field, name, field.integer());
            }
            reader.endObject();
        } else if (reader.peek() == JsonToken.BEGIN_ARRAY) {
            reader.beginArray();
            while (reader.hasNext()) {
                var field = new Json(JsonParser.parseReader(reader), path + "[" + names.size() + "]");
                register(field, field.string(), names.size());
            }
            reader.endArray();
        } else {
            throw new IOException(path + ": expected an object or array");
        }
    }

    private void register(Json field, String name, int id) throws IOException {
        if (name.isBlank() || names.containsKey(name))
            throw field.invalid("blank or repeated collision group name " + name);
        if (names.containsValue(id))
            throw field.invalid("repeated collision group number " + id);
        names.put(name, checked(field, id));
    }

    private static int checked(Json field, int id) throws IOException {
        if (id < 0 || id >= PhysicsCollisionGroups.GROUP_COUNT)
            throw field.invalid("expected a collision group from 0 to 15");
        return id;
    }

    private int resolve(Json field) throws IOException {
        if (!field.isString())
            return checked(field, field.integer());
        var id = names.get(field.string());
        if (id == null)
            throw field.invalid("unknown collision group " + field.string());
        return id;
    }

    int group(Json item, int fallback) throws IOException {
        return item.has("collision_group") ? resolve(item.require("collision_group")) : fallback;
    }

    int mask(Json item) throws IOException {
        boolean raw = item.has("non_collision_mask");
        boolean ignore = item.has("ignore_groups");
        boolean allow = item.has("collide_groups");
        if (raw && (ignore || allow) || ignore && allow)
            throw item.invalid("choose only one of non_collision_mask, ignore_groups and collide_groups");
        if (raw) {
            var field = item.require("non_collision_mask");
            int mask = field.integer();
            if (mask < 0 || mask > 0xffff)
                throw field.invalid("expected a mask from 0 to 65535");
            return mask;
        }
        if (!ignore && !allow)
            return 0;
        int bits = 0;
        for (var group : item.list(ignore ? "ignore_groups" : "collide_groups"))
            bits |= 1 << resolve(group);
        return ignore ? bits : bits ^ 0xffff;
    }
}
