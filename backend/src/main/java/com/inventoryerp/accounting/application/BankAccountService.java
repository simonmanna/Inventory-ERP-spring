package com.inventoryerp.accounting.application;

import com.inventoryerp.accounting.domain.Account;
import com.inventoryerp.accounting.domain.BankAccount;
import com.inventoryerp.kernel.crud.BaseCrudService;
import com.inventoryerp.kernel.crud.EntityPatch;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.EntityJson;
import jakarta.persistence.EntityManager;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Bank accounts (port of {@code bank-account.service.ts}): generic CRUD with the GL {@code account} included. */
@Service
public class BankAccountService extends BaseCrudService<BankAccount> {

    private final JdbcClient jdbc;

    public BankAccountService(EntityManager em, JdbcClient jdbc) {
        super(em, BankAccount.class);
        this.jdbc = jdbc;
    }

    @Override
    protected String entityName() {
        return "BankAccount";
    }

    @Override
    protected List<String> searchFields() {
        return List.of("name", "bankName", "accountNumber");
    }

    /** Bank readiness (2026-12-22): the ledger account must be a cash, bank or wallet account of the same company. */
    @Override
    @Transactional
    public Map<String, Object> create(Record dto) {
        String accountId = String.valueOf(EntityPatch.data(dto).get("accountId"));
        boolean own = jdbc.sql("SELECT EXISTS (SELECT 1 FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id ="
                        + " a.\"categoryId\" WHERE a.id = ? AND a.\"organizationId\" = ? AND a.\"deletedAt\" IS NULL AND"
                        + " c.\"isCashEquivalent\")").params(accountId, TenantContext.organizationId())
                .query(Boolean.class).single();
        if (!own) {
            throw ApiException.badRequest("Choose a cash, bank or mobile money account of the company");
        }
        return super.create(dto);
    }

    @Override
    protected List<Map<String, Object>> render(List<BankAccount> rows) {
        return rows.stream().map(b -> {
            Map<String, Object> m = EntityJson.of(b);
            m.put("account", one(em, Account.class, b.getAccountId()));
            return m;
        }).toList();
    }

}
