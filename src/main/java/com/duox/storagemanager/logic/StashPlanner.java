package com.duox.storagemanager.logic;

import com.duox.storagemanager.utils.InventoryUtils;
import com.duox.storagemanager.utils.ItemSerializer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class StashPlanner {
    private final ChestScoringEngine scoringEngine;

    public StashPlanner(ChestScoringEngine scoringEngine) {
        this.scoringEngine = scoringEngine;
    }

    public Map<BlockPos, List<Integer>> calculatePlan(LocalPlayer player, boolean includeHotbar, double range,
                                                      Map<BlockPos, Map<String, Integer>> cache,
                                                      Set<BlockPos> processedChests,
                                                      boolean forceDump) {
        Map<BlockPos, List<Integer>> plan = new LinkedHashMap<>();

        if (player == null) {
            return plan;
        }

        int startInv = includeHotbar ? 0 : Inventory.SELECTION_SIZE;

        for (int i = startInv; i < Inventory.INVENTORY_SIZE; i++) {
            if (!canBulkStash(player.getInventory().getItem(i))) continue;
            addInventorySlot(plan, player, i, range, cache, processedChests, forceDump);
        }

        return plan;
    }

    public Map<BlockPos, List<Integer>> calculatePlanForSlot(LocalPlayer player, int inventorySlot,
                                                               double range, Map<BlockPos, Map<String, Integer>> cache,
                                                               Set<BlockPos> processedChests, boolean forceDump) {
        Map<BlockPos, List<Integer>> plan = new LinkedHashMap<>();
        if (player != null && InventoryUtils.isPlayerInventoryIndex(inventorySlot)) {
            addInventorySlot(plan, player, inventorySlot, range, cache, processedChests, forceDump);
        }
        return plan;
    }

    public static boolean canBulkStash(ItemStack stack) {
        return !stack.isEmpty() && !FavouriteItems.contains(stack);
    }

    private void addInventorySlot(Map<BlockPos, List<Integer>> plan, LocalPlayer player,
                                  int inventorySlot, double range, Map<BlockPos, Map<String, Integer>> cache,
                                  Set<BlockPos> processedChests, boolean forceDump) {
        ItemStack stack = player.getInventory().getItem(inventorySlot);
        if (stack.isEmpty()) return;

        String itemId = ItemSerializer.serialize(stack);
        BlockPos bestChest = scoringEngine.findBestChest(stack, itemId, player.blockPosition(), range,
                cache, processedChests, forceDump);
        if (bestChest != null) {
            plan.computeIfAbsent(bestChest, k -> new ArrayList<>()).add(inventorySlot);
        }
    }
}
