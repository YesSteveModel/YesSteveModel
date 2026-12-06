package com.elfmcys.ysm.expression.host;

import com.elfmcys.ysm.util.StringPool;
import dev.semaweave.registry.StringAdapterDescriptor;
import dev.semaweave.registry.StringTypeIdentity;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.EquipmentSlot;

/** Prepares the immutable parts of builtin arguments without consulting live entities or registry contents. */
public final class BuiltinStrings {
    private static final Map<String, StringAdapterDescriptor> ADAPTERS =
        Map.of(ModelName.class.getName(), descriptor("model-name", ModelName.class, "modelName"),
            ItemSlot.class.getName(), descriptor("item-slot", ItemSlot.class, "itemSlot"), ItemName.class.getName(),
            descriptor("item-name", ItemName.class, "itemName"));

    private BuiltinStrings() {}

    public record ModelName(String text, int id) {
    }

    public record ItemSlot(String text, EquipmentSlot slot) {
    }

    public record ItemName(String text, ResourceLocation id) {
    }

    static StringAdapterDescriptor adapter(String carrier) {
        var adapter = ADAPTERS.get(carrier);
        if (adapter == null)
            throw new IllegalArgumentException("unknown builtin string carrier " + carrier);
        return adapter;
    }

    private static StringAdapterDescriptor descriptor(String key, Class<?> carrier, String parser) {
        var identity = new StringTypeIdentity("ysm:" + key, carrier, Map.of(), "ysm:" + key + ":v1");
        var owner = BuiltinStrings.class;
        return new StringAdapterDescriptor(identity, LinkedDeclaration.binding(owner, parser, carrier, String.class),
            LinkedDeclaration.binding(owner, "text", String.class, carrier),
            LinkedDeclaration.binding(owner, "sameText", boolean.class, carrier, carrier),
            LinkedDeclaration.binding(owner, "sameText", boolean.class, carrier, String.class), Map.of(),
            Optional.empty());
    }

    public static ModelName modelName(String text) {
        return new ModelName(text, StringPool.computeIfAbsent(text));
    }

    public static ItemSlot itemSlot(String text) {
        return new ItemSlot(text, equipmentSlot(text));
    }

    public static EquipmentSlot equipmentSlot(String text) {
        if (text == null)
            return null;
        return switch (text.toLowerCase(Locale.ENGLISH)) {
            case "chest" -> EquipmentSlot.CHEST;
            case "feet" -> EquipmentSlot.FEET;
            case "head" -> EquipmentSlot.HEAD;
            case "legs" -> EquipmentSlot.LEGS;
            case "mainhand" -> EquipmentSlot.MAINHAND;
            case "offhand" -> EquipmentSlot.OFFHAND;
            default -> null;
        };
    }

    public static ItemName itemName(String text) {
        // Offline AOT can parse names before the item registry exists, while preserving ordered missing results.
        return new ItemName(text, ResourceLocation.tryParse(text));
    }

    public static String text(ModelName value) {
        return value.text();
    }

    public static String text(ItemSlot value) {
        return value.text();
    }

    public static String text(ItemName value) {
        return value.text();
    }

    public static boolean sameText(ModelName left, ModelName right) {
        return left.id() == right.id();
    }

    public static boolean sameText(ItemSlot left, ItemSlot right) {
        return sameText(left, right.text());
    }

    public static boolean sameText(ItemName left, ItemName right) {
        return sameText(left, right.text());
    }

    public static boolean sameText(ModelName value, String text) {
        return value.text().equals(text);
    }

    public static boolean sameText(ItemSlot value, String text) {
        return value.text().equals(text);
    }

    public static boolean sameText(ItemName value, String text) {
        return value.text().equals(text);
    }
}
