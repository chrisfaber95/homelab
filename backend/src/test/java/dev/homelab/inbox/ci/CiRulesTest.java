package dev.homelab.inbox.ci;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The shared cases for "CI is green" (HL-8), as Java judges them; {@code tests/test_ci_rules.py} runs the same ones. */
class CiRulesTest {

    @TestFactory
    Stream<DynamicTest> sharedCases() {
        JsonNode cases = JsonMapper.builder().build().readTree(Path.of("..", "tests", "ci_cases.json").toFile()).get("cases");
        assertThat(cases).isNotEmpty();
        return cases.valueStream().map(c -> DynamicTest.dynamicTest(c.get("name").asString(), () -> check(c)));
    }

    private static void check(JsonNode c) {
        List<CiRules.Run> runs = new ArrayList<>();
        for (JsonNode r : c.get("runs")) {
            runs.add(new CiRules.Run(runs.size() + 1, "ci", r.get(0).asString(), r.get(1).asString(null), ""));
        }
        CiRules.Verdict got = CiRules.judge(runs, c.get("workflows").asBoolean(), Duration.ofMinutes(c.get("minutes").asLong()));
        assertThat(got.state().name().toLowerCase()).isEqualTo(c.get("expect").asString());
        assertThat(got.run()).isEqualTo(c.has("run") ? runs.get(c.get("run").asInt()) : null);
    }
}
