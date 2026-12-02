package dev.homelab.inbox.home;

import dev.homelab.inbox.home.HomeService.Result;
import java.util.function.Consumer;

/**
 * Where another stream (the overview's, H-031) listens to the home state: the same events {@code GET /api/home/events}
 * sends, without a second connection of the page. The Home Assistant websocket is open while at least one feed or
 * events listener is open.
 */
public interface HomeFeed {

    /**
     * Sends the state of {@code client} to {@code sink} at once and again whenever it is pushed to listeners (a change
     * Home Assistant reports, an action, a switch). The result has the status and body {@code GET /api/home/state}
     * gives that client; when it is not 200 (the client may not use home) it is sent once and nothing is listened to.
     *
     * @return what to run when the stream closes
     */
    Runnable listen(String client, Consumer<Result> sink);
}
