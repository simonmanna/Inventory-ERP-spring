package com.inventoryerp.hr.application;

import com.inventoryerp.kernel.modules.ModuleRegistry;
import jakarta.annotation.PostConstruct;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Module manifest of {@code hr}, registered when ENABLE_HR is on, so that an add-on such as performance can name it. */
@Component
@ConditionalOnProperty(name = "app.modules.hr", havingValue = "true")
public class HrModule {

    public static final String NAME = "hr";

    private final ModuleRegistry modules;

    public HrModule(ModuleRegistry modules) {
        this.modules = modules;
    }

    @PostConstruct
    void register() {
        modules.register(new ModuleRegistry.ErpModule(NAME, "1.0.0", List.of()));
    }
}
