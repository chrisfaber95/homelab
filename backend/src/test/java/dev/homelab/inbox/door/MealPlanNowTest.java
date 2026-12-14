package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.meal.FlowFixture;
import dev.homelab.inbox.meal.PlanJob;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.ZoneId;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The "plan now" action of the chat door (H-039): kitt-assist may start the coming week's plan, the answer comes at once. */
class MealPlanNowTest {

    DoorFixture f;
    FlowFixture meals;
    PlanJob job;

    @BeforeEach
    void setUp() throws Exception {
        f = new DoorFixture();
        f.reset("{\"clients\": {\"kitt-assist\": {\"permissions\": [\"read\",\"write\",\"ask\",\"run_job\"]},"
                + "\"discord\": {\"permissions\": [\"read\",\"write\",\"ask\"]}}}");
        meals = new FlowFixture();
        job = new PlanJob(meals.flow, () -> "SUNDAY", () -> "10:00", ZoneId.of("UTC"), Clock.systemUTC(),
                FlowFixture.mem(new AtomicReference<>()), (t, r) -> { });
        f.chat.attachPlanJob(job);
    }

    /** The plan is made on its own thread; wait for it, up to 5 seconds. */
    private void awaitPlan() throws InterruptedException {
        for (int i = 0; i < 100 && meals.flow.current().isEmpty(); i++) {
            Thread.sleep(50);
        }
    }

    @Test
    void planNowMakesTheComingWeeksPlanOnceAndAnswersAtOnce() throws Exception {
        Result first = f.chat.planNow("kitt-assist");
        assertThat(first.status()).isEqualTo(202);
        assertThat(first.body()).containsEntry("started", true).containsEntry("monday", job.comingMonday().toString());
        awaitPlan();
        assertThat(meals.flow.current().orElseThrow().plan().monday()).isEqualTo(job.comingMonday());
        assertThat(meals.cards).hasSize(1);
        int calls = meals.modelCalls.get();

        Result again = f.chat.planNow("kitt-assist");
        assertThat(again.status()).isEqualTo(200);
        assertThat(again.body()).containsEntry("started", false);
        assertThat(meals.modelCalls).hasValue(calls);
    }

    @Test
    void theRouteIsCheckedAgainstTheClientsPermission() {
        Result refused = f.chatDoor.action("discord", "POST", "{\"action\":\"plan_now\"}".getBytes(StandardCharsets.UTF_8));
        assertThat(refused.status()).isEqualTo(403);
        assertThat(meals.modelCalls).hasValue(0);
    }

    @Test
    void theRouteStartsThePlanForKittAssist() throws Exception {
        Result r = f.chatDoor.action("kitt-assist", "POST", "{\"action\":\"plan_now\"}".getBytes(StandardCharsets.UTF_8));
        assertThat(r.status()).isEqualTo(202);
        awaitPlan();
        assertThat(meals.flow.current()).isPresent();
    }

    @Test
    void kittsPageMakesThePlanOnlyWithRunJob() throws Exception {
        f.kitt.attachPlan(meals.flow);
        f.reset("{\"clients\": {\"kitt\": {\"permissions\": [\"read\",\"write\",\"ask\"]}}}");
        assertThat(f.kitt.route("POST", "/api/meals/plan/now", Map.of(), DoorFixture.JSON.createObjectNode()).status())
                .isEqualTo(403);
        assertThat(meals.modelCalls).hasValue(0);

        f.reset("{\"clients\": {\"kitt\": {\"permissions\": [\"read\",\"write\",\"ask\",\"run_job\"]}}}");
        Result r = f.kitt.route("POST", "/api/meals/plan/now", Map.of(), DoorFixture.JSON.createObjectNode());
        assertThat(r.status()).isEqualTo(202);
        awaitPlan();
        assertThat(meals.flow.current().orElseThrow().plan().monday()).isEqualTo(job.comingMonday());
    }

    @Test
    void withoutThePlannerItSaysSo() throws Exception {
        DoorFixture g = new DoorFixture();
        g.reset("{\"clients\": {\"kitt-assist\": {\"permissions\": [\"run_job\"]}}}");
        assertThat(g.chat.planNow("kitt-assist").status()).isEqualTo(503);
    }
}
