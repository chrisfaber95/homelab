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
                assertEquals(p.get("hinted").isNull() ? null : p.get("hinted").asText(), d.hinted(), say);
            }
        }
    }

    @Test
    void theModelDecides_triggerWordsOnlyHintAndAreTheFallback() {
        for (String say : new String[] {"brainstorm", "think freely", "brainstormen", "denk vrij", "Think  Freely please"}) {
            assertTrue(IntentRouter.hasTrigger(say), say);
            assertEquals(Route.IDEA, router.decide(say, null).route(), "the call failed: fallback / " + say);
            assertEquals(Route.LOOKUP, router.decide(say, "LOOKUP").route(), say);
            assertEquals(Route.QUICK, router.decide(say, "an answer").route(), say);
            assertEquals(1, router.routeHints(say).size(), say);
        }
        assertFalse(IntentRouter.hasTrigger("is everything green?"));
        assertTrue(router.routeHints("is everything green?").isEmpty());
    }

    @Test
    void projectHintsNameWhatTheWordsSuggest() {
        assertTrue(router.projectHints("ideas like forge but not kitt").stream().anyMatch(h -> h.contains("project forge")));
        assertTrue(router.projectHints("ideas like forge but not kitt").stream().anyMatch(h -> h.contains("project kitt")));
        assertTrue(router.projectHints("self-improve please").stream().anyMatch(h -> h.contains("kitt itself")));
        assertTrue(router.projectHints("something new").stream().anyMatch(h -> h.contains("maybe no project")));
        assertTrue(router.projectHints("what could we build?").isEmpty());
        assertTrue(router.answerHints("yes", "forge").stream().anyMatch(h -> h.contains("(forge)")));
    }

    @Test
    void aWrongOrGarbledMarkerIsTheQuickAnswerAndNamesNoProject() {
        assertEquals(Route.QUICK, router.decide("hello", "IDEAS are nice").route());
        assertEquals(Route.QUICK, router.decide("hello", null).route());
        assertEquals("forge", router.decide("is the forge service up?", "LOOKUP").hinted());
    }

    @Test
    void selfImproveAndZelfVerbeterenNameKitt() {
        assertEquals("kitt", router.project("I want you to self-improve"));
        assertEquals("kitt", router.project("How about self improvement for you"));
        assertEquals("kitt", router.project("hoe kun je zelfverbeteren?"));
    }

    @Test
    void theGuessIsReadOnlyInItsFormat() {
        assertEquals(new IntentRouter.Guess(true, true, "kitt"), router.guess("PROJECT kitt"));
        assertEquals(new IntentRouter.Guess(true, true, "f1-dashboard"), router.guess("project F1-Dashboard\n"));
        assertEquals(new IntentRouter.Guess(true, true, null), router.guess("PROJECT NONE"));
        assertEquals(new IntentRouter.Guess(true, false, "forge"), router.guess("UNSURE forge"));
        assertEquals(new IntentRouter.Guess(true, false, null), router.guess("UNSURE none"));
        assertFalse(router.guess("PROJECT spaceship").understood(), "a project that does not exist");
        assertFalse(router.guess("I think kitt").understood());
        assertFalse(router.guess(null).understood());
    }

    @Test
    void theFallbackForAnAnswerReadsTheWords() {
        assertEquals("forge", router.answerTo("for forge please", "kitt").project());
        assertNull(router.answerTo("something new", "kitt").project());
        assertNull(router.answerTo("iets nieuws", "kitt").project());
        assertEquals("kitt", router.answerTo("yes", "kitt").project());
        assertEquals("kitt", router.answerTo("Ja, klopt", "kitt").project());
        assertNull(router.answerTo("the racing one", "kitt"), "the words do not tell: the model reads it");
    }
}
