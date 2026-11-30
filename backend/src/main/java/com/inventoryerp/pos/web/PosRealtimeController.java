package com.inventoryerp.pos.web;

import com.inventoryerp.kernel.security.AuthUser;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.kernel.security.StreamTicketService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.pos.application.PosRealtime;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * ADR-S097 live updates: {@code POST /pos/stream-ticket} issues a one-time ticket that opens any POS event stream (to
 * a user who can open a till or a KDS — each stream route still checks its own permission), and
 * {@code GET /pos/events/stream} relays change signals ({@code kind, id, branchId, …}) for this organisation, optionally
 * only one branch's. Signals carry no state, so a kitchen-only user ({@code pos:kds}) may receive them too.
 */
@RestController
@RequestMapping("/pos")
public class PosRealtimeController {

    private final StreamTicketService tickets;
    private final PosRealtime realtime;

    public PosRealtimeController(StreamTicketService tickets, PosRealtime realtime) {
        this.tickets = tickets;
        this.realtime = realtime;
    }

    @PostMapping("/stream-ticket")
    @RequirePermissions(value = {Permissions.POS__READ, Permissions.POS__KDS}, anyOf = true)
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> streamTicket(HttpServletRequest request) {
        return tickets.issue((AuthUser) request.getAttribute(AuthUser.ATTRIBUTE), TenantContext.posUserId());
    }

    @GetMapping("/events/stream")
    @RequirePermissions(value = {Permissions.POS__READ, Permissions.POS__KDS}, anyOf = true)
    public SseEmitter events(@RequestParam(required = false) String branchId) {
        return realtime.connect(branchId);
    }
}
