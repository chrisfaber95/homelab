package dev.homelab.inbox.core;

import dev.homelab.inbox.core.CommandRunner.Command;
import dev.homelab.inbox.core.CommandRunner.Finished;
import dev.homelab.inbox.read.Settings;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** One ntfy message ({@code helpers.notify}): priority 4, tag robot, a "view" action when there is a link. */
final class NtfyPush implements Notifications.Push {

    private static final Logger log = LoggerFactory.getLogger(NtfyPush.class);

    private final CommandRunner commands;
    private final Settings conf;

    NtfyPush(CommandRunner commands, Settings conf) {
        this.commands = commands;
        this.conf = conf;
    }

    @Override
    public void send(String title, String message, String click) throws IOException {
        if ("1".equals(conf.env("NTFY_FAKE"))) {
            log.info("MELDING: {} | {} | {}", title, message.length() > 300 ? message.substring(0, 300) : message,
                    click == null ? "" : click);
            return;
        }
        // The token goes through a curl config on stdin, not through the arguments (they are visible in ps).
        String cfg = "header = \"Authorization: Bearer " + token() + "\"\nheader = \"Content-Type: application/json\"\n";
        Finished o = commands.run(Command.of("curl", "-sS", "--fail", "-m", "10", "-X", "POST", "--config", "-",
                "--data-binary", Gh.JSON.writeValueAsString(body(title, message, click)),
                "http://127.0.0.1:" + conf.conf("NTFY_PORT", "8102") + "/").withStdin(cfg));
        if (o.code() != 0) {
            throw new IOException(o.combined());
        }
    }

    private Map<String, Object> body(String title, String message, String click) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("topic", conf.conf("NTFY_TOPIC", "homelab"));
        body.put("title", title);
        body.put("message", message);
        body.put("priority", 4);
        body.put("tags", List.of("robot"));
        if (click != null && !click.isEmpty()) {
            body.put("click", click);
            body.put("actions", List.of(Map.of("action", "view", "label", "Open", "url", click)));
        }
        return body;
    }

    private String token() throws IOException {
        String file = conf.env("NTFY_TOKEN_FILE");
        try {
            return Files.readString(Path.of(file == null ? "/etc/homelab/inbox-ntfy-token" : file)).strip();
        } catch (IOException e) {
            throw new IOException("no ntfy token", e);
        }
    }
}
