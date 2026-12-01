package com.inventoryerp.core.application;

import com.inventoryerp.core.domain.Address;
import com.inventoryerp.core.domain.Contact;
import com.inventoryerp.core.domain.Partner;
import com.inventoryerp.core.domain.PartnerCategory;
import com.inventoryerp.core.domain.PartnerStatus;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.crud.AfterCommit;
import com.inventoryerp.kernel.crud.BaseCrudService;
import com.inventoryerp.kernel.crud.EntityPatch;
import com.inventoryerp.kernel.events.EventBus;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.events.DomainEvents;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.EntityJson;
import com.inventoryerp.shared.web.PageQuery;
import com.inventoryerp.shared.web.PageResult;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Port of {@code partner.service.ts}: include {@code category}, live {@code contacts}/{@code addresses}
 * (primary first); create/update replace nested contacts/addresses; audit in the transaction and
 * {@code partner.*} events after commit.
 */
@Service
public class PartnerService extends BaseCrudService<Partner> {

    private final AuditService audit;
    private final EventBus events;

    public PartnerService(EntityManager em, AuditService audit, EventBus events) {
        super(em, Partner.class);
        this.audit = audit;
        this.events = events;
    }

    @Override
    protected String entityName() {
        return "Partner";
    }

    @Override
    protected List<String> searchFields() {
        return List.of("code", "name", "email", "phone", "taxNumber");
    }

    @Override
    protected List<Map<String, Object>> render(List<Partner> rows) {
        List<Object> ids = ids(rows);
        Map<Object, List<Map<String, Object>>> contacts = ids.isEmpty() ? Map.of() : groupBy(em.createQuery(
                        "select c from Contact c where c.partnerId in :ids and c.deletedAt is null", Contact.class)
                .setParameter("ids", ids).getResultList().stream()
                .sorted(Comparator.comparing(c -> !Boolean.TRUE.equals(c.getIsPrimary())))
                .toList(), "partnerId");
        Map<Object, List<Map<String, Object>>> addresses = ids.isEmpty() ? Map.of() : groupBy(em.createQuery(
                        "select a from Address a where a.partnerId in :ids and a.deletedAt is null", Address.class)
                .setParameter("ids", ids).getResultList().stream()
                .sorted(Comparator.comparing(a -> !Boolean.TRUE.equals(a.getIsPrimary())))
                .toList(), "partnerId");
        return rows.stream().map(p -> {
            Map<String, Object> out = EntityJson.of(p);
            out.put("category", one(em, PartnerCategory.class, p.getCategoryId()));
            out.put("contacts", contacts.getOrDefault(p.getId(), List.of()));
            out.put("addresses", addresses.getOrDefault(p.getId(), List.of()));
            return out;
        }).toList();
    }

    /** Columns a list may sort by; anything else is a 400 instead of a 500. */
    static final List<String> SORTABLE = List.of("code", "name", "email", "phone", "status", "createdAt", "updatedAt");

    /**
     * List with the optional {@code type} (customer, supplier, employee) and {@code status} filters, applied in the
     * query so paging and totals count only matching partners.
     */
    @Transactional(readOnly = true)
    public PageResult<Map<String, Object>> list(PageQuery query, String partnerType, String status) {
        List<String> errors = new java.util.ArrayList<>();
        if (partnerType != null && !List.of("customer", "supplier", "employee").contains(partnerType)) {
            errors.add("type must be one of the following values: customer, supplier, employee");
        }
        PartnerStatus st = null;
        if (status != null) {
            st = Arrays.stream(PartnerStatus.values()).filter(v -> v.value().equals(status)).findFirst().orElse(null);
            if (st == null) {
                errors.add("status must be one of the following values: active, inactive, archived");
            }
        }
        if (query.sortBy() != null && !query.sortBy().isEmpty() && !SORTABLE.contains(query.sortBy())) {
            errors.add("sortBy must be one of the following values: " + String.join(", ", SORTABLE));
        }
        if (!errors.isEmpty()) {
            throw com.inventoryerp.kernel.crud.QueryParams.validation(errors);
        }
        String flag = partnerType == null ? null : switch (partnerType) {
            case "customer" -> "isCustomer";
            case "supplier" -> "isSupplier";
            default -> "isEmployee";
        };
        PartnerStatus statusFilter = st;
        return list(query, (cb, root, p) -> {
            if (flag != null) {
                p.add(cb.isTrue(root.get(flag)));
            }
            if (statusFilter != null) {
                p.add(cb.equal(root.get("status"), statusFilter));
            }
        });
    }

    /** Create with nested contacts/addresses (one transaction). */
    @Transactional
    public Map<String, Object> create(Record dto, List<Map<String, Object>> contacts,
            List<Map<String, Object>> addresses) {
        Partner row = EntityPatch.apply(newInstance(), dto, "contacts", "addresses");
        if (row.getCode() == null || row.getCode().isEmpty()) {
            row.setCode("CUST-" + Long.toString(System.currentTimeMillis(), 36).toUpperCase());
        }
        persist(row);
        Map<String, Object> created = EntityJson.of(row);
        if (contacts != null && !contacts.isEmpty()) {
            insertContacts(row.getOrganizationId(), row.getId(), contacts);
        }
        if (addresses != null && !addresses.isEmpty()) {
            insertAddresses(row.getOrganizationId(), row.getId(), addresses);
        }
        audit.recordInTx(AuditInput.of("Partner", row.getId(), "create", null, created));
        String orgId = TenantContext.organizationId();
        String id = row.getId();
        AfterCommit.run(() -> events.publish(DomainEvents.PARTNER_CREATED, Map.of("id", id, "organizationId", orgId)));
        // Nest returns the created row without the include.
        return created;
    }

    /** Update; non-empty contacts/addresses replace the existing set. */
    @Transactional
    public Map<String, Object> update(String id, Record dto, List<Map<String, Object>> contacts,
            List<Map<String, Object>> addresses) {
        Partner row = find(id);
        if (row == null) {
            throw ApiException.notFound("Partner " + id + " not found");
        }
        Map<String, Object> before = EntityJson.of(row);
        String orgId = row.getOrganizationId();
        EntityPatch.apply(row, dto, "contacts", "addresses");
        em.flush();
        if (contacts != null && !contacts.isEmpty()) {
            em.createNativeQuery("DELETE FROM \"Contact\" WHERE \"partnerId\" = ?1 AND \"organizationId\" = ?2")
                    .setParameter(1, id).setParameter(2, orgId).executeUpdate();
            insertContacts(orgId, id, contacts);
        }
        if (addresses != null && !addresses.isEmpty()) {
            em.createNativeQuery("DELETE FROM \"Address\" WHERE \"partnerId\" = ?1 AND \"organizationId\" = ?2")
                    .setParameter(1, id).setParameter(2, orgId).executeUpdate();
            insertAddresses(orgId, id, addresses);
        }
        em.refresh(row);
        Map<String, Object> after = EntityJson.of(row);
        audit.recordInTx(AuditInput.of("Partner", id, "update", before, after));
        String tenant = TenantContext.organizationId();
        AfterCommit.run(() -> events.publish(DomainEvents.PARTNER_UPDATED, Map.of("id", id, "organizationId", tenant)));
        return after;
    }

    /** Soft delete; like Nest, a missing id still succeeds (updateMany count is not checked). */
    @Override
    @Transactional
    public void remove(String id) {
        em.createQuery("update Partner p set p.deletedAt = :now, p.updatedAt = :now where p.id = :id"
                        + " and p.organizationId = :org and p.deletedAt is null")
                .setParameter("now", Instant.now())
                .setParameter("id", id)
                .setParameter("org", TenantContext.organizationId())
                .executeUpdate();
        audit.recordInTx(AuditInput.of("Partner", id, "delete"));
        String tenant = TenantContext.organizationId();
        AfterCommit.run(() -> events.publish(DomainEvents.PARTNER_DELETED, Map.of("id", id, "organizationId", tenant)));
    }

    /**
     * The user-facing delete ({@code DELETE /partners/:id}): refused while business records point at the partner.
     * Internal callers (the CRM merge, which has already moved the records it owns) use {@link #remove}.
     */
    @Transactional
    public void delete(String id) {
        if (hasTransactions(id)) {
            throw ApiException.conflict(
                    "This partner has transactions and cannot be deleted. Set it to inactive or archived instead.");
        }
        remove(id);
    }

    /** True when any posted or open business record points at the partner (deleting it would orphan them). */
    boolean hasTransactions(String id) {
        String org = TenantContext.organizationId();
        StringBuilder sql = new StringBuilder("SELECT ");
        // table:column — customer side, then supplier side (SUPP-1: expenses, debit notes, quotes and claims too)
        List<String> refs = List.of("Document:partnerId", "JournalLine:partnerId", "Payment:partnerId",
                "SalesOrder:partnerId", "SalesQuotation:partnerId", "Order:partnerId", "CustomerDeposit:partnerId",
                "Invoice:partnerId", "PurchaseOrder:partnerId", "GoodsReceiptNote:partnerId", "DebitNote:partnerId",
                "SupplierQuotation:partnerId", "SupplierClaim:partnerId", "Expense:supplierId");
        for (int i = 0; i < refs.size(); i++) {
            if (i > 0) {
                sql.append(" OR ");
            }
            String[] ref = refs.get(i).split(":");
            sql.append("EXISTS (SELECT 1 FROM \"").append(ref[0]).append("\" WHERE \"").append(ref[1])
                    .append("\" = ?1 AND \"organizationId\" = ?2)");
        }
        Object r = em.createNativeQuery(sql.toString()).setParameter(1, id).setParameter(2, org).getSingleResult();
        return Boolean.TRUE.equals(r);
    }

    // ------------------------------------------------------------------ addresses (customer detail page)

    /** Add one address; a primary address demotes the partner's other addresses. */
    @Transactional
    public Map<String, Object> addAddress(String partnerId, Record dto) {
        Partner partner = find(partnerId);
        if (partner == null) {
            throw ApiException.notFound("Partner " + partnerId + " not found");
        }
        Address a = EntityPatch.apply(new Address(), dto);
        if (a.getLine1() == null || a.getLine1().isBlank()) {
            throw ApiException.badRequest("line1 should not be empty");
        }
        a.setOrganizationId(partner.getOrganizationId());
        a.setPartnerId(partnerId);
        if (a.getType() == null) {
            EntityPatch.set(a, "type", "billing");
        }
        if (a.getIsPrimary() == null) {
            a.setIsPrimary(false);
        }
        em.persist(a);
        em.flush();
        if (Boolean.TRUE.equals(a.getIsPrimary())) {
            demoteOtherAddresses(partnerId, a.getId());
        }
        Map<String, Object> out = EntityJson.of(a);
        audit.recordInTx(AuditInput.of("Address", a.getId(), "create", null, out));
        return out;
    }

    /** Patch one address (explicit null clears a column; absent keys stay). */
    @Transactional
    public Map<String, Object> updateAddress(String partnerId, String addressId, Record dto) {
        Address a = requireAddress(partnerId, addressId);
        Map<String, Object> before = EntityJson.of(a);
        EntityPatch.apply(a, dto);
        if (a.getLine1() == null || a.getLine1().isBlank()) {
            throw ApiException.badRequest("line1 should not be empty");
        }
        if (a.getType() == null) {
            EntityPatch.set(a, "type", "billing");
        }
        if (a.getIsPrimary() == null) {
            a.setIsPrimary(false);
        }
        em.flush();
        if (Boolean.TRUE.equals(a.getIsPrimary())) {
            demoteOtherAddresses(partnerId, addressId);
        }
        Map<String, Object> after = EntityJson.of(a);
        audit.recordInTx(AuditInput.of("Address", addressId, "update", before, after));
        return after;
    }

    /** Soft delete one address. */
    @Transactional
    public void removeAddress(String partnerId, String addressId) {
        Address a = requireAddress(partnerId, addressId);
        a.setDeletedAt(Instant.now());
        em.flush();
        audit.recordInTx(AuditInput.of("Address", addressId, "delete"));
    }

    private Address requireAddress(String partnerId, String addressId) {
        return em.createQuery("select a from Address a where a.id = :id and a.partnerId = :pid"
                        + " and a.organizationId = :org and a.deletedAt is null", Address.class)
                .setParameter("id", addressId).setParameter("pid", partnerId)
                .setParameter("org", TenantContext.organizationId())
                .getResultList().stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Address " + addressId + " not found"));
    }

    private void demoteOtherAddresses(String partnerId, String keepId) {
        em.createQuery("update Address a set a.isPrimary = false where a.partnerId = :pid and a.id <> :id"
                        + " and a.organizationId = :org")
                .setParameter("pid", partnerId).setParameter("id", keepId)
                .setParameter("org", TenantContext.organizationId()).executeUpdate();
    }

    // ------------------------------------------------------------------ contacts (customer detail page)

    /** Add one contact; a primary contact demotes the partner's other contacts. */
    @Transactional
    public Map<String, Object> addContact(String partnerId, Record dto) {
        Partner partner = find(partnerId);
        if (partner == null) {
            throw ApiException.notFound("Partner " + partnerId + " not found");
        }
        Contact c = EntityPatch.apply(new Contact(), dto);
        if (c.getFirstName() == null || c.getFirstName().isBlank()) {
            throw ApiException.badRequest("firstName should not be empty");
        }
        c.setOrganizationId(partner.getOrganizationId());
        c.setPartnerId(partnerId);
        if (c.getFirstName() == null) {
            c.setFirstName("");
        }
        if (c.getIsPrimary() == null) {
            c.setIsPrimary(false);
        }
        if (c.getIsActive() == null) {
            c.setIsActive(true);
        }
        em.persist(c);
        em.flush();
        if (Boolean.TRUE.equals(c.getIsPrimary())) {
            demoteOtherContacts(partnerId, c.getId());
        }
        Map<String, Object> out = EntityJson.of(c);
        audit.recordInTx(AuditInput.of("Contact", c.getId(), "create", null, out));
        return out;
    }

    /** Patch one contact (explicit null clears a column; absent keys stay). */
    @Transactional
    public Map<String, Object> updateContact(String partnerId, String contactId, Record dto) {
        Contact c = requireContact(partnerId, contactId);
        Map<String, Object> before = EntityJson.of(c);
        EntityPatch.apply(c, dto);
        if (c.getFirstName() == null) {
            c.setFirstName("");
        }
        if (c.getIsPrimary() == null) {
            c.setIsPrimary(false);
        }
        if (c.getIsActive() == null) {
            c.setIsActive(true);
        }
        if (Boolean.FALSE.equals(c.getIsActive()) && Boolean.TRUE.equals(c.getIsPrimary())) {
            throw ApiException.badRequest("A primary contact cannot be deactivated");
        }
        em.flush();
        if (Boolean.TRUE.equals(c.getIsPrimary())) {
            demoteOtherContacts(partnerId, contactId);
        }
        Map<String, Object> after = EntityJson.of(c);
        audit.recordInTx(AuditInput.of("Contact", contactId, "update", before, after));
        return after;
    }

    /** Soft delete one contact. */
    @Transactional
    public void removeContact(String partnerId, String contactId) {
        Contact c = requireContact(partnerId, contactId);
        c.setDeletedAt(Instant.now());
        em.flush();
        audit.recordInTx(AuditInput.of("Contact", contactId, "delete"));
    }

    private Contact requireContact(String partnerId, String contactId) {
        return em.createQuery("select c from Contact c where c.id = :id and c.partnerId = :pid"
                        + " and c.organizationId = :org and c.deletedAt is null", Contact.class)
                .setParameter("id", contactId).setParameter("pid", partnerId)
                .setParameter("org", TenantContext.organizationId())
                .getResultList().stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("Contact " + contactId + " not found"));
    }

    private void demoteOtherContacts(String partnerId, String keepId) {
        em.createQuery("update Contact c set c.isPrimary = false where c.partnerId = :pid and c.id <> :id"
                        + " and c.organizationId = :org")
                .setParameter("pid", partnerId).setParameter("id", keepId)
                .setParameter("org", TenantContext.organizationId()).executeUpdate();
    }

    private void insertContacts(String orgId, String partnerId, List<Map<String, Object>> rows) {
        for (Map<String, Object> c : rows) {
            Contact x = new Contact();
            x.setOrganizationId(orgId);
            x.setPartnerId(partnerId);
            x.setFirstName(c.get("firstName") == null ? "" : String.valueOf(c.get("firstName")));
            x.setLastName(str(c.get("lastName")));
            x.setPosition(str(c.get("position")));
            x.setEmail(str(c.get("email")));
            x.setPhone(str(c.get("phone")));
            x.setIsPrimary(Boolean.TRUE.equals(c.get("isPrimary")));
            em.persist(x);
        }
        em.flush();
    }

    private void insertAddresses(String orgId, String partnerId, List<Map<String, Object>> rows) {
        for (Map<String, Object> a : rows) {
            Address x = new Address();
            x.setOrganizationId(orgId);
            x.setPartnerId(partnerId);
            EntityPatch.set(x, "type", a.get("type") == null ? "billing" : a.get("type"));
            x.setLine1(a.get("line1") == null ? "" : String.valueOf(a.get("line1")));
            x.setLine2(str(a.get("line2")));
            x.setCity(str(a.get("city")));
            x.setState(str(a.get("state")));
            x.setPostalCode(str(a.get("postalCode")));
            x.setCountry(str(a.get("country")));
            x.setIsPrimary(Boolean.TRUE.equals(a.get("isPrimary")));
            em.persist(x);
        }
        em.flush();
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    /** Credit limit and hold (SALES-1); null leaves a value unchanged. Used by invoicing's credit control. */
    @Transactional
    public void updateCreditPolicy(String id, BigDecimal creditLimit, Boolean creditHold) {
        Partner p = em.createQuery("select p from Partner p where p.id = :id", Partner.class).setParameter("id", id)
                .getResultList().stream().findFirst().orElseThrow(() -> ApiException.notFound("Partner not found"));
        if (creditLimit != null) {
            p.setCreditLimit(creditLimit.setScale(2, RoundingMode.HALF_UP));
        }
        if (creditHold != null) {
            p.setCreditHold(creditHold);
        }
        em.flush();
    }
}
