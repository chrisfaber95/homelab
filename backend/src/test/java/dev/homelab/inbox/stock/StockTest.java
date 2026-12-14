package dev.homelab.inbox.stock;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.stock.StockParser.Kind;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** The stock list (H-039): the message forms, loose amounts, and the three functions later features call. */
class StockTest {

    final AtomicReference<String> saved = new AtomicReference<>();
    final Stock stock = new Stock(new Stock.Persist() {
        public Optional<String> load() {
            return Optional.ofNullable(saved.get());
        }

        public void save(String json) {
            saved.set(json);
        }
    });
    final StockChat chat = new StockChat(stock);

    static List<String> texts(List<StockItem> items) {
        return items.stream().map(StockItem::text).toList();
    }

    // ---- parsing ----

    @Test
    void iHaveEggsRiceAndTwoLeeks() {
        StockParser.Parsed p = StockParser.parse("I have eggs, rice and two leeks");
        assertThat(p.kind()).isEqualTo(Kind.ADD);
        assertThat(texts(p.items())).containsExactly("eggs", "rice", "2 leeks");
    }

    @Test
    void amountsWithUnitsAreKeptInGramsAndMillilitres() {
        assertThat(texts(StockParser.parse("I bought 500 g rice").items())).containsExactly("500 g rice");
        assertThat(texts(StockParser.parse("I have 1.5 kg potatoes").items())).containsExactly("1500 g potatoes");
        assertThat(texts(StockParser.parse("we have a litre of milk").items())).containsExactly("1000 ml milk");
        assertThat(texts(StockParser.parse("I have a bag of rice and 3 tins of tomatoes").items()))
                .containsExactly("1 bag rice", "3 can tomatoes");
    }

    @Test
    void anUnclearAmountIsStoredWithoutOne() {
        assertThat(texts(StockParser.parse("I have some rice, a few onions and a bit of cheese").items()))
                .containsExactly("rice", "onions", "cheese");
    }

    @Test
    void goneForms() {
        for (String m : List.of("the rice is gone", "The rice is gone.", "I'm out of rice", "we ran out of rice",
                "no more rice", "I have no rice left", "rice is finished", "de rijst is op", "ik heb geen rijst meer")) {
            StockParser.Parsed p = StockParser.parse(m);
            assertThat(p.kind()).as(m).isEqualTo(Kind.GONE);
            assertThat(p.items().get(0).name()).as(m).isIn("rice", "rijst");
        }
    }

    @Test
    void lessRiceIsNotRiceIsGone() {
        for (String m : List.of("less rice", "I have less rice", "I'm low on rice", "the rice is running low", "nog maar een beetje rijst")) {
            assertThat(StockParser.parse(m).kind()).as(m).isEqualTo(Kind.LESS);
        }
        assertThat(StockParser.parse("I have 200 g rice left").kind()).isEqualTo(Kind.ADD);
    }

    @Test
    void usedForm() {
        StockParser.Parsed p = StockParser.parse("I used 2 eggs");
        assertThat(p.kind()).isEqualTo(Kind.USED);
        assertThat(texts(p.items())).containsExactly("2 eggs");
    }

    @Test
    void dutchAdd() {
        StockParser.Parsed p = StockParser.parse("ik heb eieren, rijst en twee prei");
        assertThat(p.kind()).isEqualTo(Kind.ADD);
        assertThat(p.dutch()).isTrue();
        assertThat(texts(p.items())).containsExactly("eieren", "rijst", "2 prei");
    }

    @Test
    void otherMessagesAreNotStock() {
        for (String m : List.of("I have a question about the build", "I have to go now", "do I have eggs?", "turn off the desk lamp",
                "what is the status", "I have not been sleeping well", "the build is gone wrong because of the cache", "")) {
            assertThat(StockParser.parse(m).kind()).as(m).isEqualTo(Kind.NONE);
        }
    }

    // ---- add, remove, set ----

    @Test
    void addSumsAmountsOfTheSameUnit() {
        stock.add(List.of(StockItem.of("rice", 500, "g"), StockItem.of("eggs")));
        stock.add(List.of(StockItem.of("Rice", 250, "g")));
        assertThat(texts(stock.list())).containsExactly("750 g rice", "eggs");
    }

    @Test
    void addKeepsAKnownAmountWhenTheNewOneIsUnclearAndMatchesPlurals() {
        stock.add(List.of(StockItem.of("leeks", 2, null)));
        stock.add(List.of(StockItem.of("leek")));
        assertThat(texts(stock.list())).containsExactly("2 leek");
    }

    @Test
    void removeSubtractsAndDropsTheItemWhenMoreThanInStockWithoutAnError() {
        stock.add(List.of(StockItem.of("rice", 500, "g"), StockItem.of("eggs", 6, null)));
        stock.remove(List.of(StockItem.of("rice", 200, "g")));
        assertThat(texts(stock.list())).containsExactly("300 g rice", "6 eggs");
        stock.remove(List.of(StockItem.of("rice", 900, "g"), StockItem.of("eggs", 6, null), StockItem.of("unicorn", 1, null)));
        assertThat(stock.list()).isEmpty();
    }

    @Test
    void removeWithoutAnAmountDropsTheItemAndADifferentUnitLeavesIt() {
        stock.add(List.of(StockItem.of("rice", 500, "g"), StockItem.of("milk", 1000, "ml")));
        stock.remove(List.of(StockItem.of("milk", 2, "cup")));
        assertThat(texts(stock.list())).containsExactly("500 g rice", "1000 ml milk");
        stock.remove(List.of(StockItem.of("rice")));
        assertThat(texts(stock.list())).containsExactly("1000 ml milk");
    }

    @Test
    void setReplacesTheAmountAndKeepsTheOldOneWhenNoneIsGiven() {
        stock.add(List.of(StockItem.of("rice", 500, "g"), StockItem.of("leeks", 2, null)));
        stock.set(List.of(StockItem.of("rice"), StockItem.of("leeks", 3, null)));
        assertThat(texts(stock.list())).containsExactly("500 g rice", "3 leeks");
    }

    // ---- in the conversation ----

    @Test
    void chatAddsAndRepliesWithTheFullList() {
        chat.handle("I have rice");
        String reply = chat.handle("I have eggs, rice and two leeks").orElseThrow();
        assertThat(reply).contains("Noted: eggs, rice, 2 leeks.").endsWith("At home now: rice, eggs, 2 leeks.");
    }

    @Test
    void chatRemovesAndConfirms() {
        chat.handle("I have eggs, rice and two leeks");
        String reply = chat.handle("the rice is gone").orElseThrow();
        assertThat(reply).isEqualTo("Removed: rice. At home now: eggs, 2 leeks.");
        assertThat(texts(stock.list())).containsExactly("eggs", "2 leeks");
        assertThat(chat.handle("the rice is gone").orElseThrow()).startsWith("rice was not on the list anyway.");
    }

    @Test
    void lessRiceKeepsTheItemWithoutAnAmount() {
        chat.handle("I have 500 g rice");
        assertThat(chat.handle("less rice").orElseThrow()).contains("At home now: rice.");
        assertThat(stock.list().get(0).amount()).isNull();
    }

    @Test
    void anOrdinaryMessageIsNotHandled() {
        assertThat(chat.handle("which port does the inbox use?")).isEmpty();
        assertThat(stock.list()).isEmpty();
    }

    @Test
    void theSnapshotShowsAmountsWhereGiven() {
        chat.handle("I have eggs and 500 g rice");
        assertThat(stock.snapshot().toString()).contains("name=rice, amount=500.0, unit=g, text=500 g rice")
                .contains("name=eggs, amount=null");
    }
}
