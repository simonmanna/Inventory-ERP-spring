package com.inventoryerp.decision.application;

import com.inventoryerp.decision.application.CostClasses.CostClass;
import com.inventoryerp.reporting.application.LedgerAggregator.AccountInfo;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Lists and changes the cost class of income-statement cost accounts (DC-COST-1..4). */
@Service
public class CostClassService {

    /** One cost or deduction account with its effective class and the default it would fall back to. */
    public record Row(String accountId, String code, String name, String section, String behaviour,
            String directness, BigDecimal stepCapacity, boolean overridden, String defaultBehaviour,
            String defaultDirectness) {}

    /** A change; behaviour null removes the override (back to the default). */
    public record Change(String behaviour, String directness, BigDecimal stepCapacity, String note) {}

    private final DcDb db;
    private final LedgerFacts facts;
    private final CostClasses classes;
    private final DcAudit audit;

    CostClassService(DcDb db, LedgerFacts facts, CostClasses classes, DcAudit audit) {
        this.db = db;
        this.facts = facts;
        this.classes = classes;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<Row> list() {
        Map<String, CostClass> overrides = classes.overrides();
        List<Row> out = new ArrayList<>();
        for (AccountInfo a : facts.accounts(DcDb.org()).values()) {
            if (!CostClasses.COST_SECTIONS.contains(a.section())) {
                continue;
            }
            CostClass eff = CostClasses.effective(a.id(), a.section(), overrides);
            CostClass def = CostClasses.defaultFor(a.section());
            out.add(new Row(a.id(), a.code(), a.name(), a.section(), eff.behaviour(), eff.directness(),
                    eff.stepCapacity(), eff.overridden(), def.behaviour(), def.directness()));
        }
        return out;
    }

    @Transactional
    public Row set(String accountId, Change c) {
        AccountInfo a = facts.accounts(DcDb.org()).get(accountId);
        if (a == null) {
            throw ApiException.notFound("Account not found");
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("accountId", accountId);
        if (c.behaviour() == null) {
            db.update("DELETE FROM \"DcCostClass\" WHERE \"organizationId\" = ? AND \"accountId\" = ?", DcDb.org(),
                    accountId);
            audit.record("cost_class", accountId, "reset", detail);
        } else {
            CostClasses.validate(a.section(), c.behaviour(), c.directness(), c.stepCapacity());
            db.update("INSERT INTO \"DcCostClass\" (id, \"organizationId\", \"accountId\", behaviour, \"stepCapacity\","
                    + " directness, note, \"updatedBy\") VALUES (gen_random_uuid()::text, ?, ?, ?, ?, ?, ?, ?) ON"
                    + " CONFLICT (\"organizationId\", \"accountId\") DO UPDATE SET behaviour = EXCLUDED.behaviour,"
                    + " \"stepCapacity\" = EXCLUDED.\"stepCapacity\", directness = EXCLUDED.directness, note ="
                    + " EXCLUDED.note, \"updatedBy\" = EXCLUDED.\"updatedBy\", \"updatedAt\" = CURRENT_TIMESTAMP",
                    DcDb.org(), accountId, c.behaviour(), c.stepCapacity(), c.directness(), c.note(), DcDb.user());
            detail.put("behaviour", c.behaviour());
            detail.put("directness", c.directness());
            detail.put("stepCapacity", c.stepCapacity());
            audit.record("cost_class", accountId, "set", detail);
        }
        return list().stream().filter(r -> r.accountId().equals(accountId)).findFirst().orElseThrow();
    }
}
