package dev.homelab.inbox.voice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import dev.homelab.inbox.voice.IntentRouter.Decision;
import dev.homelab.inbox.voice.IntentRouter.Route;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

/** H-038: the recorded English and Dutch phrases and the route each must take (voice/routes.json). */
class IntentRouterTest {

    private final IntentRouter router = new IntentRouter();

    @Test
    void everyRecordedPhraseTakesItsRoute() throws Exception {
        try (InputStream in = IntentRouterTest.class.getResourceAsStream("/voice/routes.json")) {
            JsonNode phrases = new ObjectMapper().readTree(in).get("phrases");
            assertTrue(phrases.size() >= 20);
            for (JsonNode p : phrases) {
                String say = p.get("say").asText();
                String model = p.get("model").isNull() ? null : p.get("model").asText();
                Decision d = router.decide(say, model);
                assertEquals(Route.valueOf(p.get("route").asText()), d.route(), say);
                assertEquals(p.get("project").isNull() ? null : p.get("project").asText(), d.project(), say);
            }
        }
    }

    @Test
    void triggerWordsAlwaysWinOverTheModel() {
        for (String say : new String[] {"brainstorm", "think freely", "brainstormen", "denk vrij", "Think  Freely please"}) {
            assertTrue(IntentRouter.hasTrigger(say), say);
            for (String model : new String[] {null, "LOOKUP", "an answer", ""}) {
                assertEquals(Route.IDEA, router.decide(say, model).route(), say + " / " + model);
            }
        }
        assertFalse(IntentRouter.hasTrigger("is everything green?"));
    }

    @Test
    void aWrongOrGarbledMarkerIsTheQuickAnswerAndNamesNoProject() {
        assertEquals(Route.QUICK, router.decide("hello", "IDEAS are nice").route());
        assertEquals(Route.QUICK, router.decide("hello", null).route());
        assertNull(router.decide("is the forge service up?", "LOOKUP").project());
    }
}
