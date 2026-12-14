package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.meal.DishMarks;
import dev.homelab.inbox.meal.DishMarks.Mark;
import dev.homelab.inbox.meal.MealMarksChat;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Dish marks through the doors (H-039): a message in the conversation and kitt's endpoint set and show them. */
class MealMarksDoorTest {

    DoorFixture f;
    DishMarks marks;

    @BeforeEach
    void setUp() throws Exception {
        f = new DoorFixture();
        f.reset("{\"clients\": {\"discord\": {\"permissions\": [\"read\",\"write\",\"ask\"]},"
                + "\"kitt\": {\"permissions\": [\"read\",\"write\",\"ask\"]}}}");
        f.db.open().createStatement().execute("DELETE FROM kv WHERE key = 'meal:marks'");
        marks = DishMarks.inKv(f.db);
        f.chat.attachMeals(new MealMarksChat(marks));
        f.kitt.attachMeals(marks);
    }

    @Test
    void aMessageSetsAMarkAndTheReplyConfirms() {
        Result r = f.chat.message("discord", "make shakshuka a favourite");
        assertThat(r.body().get("handled")).isEqualTo(true);
        assertThat(r.body().get("reply").toString()).startsWith("Noted: shakshuka is a favourite");
        f.kitt.answerQuestion("never plan liver again");
        assertThat(marks.markOf("liver")).contains(Mark.NEVER);
        assertThat(f.search.asked).isEmpty();
    }

    @Test
    void theEndpointSetsClearsAndLists() {
        Result set = f.kitt.route("POST", "/api/meals/marks", Map.of(), json("{\"name\":\"Shakshuka\",\"mark\":\"favourite\"}"));
        assertThat(set.status()).isEqualTo(200);
        f.kitt.route("POST", "/api/meals/marks", Map.of(), json("{\"name\":\"Liver\",\"mark\":\"never\"}"));
        Result list = f.kitt.route("GET", "/api/meals/marks", Map.of(), DoorFixture.JSON.createObjectNode());
        assertThat(list.body().get("count")).isEqualTo(2);
        assertThat(list.body().get("items").toString()).contains("name=Shakshuka, mark=favourite").contains("name=Liver, mark=never");
        f.kitt.route("POST", "/api/meals/marks", Map.of(), json("{\"name\":\"liver\",\"mark\":\"none\"}"));
        assertThat(marks.markOf("Liver")).isEmpty();
    }

    @Test
    void aBadMarkOrNameIsRefused() {
        assertThat(f.kitt.route("POST", "/api/meals/marks", Map.of(), json("{\"name\":\"Liver\",\"mark\":\"yummy\"}")).status()).isEqualTo(400);
        assertThat(f.kitt.route("POST", "/api/meals/marks", Map.of(), json("{\"mark\":\"never\"}")).status()).isEqualTo(400);
    }

    private static tools.jackson.databind.JsonNode json(String s) {
        return DoorFixture.JSON.readTree(s);
    }
}
