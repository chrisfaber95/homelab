package dev.homelab.inbox.voice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.homelab.inbox.voice.IdeaRun.Inputs;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** H-038: the idea run's prompt, permissions, model and budget. No model is called. */
class IdeaRunTest {

    private static final List<String> PROJECTS = IntentRouter.PROJECTS;
    private static final Map<String, String> DESC = Map.of(
            "forge", "Forge starts and stops the build machine from the homelab page.",
            "kitt", "Kitt is the voice and chat cockpit of the box.");
    private static final List<String> PLANNED = List.of("H-033 Voice mode in kitt", "H-035 Kitt speaks first");

    private static String prompt(String q, String project) {
        return IdeaRun.prompt(new Inputs(q, project, PROJECTS, DESC, PLANNED));
    }

    @Test
    void hasTheQuestionAndNoBoxNotes() {
        String p = prompt("think of something completely new", null);
        assertTrue(p.contains("think of something completely new"));
        // the things the quick answer's notes hold are not inputs; nothing recognisable of them is in the prompt
        for (String s : List.of("health", "Health", "task #", "draft brief", "search hit", "earlier conversation",
                "last time", "summary")) {
            assertFalse(p.contains(s), s);
        }
    }

    @Test
    void namesProjectsAndForbidsThemUnlessNamed() {
        String p = prompt("think of something completely new", null);
        for (String n : PROJECTS) {
            assertTrue(p.contains(n), n);
        }
        assertTrue(p.contains("no idea may be about these projects"));
        assertFalse(p.contains("Stay on"));
        assertFalse(p.contains("Starts and stops") || p.contains("Forge starts"));
    }

    @Test
    void namedProjectGetsItsDescriptionAndStayOnIt() {
        String p = prompt("new ideas for forge", "forge");
        assertTrue(p.contains("Forge starts and stops the build machine"));
        assertTrue(p.contains("Stay on forge"));
        assertFalse(p.contains("no idea may be about these projects"));
        assertFalse(p.contains("voice and chat cockpit"));
    }

    @Test
    void improvingYourselfNamesKitt() {
        String project = new IntentRouter().project("How could you improve yourself?");
        String p = prompt("How could you improve yourself?", project);
        assertTrue(p.contains("voice and chat cockpit"));
        assertTrue(p.contains("Stay on kitt"));
    }

    @Test
    void listsWhatExistsAsDontPropose() {
        String p = prompt("brainstorm", null);
        assertTrue(p.contains("don't propose these"));
        assertTrue(p.contains("- H-033 Voice mode in kitt"));
        assertTrue(p.contains("- H-035 Kitt speaks first"));
    }

    @Test
    void saysResearchOnTheWebAndManyDirectionsFirst() {
        String p = prompt("brainstorm", null);
        assertTrue(p.contains("research on the web"));
        assertTrue(p.contains("list many directions, then work out a few"));
    }

    @Test
    void forbidsPrivateDetailsInSearches() {
        String p = prompt("brainstorm", null);
        assertTrue(p.contains("Private details never go in a web search"));
        for (String w : List.of("names of people", "email addresses", "secrets", "private projects")) {
            assertTrue(p.contains(w), w);
        }
    }

    @Test
    void permissionsAreTheWebOnly() {
        IdeaRun.Permissions perm = IdeaRun.permissions();
        assertEquals(List.of("WebSearch", "WebFetch"), perm.allowedTools());
        for (String t : List.of("Bash", "Write", "Edit", "mcp__*")) {
            assertTrue(perm.deniedTools().contains(t), t);
        }
        assertFalse(perm.loadMcpServers());
        assertFalse(perm.loadUserInstructions());
        assertFalse(perm.mergeException());
        // "Kitt's lookup may act" is no input: the permissions are the same object content either way
        assertEquals(perm, IdeaRun.permissions());
    }

    @Test
    void usesOpus() {
        assertTrue(IdeaRun.model().contains("opus"));
        assertEquals("claude-opus-5-5", IdeaRun.MODEL);
    }

    @Test
    void budget() {
        assertEquals(Duration.ofMinutes(5), IdeaRun.budget("think of something completely new"));
        assertEquals(Duration.ofMinutes(5), IdeaRun.budget(null));
        assertEquals(Duration.ofMinutes(10), IdeaRun.budget("research for 10 minutes what others have"));
        assertEquals(Duration.ofMinutes(3), IdeaRun.budget("denk 3 min vrij na"));
        assertEquals(Duration.ofMinutes(15), IdeaRun.budget("brainstorm for 60 minutes"));
        assertEquals(Duration.ofMinutes(15), IdeaRun.budget("do a deep brainstorm"));
        assertEquals(Duration.ofMinutes(15), IdeaRun.budget("denk diep na"));
        assertEquals(Duration.ofMinutes(5), IdeaRun.budget("brainstorm for 0 minutes"));
    }
}
