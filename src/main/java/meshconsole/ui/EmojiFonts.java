package meshconsole.ui;

import java.awt.Font;
import java.awt.GraphicsEnvironment;
import java.util.*;

/**
 * 1.29.17: Java can't draw colour emoji fonts (Noto Color Emoji is a bitmap font Java ignores), so on the Pi most emoji
 * came out as empty boxes. This finds an installed font that really has each emoji – a black-and-white emoji font such
 * as Symbola or Noto Emoji if one is installed – and falls back to a short word when none does.
 */
final class EmojiFonts {
    private EmojiFonts() { }

    private static final String[] CANDIDATES = {"Segoe UI Emoji", "Apple Color Emoji", "Noto Emoji", "Symbola", "Noto Sans Symbols 2",
            "Noto Sans Symbols2", "DejaVu Sans", "OpenSymbol", "Segoe UI Symbol"};
    // Not "Dialog": on Linux it claims emoji through the colour emoji font, which Java then draws as empty boxes.
    private static List<Font> fonts;

    private static synchronized List<Font> fonts() {
        if (fonts != null) return fonts;
        Set<String> have = new HashSet<>(Arrays.asList(GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()));
        fonts = new ArrayList<>();
        for (String c : CANDIDATES) if (have.contains(c)) fonts.add(new Font(c, Font.PLAIN, 16));
        return fonts;
    }

    /** The emoji without variation selectors / joiners, which fonts don't need to have. */
    private static String core(String s) { return s.replace("️", "").replace("︎", "").replace("‍", ""); }

    /** A font (size pt) that can draw every character of s, or null if none installed can. */
    static Font fontFor(String s, float size) {
        String c = core(s);
        for (Font f : fonts()) if (f.canDisplayUpTo(c) == -1) return f.deriveFont(size);
        return null;
    }

    /** True when some installed font can draw s. */
    static boolean canShow(String s) { return fontFor(s, 16f) != null; }

    /** Name of an installed black-and-white emoji font, or null (then the README tip about fonts-symbola applies). */
    static String emojiFontName() {
        for (Font f : fonts()) if (f.getFamily().equals("Symbola") || f.getFamily().equals("Noto Emoji") || f.getFamily().contains("Emoji")) return f.getFamily();
        return null;
    }

    private static final Map<String, String> WORDS = Map.ofEntries(Map.entry("👍", "like"), Map.entry("✔️", "✔"), Map.entry("❤️", "love"),
            Map.entry("😂", "lol"), Map.entry("😮", "wow"), Map.entry("😢", "sad"), Map.entry("🔥", "fire"), Map.entry("👋", "wave"),
            Map.entry("✅", "ok"), Map.entry("❓", "?"));

    /** 1.29.24: text with every emoji that no installed font can draw replaced by its name in brackets ("[thumbs up]"),
     *  so a missing emoji shows as a word instead of a box. Skin-tone, variation and joiner marks are dropped when the
     *  emoji itself can't be drawn. With base given, an emoji counts as drawable only if base has it (for text areas,
     *  which can't switch fonts mid-line). */
    static String readable(String s, Font base, boolean baseOnly) {
        if (s == null || s.isEmpty()) return s == null ? "" : s;
        StringBuilder out = new StringBuilder(s.length());
        boolean lastDropped = false;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i); i += Character.charCount(cp);
            boolean mark = cp == 0xFE0F || cp == 0xFE0E || cp == 0x200D || (cp >= 0x1F3FB && cp <= 0x1F3FF) || cp == 0x20E3;
            // 1.29.25: skin tones, variation selectors and joiners are always dropped – fonts like Symbola don't have them,
            // and one of them left in made the whole cell fall back to a box ("hand + box" on Dec 13). Keycaps stay.
            if (mark) { if (cp == 0x20E3 && !lastDropped) out.appendCodePoint(cp); continue; }
            if (cp < 0x2000 || (base != null && base.canDisplay(cp)) || (!baseOnly && anyCanShow(cp))) { out.appendCodePoint(cp); lastDropped = false; continue; }
            String w = WORDS.get(new String(Character.toChars(cp)) + "️");
            if (w == null) w = WORDS.get(new String(Character.toChars(cp)));
            if (w == null) { String n = Character.getName(cp); w = n == null ? "emoji" : n.toLowerCase().replace(" sign", "").replace("smiling face with ", "").replace("face with ", ""); }
            out.append('[').append(w).append(']'); lastDropped = true;
        }
        return out.toString();
    }

    private static boolean anyCanShow(int cp) { for (Font f : fonts()) if (f.canDisplay(cp)) return true; return false; }

    /** What to print on a button when no font has the emoji. */
    static String word(String emo) { return WORDS.getOrDefault(emo, "emoji"); }
}
