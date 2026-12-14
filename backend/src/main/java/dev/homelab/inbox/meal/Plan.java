package dev.homelab.inbox.meal;

import dev.homelab.inbox.stock.StockItem;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * A week's dinner plan (H-039, docs/meals.md): 4 dinners on 4 of Monday, Tuesday, Wednesday, Thursday, Saturday and
 * Sunday; Friday is "takeaway", the two other days are free.
 */
public record Plan(LocalDate monday, List<Dinner> dinners, boolean bigShop) {

    public static final String AT_HOME = "at home";
    public static final String TO_BUY = "to buy";
    public static final String BIG_SHOP_TEXT = "big shop this week";
    /** The days a dinner may be planned on. */
    public static final Set<DayOfWeek> DINNER_DAYS = Set.of(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY,
            DayOfWeek.THURSDAY, DayOfWeek.SATURDAY, DayOfWeek.SUNDAY);

    /** One ingredient for one person; {@code status} is {@link #AT_HOME} or {@link #TO_BUY}, set by the code. */
    public record Ingredient(String name, double amount, String unit, String status) {
        public String text() {
            return new StockItem(name, amount, unit).text();
        }

        StockItem asStock() {
            return new StockItem(name, amount, unit);
        }
    }

    public record Dinner(DayOfWeek day, String name, List<Ingredient> ingredients, List<String> steps) {}

    public Plan {
        dinners = List.copyOf(dinners);
    }

    /** How many different ingredients still have to be bought for the dinners. */
    public int itemsToBuy() {
        Set<String> keys = new LinkedHashSet<>();
        for (Dinner d : dinners) {
            for (Ingredient i : d.ingredients()) {
                if (TO_BUY.equals(i.status())) {
                    keys.add(i.asStock().key());
                }
            }
        }
        return keys.size();
    }

    /** The plan for kitt's page: all seven days, Friday as takeaway, the free days marked, the big shop flag and count. */
    public Map<String, Object> toMap() {
        List<Map<String, Object>> days = new ArrayList<>();
        for (DayOfWeek day : DayOfWeek.values()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("day", day.getDisplayName(TextStyle.FULL, Locale.ENGLISH));
            row.put("date", monday.plusDays(day.getValue() - 1L).toString());
            Dinner dinner = dinners.stream().filter(d -> d.day() == day).findFirst().orElse(null);
            if (day == DayOfWeek.FRIDAY) {
                row.put("kind", "takeaway");
                row.put("label", "takeaway");
            } else if (dinner == null) {
                row.put("kind", "free");
            } else {
                row.put("kind", "dinner");
                row.put("dinner", dinnerMap(dinner));
            }
            days.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("week_start", monday.toString());
        out.put("days", days);
        out.put("big_shop", bigShop);
        out.put("big_shop_text", bigShop ? BIG_SHOP_TEXT : null);
        out.put("items_to_buy", itemsToBuy());
        return out;
    }

    static Map<String, Object> dinnerMap(Dinner d) {
        List<Map<String, Object>> ing = new ArrayList<>();
        for (Ingredient i : d.ingredients()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", i.name());
            row.put("amount", i.amount());
            row.put("unit", i.unit());
            row.put("text", i.text());
            row.put("status", i.status());
            ing.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", d.name());
        out.put("ingredients", ing);
        out.put("steps", d.steps());
        return out;
    }
}
