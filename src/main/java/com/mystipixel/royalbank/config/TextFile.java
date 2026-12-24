package com.mystipixel.royalbank.config;

import com.mystipixel.royalcommon.config.BadYamlException;
import com.mystipixel.royalcommon.config.ConfigFile;
import com.mystipixel.royalcommon.config.Yaml;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * messages.yml or a gui/*.yml menu. Unlike config.yml, a file that does not parse at startup does not stop the
 * bank: it runs on the jar's texts until the file is fixed and reloaded.
 */
public final class TextFile {

    private final JavaPlugin plugin;
    private final ConfigFile file;
    private volatile YamlConfiguration current;

    public TextFile(JavaPlugin plugin, String name) {
        this.plugin = plugin;
        this.file = ConfigFile.of(plugin, name).build();
        try {
            file.load();
            current = file.yaml();
        } catch (BadYamlException broken) {
            plugin.getLogger().severe(broken.getMessage() + ". The default texts are used until it is fixed.");
            current = shipped(name);
        }
    }

    public ConfigFile.Reload reload() {
        ConfigFile.Reload result = file.reload();
        if (result.ok()) {
            current = file.yaml();
        }
        return result;
    }

    public YamlConfiguration yaml() {
        return current;
    }

    private YamlConfiguration shipped(String name) {
        try (InputStream in = plugin.getResource(name)) {
            return in == null ? new YamlConfiguration()
                    : Yaml.parse(new InputStreamReader(in, StandardCharsets.UTF_8), name + " (in the jar)");
        } catch (IOException | BadYamlException exception) {
            plugin.getLogger().severe("Could not read the bundled " + name + ": " + exception.getMessage());
            return new YamlConfiguration();
        }
    }
}
