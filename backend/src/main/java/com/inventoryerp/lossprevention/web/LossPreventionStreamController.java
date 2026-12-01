package com.inventoryerp.lossprevention.web;

import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.kernel.security.AuthUser;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.kernel.security.StreamTicketService;
import com.inventoryerp.lossprevention.application.LpLiveStream;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * AI-2 (ADR-S102): live signals for AI Operations. {@code POST /loss-prevention/stream-ticket} issues a one-time ticket
 * (ADR-S097); {@code GET /loss-prevention/stream?ticket=} opens the stream. Signals carry no case data.
 */
@RestController
@RequestMapping("/loss-prevention")
@RequiresModule("loss-prevention")
@ConditionalOnProperty(name = "app.modules.lossprevention", havingValue = "true")
public class LossPreventionStreamController {

    private final StreamTicketService tickets;
    private final LpLiveStream stream;

    public LossPreventionStreamController(StreamTicketService tickets, LpLiveStream stream) {
        this.tickets = tickets;
        this.stream = stream;
    }

    @PostMapping("/stream-ticket")
    @ResponseStatus(HttpStatus.CREATED)
    @RequirePermissions(Permissions.LOSS_PREVENTION__VIEW)
    public Map<String, Object> ticket(HttpServletRequest request) {
        return tickets.issue((AuthUser) request.getAttribute(AuthUser.ATTRIBUTE), null);
    }

    @GetMapping("/stream")
    @RequirePermissions(Permissions.LOSS_PREVENTION__VIEW)
    public SseEmitter stream() {
        return stream.connect();
    }
}
