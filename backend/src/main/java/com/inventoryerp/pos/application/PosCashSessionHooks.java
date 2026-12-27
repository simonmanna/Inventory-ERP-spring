package com.inventoryerp.pos.application;

import com.inventoryerp.accounting.application.CashSessionHooks;
import org.springframework.stereotype.Component;

/**
 * POS side of the cash-session hooks: the close screen drains the shift's stock postings first (Nest
 * {@code registerStockPostingDrainer}), and the daily reset asks for the Z-report ({@code PosReportsService.zReport},
 * which throws when no frozen snapshot exists — reported by the caller as "Failed to generate Z-report snapshot").
 */
@Component
public class PosCashSessionHooks implements CashSessionHooks {

    private final PosStockPostingService stockPosting;
    private final PosReportsService reports;
    private final PosSettingsService settings;

    public PosCashSessionHooks(PosStockPostingService stockPosting, PosReportsService reports,
            PosSettingsService settings) {
        this.stockPosting = stockPosting;
        this.reports = reports;
        this.settings = settings;
    }

    @Override
    public boolean blindClose() {
        return Boolean.TRUE.equals(settings.capabilities().get("blindClose"));
    }

    @Override
    public boolean blindSales() {
        return !Boolean.FALSE.equals(settings.capabilities().get("blindSales"));
    }

    @Override
    public boolean counterShop(String organizationId) {
        return settings.counterShop(organizationId);
    }

    @Override
    public boolean tillBanking() {
        return settings.tillBanking();
    }

    @Override
    public void drainStockPostings(String cashSessionId) {
        stockPosting.drainSession(cashSessionId);
    }

    @Override
    public boolean generateZReport(String cashSessionId) {
        reports.zReport(cashSessionId);
        return true;
    }
}
