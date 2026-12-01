package com.duox.storagemanager.logic;

import com.duox.storagemanager.utils.ItemSerializer;
import com.duox.storagemanager.compat.SophisticatedStorageCompat;
import com.duox.storagemanager.utils.ChestCache;
import net.minecraft.world.item.ItemStack;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/* Scores candidate chests for stashing. */
public class ChestScoringEngine {
    private static final int UNKNOWN_SLOT_CAPACITY = -1;
    /* Stack sizes are registry constants; memoize the parsed id lookups. */
    private static final Map<String, Integer> MAX_STACK_SIZES = new HashMap<>();

    private final Level level;
    private final double distanceWeight;
    private final double concentrationWeight;
    private final double spaceWeight;
    private final double totalWeight;

    public ChestScoringEngine(Level level, double distWeight, double concWeight, double spaceWeight) {
        this.level = level;
        this.distanceWeight = distWeight;
        this.concentrationWeight = concWeight;
        this.spaceWeight = spaceWeight;
        double sum = distWeight + concWeight + spaceWeight;
        this.totalWeight = sum == 0 ? 1.0 : sum;
    }

    public BlockPos findBestChest(ItemStack stack, String itemId, BlockPos playerPos, double maxRange,
                                  Map<BlockPos, Map<String, Integer>> cache,
                                  Set<BlockPos> processedChests,
                                  boolean forceDump) {
        BlockPos bestPos = null;
        double maxScore = -1;
        double rangeSq = maxRange * maxRange;
        String baseItemId = ItemSerializer.getBaseId(itemId);

        for (Map.Entry<BlockPos, Map<String, Integer>> entry : cache.entrySet()) {
            BlockPos pos = entry.getKey();
            Map<String, Integer> contents = entry.getValue();

            double distSq = pos.distSqr(playerPos);
            if (distSq > rangeSq) {
                continue;
            }

            if (processedChests.contains(pos)) {
                continue;
            }

            BlockEntity container = level.getBlockEntity(pos);
            boolean sophisticated = SophisticatedStorageCompat.isStorage(container);
            if (sophisticated && Boolean.FALSE.equals(ChestCache.hasSpaceFor(pos, stack))) continue;

            int slotCapacity = sophisticated ? UNKNOWN_SLOT_CAPACITY : getChestCapacity(container);
            double score = scoreChest(contents, itemId, baseItemId, distSq, slotCapacity, forceDump);

            if (score > maxScore) {
                maxScore = score;
                bestPos = pos;
            }
        }

        return bestPos;
    }

    /* Scores one chest; matching, concentration, and space share a single pass. */
    private double scoreChest(Map<String, Integer> contents, String itemId, String baseItemId,
                              double distanceSquared, int slotCapacity, boolean forceDump) {
        // Match containers by base id, ignoring item components.
        long baseItemCount = 0;
        long usedCapacity = 0;
        long occupiedSlots = 0;

        for (Map.Entry<String, Integer> entry : contents.entrySet()) {
            String storedBaseId = ItemSerializer.getBaseId(entry.getKey());
            int count = entry.getValue();
            if (storedBaseId.equals(baseItemId)) {
                baseItemCount += count;
            }
            if (slotCapacity != UNKNOWN_SLOT_CAPACITY) {
                int maxStack = getMaxStackSize(storedBaseId);
                occupiedSlots += ((long) count + maxStack - 1) / maxStack;
                usedCapacity += count;
            }
        }

        // Normal stashing only uses chests that already hold this item type.
        if (!forceDump && baseItemCount == 0) {
            return -1.0;
        }

        double distScore = 1.0 / (1.0 + Math.sqrt(distanceSquared) / 10.0);
        double itemScore = Math.min(1.0, baseItemCount / 64.0);

        double spaceScore;
        if (slotCapacity == UNKNOWN_SLOT_CAPACITY) {
            // Aggregate counts cannot reveal storage upgrades. Let the menu verify space.
            spaceScore = 1.0;
        } else if (occupiedSlots >= slotCapacity) {
            // A full chest can only accept a partially filled matching stack.
            int exactCount = contents.getOrDefault(itemId, 0);
            if (exactCount == 0 || exactCount % getMaxStackSize(baseItemId) == 0) return -1.0;
            spaceScore = 0.3; // Room in the last stack.
        } else {
            spaceScore = Math.max(0, 1.0 - (double) usedCapacity / (slotCapacity * 64));
        }

        return (distScore * distanceWeight + itemScore * concentrationWeight + spaceScore * spaceWeight) / totalWeight;
    }

    private static int getMaxStackSize(String baseItemId) {
        return MAX_STACK_SIZES.computeIfAbsent(baseItemId, ChestScoringEngine::readDefaultStackSize);
    }

    private static int readDefaultStackSize(String baseItemId) {
        try {
            Identifier location = Identifier.parse(baseItemId);
            Item item = BuiltInRegistries.ITEM.getOptional(location).orElse(null);
            if (item != null) {
                return item.getDefaultMaxStackSize();
            }
        } catch (Exception e) {
            // Use the vanilla default on failure.
        }
        return 64;
    }

    private static int getChestCapacity(BlockEntity be) {
        if (be instanceof ChestBlockEntity) {
            var state = be.getBlockState();
            if (state.hasProperty(ChestBlock.TYPE) && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) return 54;
        }
        return 27;
    }
}
