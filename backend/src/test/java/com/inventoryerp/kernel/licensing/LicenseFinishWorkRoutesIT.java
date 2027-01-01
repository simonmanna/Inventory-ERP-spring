package com.inventoryerp.kernel.licensing;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.ApiTestSupport;
import com.inventoryerp.kernel.web.ApiPathConfig;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.RequestMethod;

/** The addresses a shop may still use after its licence ended exist in the application, and change something. */
class LicenseFinishWorkRoutesIT extends ApiTestSupport {

    @Test
    @DisplayName("every address of the list that lets a shop finish its open work is a real route")
    void everyFinishAddressIsARealRoute() {
        Set<String> real = mappings.getHandlerMethods().keySet().stream()
                .filter(info -> info.getMethodsCondition().getMethods().stream().anyMatch(m -> m != RequestMethod.GET))
                .flatMap(info -> info.getPatternValues().stream())
                .map(p -> p.startsWith(ApiPathConfig.PREFIX) ? p.substring(ApiPathConfig.PREFIX.length()) : p)
                .map(p -> p.replaceAll("\\{[^}]+}", "*"))
                .collect(Collectors.toSet());
        assertThat(real).isNotEmpty();
        assertThat(LicenseEnforcementInterceptor.FINISH_OPEN_WORK).allSatisfy(p -> assertThat(real).contains(p));
    }
}
