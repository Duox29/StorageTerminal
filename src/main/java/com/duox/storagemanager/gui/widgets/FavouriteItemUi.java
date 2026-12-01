package com.duox.storagemanager.gui.widgets;

import com.duox.storagemanager.logic.FavouriteItems;
import com.duox.storagemanager.logic.StorageTransferCoordinator;
import com.duox.storagemanager.system.ConfigManager;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

public final class FavouriteItemUi {
    private static final Identifier STAR_TEXTURE =
            Identifier.fromNamespaceAndPath("storagemanager", "textures/gui/favourite_star.png");
    private static final int STAR_SIZE = 7;

    private FavouriteItemUi() {}

    public static boolean isToggleClick(MouseButtonEvent event) {
        return isPlainModifiedLeftClick(event) && event.hasAltDown() && !event.hasControlDown();
    }

    public static boolean isQuickClick(MouseButtonEvent event) {
        return isPlainModifiedLeftClick(event) && event.hasControlDown() && !event.hasAltDown();
    }

    private static boolean isPlainModifiedLeftClick(MouseButtonEvent event) {
        return event.button() == InputConstants.MOUSE_BUTTON_LEFT && !event.hasShiftDown()
                && (event.modifiers() & InputConstants.MOD_SUPER) == 0;
    }

    public static void toggle(String key) {
        if (key.isEmpty()) return;
        if (FavouriteItems.toggle(key)) {
            StorageTransferCoordinator.cancelFavouritedQuickTransfers();
        }
        ConfigManager.getInstance().save();
        StorageUi.playClick();
    }

    public static Component tooltip(boolean favourite) {
        return Component.literal(favourite ? "§6Favourite §7(Alt-click to unfavourite)"
                : "§8[Alt-click to favourite]");
    }

    public static void drawStar(GuiGraphicsExtractor graphics, int x, int y) {
        graphics.blit(STAR_TEXTURE, x, y, x + STAR_SIZE, y + STAR_SIZE, 0, 1, 0, 1);
    }
}
