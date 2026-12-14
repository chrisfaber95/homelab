package dev.homelab.inbox.meal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.homelab.inbox.meal.PlanFlow.Item;
import dev.homelab.inbox.meal.PlanFlow.State;
import dev.homelab.inbox.stock.StockItem;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** The weekly flow (H-039): the job, approve, swap, the merged shopping list and ticking, with a stubbed model. */
class PlanFlowTest {

    static final LocalDate MONDAY = LocalDate.of(2026, 12, 21);
    final FlowFixture f = new FlowFixture();

    Item item(State s, String name) {
        return s.items().stream().filter(i -> i.name().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void generatingStoresTheCurrentPlanPostsTheCardAndSpeaksTheFourDinners() {
        State s = f.flow.generate(MONDAY);
        assertThat(s.approved()).isFalse();
        assertThat(f.flow.current()).isPresent();
        assertThat(f.flow.current().get().plan().dinners()).hasSize(4);
        assertThat(f.cards).hasSize(1);
        assertThat(f.cards.get(0)).contains("Monday: Tomato pasta").contains("Friday: takeaway");
        assertThat(f.refs.get(0)).startsWith("meal:plan:2026-12-21");
        assertThat(f.spoken).hasSize(1);
        assertThat(f.spoken.get(0)).contains("Tomato pasta", "Shakshuka", "Fried rice with egg", "Salmon with broccoli");
        assertThat(f.flow.snapshot()).containsEntry("status", "proposed").containsEntry("shopping", null);
    }

    @Test
    void approvingMarksThePlanApprovedAndTheDishesCountForTheThreeWeekRule() {
        f.flow.generate(MONDAY);
        State s = f.flow.approve();
        assertThat(s.approved()).isTrue();
        assertThat(f.flow.snapshot()).containsEntry("status", "approved");
        assertThat(f.history.previous(MONDAY.plusWeeks(1))).hasSize(1);
        assertThat(f.history.previous(MONDAY.plusWeeks(1)).get(0).dishes())
                .containsExactlyInAnyOrder("Tomato pasta", "Shakshuka", "Fried rice with egg", "Salmon with broccoli");
        assertThat(f.history.previous(MONDAY)).isEmpty();
    }

    @Test
    void anUnapprovedPlanIsNotInTheHistory() {
        f.flow.generate(MONDAY);
        assertThat(f.history.weeks()).isEmpty();
        assertThatThrownBy(() -> new PlanFlow(f.planner, f.history, f.stock, FlowFixture.mem(new AtomicReference<>()), null).approve())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void approvingTwiceIsRefused() {
        f.flow.generate(MONDAY);
        f.flow.approve();
        assertThatThrownBy(f.flow::approve).isInstanceOf(IllegalStateException.class).hasMessageContaining("already approved");
    }

    @Test
    void theShoppingListHasEveryToBuyIngredientAndAddsUpSharedOnes() {
        f.flow.generate(MONDAY);
        State s = f.flow.approve();
        // Tomato pasta 200 g + Shakshuka 300 g tomatoes; onion 1 + 1; eggs 2 (shakshuka) + 2 (fried rice)
        assertThat(item(s, "tomatoes").amount()).isEqualTo(500.0);
        assertThat(item(s, "tomatoes").unit()).isEqualTo("g");
        assertThat(item(s, "onion").amount()).isEqualTo(2.0);
        assertThat(item(s, "eggs").amount()).isEqualTo(4.0);
        assertThat(s.items().stream().filter(i -> i.name().equals("tomatoes"))).hasSize(1);
        assertThat(s.items()).hasSize(s.plan().itemsToBuy());
        assertThat(s.items().stream().map(Item::name)).contains("pasta", "rice", "peas", "salmon", "broccoli", "lemon");
        // the card in the conversation (which Discord relays) carries the same list
        String card = f.cards.get(f.cards.size() - 1);
        assertThat(card).startsWith("Shopping list").contains("- 500 g tomatoes").contains("- 4 eggs");
        assertThat(f.refs.get(f.refs.size() - 1)).startsWith("meal:shopping:2026-12-21");
    }

    @Test
    void anIngredientAtHomeIsNotOnTheList() {
        f.stock.add(List.of(StockItem.of("pasta", 500, "g"), StockItem.of("onion", 5, null)));
        f.flow.generate(MONDAY);
        State s = f.flow.approve();
        assertThat(s.items().stream().map(Item::name)).doesNotContain("pasta", "onion");
    }

    @Test
    void tickingAddsToTheStockListAndUntickingTakesItOffAgain() {
        f.flow.generate(MONDAY);
        State s = f.flow.approve();
        String id = item(s, "tomatoes").id();
        f.flow.tick(id, true);
        assertThat(f.stock.list()).extracting(StockItem::text).containsExactly("500 g tomatoes");
        assertThat(item(f.flow.current().get(), "tomatoes").ticked()).isTrue();
        f.flow.tick(id, true);  // twice does not add twice
        assertThat(f.stock.list()).extracting(StockItem::text).containsExactly("500 g tomatoes");
        f.flow.tick(id, false);
        assertThat(f.stock.list()).isEmpty();
        assertThat(item(f.flow.current().get(), "tomatoes").ticked()).isFalse();
        f.flow.tick(id, false);  // nor removes twice
        assertThat(f.stock.list()).isEmpty();
    }

    @Test
    void untickingKeepsWhatWasAtHomeBefore() {
        f.stock.add(List.of(StockItem.of("tomatoes", 100, "g"), StockItem.of("onion", 5, null)));
        f.flow.generate(MONDAY);
        State s = f.flow.approve();
        assertThat(item(s, "tomatoes").amount()).isEqualTo(500.0);  // 100 g at home is not enough for either dinner
        String id = item(s, "tomatoes").id();
        f.flow.tick(id, true);
        assertThat(f.stock.list()).extracting(StockItem::text).contains("600 g tomatoes");
        f.flow.tick(id, false);
        assertThat(f.stock.list()).extracting(StockItem::text).contains("100 g tomatoes");
    }

    @Test
    void tickingNeedsAnApprovedPlanAndAKnownItem() {
        f.flow.generate(MONDAY);
        assertThatThrownBy(() -> f.flow.tick("x|", true)).isInstanceOf(IllegalStateException.class);
        f.flow.approve();
        assertThatThrownBy(() -> f.flow.tick("nothing|", true)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void swapReplacesOnlyThatDinnerWithoutRepeatingAnother() {
        State before = f.flow.generate(MONDAY);
        State after = f.flow.swap(DayOfWeek.TUESDAY);
        assertThat(after.approved()).isFalse();
        List<String> was = PlanFlow.names(before.plan());
        List<String> now = PlanFlow.names(after.plan());
        assertThat(now).hasSize(4).doesNotHaveDuplicates();
        assertThat(after.plan().dinners().get(1).name()).isNotEqualTo("Shakshuka");
        for (DayOfWeek d : List.of(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY)) {
            assertThat(after.plan().dinners().stream().filter(x -> x.day() == d).findFirst().orElseThrow().name())
                    .isEqualTo(before.plan().dinners().stream().filter(x -> x.day() == d).findFirst().orElseThrow().name());
        }
        assertThat(was).contains("Shakshuka");
        assertThat(f.history.weeks()).isEmpty();  // not approved yet: nothing in the history
        assertThatThrownBy(() -> f.flow.swap(DayOfWeek.FRIDAY)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aSwapAfterApprovalUpdatesTheShoppingListTheHistoryAndPostsTheListAgain() {
        f.flow.generate(MONDAY);
        State approved = f.flow.approve();
        String tomatoes = item(approved, "tomatoes").id();
        String pasta = item(approved, "pasta").id();
        f.flow.tick(pasta, true);
        int cards = f.cards.size();
        State s = f.flow.swap(DayOfWeek.TUESDAY);  // Shakshuka (eggs, tomatoes, onion) goes
        assertThat(s.approved()).isTrue();
        assertThat(item(s, "tomatoes").amount()).isEqualTo(200.0);
        assertThat(s.items().stream().map(Item::name)).doesNotContain("mint").contains("mushrooms");
        assertThat(item(s, "pasta").ticked()).isTrue();  // an earlier tick stays
        assertThat(f.cards.size()).isEqualTo(cards + 2);  // the plan card and the new list
        assertThat(f.cards.get(f.cards.size() - 1)).startsWith("Shopping list").doesNotContain("500 g tomatoes");
        assertThat(f.refs.get(f.refs.size() - 1)).startsWith("meal:shopping:2026-12-21").isNotEqualTo(f.refs.get(f.refs.size() - 3));
        assertThat(f.history.weeks().get(0).dishes()).doesNotContain("Shakshuka");
        assertThat(tomatoes).isNotEmpty();
    }

    @Test
    void theJobMakesThePlanOnTheSetDayAndTimeForTheComingMonday() {
        Instant[] now = {Instant.parse("2026-12-20T08:00:00Z")};  // Sunday 09:00 in Amsterdam
        Clock clock = new Clock() {
            public ZoneId getZone() {
                return ZoneId.of("UTC");
            }

            public Clock withZone(ZoneId z) {
                return this;
            }

            public Instant instant() {
                return now[0];
            }
        };
        AtomicReference<String> time = new AtomicReference<>("10:00");
        PlanJob job = new PlanJob(f.flow, () -> "SUNDAY", time::get, ZoneId.of("Europe/Amsterdam"), clock,
                FlowFixture.mem(new AtomicReference<>()), (t, r) -> f.cards.add(t));
        job.tick();
        assertThat(f.flow.current()).isEmpty();
        now[0] = Instant.parse("2026-12-20T08:59:00Z");  // 09:59
        job.tick();
        assertThat(f.flow.current()).isEmpty();
        now[0] = Instant.parse("2026-12-20T09:01:00Z");  // 10:01
        job.tick();
        assertThat(f.flow.current().orElseThrow().plan().monday()).isEqualTo(MONDAY);
        assertThat(f.cards).hasSize(1);
        assertThat(f.spoken).hasSize(1);
        now[0] = Instant.parse("2026-12-20T09:30:00Z");
        job.tick();
        assertThat(f.modelCalls).hasValue(1);  // once
    }

    @Test
    void theTimeAndDayAreSettableAndAnInvalidValueFallsBackToSundayTen() {
        PlanJob job = new PlanJob(f.flow, () -> "wednesday", () -> "18:30", ZoneId.of("UTC"), Clock.systemUTC(),
                FlowFixture.mem(new AtomicReference<>()), (t, r) -> { });
        assertThat(job.day()).isEqualTo(DayOfWeek.WEDNESDAY);
        assertThat(job.time().toString()).isEqualTo("18:30");
        PlanJob bad = new PlanJob(f.flow, () -> "someday", () -> "late", ZoneId.of("UTC"), Clock.systemUTC(),
                FlowFixture.mem(new AtomicReference<>()), (t, r) -> { });
        assertThat(bad.day()).isEqualTo(DayOfWeek.SUNDAY);
        assertThat(bad.time().toString()).isEqualTo("10:00");
    }
}
