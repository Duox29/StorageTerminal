package com.duox.storagemanager.logic;

import com.duox.storagemanager.utils.ItemSerializer;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Allocates cached stock to requests without opening containers or changing the cache. */
public final class RetrievalPlanner {
    public record Plan(Map<BlockPos, Map<String, Integer>> withdrawals, Map<String, Integer> missing) {}

    private record Chest(BlockPos pos, Map<String, Integer> contents, int priority, double distanceSquared) {}

    private RetrievalPlanner() {}

    public static Plan calculate(Map<String, Integer> requests, Map<BlockPos, Map<String, Integer>> cache,
                                 BlockPos playerPos, boolean allowBaseIdFallback) {
        Map<String, Integer> missing = new HashMap<>(requests);
        missing.values().removeIf(count -> count <= 0);

        List<Chest> chests = new ArrayList<>();
        for (var entry : cache.entrySet()) {
            BlockPos pos = entry.getKey();
            Map<String, Integer> contents = entry.getValue();
            if (!contents.isEmpty()) {
                chests.add(new Chest(pos, contents, smallestExactStock(contents, missing), pos.distSqr(playerPos)));
            }
        }
        chests.sort(Comparator.comparingInt(Chest::priority).thenComparingDouble(Chest::distanceSquared));

        Map<BlockPos, Map<String, Integer>> withdrawals = new HashMap<>();
        // Reserve exact requests across all chests before recipe fallback can use their stock.
        for (Chest chest : chests) {
            if (missing.isEmpty()) break;
            var requestsToAllocate = missing.entrySet().iterator();
            while (requestsToAllocate.hasNext()) {
                var request = requestsToAllocate.next();
                int count = Math.min(request.getValue(), chest.contents().getOrDefault(request.getKey(), 0));
                if (count <= 0) continue;
                withdrawals.computeIfAbsent(chest.pos(), pos -> new HashMap<>()).put(request.getKey(), count);
                if (count == request.getValue()) requestsToAllocate.remove();
                else request.setValue(request.getValue() - count);
            }
        }

        if (allowBaseIdFallback && missing.keySet().stream().anyMatch(key -> !key.startsWith("{"))) {
            for (Chest chest : chests) {
                if (missing.isEmpty()) break;
                allocateVariants(chest, withdrawals, missing);
            }
        }

        Map<BlockPos, Map<String, Integer>> ordered = new LinkedHashMap<>();
        for (Chest chest : chests) {
            Map<String, Integer> items = withdrawals.get(chest.pos());
            if (items != null) ordered.put(chest.pos(), items);
        }
        return new Plan(ordered, missing);
    }

    private static void allocateVariants(Chest chest, Map<BlockPos, Map<String, Integer>> withdrawals,
                                         Map<String, Integer> missing) {
        Map<String, Integer> reserved = withdrawals.getOrDefault(chest.pos(), Map.of());
        for (var entry : chest.contents().entrySet()) {
            String key = entry.getKey();
            String baseId = ItemSerializer.getBaseId(key);
            if (key.equals(baseId)) continue;
            int needed = missing.getOrDefault(baseId, 0);
            int count = Math.min(needed, entry.getValue() - reserved.getOrDefault(key, 0));
            if (count <= 0) continue;

            withdrawals.computeIfAbsent(chest.pos(), pos -> new HashMap<>()).merge(key, count, Integer::sum);
            if (count == needed) missing.remove(baseId);
            else missing.put(baseId, needed - count);
            if (missing.isEmpty()) return;
        }
    }

    private static int smallestExactStock(Map<String, Integer> contents, Map<String, Integer> requests) {
        int min = Integer.MAX_VALUE;
        for (String itemId : requests.keySet()) {
            min = Math.min(min, contents.getOrDefault(itemId, Integer.MAX_VALUE));
        }
        return min;
    }
}
