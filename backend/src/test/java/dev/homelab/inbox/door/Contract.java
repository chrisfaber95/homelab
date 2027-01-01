package dev.homelab.inbox.door;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.JsonNode;

/** {@code backend/openapi.yaml} for the tests: its operations, and whether an answer is what it says. */
final class Contract {

    /** One operation: {@code GET /api/logs/{key}}, who may call it ({@code x-access}) and its responses by status. */
    record Operation(String method, String path, String access, Map<String, Object> responses) {
        String name() {
            return method + " " + path;
        }

        boolean answers(String method, String path) {
            String regex = this.path.replaceAll("\\{[a-z]+}", "\\\\E[^/]+\\\\Q");
            return this.method.equals(method) && Pattern.matches("\\Q" + regex + "\\E", path);
        }
    }

    private static final Contract FILE = new Contract(Path.of("openapi.yaml"));

    private final Map<String, Object> spec;
    final List<Operation> operations = new ArrayList<>();

    private Contract(Path file) {
        try (Reader in = Files.newBufferedReader(file)) {
            spec = new Yaml().load(in);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        map(spec.get("paths")).forEach((path, item) -> map(item).forEach((method, op) -> {
            if (List.of("get", "post").contains(method)) {
                operations.add(new Operation(method.toUpperCase(), path, String.valueOf(map(op).get("x-access")),
                        map(map(op).get("responses"))));
            }
        }));
    }

    static Contract file() {
        return FILE;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o) {
        return o == null ? Map.of() : (Map<String, Object>) o;
    }

    private Map<String, Object> resolve(Object node) {
        Map<String, Object> m = map(node);
        if (!(m.get("$ref") instanceof String ref)) {
            return m;
        }
        Map<String, Object> at = spec;
        for (String part : ref.substring(2).split("/")) {
            at = map(at.get(part));
        }
        return resolve(at);
    }

    /** What is wrong with a door's JSON answer to a call; empty when it is as written. */
    List<String> violations(String door, String method, String path, int status, JsonNode body) {
        Operation op = operations.stream().filter(o -> o.access().contains(door) && o.answers(method, path))
                .findFirst().orElse(null);
        if (op == null) {
            return List.of("no operation for " + method + " " + path);
        }
        Map<String, Object> response = resolve(op.responses().get(String.valueOf(status)));
        if (response.isEmpty()) {
            return List.of(op.name() + " has no " + status + ": " + body);
        }
        Map<String, Object> json = map(map(response.get("content")).get("application/json; charset=utf-8"));
        List<String> wrong = new ArrayList<>();
        check(json.get("schema"), body, op.name() + " " + status, wrong);
        return wrong;
    }

    /** Gives {@code value} back after checking that it is what the schema {@code name} says; for what is not an answer of a route. */
    static <T> T sent(String name, T value) {
        List<String> wrong = new ArrayList<>();
        if (value != null) {
            FILE.check(Map.of("$ref", "#/components/schemas/" + name),
                    DoorFixture.JSON.readTree(DoorFixture.JSON.writeValueAsBytes(value)), name, wrong);
        }
        assertThat(wrong).isEmpty();
        return value;
    }

    private void check(Object node, JsonNode value, String where, List<String> wrong) {
        Map<String, Object> schema = resolve(node);
        if (value.isNull()) {
            if (!Boolean.TRUE.equals(schema.get("nullable"))) {
                wrong.add(where + " is null");
            }
            return;
        }
        if (schema.get("allOf") instanceof List<?> all) {
            all.forEach(s -> check(s, value, where, wrong));
            return;
        }
        if (schema.get("oneOf") instanceof List<?> any) {
            boolean fits = any.stream().anyMatch(s -> {
                List<String> tried = new ArrayList<>();
                check(s, value, where, tried);
                return tried.isEmpty();
            });
            if (!fits) {
                wrong.add(where + " fits none of its schemas: " + value);
            }
            return;
        }
        if (!typed(String.valueOf(schema.get("type")), value)) {
            wrong.add(where + " is not " + schema.get("type") + ": " + value);
            return;
        }
        if (schema.get("enum") instanceof List<?> allowed && !allowed.contains(value.asString())) {
            wrong.add(where + " is not one of " + allowed + ": " + value);
        }
        if (value.isObject()) {
            fields(schema, value, where, wrong);
        }
        for (int i = 0; value.isArray() && i < value.size(); i++) {
            check(schema.get("items"), value.get(i), where + "[" + i + "]", wrong);
        }
    }

    private void fields(Map<String, Object> schema, JsonNode value, String where, List<String> wrong) {
        if (schema.get("required") instanceof List<?> required) {
            required.stream().filter(k -> !value.has(k.toString())).forEach(k -> wrong.add(where + " misses " + k));
        }
        Map<String, Object> known = new LinkedHashMap<>(map(schema.get("properties")));
        Object others = schema.get("additionalProperties");
        value.properties().forEach(e -> {
            String at = where + "." + e.getKey();
            if (known.containsKey(e.getKey())) {
                check(known.get(e.getKey()), e.getValue(), at, wrong);
            } else if (others instanceof Map) {
                check(others, e.getValue(), at, wrong);
            } else if (!Boolean.TRUE.equals(others)) {
                wrong.add(at + " is not in the file");
            }
        });
    }

    private static boolean typed(String type, JsonNode v) {
        return switch (type) {
            case "object" -> v.isObject();
            case "array" -> v.isArray();
            case "string" -> v.isString();
            case "boolean" -> v.isBoolean();
            case "integer" -> v.isIntegralNumber();
            case "number" -> v.isNumber();
            default -> false;
        };
    }
}
