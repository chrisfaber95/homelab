package dev.homelab.inbox.stock;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * The stock list in the conversation (H-039): {@link dev.homelab.inbox.door.ChatActions#plainMessage} offers every message
 * of the one conversation (typed or spoken on kitt's page, Discord) here first. A message that is a stock change is
 * carried out and the reply says what changed and shows the whole list; anything else comes back empty and goes on.
 */
public class StockChat {

    private final Stock stock;

    public StockChat(Stock stock) {
        this.stock = stock;
    }

    public Stock stock() {
        return stock;
    }

    /** The reply when {@code message} was a stock change, empty when it was not. */
    public Optional<String> handle(String message) {
        StockParser.Parsed p = StockParser.parse(message);
        if (p.kind() == StockParser.Kind.NONE) {
            return Optional.empty();
        }
        boolean nl = p.dutch();
        List<StockItem> before = stock.list();
        List<StockItem> after;
        String head;
        switch (p.kind()) {
            case ADD -> {
                after = stock.set(p.items());
                head = nl ? "Genoteerd: " : "Noted: ";
                head += names(p.items()) + ".";
            }
            case LESS -> {
                after = stock.forgetAmount(p.items());
                head = nl ? "Dan noteer ik " + names(p.items()) + " zonder hoeveelheid." : "Noted: " + names(p.items())
                        + " stays on the list, without an amount.";
            }
            case USED -> {
                after = stock.remove(p.items());
                head = nl ? "Afgetrokken: " + names(p.items()) + "." : "Taken off: " + names(p.items()) + ".";
            }
            default -> {
                List<String> gone = new ArrayList<>();
                List<String> missing = new ArrayList<>();
                for (StockItem i : p.items()) {
                    (before.stream().anyMatch(b -> b.key().equals(i.key())) ? gone : missing).add(i.name());
                }
                after = stock.remove(p.items());
                head = (gone.isEmpty() ? "" : (nl ? "Van de lijst gehaald: " : "Removed: ") + String.join(", ", gone) + ". ")
                        + (missing.isEmpty() ? "" : String.join(", ", missing)
                        + (nl ? " stond niet op de lijst." : " was not on the list anyway."));
                head = head.strip();
            }
        }
        return Optional.of(head + " " + listText(after, nl));
    }

    private static String names(List<StockItem> items) {
        return items.stream().map(StockItem::text).collect(Collectors.joining(", "));
    }

    /** "At home now: eggs, rice, 2 leeks." or that the list is empty. */
    public static String listText(List<StockItem> items, boolean dutch) {
        if (items.isEmpty()) {
            return dutch ? "De voorraadlijst is leeg." : "The stock list is empty.";
        }
        return (dutch ? "In huis: " : "At home now: ") + names(items) + ".";
    }
}
