package com.inventoryerp.kernel.onlinecopy;

import com.inventoryerp.kernel.security.Public;
import com.inventoryerp.kernel.web.JsonConfig;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Whether this server is a read-only online copy and how old its figures are (ADR-S118). No company data. */
@RestController
@Public
@RequestMapping("/server")
public class ServerModeController {

    public record ServerModeResponse(boolean readOnly, String dataAsOf) {}

    private final ServerClock clock;

    public ServerModeController(ServerClock clock) {
        this.clock = clock;
    }

    @GetMapping("/mode")
    public ServerModeResponse mode() {
        return new ServerModeResponse(clock.readOnly(), clock.dataAsOf().map(JsonConfig::toJsIso).orElse(null));
    }
}
