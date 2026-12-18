package com.inventoryerp.pos.web;

import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.security.RequirePermissions;
import com.inventoryerp.pos.application.PosStockLevelsService;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** POS terminals readiness W3: stock the till can still sell, for the stock badge on its tiles. */
@RestController
@RequestMapping("/pos")
public class PosStockLevelsController {

    private final PosStockLevelsService levels;

    public PosStockLevelsController(PosStockLevelsService levels) {
        this.levels = levels;
    }

    @GetMapping("/stock-levels")
    @RequirePermissions(Permissions.POS__READ)
    public Map<String, Object> stockLevels(@RequestParam(required = false) String cashSessionId) {
        return levels.levels(cashSessionId);
    }
}
