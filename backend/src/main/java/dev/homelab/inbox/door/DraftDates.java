package dev.homelab.inbox.door;

import dev.homelab.inbox.core.BriefParsing;
import dev.homelab.inbox.core.Effects.ProductRepo;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Since when a brief is a draft, from the history of the product repo; asked again only when the brief's text changes. */
class DraftDates {

    private static final Logger LOG = LoggerFactory.getLogger(DraftDates.class);

    private record Known(String text, Instant since) {}

    private final ProductRepo product;
    private final Map<String, Known> known = new ConcurrentHashMap<>();

    DraftDates(ProductRepo product) {
        this.product = product;
    }

    /** Null when the history does not say. */
    Instant since(BriefParsing.Brief brief) {
        Known k = known.get(brief.path());
        if (k != null && k.text().equals(brief.text())) {
            return k.since();
        }
        try {
            Instant since = product.draftSince(brief.path());
            known.put(brief.path(), new Known(brief.text(), since));
            return since;
        } catch (RuntimeException e) {
            LOG.warn("brief {}: no date for the draft: {}", brief.id(), e.toString());
            return null;
        }
    }
}
