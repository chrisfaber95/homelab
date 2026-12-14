package dev.homelab.inbox.meal;

import java.util.Locale;

/** What two spellings of one dish name share (H-039): lower case, letters and digits only, one space between words. */
final class Dish {

    private Dish() {}

    static String key(String name) {
        if (name == null) {
            return "";
        }
        return name.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
    }
}
