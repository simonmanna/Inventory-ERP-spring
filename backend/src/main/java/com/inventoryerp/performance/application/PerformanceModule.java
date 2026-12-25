package com.inventoryerp.performance.application;

import com.inventoryerp.kernel.modules.ModuleRegistry;
import jakarta.annotation.PostConstruct;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Module manifest of {@code performance} (ADR-S104), registered when ENABLE_PERFORMANCE is on (default: ENABLE_HR). An
 * add-on of {@code hr}: on wherever HR is on unless a company switches it off on the Modules screen (SEC-8). Its routes
 * are gated by {@code @RequiresModule("performance")}.
 */
@Component
@ConditionalOnProperty(name = {"app.modules.performance", "app.modules.hr"}, havingValue = "true")
public class PerformanceModule {

    public static final String NAME = "performance";

    private final ModuleRegistry modules;

    public PerformanceModule(ModuleRegistry modules) {
        this.modules = modules;
    }

    @PostConstruct
    void register() {
        modules.register(ModuleRegistry.ErpModule.addOn(NAME, "1.0.0", List.of("hr")));
    }
}
