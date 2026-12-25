package com.inventoryerp.decision.application;

import com.inventoryerp.kernel.ai.AiHttp;
import com.inventoryerp.kernel.auth.EncryptionService;
import org.springframework.context.ApplicationContext;
import tools.jackson.databind.json.JsonMapper;

/** Builds the advisor from the context's beans with a fake HTTP client: tests never touch the network. */
public final class DcAdvisorTestFactory {

    private DcAdvisorTestFactory() {}

    public static DcAdvisorService withHttp(ApplicationContext c, AiHttp http) {
        return new DcAdvisorService(c.getBean(DcDb.class), c.getBean(DcAudit.class), c.getBean(
                EncryptionService.class), c.getBean(JsonMapper.class), c.getBean(OverviewService.class), c.getBean(
                        DcInsightService.class), c.getBean(DcActionService.class), c.getBean(DcForecastService.class),
                c.getBean(DcIntelligenceService.class), c.getBean(DcDecisionService.class), c.getBean(
                        DcSettingsService.class), http);
    }
}
