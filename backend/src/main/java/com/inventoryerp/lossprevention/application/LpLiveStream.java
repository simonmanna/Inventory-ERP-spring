package com.inventoryerp.lossprevention.application;

import com.inventoryerp.pos.application.PosSseHub;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.json.JsonMapper;

/**
 * AI-2 (ADR-S102): {@code GET /loss-prevention/stream}. Signals only, never case data: on connect and after every case
 * or agent change the client receives {@code {"type":"changed"}} and refetches through the permission- and
 * scope-checked routes, so a branch-restricted user learns nothing from the stream itself. One replica's clients are
 * signalled by that replica's outbox worker; the web keeps a slow poll as the fallback.
 */
@Component
@ConditionalOnProperty(name = "app.modules.lossprevention", havingValue = "true")
public class LpLiveStream {

    private final PosSseHub hub;

    public LpLiveStream(JsonMapper mapper) {
        this.hub = new PosSseHub("loss-prevention", mapper, c -> Map.of("type", "changed", "at",
                Instant.now().toString()));
    }

    public SseEmitter connect() {
        return hub.connect(null);
    }

    public void changed(String organizationId) {
        hub.changed(organizationId);
    }

    public int clients() {
        return hub.size();
    }

    @PreDestroy
    void close() {
        hub.close();
    }
}
