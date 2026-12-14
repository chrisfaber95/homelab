package dev.homelab.inbox.meal;

import dev.homelab.inbox.meal.DishMarks.Mark;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Dish marks in the conversation (H-039): "make shakshuka a favourite", "never plan liver again", "unmark liver". Every
 * message of the one conversation is offered here by {@link dev.homelab.inbox.door.ChatActions#plainMessage}; a message
 * that is a mark is carried out and answered, anything else comes back empty. No model is used; English and Dutch.
 */
public class MealMarksChat {

    private static final int FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
    private static final String FAV = "favou?rite";
    private static final Pattern FAVOURITE = Pattern.compile(
            "(?:(?:please\\s+)?(?:make|mark|set)\\s+(.+?)\\s+(?:as\\s+)?(?:a\\s+|my\\s+)?" + FAV + ")"
                    + "|(?:(.+?)\\s+is\\s+(?:a\\s+|my\\s+)?" + FAV + ")", FLAGS);
    private static final Pattern NEVER = Pattern.compile(
            "(?:please\\s+)?(?:never|don'?t|do\\s+not|stop)\\s+(?:ever\\s+)?(?:plan|planning|propose|suggest)\\s+(.+?)"
                    + "(?:\\s+(?:again|ever|anymore|any\\s+more))*"
                    + "|(?:please\\s+)?(?:make|mark|set)\\s+(.+?)\\s+(?:as\\s+)?never", FLAGS);
    private static final Pattern UNMARK = Pattern.compile("(?:please\\s+)?unmark\\s+(.+)", FLAGS);
    private static final Pattern NL_FAVOURITE = Pattern.compile("maak\\s+(.+?)\\s+(?:tot\\s+)?een\\s+favoriet", FLAGS);
    private static final Pattern NL_NEVER = Pattern.compile("plan\\s+(.+?)\\s+(?:nooit|niet)\\s+(?:meer|weer)", FLAGS);

    private final DishMarks marks;

    public MealMarksChat(DishMarks marks) {
        this.marks = marks;
    }

    public DishMarks marks() {
        return marks;
    }

    /** The reply when {@code message} was a mark, empty when it was not. */
    public Optional<String> handle(String message) {
        if (message == null || message.contains("?")) {
            return Optional.empty();
        }
        String m = message.strip().replaceAll("[.!\\s]+$", "");
        Optional<String> dish = match(NL_FAVOURITE, m);
        if (dish.isPresent()) {
            return Optional.of(setMark(dish.get(), Mark.FAVOURITE, true));
        }
        dish = match(NL_NEVER, m);
        if (dish.isPresent()) {
            return Optional.of(setMark(dish.get(), Mark.NEVER, true));
        }
        dish = match(FAVOURITE, m);
        if (dish.isPresent()) {
            return Optional.of(setMark(dish.get(), Mark.FAVOURITE, false));
        }
        dish = match(NEVER, m);
        if (dish.isPresent()) {
            return Optional.of(setMark(dish.get(), Mark.NEVER, false));
        }
        dish = match(UNMARK, m);
        if (dish.isPresent()) {
            String name = dish.get();
            return Optional.of(marks.clear(name) ? "Noted: " + name + " has no mark now."
                    : name + " had no mark.");
        }
        return Optional.empty();
    }

    private static Optional<String> match(Pattern p, String m) {
        Matcher x = p.matcher(m);
        if (!x.matches()) {
            return Optional.empty();
        }
        for (int i = 1; i <= x.groupCount(); i++) {
            if (x.group(i) != null) {
                String name = x.group(i).strip().replaceAll("^[\"'“‘]+|[\"'”’]+$", "").replaceAll("(?i)^(?:the|a|an|de|het|een)\\s+", "").strip();
                return name.isEmpty() || name.split("\\s+").length > 6 ? Optional.empty() : Optional.of(name);
            }
        }
        return Optional.empty();
    }

    private String setMark(String name, Mark mark, boolean dutch) {
        marks.set(name, mark);
        if (mark == Mark.FAVOURITE) {
            return dutch ? "Genoteerd: " + name + " is een favoriet. Hij komt vaker terug in het plan, zodra de 3 weken om zijn."
                    : "Noted: " + name + " is a favourite. It comes up more often once its 3 weeks have passed.";
        }
        return dutch ? "Genoteerd: " + name + " komt nooit meer in het plan." : "Noted: " + name + " will never be planned.";
    }
}
