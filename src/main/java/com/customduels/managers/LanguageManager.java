package com.customduels.managers;

import com.customduels.CustomDuels;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.util.logging.Level;

/**
 * Manages plugin localization.
 *
 * <h3>Key methods</h3>
 * <ul>
 *   <li>{@link #get(String)}               — static message (no placeholders)</li>
 *   <li>{@link #get(String, TagResolver...)}— message with Adventure TagResolvers</li>
 *   <li>{@link #getf(String, String...)}   — message with String (name,value) pairs</li>
 *   <li>{@link #send(CommandSender, String, String...)} — send prefixed message</li>
 * </ul>
 *
 * <h3>Why getf() instead of get() for strings?</h3>
 * Having both {@code get(String, TagResolver...)} and {@code get(String, String...)}
 * as varargs overloads causes a Java compile-time ambiguity error when called with
 * zero extra arguments. The {@code getf()} name (format) eliminates this ambiguity.
 */
public final class LanguageManager {

    private static final MiniMessage MM = MiniMessage.miniMessage();

    private final CustomDuels plugin;
    private FileConfiguration langConfig;
    private String currentLanguage;

    // ── Constructor ───────────────────────────────────────────────

    public LanguageManager(final CustomDuels plugin) throws IOException {
        this.plugin = plugin;
        load();
    }

    // ═══════════════════════════════════════════════════════════════
    //  Load / Reload
    // ═══════════════════════════════════════════════════════════════

    public void load() throws IOException {
        this.currentLanguage = plugin.getConfig().getString("lang", "en").toLowerCase();

        final File langDir = new File(plugin.getDataFolder(), "lang");
        if (!langDir.exists() && !langDir.mkdirs()) {
            throw new IOException("Cannot create lang directory: " + langDir.getAbsolutePath());
        }

        String resourcePath = "lang/messages_" + currentLanguage + ".yml";
        File   diskFile     = new File(plugin.getDataFolder(), resourcePath);

        // Make sure the bundled resource actually exists for this language code
        // before committing to it — otherwise fall back to English.
        if (plugin.getResource(resourcePath) == null && !diskFile.exists()) {
            plugin.getLogger().warning(
                    "Locale '" + currentLanguage + "' not found. Falling back to 'en'.");
            currentLanguage = "en";
            resourcePath    = "lang/messages_en.yml";
            diskFile        = new File(plugin.getDataFolder(), resourcePath);
        }

        langConfig = loadLangFileWithFallback(resourcePath, diskFile);
        plugin.getLogger().info("Locale loaded: " + currentLanguage);
    }

    public void reload() throws IOException {
        load();
    }

    // ═══════════════════════════════════════════════════════════════
    //  Core get() methods
    // ═══════════════════════════════════════════════════════════════

    /**
     * Returns the raw MiniMessage string for the given key.
     * Logs a warning and returns a visible error token for missing keys.
     */
    public String getRaw(final String key) {
        final String value = langConfig.getString(key);
        if (value == null) {
            plugin.getLogger().warning("Missing language key: '" + key + "'");
            return "<red>[Missing key: " + key + "]</red>";
        }
        return value;
    }

    /**
     * Returns the raw string for {@code key} with {@code <name>} placeholders
     * substituted from alternating (name, value) pairs, WITHOUT MiniMessage
     * parsing. Used for plain-text destinations such as Discord embeds, where
     * MiniMessage tags would render literally instead of being interpreted.
     */
    public String getRawf(final String key, final String... replacements) {
        String value = getRaw(key);
        for (int i = 0; i + 1 < replacements.length; i += 2) {
            value = value.replace("<" + replacements[i] + ">", replacements[i + 1]);
        }
        return value;
    }

    /**
     * Parses a static message (no placeholders).
     * Use for keys like "duel.freeze.go", "rating.top-header", etc.
     * <p>
     * This explicit no-arg overload eliminates varargs ambiguity between
     * {@link #get(String, TagResolver...)} and {@link #getf(String, String...)}.
     */
    public Component get(final String key) {
        return MM.deserialize(getRaw(key));
    }

    /**
     * Parses a message with Adventure {@link TagResolver}s.
     * Use when you already have resolver objects.
     */
    public Component get(final String key, final TagResolver... resolvers) {
        return MM.deserialize(getRaw(key), resolvers);
    }

    /**
     * Formats a message using alternating (name, value) String pairs.
     * Named {@code getf} ("format") to avoid varargs ambiguity with
     * {@link #get(String, TagResolver...)}.
     *
     * <pre>{@code
     * // ✅ Correct usage:
     * lang.getf("duel.request.sent", "target", "Steve");
     * lang.getf("wager.taken",       "amount", "100", "balance", "50");
     *
     * // ✅ Zero-arg — use get(), not getf():
     * lang.get("duel.freeze.go");
     * }</pre>
     */
    public Component getf(final String key, final String... replacements) {
        return get(key, buildResolvers(replacements));
    }

    // ── Prefix helpers ────────────────────────────────────────────

    /** Returns the plugin prefix Component (from {@code general.prefix}). */
    public Component prefix() {
        return get("general.prefix");
    }

    /**
     * Returns {@code prefix + message} formatted with String pairs.
     * The main helper for all player-facing messages.
     */
    public Component getPrefixed(final String key, final String... replacements) {
        return prefix().append(getf(key, replacements));
    }

    /**
     * Sends a prefixed message to a {@link CommandSender}.
     */
    public void send(final CommandSender sender, final String key, final String... replacements) {
        if (sender == null) return;
        sender.sendMessage(getPrefixed(key, replacements));
    }

    /**
     * Sends an un-prefixed message to a {@link CommandSender}.
     */
    public void sendRaw(final CommandSender sender, final String key, final String... replacements) {
        if (sender == null) return;
        sender.sendMessage(getf(key, replacements));
    }

    // ═══════════════════════════════════════════════════════════════
    //  Internal helpers
    // ═══════════════════════════════════════════════════════════════

    /**
     * Ensures the locale file exists on disk (extracted as-is on first run),
     * then loads it with the bundled JAR version layered underneath as a
     * fallback for any key the admin's file doesn't have.
     *
     * <p>This NEVER writes back to the file on disk — only the in-memory
     * config gets the fallback layer, via {@link YamlConfiguration#setDefaults}.
     * An admin's customised wording, comments, and formatting are therefore
     * always preserved exactly as they left them; new keys added by a
     * plugin update simply resolve from the bundled defaults until the
     * admin adds their own translation for them.
     */
    private YamlConfiguration loadLangFileWithFallback(final String resourcePath, final File diskFile) {
        if (!diskFile.exists()) {
            try {
                plugin.saveResource(resourcePath, false);
            } catch (final IllegalArgumentException e) {
                plugin.getLogger().log(Level.WARNING,
                        "Bundled resource '" + resourcePath + "' is missing from the JAR!", e);
            }
        }

        final YamlConfiguration onDisk = YamlConfiguration.loadConfiguration(diskFile);

        final java.io.InputStream bundled = plugin.getResource(resourcePath);
        if (bundled != null) {
            try (var reader = new java.io.InputStreamReader(bundled, java.nio.charset.StandardCharsets.UTF_8)) {
                onDisk.setDefaults(YamlConfiguration.loadConfiguration(reader));
            } catch (final IOException e) {
                plugin.getLogger().log(Level.WARNING,
                        "Failed to read bundled default for '" + resourcePath + "'.", e);
            }
        }
        return onDisk;
    }

    /**
     * Converts alternating (name, value) String pairs into TagResolver array.
     */
    private TagResolver[] buildResolvers(final String... pairs) {
        if (pairs.length == 0) return new TagResolver[0];
        if (pairs.length % 2 != 0) {
            plugin.getLogger().warning(
                    "getf() called with odd number of replacement arguments. " +
                            "Each placeholder name must be followed by its value.");
        }

        final int count = pairs.length / 2;
        final TagResolver[] resolvers = new TagResolver[count];
        for (int i = 0; i < count; i++) {
            final String name  = pairs[i * 2];
            final String value = (i * 2 + 1 < pairs.length) ? pairs[i * 2 + 1] : "";
            resolvers[i] = Placeholder.unparsed(name, value);
        }
        return resolvers;
    }

    // ── Accessor ─────────────────────────────────────────────────

    public String getCurrentLanguage() {
        return currentLanguage;
    }
}