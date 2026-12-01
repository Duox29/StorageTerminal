package com.duox.storagemanager.system;

import com.duox.storagemanager.logic.FavouriteItems;
import com.duox.storagemanager.system.settings.Setting;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import net.neoforged.fml.loading.FMLPaths;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/* Loads and saves module configuration. */
public class ConfigManager {
    private static final Logger LOGGER = LogManager.getLogger();
    private static final ConfigManager INSTANCE = new ConfigManager();
    private static final String FAVOURITE_ITEMS_KEY = "favouriteItems";

    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private final Path configPath = FMLPaths.CONFIGDIR.get().resolve("storagemanager.json");

    // Debounce config writes; the dirty flag makes rescheduling unnecessary.
    private final ScheduledExecutorService saveExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "ConfigSaver");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean isDirty = new AtomicBoolean(false);
    private static final long SAVE_DELAY_MS = 2000;

    private ConfigManager() {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (isDirty.compareAndSet(true, false)) performSave();
        }, "ConfigSaver-Flush"));
    }

    public static ConfigManager getInstance() {
        return INSTANCE;
    }

    public void load() {
        if (!Files.exists(configPath)) {
            LOGGER.info("Config file not found, creating default configuration");
            save();
            return;
        }

        try (Reader reader = new FileReader(configPath.toFile())) {
            JsonObject json = gson.fromJson(reader, JsonObject.class);
            if (json == null) {
                LOGGER.warn("Config file is empty or invalid, using defaults");
                return;
            }

            FavouriteItems.load(json.get(FAVOURITE_ITEMS_KEY));
            int loadedModules = 0;
            for (Module module : ModuleManager.INSTANCE.getModules()) {
                if (json.has(module.getName())) {
                    JsonObject moduleJson = json.getAsJsonObject(module.getName());

                    if (moduleJson.has("enabled")) {
                        module.setEnabled(moduleJson.get("enabled").getAsBoolean());
                    }

                    if (moduleJson.has("settings")) {
                        JsonObject settingsJson = moduleJson.getAsJsonObject("settings");
                        int loadedSettings = 0;
                        for (Setting<?> setting : module.getSettings()) {
                            if (settingsJson.has(setting.getName())) {
                                try {
                                    setting.load(settingsJson.get(setting.getName()));
                                    loadedSettings++;
                                } catch (Exception e) {
                                    LOGGER.error("Failed to load setting '{}' for module '{}': {}", 
                                            setting.getName(), module.getName(), e.getMessage());
                                }
                            }
                        }
                        if (loadedSettings > 0) {
                            LOGGER.debug("Loaded {} settings for module '{}'", loadedSettings, module.getName());
                        }
                    }
                    loadedModules++;
                }
            }
            LOGGER.info("Successfully loaded configuration for {} modules", loadedModules);
        } catch (IOException e) {
            LOGGER.error("Failed to load configuration file: {}", e.getMessage(), e);
        }
    }

    public void save() {
        isDirty.set(true);
        // Extra scheduled tasks lose the CAS and become no-ops.
        saveExecutor.schedule(() -> {
            if (isDirty.compareAndSet(true, false)) {
                performSave();
            }
        }, SAVE_DELAY_MS, TimeUnit.MILLISECONDS);
    }

    private synchronized void performSave() {
        JsonObject json = new JsonObject();
        json.add(FAVOURITE_ITEMS_KEY, FavouriteItems.save());

        for (Module module : ModuleManager.INSTANCE.getModules()) {
            JsonObject moduleJson = new JsonObject();
            moduleJson.addProperty("enabled", module.isEnabled());

            JsonObject settingsJson = new JsonObject();
            for (Setting<?> setting : module.getSettings()) {
                settingsJson.add(setting.getName(), setting.save());
            }
            moduleJson.add("settings", settingsJson);

            json.add(module.getName(), moduleJson);
        }

        try {
            if (!Files.exists(FMLPaths.CONFIGDIR.get())) {
                Files.createDirectories(FMLPaths.CONFIGDIR.get());
            }
            try (Writer writer = new FileWriter(configPath.toFile())) {
                gson.toJson(json, writer);
            }
            LOGGER.debug("Configuration saved successfully");
        } catch (IOException e) {
            LOGGER.error("Failed to save configuration file: {}", e.getMessage(), e);
        }
    }
}
