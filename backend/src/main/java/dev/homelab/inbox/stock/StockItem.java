package dev.homelab.inbox.stock;

import java.util.Locale;

/**
 * One line of the stock list (H-039): a name and, when one was given, an amount with an optional unit. Amounts are loose:
 * {@code amount} is null when it is unknown or unclear, and a unit is only kept next to an amount. Weights and volumes are
 * stored in grams and millilitres so that two amounts of the same thing can be added and subtracted.
 */
public record StockItem(String name, Double amount, String unit) {

    public StockItem {
        name = name == null ? "" : name.strip().toLowerCase(Locale.ROOT);
        if (amount == null || amount <= 0) {
            amount = null;
        }
        unit = amount == null || unit == null || unit.isBlank() ? null : unit.strip().toLowerCase(Locale.ROOT);
    }

    public static StockItem of(String name) {
        return new StockItem(name, null, null);
    }

    public static StockItem of(String name, double amount, String unit) {
        return new StockItem(name, amount, unit);
    }

    /** The key two spellings of one thing share: lower case, singular ("Leeks" and "leek"). */
    public String key() {
        return singular(name);
    }

    static String singular(String name) {
        String n = name.strip().toLowerCase(Locale.ROOT);
        if (n.length() > 3 && n.endsWith("ies")) {
            return n.substring(0, n.length() - 3) + "y";
        }
        if (n.length() > 3 && (n.endsWith("oes") || n.endsWith("ches") || n.endsWith("shes"))) {
            return n.substring(0, n.length() - 2);
        }
        if (n.length() > 3 && n.endsWith("s") && !n.endsWith("ss")) {
            return n.substring(0, n.length() - 1);
        }
        return n;
    }

    /** "2 leeks", "500 g rice", "eggs". */
    public String text() {
        if (amount == null) {
            return name;
        }
        String number = amount == Math.rint(amount) ? String.valueOf(amount.longValue()) : String.valueOf(amount);
        return number + (unit == null ? " " : " " + unit + " ") + name;
    }
}
