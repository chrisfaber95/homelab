package dev.homelab.inbox.limit;

import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Has the LLM router make one tiny Claude call ({@code POST /v1/limit/check}, at most once per 5 minutes there). The
 * router reports what came of it to {@link LocalLimitFilter} before it answers, so the answer itself is not read.
 */
public class RouterProbe implements Runnable {

    private static final Logger LOG = LoggerFactory.getLogger(RouterProbe.class);

    private final URI check;
    private final HttpClient http;

    public RouterProbe(String routerUrl) {
        this.check = URI.create(routerUrl.replaceAll("/+$", "") + "/v1/limit/check");
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).proxy(ProxySelector.of(null)).build();
    }

    @Override
    public void run() {
        HttpRequest request = HttpRequest.newBuilder(check).timeout(Duration.ofSeconds(70))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        try {
            HttpResponse<Void> r = http.send(request, HttpResponse.BodyHandlers.discarding());
            if (r.statusCode() != 200) {
                LOG.warn("claude usage limit: the router's check answered HTTP {}", r.statusCode());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            LOG.warn("claude usage limit: the router could not be asked: {}", e.toString());
        }
    }
}
