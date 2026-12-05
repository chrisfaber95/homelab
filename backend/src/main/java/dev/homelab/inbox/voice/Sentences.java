package dev.homelab.inbox.voice;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Cuts an answer into the sentences kitt speaks one by one, so the first one can play while the rest is still being
 * made (H-033). Markdown marks and links are dropped first (they are not read out). A full stop after an abbreviation
 * or inside a number is not a sentence end.
 */
final class Sentences {

    private static final Set<String> ABBREVIATIONS =
            Set.of("e.g", "i.e", "etc", "vs", "mr", "mrs", "dr", "approx", "no", "st");
    private static final Pattern MARKDOWN = Pattern.compile("[*_`#>|]+");
    private static final Pattern LINK = Pattern.compile("\\[([^\\]]*)]\\([^)]*\\)");
    private static final Pattern URL = Pattern.compile("https?://\\S+");
    private static final int MAX_SENTENCES = 20;

    private Sentences() {}

    static String plain(String text) {
        String t = LINK.matcher(text == null ? "" : text).replaceAll("$1");
        t = URL.matcher(t).replaceAll("");
        t = MARKDOWN.matcher(t).replaceAll("");
        return t.replaceAll("(?m)^\\s*[-+]\\s+", "").replaceAll("\\s+", " ").strip();
    }

    static List<String> split(String text) {
        String t = plain(text);
        List<String> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < t.length() && out.size() < MAX_SENTENCES; i++) {
            char c = t.charAt(i);
            if ((c == '.' || c == '!' || c == '?') && end(t, i)) {
                String s = t.substring(start, i + 1).strip();
                if (!s.isEmpty()) {
                    out.add(s);
                }
                start = i + 1;
            }
        }
        if (start < t.length() && out.size() < MAX_SENTENCES) {
            String rest = t.substring(start).strip();
            if (!rest.isEmpty()) {
                out.add(rest);
            }
        }
        return out;
    }

    private static boolean end(String t, int i) {
        if (i + 1 < t.length() && !Character.isWhitespace(t.charAt(i + 1))) {
            return false;  // 3.5, H-033.md, a closing quote
        }
        if (t.charAt(i) != '.') {
            return true;
        }
        int from = i;
        while (from > 0 && !Character.isWhitespace(t.charAt(from - 1))) {
            from--;
        }
        String word = t.substring(from, i).toLowerCase();
        return !ABBREVIATIONS.contains(word) && !(word.length() == 1 && Character.isLetter(word.charAt(0)));
    }
}
