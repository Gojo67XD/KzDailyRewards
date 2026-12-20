package com.kzdailyrewards;

import com.kzdailyrewards.config.ConfigUpdater;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ConfigUpdaterTest {

    @Test
    void upgradesExistingConfigWithoutOverwritingUserValuesOrRewritingWhenCurrent(@TempDir Path dir) throws IOException {
        Path pluginDir = dir.resolve("KzDailyRewards");
        Files.createDirectories(pluginDir);
        Path configPath = pluginDir.resolve("config.yml");
        Files.writeString(configPath, """
                timezone: "Asia/Karachi"
                required-daily-minutes: 25
                database:
                  type: mysql
                discord:
                  enabled: true
                  webhook-url: "https://discord.com/api/webhooks/123/secret"
                """, StandardCharsets.UTF_8);

        Plugin plugin = proxyPlugin(pluginDir.toFile());
        ConfigUpdater.UpdateResult first = ConfigUpdater.updateMainConfig(plugin);
        assertTrue(first.keysAdded() > 0);
        assertTrue(first.migratedAliases());
        assertTrue(Files.exists(pluginDir.resolve("config.yml.bak")));

        YamlConfiguration upgraded = YamlConfiguration.loadConfiguration(configPath.toFile());
        assertEquals("Asia/Karachi", upgraded.getString("timezone"));
        assertEquals(25, upgraded.getInt("required-daily-minutes"));
        assertEquals("mysql", upgraded.getString("database.active-db"));
        assertTrue(upgraded.getBoolean("discord.webhook.enabled"));
        assertEquals("https://discord.com/api/webhooks/123/secret", upgraded.getString("discord.webhook.url"));
        assertEquals(60, upgraded.getInt("processing.delivery.lease-seconds"));
        assertEquals(7, upgraded.getInt("storage.claim-locks.completed-retention-days"));
        assertFalse(upgraded.getBoolean("network.multi-server"));

        // Second run is a clean no-op
        ConfigUpdater.UpdateResult second = ConfigUpdater.updateMainConfig(plugin);
        assertFalse(second.changed());
    }

    @Test
    void importsLegacyKzDailyConfigOnFreshInstallAndLeavesLegacyUntouched(@TempDir Path dir) throws IOException {
        Path legacyDir = dir.resolve("KzDaily");
        Files.createDirectories(legacyDir);
        Path legacyConfig = legacyDir.resolve("config.yml");
        String legacyText = """
                timezone: "UTC"
                required-daily-minutes: 15
                active-db: postgresql
                """;
        Files.writeString(legacyConfig, legacyText, StandardCharsets.UTF_8);

        Path pluginDir = dir.resolve("KzDailyRewards");
        Files.createDirectories(pluginDir);
        Plugin plugin = proxyPlugin(pluginDir.toFile());

        ConfigUpdater.UpdateResult result = ConfigUpdater.updateMainConfig(plugin);
        assertTrue(result.importedLegacy());
        assertEquals("KzDaily/config.yml", result.legacySource());
        assertTrue(Files.exists(pluginDir.resolve(ConfigUpdater.LEGACY_CONFIG_MARKER)));

        YamlConfiguration merged = YamlConfiguration.loadConfiguration(pluginDir.resolve("config.yml").toFile());
        assertEquals(15, merged.getInt("required-daily-minutes"));
        assertEquals("postgresql", merged.getString("database.active-db"));
        assertEquals(60, merged.getInt("processing.delivery.lease-seconds"));
        assertEquals(legacyText, Files.readString(legacyConfig, StandardCharsets.UTF_8));
    }

    @Test
    void preservesCustomRewardsDaysWithoutResurrectingDeletedDefaults(@TempDir Path dir) throws IOException {
        Path pluginDir = dir.resolve("KzDailyRewards");
        Files.createDirectories(pluginDir);
        Path rewardsPath = pluginDir.resolve("rewards.yml");
        Files.writeString(rewardsPath, """
                streak-rewards:
                  reset-after-cycle: true
                  cycle-days: 0
                  days:
                    "7":
                      name: "Custom Day 7"
                      commands:
                        - "say custom {player}"
                """, StandardCharsets.UTF_8);

        Plugin plugin = proxyPlugin(pluginDir.toFile());
        ConfigUpdater.updateResourceConfig(plugin, "rewards.yml");

        YamlConfiguration updated = YamlConfiguration.loadConfiguration(rewardsPath.toFile());
        assertEquals("Custom Day 7", updated.getString("streak-rewards.days.7.name"));
        assertFalse(updated.contains("streak-rewards.days.30"));
        assertFalse(updated.contains("streak-rewards.days.3"));
    }

    private static Plugin proxyPlugin(File dataFolder) {
        Logger logger = Logger.getLogger("ConfigUpdaterTest");
        logger.setUseParentHandlers(false);
        return (Plugin) Proxy.newProxyInstance(
                Plugin.class.getClassLoader(),
                new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getDataFolder" -> dataFolder;
                    case "getLogger" -> logger;
                    case "getResource" -> ConfigUpdaterTest.class.getClassLoader().getResourceAsStream((String) args[0]);
                    case "saveDefaultConfig" -> {
                        saveResourceTo(dataFolder, "config.yml");
                        yield null;
                    }
                    case "saveResource" -> {
                        saveResourceTo(dataFolder, (String) args[0]);
                        yield null;
                    }
                    case "reloadConfig" -> null;
                    case "getName" -> "KzDailyRewards";
                    default -> method.getReturnType().isPrimitive() ? false : null;
                }
        );
    }

    private static void saveResourceTo(File dataFolder, String name) {
        try (InputStream in = ConfigUpdaterTest.class.getClassLoader().getResourceAsStream(name)) {
            if (in != null) {
                Files.copy(in, new File(dataFolder, name).toPath());
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
}
