package dev.homelab.inbox.stock;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads a chat message for a stock change (H-039), English and Dutch, without a model: a fixed set of sentence forms.
 * Anything that does not fit is {@link Kind#NONE} and goes on to the home intent and the answer path. Forms:
 * <ul>
 * <li>add or update: "I have eggs, rice and two leeks", "I bought 500 g rice", "ik heb eieren en rijst"</li>
 * <li>gone: "the rice is gone", "I'm out of eggs", "no more rice", "de rijst is op", "ik heb geen rijst meer"</li>
 * <li>less: "less rice", "I'm low on rice", "bijna geen rijst": the item stays, its amount is forgotten</li>
 * <li>used: "I used 2 eggs": the amount comes off</li>
 * </ul>
 */
public final class StockParser {

    public enum Kind { NONE, ADD, GONE, LESS, USED }

    /** What was found; {@code dutch} picks the language of the reply. */
    public record Parsed(Kind kind, List<StockItem> items, boolean dutch) {
        static final Parsed NONE = new Parsed(Kind.NONE, List.of(), false);
    }

    private StockParser() {
    }

    private static final String ITEMS = "(.+?)";
    private static final int FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;

    private static Pattern p(String regex) {
        return Pattern.compile("^" + regex + "$", FLAGS);
    }

    // "the rice is gone" ... (checked first: "is gone" must not read as "I have")
    private static final List<Pattern> GONE = List.of(
            p("(?:the |my |de |het )?" + ITEMS + " (?:is|are|was|were|zijn) (?:all |now |completely )?(?:gone|finished|used up|empty|all gone|out)"),
            p("(?:the |my |de |het )?" + ITEMS + " (?:is|zijn) (?:nu |helemaal )?(?:op|weg|leeg)"),
            p("(?:i(?:'m| am|'ve run| have run| ran)|we(?:'re| are|'ve run| have run| ran)) out of " + ITEMS),
            p("(?:i|we) (?:ran|have run|'ve run) out of " + ITEMS),
            p("(?:there is|there's|there are) no more " + ITEMS + "(?: left)?"),
            p("no more " + ITEMS + "(?: left)?"),
            p("(?:i|we) (?:have|got|'ve got) no " + ITEMS + " (?:left|anymore|any more)"),
            p("(?:ik|we) (?:heb|hebben) geen " + ITEMS + " meer"),
            p("(?:ik|we) (?:heb|hebben) " + ITEMS + " niet meer"),
            p("(?:remove|delete|take|haal|verwijder) " + ITEMS + " (?:from|off|van|uit) (?:the |de |het )?(?:stock|pantry|list|voorraad|lijst)(?: list)?"));

    // "less rice": there is some, but not what was recorded
    private static final List<Pattern> LESS = List.of(
            p("(?:i have |we have |ik heb |er is |there is |there's )?(?:less|minder|a bit less|a little less|bijna geen|almost no|nearly no|hardly any|little|not much|weinig|nog maar een beetje) " + ITEMS + "(?: left| over| meer)?"),
            p("(?:the |my |de |het )?" + ITEMS + " (?:is|are|zijn) (?:running low|almost gone|nearly gone|almost out|bijna op|bijna weg)"),
            p("(?:i(?:'m| am)|we(?:'re| are)) (?:low on|running low on|almost out of|nearly out of) " + ITEMS));

    // "I used 2 eggs"
    private static final List<Pattern> USED = List.of(
            p("(?:i|we) (?:used|have used|'ve used|ate|have eaten|'ve eaten|cooked with) " + ITEMS),
            p("(?:ik|we) (?:heb|hebben) " + ITEMS + " (?:gebruikt|opgegeten|verbruikt)"));

    private static final List<Pattern> ADD = List.of(
            p("(?:i|we) (?:now |just |also )?(?:have|got|'ve got|have got|bought|'ve bought|picked up|have bought) " + ITEMS
                    + "(?: at home| in (?:the |my )?(?:fridge|freezer|cupboard|pantry)| in stock| left| now)?"),
            p("there (?:is|are|'s) " + ITEMS + " (?:at home|in (?:the |my )?(?:fridge|freezer|cupboard|pantry)|in stock)"),
            p("(?:add|put) " + ITEMS + " (?:to|on|in) (?:the |my )?(?:stock|pantry|stock list)"),
            p("(?:ik|we) (?:heb|hebben) " + ITEMS + "(?: in huis| nog| gekocht| in de koelkast| in de vriezer| in de kast| op voorraad)?"),
            p("(?:ik|we) (?:heb|hebben) " + ITEMS + " (?:gekocht|gehaald|nog)"),
            p("(?:voeg|zet) " + ITEMS + " (?:toe aan|op) (?:de |mijn )?(?:voorraad|voorraadlijst)"));

    /** Words that make "I have ..." not a food list ("I have to go", "I have a question"). */
    private static final Set<String> NOT_FOOD = Set.of("to", "that", "been", "not", "no", "question", "questions", "idea",
            "meeting", "feeling", "problem", "problems", "time", "plan", "plans", "cold", "fever", "headache", "doubt", "doubts",
            "work", "something", "nothing", "everything", "anything", "it", "you", "your", "this", "these", "those", "what",
            "how", "why", "when", "who", "where", "which", "with", "for", "from", "about", "is", "are", "was", "will", "would",
            "should", "could", "can", "do", "does", "did", "als", "dat", "niet", "geen", "vraag", "idee", "afspraak", "tijd",
            "om", "te", "dit", "deze", "wat", "hoe", "waarom", "wanneer", "wie", "waar", "met", "voor", "van", "over");

    private static final Map<String, Double> NUMBER_WORDS = Map.ofEntries(Map.entry("one", 1.0), Map.entry("two", 2.0),
            Map.entry("three", 3.0), Map.entry("four", 4.0), Map.entry("five", 5.0), Map.entry("six", 6.0),
            Map.entry("seven", 7.0), Map.entry("eight", 8.0), Map.entry("nine", 9.0), Map.entry("ten", 10.0),
            Map.entry("eleven", 11.0), Map.entry("twelve", 12.0), Map.entry("half", 0.5), Map.entry("een", 1.0),
            Map.entry("twee", 2.0), Map.entry("drie", 3.0), Map.entry("vier", 4.0), Map.entry("vijf", 5.0),
            Map.entry("zes", 6.0), Map.entry("zeven", 7.0), Map.entry("acht", 8.0), Map.entry("negen", 9.0),
            Map.entry("tien", 10.0), Map.entry("elf", 11.0), Map.entry("twaalf", 12.0), Map.entry("a", 1.0),
            Map.entry("an", 1.0), Map.entry("halve", 0.5));

    /** Words that say there is some, but not how much: the item is stored without an amount. */
    private static final Pattern VAGUE = Pattern.compile(
            "^(?:some|a few|a couple of|a couple|several|lots of|a lot of|plenty of|a bit of|a little|a little bit of|wat|een paar|een beetje|veel|genoeg)\\s+",
            FLAGS);

    /** Units, with the unit stored and the factor to it; containers are kept as they are. */
    private static final Map<String, Object[]> UNITS = Map.ofEntries(
            Map.entry("g", new Object[]{"g", 1.0}), Map.entry("gr", new Object[]{"g", 1.0}),
            Map.entry("gram", new Object[]{"g", 1.0}), Map.entry("grams", new Object[]{"g", 1.0}),
            Map.entry("kg", new Object[]{"g", 1000.0}), Map.entry("kilo", new Object[]{"g", 1000.0}),
            Map.entry("kilos", new Object[]{"g", 1000.0}), Map.entry("kilogram", new Object[]{"g", 1000.0}),
            Map.entry("ml", new Object[]{"ml", 1.0}), Map.entry("cl", new Object[]{"ml", 10.0}),
            Map.entry("dl", new Object[]{"ml", 100.0}), Map.entry("l", new Object[]{"ml", 1000.0}),
            Map.entry("liter", new Object[]{"ml", 1000.0}), Map.entry("litre", new Object[]{"ml", 1000.0}),
            Map.entry("liters", new Object[]{"ml", 1000.0}), Map.entry("litres", new Object[]{"ml", 1000.0}),
            Map.entry("tsp", new Object[]{"tsp", 1.0}), Map.entry("teaspoon", new Object[]{"tsp", 1.0}),
            Map.entry("teaspoons", new Object[]{"tsp", 1.0}), Map.entry("tbsp", new Object[]{"tbsp", 1.0}),
            Map.entry("tablespoon", new Object[]{"tbsp", 1.0}), Map.entry("tablespoons", new Object[]{"tbsp", 1.0}),
            Map.entry("cup", new Object[]{"cup", 1.0}), Map.entry("cups", new Object[]{"cup", 1.0}),
            Map.entry("bag", new Object[]{"bag", 1.0}), Map.entry("bags", new Object[]{"bag", 1.0}),
            Map.entry("pack", new Object[]{"pack", 1.0}), Map.entry("packs", new Object[]{"pack", 1.0}),
            Map.entry("packet", new Object[]{"pack", 1.0}), Map.entry("packets", new Object[]{"pack", 1.0}),
            Map.entry("can", new Object[]{"can", 1.0}), Map.entry("cans", new Object[]{"can", 1.0}),
            Map.entry("tin", new Object[]{"can", 1.0}), Map.entry("tins", new Object[]{"can", 1.0}),
            Map.entry("jar", new Object[]{"jar", 1.0}), Map.entry("jars", new Object[]{"jar", 1.0}),
            Map.entry("bottle", new Object[]{"bottle", 1.0}), Map.entry("bottles", new Object[]{"bottle", 1.0}),
            Map.entry("box", new Object[]{"box", 1.0}), Map.entry("boxes", new Object[]{"box", 1.0}),
            Map.entry("bunch", new Object[]{"bunch", 1.0}), Map.entry("bunches", new Object[]{"bunch", 1.0}),
            Map.entry("loaf", new Object[]{"loaf", 1.0}), Map.entry("loaves", new Object[]{"loaf", 1.0}),
            Map.entry("zak", new Object[]{"bag", 1.0}), Map.entry("zakken", new Object[]{"bag", 1.0}),
            Map.entry("pak", new Object[]{"pack", 1.0}), Map.entry("pakken", new Object[]{"pack", 1.0}),
            Map.entry("blik", new Object[]{"can", 1.0}), Map.entry("blikken", new Object[]{"can", 1.0}),
            Map.entry("pot", new Object[]{"jar", 1.0}), Map.entry("potten", new Object[]{"jar", 1.0}),
            Map.entry("fles", new Object[]{"bottle", 1.0}), Map.entry("flessen", new Object[]{"bottle", 1.0}),
            Map.entry("doos", new Object[]{"box", 1.0}), Map.entry("dozen", new Object[]{"box", 1.0}),
            Map.entry("bos", new Object[]{"bunch", 1.0}));

    private static final Pattern NUM_UNIT_NAME = Pattern.compile("^(\\d+(?:[.,]\\d+)?)\\s*([a-z]+)\\s+(?:of |van )?(.+)$", FLAGS);
    private static final Pattern NUM_NAME = Pattern.compile("^(\\d+(?:[.,]\\d+)?)\\s+(.+)$", FLAGS);
    private static final Pattern WORD_UNIT_NAME = Pattern.compile("^([a-z]+)\\s+([a-z]+)\\s+(?:of |van )(.+)$", FLAGS);
    private static final Pattern WORD_NAME = Pattern.compile("^([a-z]+)\\s+(.+)$", FLAGS);
    private static final Pattern ARTICLE = Pattern.compile("^(?:the|my|our|de|het|mijn|onze)\\s+", FLAGS);

    public static Parsed parse(String message) {
        if (message == null) {
            return Parsed.NONE;
        }
        String text = message.strip().replaceAll("[\\s]+", " ").replaceAll("[.!]+$", "").strip();
        if (text.isEmpty() || text.contains("?") || text.length() > 200) {
            return Parsed.NONE;
        }
        for (Object[] group : new Object[][]{{GONE, Kind.GONE}, {LESS, Kind.LESS}, {USED, Kind.USED}, {ADD, Kind.ADD}}) {
            @SuppressWarnings("unchecked")
            List<Pattern> patterns = (List<Pattern>) group[0];
            Kind kind = (Kind) group[1];
            for (Pattern pattern : patterns) {
                Matcher m = pattern.matcher(text);
                if (m.matches()) {
                    List<StockItem> items = items(m.group(1), kind != Kind.GONE);
                    if (!items.isEmpty()) {
                        return new Parsed(kind, items, isDutch(text));
                    }
                }
            }
        }
        return Parsed.NONE;
    }

    private static boolean isDutch(String text) {
        return Pattern.compile("\\b(?:ik|heb|hebben|geen|meer|op|weg|bijna|voorraad|gekocht|gebruikt|huis|koelkast)\\b", FLAGS)
                .matcher(text).find();
    }

    /** "eggs, rice and two leeks" into items; null-safe; empty when any part does not look like food. */
    static List<StockItem> items(String list, boolean withAmounts) {
        List<StockItem> out = new ArrayList<>();
        for (String part : list.split("\\s*(?:,|;|&|\\band\\b|\\ben\\b|\\+)\\s*")) {
            String part2 = part.strip();
            if (part2.isEmpty()) {
                continue;
            }
            StockItem item = item(part2, withAmounts);
            if (item == null) {
                return List.of();
            }
            out.add(item);
        }
        return out;
    }

    private static StockItem item(String part, boolean withAmounts) {
        String rest = ARTICLE.matcher(part).replaceFirst("");
        Double amount = null;
        String unit = null;
        Matcher m;
        if (VAGUE.matcher(rest).find()) {
            rest = VAGUE.matcher(rest).replaceFirst("");
        } else if ((m = NUM_UNIT_NAME.matcher(rest)).matches() && UNITS.containsKey(m.group(2).toLowerCase(Locale.ROOT))) {
            Object[] u = UNITS.get(m.group(2).toLowerCase(Locale.ROOT));
            amount = number(m.group(1)) * (double) u[1];
            unit = (String) u[0];
            rest = m.group(3);
        } else if ((m = NUM_NAME.matcher(rest)).matches()) {
            amount = number(m.group(1));
            rest = m.group(2);
        } else if ((m = WORD_UNIT_NAME.matcher(rest)).matches() && NUMBER_WORDS.containsKey(m.group(1).toLowerCase(Locale.ROOT))
                && UNITS.containsKey(m.group(2).toLowerCase(Locale.ROOT))) {
            Object[] u = UNITS.get(m.group(2).toLowerCase(Locale.ROOT));
            amount = NUMBER_WORDS.get(m.group(1).toLowerCase(Locale.ROOT)) * (double) u[1];
            unit = (String) u[0];
            rest = m.group(3);
        } else if ((m = WORD_NAME.matcher(rest)).matches() && NUMBER_WORDS.containsKey(m.group(1).toLowerCase(Locale.ROOT))) {
            amount = NUMBER_WORDS.get(m.group(1).toLowerCase(Locale.ROOT));
            rest = m.group(2);
        }
        rest = rest.strip().replaceAll("^(?:of|van)\\s+", "").strip();
        String name = rest.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N} '-]", "").strip();
        if (name.isEmpty() || name.split(" ").length > 3) {
            return null;
        }
        for (String word : name.split(" ")) {
            if (NOT_FOOD.contains(word)) {
                return null;
            }
        }
        return new StockItem(name, withAmounts ? amount : null, withAmounts ? unit : null);
    }

    private static double number(String s) {
        if (s.contains("/")) {
            String[] f = s.split("/");
            return Double.parseDouble(f[0]) / Double.parseDouble(f[1]);
        }
        return Double.parseDouble(s.replace(',', '.'));
    }
}
