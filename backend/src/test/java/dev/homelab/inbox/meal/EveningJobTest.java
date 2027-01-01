package dev.homelab.inbox.meal;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.stock.StockItem;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The evening question (H-039): the schedule (no Friday, no free days) and both answers, with a fake clock. */
class EveningJobTest {

    static final LocalDate MONDAY = LocalDate.of(2026, 12, 21);
    final FlowFixture f = new FlowFixture();
    final AtomicReference<Instant> now = new AtomicReference<>();
    final List<String> asked = new ArrayList<>();
    final List<String> spokenQ = new ArrayList<>();
    final AtomicReference<String> time = new AtomicReference<>("20:00");
    EveningJob job;
    PlanChat chat;

    @BeforeEach
    void setUp() {
        Clock clock = new Clock() {
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            public Clock withZone(ZoneId z) {
                return this;
            }

            public Instant instant() {
                return now.get();
            }
        };
        job = new EveningJob(f.flow, f.stock, f.history, FlowFixture.mem(new AtomicReference<>()),
                new EveningTime(time::get, ZoneOffset.UTC, clock),
                new EveningQuestion((t, r) -> asked.add(t), (en, nl) -> spokenQ.add(en)));
        f.flow.attachEvening(job);
        chat = new PlanChat(f.flow).withEvening(job);
        f.flow.generate(MONDAY);
        f.flow.approve();  // Monday Tomato pasta, Tuesday Shakshuka, Wednesday Fried rice, Thursday Salmon
    }

    void at(String iso) {
        now.set(Instant.parse(iso));
        job.tick();
    }

    @Test
    void asksOnceAtTheSetTimeOnADinnerDay() {
        at("2026-12-21T19:59:00Z");
        assertThat(asked).isEmpty();
        at("2026-12-21T20:00:00Z");
        at("2026-12-21T21:00:00Z");
        assertThat(asked).containsExactly("Did you make the Tomato pasta?");
        assertThat(spokenQ).containsExactly("Did you make the Tomato pasta?");
    }

    @Test
    void theTimeIsSettable() {
        time.set("18:30");
        at("2026-12-21T18:29:00Z");
        assertThat(asked).isEmpty();
        at("2026-12-21T18:30:00Z");
        assertThat(asked).hasSize(1);
    }

    @Test
    void asksNothingOnFridayFreeDaysOrOutsideThePlansWeek() {
        at("2026-12-25T21:00:00Z");  // Friday
        at("2026-12-26T21:00:00Z");  // Saturday has no dinner in this plan (4 dinners Mon-Thu)
        at("2026-12-27T21:00:00Z");  // Sunday, free
        at("2026-12-20T21:00:00Z");  // the Sunday before the week
        at("2026-12-28T21:00:00Z");  // next week, no plan
        assertThat(asked).isEmpty();
        assertThat(spokenQ).isEmpty();
    }

    @Test
    void asksNothingWhileThePlanIsNotApproved() {
        PlanFlow.State s = f.flow.current().orElseThrow();
        f.planJson.set(f.planJson.get().replace("\"approved\":true", "\"approved\":false"));
        at("2026-12-21T21:00:00Z");
        assertThat(asked).isEmpty();
        assertThat(s.approved()).isTrue();
    }

    @Test
    void yesTakesTheIngredientsOffTheStockInThePlannedAmounts() {
        f.stock.add(List.of(new StockItem("pasta", 500.0, "g"), new StockItem("tomatoes", 1000.0, "g"),
                new StockItem("onion", 3.0, null), new StockItem("rice", 1.0, "kg")));
        at("2026-12-21T20:00:00Z");
        assertThat(chat.handle("yes")).hasValueSatisfying(r -> assertThat(r).contains("Tomato pasta"));
        assertThat(f.stock.list()).extracting(StockItem::text).contains("400 g pasta", "800 g tomatoes", "2 onion");
        assertThat(f.stock.list()).anyMatch(i -> i.name().equals("rice"));
        assertThat(f.flow.snapshot().toString()).contains("state=cooked");
        // the question is closed: another yes is not an answer, and it does not approve anything twice
        assertThat(job.answer("yes")).isEmpty();
    }

    @Test
    void noLeavesTheStockAloneMarksTheDinnerSkippedAndFreesTheDish() {
        f.stock.add(List.of(new StockItem("pasta", 500.0, "g")));
        List<StockItem> before = f.stock.list();
        at("2026-12-21T20:00:00Z");
        assertThat(f.history.previous(MONDAY.plusWeeks(1)).get(0).dishes()).contains("Tomato pasta");
        assertThat(chat.handle("No.")).isPresent();
        assertThat(f.stock.list()).isEqualTo(before);
        assertThat(job.outcomes(MONDAY)).containsValue("skipped");
        assertThat(f.flow.snapshot().toString()).contains("state=skipped");
        assertThat(f.history.previous(MONDAY.plusWeeks(1)).get(0).dishes())
                .doesNotContain("Tomato pasta").contains("Shakshuka");
        // asked once; tomorrow's dinner is asked on its own evening
        at("2026-12-21T22:00:00Z");
        at("2026-12-22T20:00:00Z");
        assertThat(asked).containsExactly("Did you make the Tomato pasta?", "Did you make the Shakshuka?");
    }

    @Test
    void anAnswerWithoutAnOpenQuestionIsNotTaken() {
        assertThat(job.answer("yes")).isEmpty();
        assertThat(job.answer("no")).isEmpty();
        assertThat(f.stock.list()).isEmpty();
    }
}
