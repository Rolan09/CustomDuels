package com.customduels.utils;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;

/**
 * Static utility methods for text processing used across the plugin.
 */
public final class TextUtils {

    private static final MiniMessage MM = MiniMessage.miniMessage();

    private TextUtils() {
        // utility class — no instances
    }

    /**
     * Parses a raw MiniMessage string into an Adventure {@link Component}.
     * Convenience shortcut for inline message building.
     */
    public static Component mm(final String miniMessageText) {
        return MM.deserialize(miniMessageText);
    }

    /**
     * Formats a number with thousand-separator commas (e.g. 1,234,567).
     * Used for displaying Vault balances and wager amounts.
     */
    public static String formatNumber(final double value) {
        if (value == Math.floor(value)) {
            // Integer value — show without decimal point
            return String.format("%,.0f", value);
        }
        return String.format("%,.2f", value);
    }

    /**
     * Pads a string to the given width with spaces on the right.
     * Useful for tabular chat output (e.g. leaderboard).
     */
    public static String padRight(final String s, final int width) {
        if (s == null) return " ".repeat(width);
        if (s.length() >= width) return s;
        return s + " ".repeat(width - s.length());
    }

    /**
     * Returns a simple progress bar built from Unicode block characters.
     *
     * @param current  current value
     * @param max      maximum value
     * @param length   total bar length in characters
     * @param filled   character for the filled portion (e.g. '█')
     * @param empty    character for the empty portion (e.g. '░')
     */
    public static String progressBar(final int current, final int max,
                                     final int length, final char filled, final char empty) {
        final int filledCount = (max == 0) ? 0 : Math.min((int) ((double) current / max * length), length);
        return String.valueOf(filled).repeat(filledCount)
             + String.valueOf(empty).repeat(length - filledCount);
    }
}
