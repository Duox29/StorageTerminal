package com.duox.storagemanager.modules;

import com.duox.storagemanager.compat.SophisticatedStorageCompat;
import com.duox.storagemanager.gui.StorageScreen;
import com.duox.storagemanager.logic.RetrievalPlanner;
import com.duox.storagemanager.logic.StorageTransferCoordinator;
import com.duox.storagemanager.system.ModuleManager;
import com.duox.storagemanager.system.Module;
import com.duox.storagemanager.system.settings.BooleanSetting;
import com.duox.storagemanager.system.settings.NumberSetting;
import com.duox.storagemanager.utils.*;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.client.gui.screens.inventory.CraftingScreen;
import net.minecraft.world.level.block.CraftingTableBlock;

import java.util.*;

/* Plans and executes item retrieval from cached chests. */
public class StorageManager extends Module {
    // Editable requests and the submitted snapshot are separate.
    private final Map<String, Integer> requestQueue = new HashMap<>();
    private Map<String, Integer> requestsToPlan = Map.of();

    // Chest position -> remaining items to withdraw, in planner order.
    private Map<BlockPos, Map<String, Integer>> retrievalPlan = Map.of();
    private Iterator<Map.Entry<BlockPos, Map<String, Integer>>> retrievalIterator;
    private Map.Entry<BlockPos, Map<String, Integer>> currentTargetEntry;

    private java.util.function.Consumer<CraftingScreen> pendingRecipeTransfer;
    private CraftingScreen pendingRecipeScreen;

    private enum State {
        IDLE,
        PLANNING,
        OPENING_CHEST,
        WAITING_FOR_OPEN,
        WITHDRAWING,
        CLOSING_CHEST,
        WAITING_FOR_RETURN_OPEN
    }

    private State currentState = State.IDLE;
    private BlockPos returnToContainerPos = null;
    private int waitTimer = 0;
    private int silentContainerId = -1;
    private int targetedInventorySlot = -1;
    private int targetedRequestedCount;
    private int targetedTransferredCount;
    private ItemStack targetedExpectedStack = ItemStack.EMPTY;
    private boolean cancelTargeted;

    public final NumberSetting panelX = new NumberSetting("Panel X", 300, 0, 2560, 1);
    public final NumberSetting panelY = new NumberSetting("Panel Y", 100, 0, 1440, 1);
    public final BooleanSetting autoRequestRecipe = new BooleanSetting("Auto-Request Recipes", true);

    public final NumberSetting panelScale = new NumberSetting("Panel Scale", 1.0, 0.5, 2.0, 0.1);
    public final NumberSetting panelGridCols = new NumberSetting("Panel Columns", 8, 4, 16, 1);
    public final NumberSetting panelGridRows = new NumberSetting("Panel Rows", 7, 4, 16, 1);

    public final NumberSetting screenScale = new NumberSetting("Screen Scale", 1.0, 0.5, 2.0, 0.1);
    public final NumberSetting screenGridCols = new NumberSetting("Screen Columns", 9, 4, 16, 1);
    public final NumberSetting screenGridRows = new NumberSetting("Screen Rows", 9, 4, 16, 1);

    // Radius used to build the active cache.
    public final NumberSetting scanRange = new NumberSetting("Scan Range", 16.0, 4.0, 64.0, 1.0);

    // Retrieval pacing. Waits are inclusive tick counts, so each minimum delays one extra tick.
    public final NumberSetting chestOpenWait = new NumberSetting("Chest Open Wait", 11.0, 1.0, 100.0, 1.0);
    public final NumberSetting withdrawDelay = new NumberSetting("Withdraw Delay", 0.0, 0.0, 100.0, 1.0);
    public final NumberSetting withdrawPerTick = new NumberSetting("Withdraw/Tick", 1.0, 1.0, 27.0, 1.0);

    public StorageManager() {
        super("StorageManager", "Manage items from cached chests.");
        this.getKeyMapping().setKey(
                InputConstants.Type.KEYBOARD.getOrCreate(InputConstants.KEY_V));
        this.addSetting(panelX);
        this.addSetting(panelY);
        this.addSetting(autoRequestRecipe);
        this.addSetting(panelScale);
        this.addSetting(panelGridCols);
        this.addSetting(panelGridRows);
        this.addSetting(screenScale);
        this.addSetting(screenGridCols);
        this.addSetting(screenGridRows);
        this.addSetting(scanRange);
        this.addSetting(chestOpenWait);
        this.addSetting(withdrawDelay);
        this.addSetting(withdrawPerTick);
    }

    @Override
    public void onEnable() {
        if (mc.player == null || cancelTargeted)
            return;

        if (!requestQueue.isEmpty()) {
            startRetrieval();
        } else {
            mc.gui.setScreen(new StorageScreen(this));
        }
    }

    @Override
    public void onDisable() {
        StorageTransferCoordinator.cancelForDisable();
        if (mc.player != null && mc.level != null && awaitingSilentContainer()) {
            cancelTargeted = true;
            clearPendingRequests();
            return;
        }
        InventoryUtils.closeSilentIfOpen(silentContainerId);
        resetState();
        clearPendingRequests();
    }

    @Override
    public void onWorldChanged() {
        InventoryUtils.closeSilentIfOpen(silentContainerId);
        resetState();
        clearPendingRequests();
    }

    @Override
    public void onTick() {
        if (mc.player == null || mc.level == null) {
            this.setEnabled(false); // Disable when the player leaves the world.
            return;
        }

        if (cancelTargeted) {
            if (awaitingSilentContainer()) {
                waitForContainer();
            } else {
                InventoryUtils.closeSilentIfOpen(silentContainerId);
                resetState();
            }
            return;
        }

        switch (currentState) {
            case PLANNING:
                calculateRetrievalPlan();
                break;
            case OPENING_CHEST:
                openTargetSilent();
                break;
            case WAITING_FOR_OPEN:
                waitForContainer();
                break;
            case WITHDRAWING:
                performWithdrawal();
                break;
            case CLOSING_CHEST:
                closeSilent();
                break;
            case WAITING_FOR_RETURN_OPEN:
                handleWaitingForReturn();
                break;
            case IDLE:
                break;
        }
    }

    public void addToRequestQueue(String itemId, int quantity) {
        long total = (long) requestQueue.getOrDefault(itemId, 0) + quantity;
        requestQueue.put(itemId, (int) Math.max(0, Math.min(Integer.MAX_VALUE, total)));
    }

    public void clearPendingRequests() {
        requestQueue.clear();
    }

    public boolean isRetrieving() {
        return currentState != State.IDLE;
    }

    public void cancelTargetedRetrieval() {
        if (targetedInventorySlot >= 0) cancelTargeted = true;
    }

    public boolean isCancelling() {
        return cancelTargeted;
    }

    public int getQueued(String itemId) {
        return requestQueue.getOrDefault(itemId, 0);
    }

    public void adjustQueued(String itemId, int delta, int max) {
        int target = (int) Math.max(0L, Math.min((long) max, (long) getQueued(itemId) + delta));
        if (target == 0) {
            requestQueue.remove(itemId);
        } else {
            requestQueue.put(itemId, target);
        }
    }

    public void startRetrieval() {
        if (requestQueue.isEmpty()) {
            if (currentState == State.IDLE) sendMessage("Queue is empty.");
            return;
        }
        StorageTransferCoordinator.retrieveRequests(requestQueue);
        requestQueue.clear();
    }

    public boolean startQueuedRetrieval(Map<String, Integer> requests) {
        if (!canStartRetrieval() || requests.isEmpty()) return false;
        beginPlanning(Map.copyOf(requests));
        return true;
    }

    public boolean startRecipeRetrieval(Map<String, Integer> requests, BlockPos pos, int menuId,
                                        java.util.function.Consumer<CraftingScreen> completion) {
        if (mc.player == null || mc.level == null || mc.player.containerMenu.containerId != menuId
                || !(mc.gui.screen() instanceof CraftingScreen screen) || screen.getMenu() != mc.player.containerMenu
                || !(mc.level.getBlockState(pos).getBlock() instanceof CraftingTableBlock)) return false;
        if (!startQueuedRetrieval(requests)) return false;
        returnToContainerPos = pos;
        pendingRecipeTransfer = completion;
        pendingRecipeScreen = screen;
        return true;
    }

    private void finishRecipeTransfer(CraftingScreen screen) {
        var completion = pendingRecipeTransfer;
        pendingRecipeTransfer = null;
        if (completion != null) completion.accept(screen);
    }

    public void cancelRecipeTransfer() {
        finishRecipeTransfer(null);
        pendingRecipeScreen = null;
    }

    /** Starts a direct drag transfer into one player inventory slot. */
    public boolean startTargetedRetrieval(String itemId, int quantity, int inventorySlot,
                                           ItemStack expectedStack) {
        if (!canStartRetrieval() || !InventoryUtils.isPlayerInventoryIndex(inventorySlot)
                || quantity <= 0 || itemId == null || expectedStack == null || expectedStack.isEmpty()
                || !itemId.equals(ItemSerializer.serialize(expectedStack))) {
            return false;
        }

        // A queued drag may start after another transfer fills its chosen slot.
        // Resolve a new empty slot once, before planning the normal request.
        if (!mc.player.getInventory().getItem(inventorySlot).isEmpty()) {
            inventorySlot = InventoryUtils.findEmptyInventorySlot();
            if (inventorySlot < 0) return false;
        }

        targetedInventorySlot = inventorySlot;
        targetedRequestedCount = quantity;
        targetedTransferredCount = 0;
        targetedExpectedStack = expectedStack.copy();
        beginPlanning(Map.of(itemId, quantity));
        return true;
    }

    private boolean canStartRetrieval() {
        if (!isEnabled() || mc.player == null || currentState != State.IDLE
                || !mc.player.containerMenu.getCarried().isEmpty()) return false;
        AutoStash stash = ModuleManager.INSTANCE.getModule(AutoStash.class);
        return stash == null || !stash.isSilentMode();
    }

    private void beginPlanning(Map<String, Integer> requests) {
        requestsToPlan = requests;
        returnToContainerPos = null;
        currentState = State.PLANNING;
    }

    private boolean awaitingSilentContainer() {
        return currentState == State.WAITING_FOR_OPEN && silentContainerId == -1 && waitTimer > 0;
    }

    public void ensureCacheLoaded() {
        if (ChestCache.ensureLoaded(mc)) {
            int size = ChestCache.getCachedChestCount();
            sendMessage("§aLoaded cache for " + CacheUtils.getDimensionId(mc) + " (" + size + " chests).");
        }
    }

    private void resetState() {
        cancelRecipeTransfer();
        finishRetrieval();
        returnToContainerPos = null;
        silentContainerId = -1;
        requestsToPlan = Map.of();
        cancelTargeted = false;
    }

    private void calculateRetrievalPlan() {
        RetrievalPlanner.Plan plan = RetrievalPlanner.calculate(requestsToPlan, ChestCache.getActiveCache(),
                mc.player.blockPosition(), targetedInventorySlot < 0);
        requestsToPlan = Map.of();
        retrievalPlan = plan.withdrawals();

        if (!plan.missing().isEmpty()) {
            sendMessage("Warning: Cannot find all items. Missing: " + plan.missing());
            finishRecipeTransfer(null);
        }
        if (retrievalPlan.isEmpty()) {
            cancelRecipeTransfer();
            returnToContainerPos = null;
            sendMessage("Could not find any items to retrieve.");
            finishRetrieval();
            return;
        }

        retrievalIterator = retrievalPlan.entrySet().iterator();
        moveToNextTarget();
    }

    private void finishRetrieval() {
        currentState = State.IDLE;
        retrievalPlan = Map.of();
        retrievalIterator = null;
        currentTargetEntry = null;
        targetedInventorySlot = -1;
        targetedRequestedCount = 0;
        targetedTransferredCount = 0;
        targetedExpectedStack = ItemStack.EMPTY;
    }

    private void moveToNextTarget() {
        if (retrievalIterator.hasNext()) {
            currentTargetEntry = retrievalIterator.next();
            currentState = State.OPENING_CHEST;
            return;
        }

        if (targetedInventorySlot >= 0) {
            sendMessage(targetedTransferredCount == 0
                    ? "No dragged items could be placed in the target slot."
                    : "Drag retrieved " + targetedTransferredCount + "/" + targetedRequestedCount + " items.");
        } else {
            sendMessage("Retrieval complete.");
        }

        if (pendingRecipeTransfer != null && retrievalPlan.values().stream()
                .flatMap(items -> items.values().stream()).anyMatch(count -> count > 0)) {
            finishRecipeTransfer(null);
        }
        if (pendingRecipeScreen != null && mc.gui.screen() != pendingRecipeScreen) {
            finishRecipeTransfer(null);
            returnToContainerPos = null;
        }
        pendingRecipeScreen = null;
        if (returnToContainerPos != null) {
            openReturnContainer();
            waitTimer = 20;
            currentState = State.WAITING_FOR_RETURN_OPEN;
        } else {
            finishRetrieval();
        }
    }

    private void handleWaitingForReturn() {
        if (mc.player != null && mc.gui.screen() instanceof CraftingScreen screen
                && screen.getMenu() == mc.player.containerMenu
                && Objects.equals(returnToContainerPos,
                        ManualContainerTracker.getConfirmedManualContainer(screen.getMenu().containerId))) {
            returnToContainerPos = null;
            finishRetrieval();
            finishRecipeTransfer(screen);
        } else if (--waitTimer <= 0) {
            returnToContainerPos = null;
            finishRecipeTransfer(null);
            finishRetrieval();
        }
    }

    private void openTargetSilent() {
        if (currentTargetEntry == null) return;

        silentContainerId = -1;
        InventoryUtils.useItemOnSilently(currentTargetEntry.getKey());

        currentState = State.WAITING_FOR_OPEN;
        waitTimer = chestOpenWait.getInt();
    }

    private void waitForContainer() {
        if (silentContainerId != -1 && mc.player.containerMenu.containerId == silentContainerId) {
            currentState = State.WITHDRAWING;
            return;
        }
        waitTimer--;
        if (waitTimer <= 0) {
            sendMessage("Timeout opening chest at " + currentTargetEntry.getKey());
            currentState = State.CLOSING_CHEST;
        }
    }

    public void onSilentContainerOpen(int containerId, MenuType<?> menuType) {
        if (currentState == State.WAITING_FOR_OPEN && currentTargetEntry != null
                && InventoryUtils.matchesStorageMenu(currentTargetEntry.getKey(), menuType)) {
            this.silentContainerId = containerId;
        }
    }

    public boolean isSilentMode() {
        return (this.isEnabled() || cancelTargeted) && (currentState != State.IDLE
                && currentState != State.PLANNING && currentState != State.WAITING_FOR_RETURN_OPEN);
    }

    public boolean isWaitingForSilentOpen() {
        return currentState == State.WAITING_FOR_OPEN && isSilentMode();
    }

    public boolean isRestoringCraftingScreen() {
        return currentState == State.WAITING_FOR_RETURN_OPEN && mc.player != null
                && mc.gui.screen() instanceof CraftingScreen screen
                && screen.getMenu() != mc.player.containerMenu
                && mc.player.containerMenu instanceof net.minecraft.world.inventory.CraftingMenu;
    }

    private void performWithdrawal() {
        if (waitTimer > 0) {
            waitTimer--;
            return;
        }
        waitTimer = withdrawDelay.getInt();

        AbstractContainerMenu menu = mc.player.containerMenu;
        if (silentContainerId == -1 || menu.containerId != silentContainerId) {
            currentState = State.CLOSING_CHEST;
            return;
        }
        int containerSlots = InventoryUtils.storageSlotCount(menu);
        if (containerSlots <= 0 || !processContainerSlots(menu, currentTargetEntry.getValue(), containerSlots)) {
            currentState = State.CLOSING_CHEST;
        }
    }

    private boolean processContainerSlots(AbstractContainerMenu menu, Map<String, Integer> itemsToTake, int containerSlots) {
        int limit = withdrawPerTick.getInt();
        int moves = 0;

        for (int i = 0; i < containerSlots && moves < limit; i++) {
            ItemStack stack = menu.getSlot(i).getItem();
            if (stack.isEmpty()) continue;

            String itemId = ItemSerializer.serialize(stack);
            int needed = itemsToTake.getOrDefault(itemId, 0);
            if (needed <= 0) continue;

            if (tryWithdrawItem(menu, i, stack, itemId, needed, containerSlots)) {
                moves++;
            }
        }
        return moves > 0;
    }

    private boolean tryWithdrawItem(AbstractContainerMenu menu, int slotIndex, ItemStack stack, String itemId,
                                    int needed, int containerSlots) {
        int inSlot = stack.getCount();
        int actualTaken;

        if (targetedInventorySlot >= 0) {
            actualTaken = transferToTargetSlot(menu, slotIndex, stack, needed, containerSlots);
        } else if (inSlot <= needed
                && !SophisticatedStorageCompat.isStorage(mc.level.getBlockEntity(currentTargetEntry.getKey()))) {
            actualTaken = transferFullStack(menu, slotIndex, stack);
        } else {
            // Sophisticated Storage quick-move may target an open upgrade tab.
            actualTaken = transferPartialStack(menu, slotIndex, needed);
        }

        if (actualTaken > 0) {
            if (targetedInventorySlot >= 0) targetedTransferredCount += actualTaken;
            ChestCache.recordWithdrawal(currentTargetEntry.getKey(), itemId, actualTaken);
            currentTargetEntry.getValue().put(itemId, needed - actualTaken);
            return true;
        }
        return false;
    }

    private int transferToTargetSlot(AbstractContainerMenu menu, int chestSlot, ItemStack stack,
                                     int needed, int containerSlots) {
        int playerSlot = InventoryUtils.findPlayerMenuSlot(menu, targetedInventorySlot);
        if (playerSlot < containerSlots || playerSlot >= menu.slots.size()
                || !menu.getCarried().isEmpty()
                || !ItemStack.isSameItemSameComponents(stack, targetedExpectedStack)) return 0;

        int move = Math.min(Math.min(Math.min(needed, stack.getCount()), stack.getMaxStackSize()),
                InventoryUtils.getSlotSpace(menu.getSlot(playerSlot), stack));
        return move > 0 ? moveItemsToSlot(menu, chestSlot, playerSlot, move) : 0;
    }

    private int moveItemsToSlot(AbstractContainerMenu menu, int sourceSlot, int targetSlot, int move) {
        ItemStack source = menu.getSlot(sourceSlot).getItem().copy();
        int before = menu.getSlot(targetSlot).getItem().getCount();
        InventoryUtils.pickup(menu, sourceSlot);
        int held = menu.getCarried().getCount();
        move = Math.min(move, held);
        if (move == held && move > 0) {
            InventoryUtils.pickup(menu, targetSlot);
        } else {
            for (int i = 0; i < move; i++) InventoryUtils.dropOne(menu, targetSlot);
        }
        if (!menu.getCarried().isEmpty()) InventoryUtils.pickup(menu, sourceSlot);

        ItemStack after = menu.getSlot(targetSlot).getItem();
        return !after.isEmpty() && ItemStack.isSameItemSameComponents(after, source)
                ? Math.max(0, after.getCount() - before) : 0;
    }

    private int transferFullStack(AbstractContainerMenu menu, int slotIndex, ItemStack stack) {
        int space = InventoryUtils.calculatePlayerSpace(menu, stack);
        int toMove = Math.min(Math.min(stack.getCount(), space), stack.getMaxStackSize());

        if (toMove > 0) {
            int before = stack.getCount();
            InventoryUtils.quickMove(menu, slotIndex);
            return Math.max(0, before - menu.getSlot(slotIndex).getItem().getCount());
        }
        return 0;
    }

    private int transferPartialStack(AbstractContainerMenu menu, int slotIndex, int needed) {
        ItemStack stack = menu.getSlot(slotIndex).getItem();
        for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
            int targetSlot = InventoryUtils.findPlayerMenuSlot(menu, InventoryUtils.mainInventoryFirst(i));
            if (targetSlot < 0) continue;
            var slot = menu.getSlot(targetSlot);
            int space = InventoryUtils.getSlotSpace(slot, stack);
            if (slot.isActive() && space > 0) {
                return moveItemsToSlot(menu, slotIndex, targetSlot,
                        Math.min(Math.min(needed, stack.getMaxStackSize()), space));
            }
        }
        return 0;
    }

    private void closeSilent() {
        InventoryUtils.closeSilentIfOpen(silentContainerId);
        silentContainerId = -1;

        moveToNextTarget();
    }

    private void openReturnContainer() {
        if (returnToContainerPos == null) return;
        // The reopened table has a new menu ID; register it as the restored
        // manual container so subsequent JEI transfers can find the table.
        InventoryUtils.useItemOnSilently(returnToContainerPos, true);
    }

    private void sendMessage(String message) {
        com.duox.storagemanager.utils.ToastUtils.sendToast("§6StorageManager", message);
    }

}
