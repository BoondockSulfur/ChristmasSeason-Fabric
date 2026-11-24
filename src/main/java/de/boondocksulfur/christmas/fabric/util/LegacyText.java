package de.boondocksulfur.christmas.fabric.util;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;

/**
 * Converts message strings with {@code &} colour codes ({@code &6}, {@code &l}, {@code &r})
 * into chat components. Only valid codes are converted, so a literal {@code &} survives.
 */
public final class LegacyText {

    private LegacyText() {
    }

    /** Builds a styled component from a string with {@code &} or {@code §} codes. */
    public static MutableComponent parse(String text) {
        MutableComponent result = Component.empty();
        Style style = Style.EMPTY;
        StringBuilder segment = new StringBuilder();

        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            ChatFormatting format = (c == '&' || c == '§') && i + 1 < text.length()
                    ? ChatFormatting.getByCode(text.charAt(i + 1))
                    : null;
            if (format == null) {
                segment.append(c);
                continue;
            }
            if (!segment.isEmpty()) {
                result.append(Component.literal(segment.toString()).setStyle(style));
                segment.setLength(0);
            }
            // Legacy semantics: a colour resets bold, italic, ...; &r resets everything. Unset
            // flags stay null instead of false, so they are not sent with every segment.
            char code = Character.toLowerCase(text.charAt(i + 1));
            boolean colour = (code >= '0' && code <= '9') || (code >= 'a' && code <= 'f');
            style = format == ChatFormatting.RESET ? Style.EMPTY
                    : colour ? Style.EMPTY.withColor(format)
                    : style.applyFormat(format);
            i++;
        }
        if (!segment.isEmpty()) {
            result.append(Component.literal(segment.toString()).setStyle(style));
        }
        return result;
    }

    /** Removes all valid colour and format codes. */
    public static String strip(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c == '&' || c == '§') && i + 1 < text.length()
                    && ChatFormatting.getByCode(text.charAt(i + 1)) != null) {
                i++;
                continue;
            }
            out.append(c);
        }
        return out.toString();
    }
}
