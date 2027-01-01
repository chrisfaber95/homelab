package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import dev.homelab.inbox.voice.VoiceSettings;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code backend/openapi.yaml} against the doors' own route lists, both ways (HL-9): kitt's types are generated from the
 * file, so a route that is missing there is one kitt cannot know about. What the answers look like is checked by
 * {@link CheckedKittDoor} in every test of the door.
 */
class DoorContractTest {

    private static DoorFixture f;

    @BeforeAll
    static void door() throws Exception {
        f = new DoorFixture();
    }

    private static Set<String> inFile(String door) {
        Set<String> out = new TreeSet<>();
        Contract.file().operations.stream().filter(o -> o.access().contains(door)).forEach(o -> out.add(o.name()));
        return out;
    }

    /** What kitt's door answers: its JSON routes, its voice routes and its streams. */
    private static Set<String> kittRoutes() {
        VoiceDoor voice = new VoiceDoor(f.kitt, null, new VoiceSettings(f.store), DoorFixture.JSON);
        Set<String> out = new TreeSet<>();
        Stream.<List<? extends Route<?>>>of(f.kitt.routes(), voice.routes()).flatMap(List::stream)
                .forEach(r -> out.add(r.method() + " " + r.path()));
        KittStreams.PATHS.keySet().forEach(p -> out.add("GET " + p));
        return out;
    }

    /** The mappings under {@code /api/chat/} of every controller; the chat door is made of Spring's own mappings. */
    private static Set<String> chatRoutes() throws ClassNotFoundException {
        var scan = new ClassPathScanningCandidateComponentProvider(false);
        scan.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        Set<String> out = new TreeSet<>();
        for (var bean : scan.findCandidateComponents("dev.homelab.inbox")) {
            for (Method m : Class.forName(bean.getBeanClassName()).getDeclaredMethods()) {
                RequestMapping mapped = AnnotatedElementUtils.findMergedAnnotation(m, RequestMapping.class);
                if (mapped == null) {
                    continue;
                }
                // a mapping without a method answers them all; the door speaks GET and POST
                List<String> methods = mapped.method().length == 0 ? List.of("GET", "POST")
                        : Stream.of(mapped.method()).map(RequestMethod::name).toList();
                Stream.of(mapped.path()).filter(p -> p.startsWith("/api/chat/"))
                        .forEach(p -> methods.forEach(x -> out.add(x + " " + p)));
            }
        }
        return out;
    }

    @Test
    void everyRouteOfKittsDoorIsInTheFileAndNothingElse() {
        assertThat(kittRoutes()).hasSizeGreaterThan(50).isEqualTo(inFile("kitt door"));
    }

    @Test
    void everyRouteOfTheChatDoorIsInTheFileAndNothingElse() throws Exception {
        assertThat(chatRoutes()).hasSizeGreaterThan(4).isEqualTo(inFile("chat door"));
    }

    @Test
    void anAnswerThatIsNotAsWrittenIsFound() {
        var body = DoorFixture.JSON.readTree("{\"jobs\": [{\"name\": 5, \"extra\": true}]}");
        assertThat(Contract.file().violations("kitt door", "GET", "/api/jobs", 200, body))
                .contains("GET /api/jobs 200.jobs[0].name is not string: 5", "GET /api/jobs 200.jobs[0].extra is not in the file",
                        "GET /api/jobs 200.jobs[0] misses schedule");
        assertThat(Contract.file().violations("kitt door", "GET", "/api/nothing", 200, body)).hasSize(1);
        assertThat(Contract.file().violations("kitt door", "GET", "/api/jobs", 418, body)).hasSize(1);
    }
}
