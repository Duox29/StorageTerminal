package com.duox.storagemanager.logic;

import com.duox.storagemanager.utils.ItemSerializer;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;

import java.util.HashSet;
import java.util.Set;

public final class FavouriteItems {
    private static volatile Set<String> keys = Set.of();

    private FavouriteItems() {}

    public static String key(ItemStack stack) {
        if (stack.isEmpty()) return "";
        if (stack.getComponentsPatch().isPatched(DataComponents.DAMAGE)) {
            stack = stack.copy();
            stack.set(DataComponents.DAMAGE, stack.getPrototype().get(DataComponents.DAMAGE));
        }
        String key = ItemSerializer.serialize(stack);
        // A failed variant encoding must not protect an entire item type.
        return stack.getComponentsPatch().isEmpty() || key.startsWith("{") ? key : "";
    }

    public static boolean contains(ItemStack stack) {
        return !keys.isEmpty() && containsKey(key(stack));
    }

    public static boolean containsKey(String key) {
        return keys.contains(key);
    }

    public static boolean toggle(String key) {
        Set<String> updated = new HashSet<>(keys);
        boolean added = updated.add(key);
        if (!added) updated.remove(key);
        keys = Set.copyOf(updated);
        return added;
    }

    public static void load(JsonElement element) {
        Set<String> loaded = new HashSet<>();
        if (element != null && element.isJsonArray()) {
            for (JsonElement entry : element.getAsJsonArray()) {
                if (entry.isJsonPrimitive() && entry.getAsJsonPrimitive().isString()
                        && !entry.getAsString().isBlank()) {
                    loaded.add(entry.getAsString());
                }
            }
        }
        keys = Set.copyOf(loaded);
    }

    public static JsonArray save() {
        JsonArray array = new JsonArray();
        keys.stream().sorted().forEach(array::add);
        return array;
    }
}
