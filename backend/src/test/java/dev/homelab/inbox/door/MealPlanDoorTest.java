package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.meal.FlowFixture;
import dev.homelab.inbox.meal.PlanChat;
import dev.homelab.inbox.meal.PlanFlow;
import java.time.LocalDate;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** The dinner plan through the doors (H-039): replies in the conversation and the card actions of kitt's page. */
class MealPlanDoorTest {

    static final LocalDate MONDAY = LocalDate.of(2026, 12, 21);
    DoorFixture f;
    FlowFixture meals;
    PlanFlow flow;

    @BeforeEach
    void setUp() throws Exception {
        f = new DoorFixture();
        f.reset("{\"clients\": {\"discord\": {\"permissions\": [\"read\",\"write\",\"ask\"]},"
                + "\"kitt\": {\"permissions\": [\"read\",\"write\",\"ask\"]}}}");
        meals = new FlowFixture();
        flow = meals.flow;
        f.chat.attachPlan(new PlanChat(flow));
        f.kitt.attachPlan(flow);
    }

    static JsonNode json(String s) {
        return DoorFixture.JSON.readTree(s);
    }

    Result post(String path, String body) {
        return f.kitt.route("POST", path, Map.of(), json(body));
    }

    String status() {
        return String.valueOf(flow.snapshot().get("status"));
    }

    @Test
    void yesAndApproveThePlanApproveItFromEveryClient() {
        flow.generate(MONDAY);
        Result r = f.chat.message("discord", "yes");
        assertThat(r.body().get("handled")).isEqualTo(true);
        assertThat(r.body().get("reply").toString()).startsWith("Approved: Tomato pasta").contains("The shopping list has");
        assertThat(status()).isEqualTo("approved");

        flow.generate(MONDAY.plusWeeks(5));
        f.kitt.answerQuestion("approve the plan");
        assertThat(status()).isEqualTo("approved");
        assertThat(flow.current().orElseThrow().plan().monday()).isEqualTo(MONDAY.plusWeeks(5));
        assertThat(f.search.asked).isEmpty();
    }

    @Test
    void aBareYesOnlyBelongsToThePlanWhileItWaits() {
        flow.generate(MONDAY);
        f.chat.message("discord", "yes");
        Result again = f.chat.message("discord", "yes");
        assertThat(again.body().get("handled")).isEqualTo(false);
        assertThat(f.chat.message("discord", "approve the plan").body().get("reply").toString()).contains("already approved");
    }

    @Test
    void swapTuesdayReplacesThatDinnerOnly() {
        flow.generate(MONDAY);
        String monday = flow.current().orElseThrow().plan().dinners().get(0).name();
        Result r = f.chat.message("discord", "swap Tuesday");
        assertThat(r.body().get("reply").toString()).startsWith("Swapped Tuesday: Shakshuka is now ");
        assertThat(flow.current().orElseThrow().plan().dinners().get(0).name()).isEqualTo(monday);
        assertThat(flow.current().orElseThrow().plan().dinners().get(1).name()).isNotEqualTo("Shakshuka");
        f.kitt.answerQuestion("swap wednesday please");
        assertThat(flow.current().orElseThrow().plan().dinners().get(2).name()).isNotEqualTo("Fried rice with egg");
    }

    @Test
    void swapOfFridayOrAFreeDayChangesNothing() {
        flow.generate(MONDAY);
        int calls = meals.modelCalls.get();
        assertThat(f.chat.message("discord", "swap Friday").body().get("reply").toString()).contains("takeaway");
        assertThat(f.chat.message("discord", "swap Saturday").body().get("reply").toString()).contains("No dinner is planned");
        assertThat(meals.modelCalls).hasValue(calls);
    }

    @Test
    void withoutAPlanNothingIsRouted() {
        assertThat(f.chat.message("discord", "yes").body().get("handled")).isEqualTo(false);
        assertThat(f.chat.message("discord", "swap Tuesday").body().get("handled")).isEqualTo(false);
    }

    @Test
    void theCardActionsApproveSwapAndTick() {
        flow.generate(MONDAY);
        Result got = f.kitt.route("GET", "/api/meals/plan", Map.of(), DoorFixture.JSON.createObjectNode());
        assertThat(got.body()).containsEntry("status", "proposed");

        assertThat(post("/api/meals/plan/swap", "{\"day\":\"Tuesday\"}").status()).isEqualTo(200);
        assertThat(flow.current().orElseThrow().plan().dinners().get(1).name()).isNotEqualTo("Shakshuka");
        assertThat(post("/api/meals/plan/swap", "{\"day\":\"Friday\"}").status()).isEqualTo(400);
        assertThat(post("/api/meals/plan/swap", "{\"day\":\"soon\"}").status()).isEqualTo(400);
        assertThat(post("/api/meals/shopping/tick", "{\"item\":\"x|\",\"ticked\":true}").status()).isEqualTo(409);

        Result approved = post("/api/meals/plan/approve", "{}");
        assertThat(approved.status()).isEqualTo(200);
        assertThat(approved.body()).containsEntry("status", "approved");
        assertThat(post("/api/meals/plan/approve", "{}").status()).isEqualTo(409);

        @SuppressWarnings("unchecked")
        Map<String, Object> shop = (Map<String, Object>) approved.body().get("shopping");
        @SuppressWarnings("unchecked")
        java.util.List<Map<String, Object>> items = (java.util.List<Map<String, Object>>) shop.get("items");
        String id = String.valueOf(items.get(0).get("id"));
        Result ticked = post("/api/meals/shopping/tick", "{\"item\":\"" + id + "\",\"ticked\":true}");
        assertThat(ticked.status()).isEqualTo(200);
        assertThat(meals.stock.list()).hasSize(1);
        assertThat(post("/api/meals/shopping/tick", "{\"item\":\"" + id + "\",\"ticked\":false}").status()).isEqualTo(200);
        assertThat(meals.stock.list()).isEmpty();
        assertThat(post("/api/meals/shopping/tick", "{\"item\":\"" + id + "\"}").status()).isEqualTo(400);
        assertThat(post("/api/meals/shopping/tick", "{\"item\":\"nope|\",\"ticked\":true}").status()).isEqualTo(400);
    }
}
