package com.kzdailyrewards.config;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Set;
import java.util.logging.Level;

/**
 * Safely merges missing default keys into existing YAML configs on upgrade
 * and performs a one-time, non-destructive import from legacy KzDaily / KzRewards
 * folders on first installation without ever overwriting user values or legacy files.
 */
public final class ConfigUpdater {

    public static final String LEGACY_CONFIG_MARKER = ".legacy-config-migrated";

    private static final List<String> LEGACY_PLUGIN_FOLDERS = List.of(
            "KzDaily",
            "KzRewards",
            "KzDaily_Kibbles-fix"
    );

    private static final Set<String> COPY_ON_MIGRATE_ROOT_KEYS = Set.of(
            "timezone",
            "required-daily-minutes",
            "required-daily-seconds",
            "afk-timeout-seconds",
            "tracking",
            "processing",
            "network",
            "storage",
            "login-streak",
            "referrals",
            "rewards",
            "notifications",
            "integrations",
            "database",
            "discord"
    );

    /**
     * User-owned map sections where we only seed defaults if the section is completely absent,
     * so deleting a milestone day or tier is respected instead of being resurrected on restart.
     */
    private static final Set<String> USER_MAP_SECTIONS = Set.of(
            "streak-rewards.days",
            "referral-rewards.milestones",
            "guild-streak-rewards.days",
            "size-milestones.tiers",
            "guild-multipliers.size-tiers",
            "guild-multipliers.role-bonus",
            "database.sql.properties"
    );

    private ConfigUpdater() {
    }

    public record UpdateResult(boolean importedLegacy, String legacySource, int keysAdded, boolean migratedAliases) {
        public boolean changed() {
            return importedLegacy || keysAdded > 0 || migratedAliases;
        }
    }

    /**
     * Initializes, optionally imports from legacy folders (first install only),
     * and merges missing default keys into {@code config.yml}.
     */
    public static UpdateResult updateMainConfig(Plugin plugin) {
        File dataFolder = plugin.getDataFolder();
        File configFile = new File(dataFolder, "config.yml");
        boolean isFreshInstall = !configFile.exists();

        if (isFreshInstall) {
            plugin.saveDefaultConfig();
        }

        UpdateResult result = updateFile(
                plugin,
                dataFolder,
                "config.yml",
                configFile,
                isFreshInstall,
                true
        );

        if (result.changed()) {
            plugin.reloadConfig();
        }
        return result;
    }

    /**
     * Ensures {@code rewards.yml} or {@code rewards_guilds.yml} exists, optionally imports legacy
     * {@code rewards.yml} on fresh install, and merges any missing default keys safely.
     */
    public static UpdateResult updateResourceConfig(Plugin plugin, String resourceName) {
        File dataFolder = plugin.getDataFolder();
        File targetFile = new File(dataFolder, resourceName);
        boolean isFreshInstall = !targetFile.exists();

        if (isFreshInstall) {
            plugin.saveResource(resourceName, false);
        }

        return updateFile(
                plugin,
                dataFolder,
                resourceName,
                targetFile,
                isFreshInstall && "rewards.yml".equals(resourceName),
                "config.yml".equals(resourceName)
        );
    }

    static UpdateResult updateFile(
            Plugin plugin,
            File dataFolder,
            String resourceName,
            File targetFile,
            boolean allowLegacyImport,
            boolean applyConfigAliases
    ) {
        if (!targetFile.exists()) {
            return new UpdateResult(false, null, 0, false);
        }

        YamlConfiguration defaults = loadDefaults(plugin, resourceName);
        YamlConfiguration disk = YamlConfiguration.loadConfiguration(targetFile);

        boolean importedLegacy = false;
        String legacySource = null;

        if (allowLegacyImport && shouldRunLegacyImport(dataFolder, resourceName)) {
            File legacyFile = findLegacyConfigFile(dataFolder, resourceName);
            if (legacyFile != null) {
                YamlConfiguration legacyYaml = YamlConfiguration.loadConfiguration(legacyFile);
                int copied = "config.yml".equals(resourceName)
                        ? importLegacyMainConfig(legacyYaml, disk)
                        : importLegacyRewardsYaml(legacyYaml, disk);
                if (copied > 0) {
                    importedLegacy = true;
                    legacySource = describeSource(dataFolder, legacyFile);
                }
                if ("config.yml".equals(resourceName)) {
                    writeLegacyMarker(dataFolder, legacySource);
                }
            }
        }

        boolean migratedAliases = false;
        if (applyConfigAliases) {
            migratedAliases = normalizeMainConfigAliases(disk);
        }

        int keysAdded = 0;
        if (defaults != null) {
            keysAdded = mergeMissingKeys(defaults, disk, "");
        }

        if (importedLegacy || keysAdded > 0 || migratedAliases) {
            backupAndSave(plugin, targetFile, disk, importedLegacy, legacySource, keysAdded, migratedAliases);
        }

        return new UpdateResult(importedLegacy, legacySource, keysAdded, migratedAliases);
    }

    private static boolean shouldRunLegacyImport(File dataFolder, String resourceName) {
        if (!"config.yml".equals(resourceName)) {
            return true;
        }
        return !new File(dataFolder, LEGACY_CONFIG_MARKER).exists();
    }

    private static File findLegacyConfigFile(File dataFolder, String fileName) {
        File pluginsRoot = dataFolder.getParentFile();
        if (pluginsRoot == null || !pluginsRoot.isDirectory()) {
            return null;
        }
        String ownPath = canonical(dataFolder);
        for (String folderName : LEGACY_PLUGIN_FOLDERS) {
            File folder = new File(pluginsRoot, folderName);
            if (!folder.isDirectory() || canonical(folder).equals(ownPath)) {
                continue;
            }
            File candidate = new File(folder, fileName);
            if (candidate.isFile() && candidate.length() > 0L) {
                return candidate;
            }
        }
        return null;
    }

    private static int importLegacyMainConfig(YamlConfiguration legacy, YamlConfiguration target) {
        int copied = 0;
        for (String key : legacy.getKeys(false)) {
            if (COPY_ON_MIGRATE_ROOT_KEYS.contains(key)) {
                copied += copySubtree(legacy, target, key);
            }
        }
        // Handle legacy flat aliases
        if (!legacy.contains("database.active-db")) {
            String flatDb = legacy.getString("active-db", legacy.getString("database.type"));
            if (flatDb != null && !flatDb.isBlank()) {
                target.set("database.active-db", flatDb.trim());
                copied++;
            }
        }
        return copied;
    }

    private static int importLegacyRewardsYaml(YamlConfiguration legacy, YamlConfiguration target) {
        int copied = 0;
        for (String key : legacy.getKeys(false)) {
            if (key.equals("streak-rewards") || key.equals("referral-rewards") || key.equals("guild-multipliers")) {
                copied += copySubtree(legacy, target, key);
            }
        }
        return copied;
    }

    private static int copySubtree(ConfigurationSection source, YamlConfiguration target, String path) {
        Object val = source.get(path);
        if (val instanceof ConfigurationSection sec) {
            int count = 0;
            for (String child : sec.getKeys(false)) {
                count += copySubtree(source, target, path + "." + child);
            }
            return count;
        }
        if (val != null) {
            target.set(path, val);
            return 1;
        }
        return 0;
    }

    /**
     * Normalizes older key names into current keys without overwriting explicit new keys.
     */
    static boolean normalizeMainConfigAliases(YamlConfiguration disk) {
        boolean changed = false;

        if (!disk.contains("database.active-db", true)) {
            String legacyDb = disk.getString("active-db", disk.getString("database.type"));
            if (legacyDb != null && !legacyDb.isBlank()) {
                disk.set("database.active-db", legacyDb.trim());
                changed = true;
            }
        }

        // Keep legacy top-level discord.enabled / discord.webhook-url synced into discord.webhook.*
        boolean legacyEnabled = disk.getBoolean("discord.enabled", false);
        String legacyUrl = disk.getString("discord.webhook-url", "");
        if (legacyEnabled && !disk.getBoolean("discord.webhook.enabled", false)) {
            disk.set("discord.webhook.enabled", true);
            changed = true;
        }
        String newUrl = disk.getString("discord.webhook.url", "");
        if ((newUrl == null || newUrl.isBlank()) && legacyUrl != null && !legacyUrl.isBlank()) {
            disk.set("discord.webhook.url", legacyUrl);
            changed = true;
        }

        return changed;
    }

    /**
     * Copies leaf keys present in {@code defaults} that are absent in {@code target}.
     */
    static int mergeMissingKeys(ConfigurationSection defaults, YamlConfiguration target, String prefix) {
        int added = 0;
        for (String key : defaults.getKeys(false)) {
            String fullPath = prefix.isEmpty() ? key : prefix + "." + key;
            Object defaultVal = defaults.get(key);

            if (defaultVal instanceof ConfigurationSection defaultSec) {
                if (USER_MAP_SECTIONS.contains(fullPath) && target.contains(fullPath, true)) {
                    // Preserve user's customized milestone/tier map without resurrecting deleted entries.
                    continue;
                }
                added += mergeMissingKeys(defaultSec, target, fullPath);
            } else if (!target.contains(fullPath, true)) {
                target.set(fullPath, defaultVal);
                added++;
            }
        }
        return added;
    }

    private static YamlConfiguration loadDefaults(Plugin plugin, String resourceName) {
        try (InputStream stream = plugin.getResource(resourceName)) {
            if (stream == null) {
                return null;
            }
            return YamlConfiguration.loadConfiguration(new InputStreamReader(stream, StandardCharsets.UTF_8));
        } catch (IOException exception) {
            plugin.getLogger().log(Level.WARNING, "Could not read default resource " + resourceName, exception);
            return null;
        }
    }

    private static void backupAndSave(
            Plugin plugin,
            File targetFile,
            YamlConfiguration disk,
            boolean importedLegacy,
            String legacySource,
            int keysAdded,
            boolean migratedAliases
    ) {
        File backupFile = new File(targetFile.getParentFile(), targetFile.getName() + ".bak");
        try {
            if (targetFile.exists() && !importedLegacy) {
                Files.copy(targetFile.toPath(), backupFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            disk.save(targetFile);
            StringBuilder msg = new StringBuilder("[ConfigUpdater] Updated ").append(targetFile.getName());
            if (importedLegacy) {
                msg.append(" (imported legacy settings from ").append(legacySource).append(')');
            }
            if (keysAdded > 0) {
                msg.append(" (added ").append(keysAdded).append(" missing default key(s))");
            }
            if (migratedAliases) {
                msg.append(" (normalized legacy key aliases)");
            }
            if (!importedLegacy && backupFile.exists()) {
                msg.append("; backup saved to ").append(backupFile.getName());
            }
            plugin.getLogger().info(msg.append('.').toString());
        } catch (IOException exception) {
            plugin.getLogger().log(Level.WARNING, "Failed saving updated " + targetFile.getName(), exception);
        }
    }

    private static void writeLegacyMarker(File dataFolder, String source) {
        try {
            Files.writeString(
                    new File(dataFolder, LEGACY_CONFIG_MARKER).toPath(),
                    "imported-from=" + (source == null ? "none" : source) + System.lineSeparator(),
                    StandardCharsets.UTF_8
            );
        } catch (IOException ignored) {
        }
    }

    private static String describeSource(File dataFolder, File file) {
        File parent = dataFolder.getParentFile();
        if (parent != null) {
            String rel = parent.toPath().relativize(file.toPath()).toString().replace('\\', '/');
            return rel;
        }
        return file.getName();
    }

    private static String canonical(File file) {
        try {
            return file.getCanonicalPath();
        } catch (IOException ignored) {
            return file.getAbsolutePath();
        }
    }
}
