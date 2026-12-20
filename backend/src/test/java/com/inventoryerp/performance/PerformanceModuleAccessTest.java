package com.inventoryerp.performance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.inventoryerp.kernel.featureflags.FeatureFlagsService;
import com.inventoryerp.kernel.licensing.LicenseFeatures;
import com.inventoryerp.kernel.modules.ModuleAccess;
import com.inventoryerp.kernel.modules.ModuleRegistry;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import com.inventoryerp.performance.application.PerformanceModule;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** The switch of Performance & Goals: an add-on of HR, on wherever HR is on unless the company switched it off. */
class PerformanceModuleAccessTest {

    private static boolean allowed(boolean hrRow, boolean hrFlag, boolean switchedOff) {
        FeatureFlagsService flags = mock(FeatureFlagsService.class);
        when(flags.hasAnyModuleRow()).thenReturn(true);
        when(flags.isModuleEnabled("hr")).thenReturn(hrRow);
        when(flags.isModuleEnabled(PerformanceModule.NAME)).thenReturn(false);
        when(flags.isModuleSwitchedOff(PerformanceModule.NAME)).thenReturn(switchedOff);
        ModuleRegistry registry = ModuleRegistry.empty();
        registry.register(new ModuleRegistry.ErpModule("hr", "1.0.0", List.of()));
        registry.register(ModuleRegistry.ErpModule.addOn(PerformanceModule.NAME, "1.0.0", List.of("hr")));
        ModuleAccess access = new ModuleAccess(flags, new MockEnvironment().withProperty("app.modules.hr",
                String.valueOf(hrFlag)), registry);
        return TenantContext.run(TenantStore.user("org-1", "user-1"), () -> access.allowed(PerformanceModule.NAME));
    }

    @Test
    @DisplayName("on with HR, off without it, off when the company switched it off")
    void followsHr() {
        assertThat(allowed(true, false, false)).isTrue();
        assertThat(allowed(false, true, false)).isTrue();
        assertThat(allowed(false, false, false)).isFalse();
        assertThat(allowed(true, true, true)).isFalse();
    }

    @Test
    @DisplayName("licence: sold as part of HR, so no installed licence loses or gains anything")
    void licence() {
        assertThat(LicenseFeatures.featureForModule(PerformanceModule.NAME)).isEqualTo(LicenseFeatures.HR);
    }
}
