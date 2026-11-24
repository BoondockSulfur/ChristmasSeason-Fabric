package de.boondocksulfur.christmas.fabric.util;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.config.ConfigSection;
import de.boondocksulfur.christmas.fabric.config.YamlConfig;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Loads {@code messages_<lang>.yml} and resolves message keys with {@code {0}}, {@code {1}}
 * placeholders.
 *
 * <p>Message files use {@code &} colour codes. Keys under {@code log.} are console only and
 * returned without colour codes. Lookup order: server file, bundled file of the same
 * language, bundled English file. A broken file on reload keeps the previous texts.
 */
public final class LanguageManager {

    private static final String FALLBACK = "en";

    private volatile ConfigSection messages;
    private volatile ConfigSection english;
    private volatile String language = FALLBACK;

    /** Loads the language file from {@code folder}, extracting the bundled copy if needed. */
    public void load(Path folder, String requested) throws IOException {
        String lang = requested == null || requested.isBlank() ? FALLBACK : requested.trim();
        String fileName = "messages_" + lang + ".yml";
        Path file = folder.resolve(fileName);

        try {
            boolean bundled = YamlConfig.readResource(fileName) != null;
            if (!bundled && !Files.exists(file)) {
                ChristmasSeasonMod.LOGGER.error("Language file not found: {} - falling back to English", fileName);
                lang = FALLBACK;
                fileName = "messages_" + FALLBACK + ".yml";
                file = folder.resolve(fileName);
                bundled = true;
            }
            YamlConfig loaded = YamlConfig.load(file, bundled ? fileName : null);
            if (loaded.error() != null && messages != null) {
                throw new IOException(fileName + ": " + loaded.error());
            }
            if (!loaded.addedKeys().isEmpty()) {
                ChristmasSeasonMod.LOGGER.info("Added {} new message keys to {}", loaded.addedKeys().size(), fileName);
            }
            this.english = FALLBACK.equals(lang) ? null : YamlConfig.bundled("messages_" + FALLBACK + ".yml");
            this.messages = loaded;
            this.language = lang;
            ChristmasSeasonMod.LOGGER.info("Language loaded: {}", lang);
        } catch (IOException e) {
            ChristmasSeasonMod.LOGGER.error("Could not load language file {}: {}", fileName, e.getMessage());
            if (messages != null) throw e;
            messages = YamlConfig.bundled("messages_" + FALLBACK + ".yml");
        }
    }

    public String language() {
        return language;
    }

    /**
     * Returns the raw message with placeholders replaced. {@code log.*} keys are returned
     * without colour codes.
     */
    public String raw(String key, Object... args) {
        String message = lookup(key);
        if (message == null) {
            ChristmasSeasonMod.LOGGER.warn("Missing translation key: {} (language: {})", key, language);
            return "&c[Missing: " + key + "]";
        }
        if (key.startsWith("log.")) message = LegacyText.strip(message);
        for (int i = 0; i < args.length; i++) {
            message = message.replace("{" + i + "}", String.valueOf(args[i]));
        }
        return message;
    }

    /** Message as a styled chat component. */
    public Component get(String key, Object... args) {
        return LegacyText.parse(raw(key, args));
    }

    /** Sends a message to a command source (player or console). */
    public void send(CommandSourceStack source, String key, Object... args) {
        source.sendSystemMessage(get(key, args));
    }

    public void logInfo(String key, Object... args) {
        ChristmasSeasonMod.LOGGER.info(raw(key, args));
    }

    public void logWarning(String key, Object... args) {
        ChristmasSeasonMod.LOGGER.warn(raw(key, args));
    }

    public void logError(String key, Object... args) {
        ChristmasSeasonMod.LOGGER.error(raw(key, args));
    }

    private String lookup(String key) {
        ConfigSection current = messages;
        String value = current != null ? current.getString(key, null) : null;
        if (value == null && english != null) value = english.getString(key, null);
        return value;
    }
}
