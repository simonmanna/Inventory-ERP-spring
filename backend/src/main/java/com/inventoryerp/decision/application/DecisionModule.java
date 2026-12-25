package com.inventoryerp.decision.application;

import com.inventoryerp.kernel.modules.ModuleRegistry;
import jakarta.annotation.PostConstruct;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Module manifest of {@code decision} (ADR-S107), registered when ENABLE_DECISION_CENTER is on (default off until the
 * owner switches it on for an installation). Its routes are gated by {@code @RequiresModule("decision")}.
 */
@Component
@ConditionalOnProperty(name = "app.modules.decision", havingValue = "true")
public class DecisionModule {

    public static final String NAME = "decision";

    private final ModuleRegistry modules;

    public DecisionModule(ModuleRegistry modules) {
        this.modules = modules;
    }

    @PostConstruct
    void register() {
        modules.register(new ModuleRegistry.ErpModule(NAME, "1.0.0", List.of()));
    }
}
