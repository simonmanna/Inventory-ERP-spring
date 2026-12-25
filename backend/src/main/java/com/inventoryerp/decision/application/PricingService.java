package com.inventoryerp.decision.application;

import com.inventoryerp.decision.application.PricingModel.PricePoint;
import com.inventoryerp.shared.web.ApiException;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Product lists and elasticity estimates for the pricing simulator (DC-PRC-5, DC-PRC-6). Read-only. */
@Service
public class PricingService {

    /** The estimate with the months it was fitted on. */
    public record ElasticityView(String productId, String from, String to, ElasticityEstimator.Estimate estimate,
            List<PricePoint> history) {}

    private final BaselineService baselines;
    private final PricingFacts facts;
    private final DcDb db;

    PricingService(BaselineService baselines, PricingFacts facts, DcDb db) {
        this.baselines = baselines;
        this.facts = facts;
        this.db = db;
    }

    @Transactional(readOnly = true)
    public List<PricingModel.ProductFacts> products(String baselineId, String search, String categoryId, int months,
            int limit) {
        check(months);
        BusinessState s = baselines.get(baselineId).state();
        return facts.catalogue(s, months, search, categoryId, Math.max(1, Math.min(limit, 200)));
    }

    @Transactional(readOnly = true)
    public ElasticityView elasticity(String baselineId, String productId, int months) {
        check(months);
        BusinessState s = baselines.get(baselineId).state();
        if (db.count("SELECT count(*) FROM \"Product\" WHERE id = ? AND \"organizationId\" = ?", productId,
                DcDb.org()) == 0) {
            throw ApiException.notFound("Product not found");
        }
        List<PricePoint> history = facts.history(s, months, productId);
        java.time.LocalDate[] w = PricingFacts.window(s, months);
        return new ElasticityView(productId, w[0].toString(), w[1].toString(), ElasticityEstimator.estimate(history),
                history);
    }

    private static void check(int months) {
        if (months < 1 || months > 36) {
            throw ApiException.badRequest("lookbackMonths must be between 1 and 36");
        }
    }
}
