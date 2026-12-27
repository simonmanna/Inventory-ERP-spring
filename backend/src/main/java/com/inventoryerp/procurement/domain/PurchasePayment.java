package com.inventoryerp.procurement.domain;

import com.inventoryerp.shared.persistence.TenancyFilters;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.DynamicInsert;
import org.hibernate.annotations.DynamicUpdate;
import org.hibernate.annotations.Filter;
import org.hibernate.annotations.UpdateTimestamp;

/** Table {@code "PurchasePayment"} (owned by module {@code procurement}). */
@Entity
@Table(name = "PurchasePayment")
@DynamicInsert
@DynamicUpdate
@Filter(name = TenancyFilters.TENANT, condition = TenancyFilters.TENANT_CONDITION, deduceAliasInjectionPoints = false)
public class PurchasePayment {

    @Id
    @Column(name = "id", nullable = false)
    private String id;

    @Column(name = "organizationId", nullable = false)
    private String organizationId;

    @Column(name = "purchaseOrderId", nullable = false)
    private String purchaseOrderId;

    @Column(name = "amount", nullable = false, precision = 20, scale = 6)
    private BigDecimal amount;

    @Column(name = "paidAt", nullable = false)
    private Instant paidAt;

    @Column(name = "paidById")
    private String paidById;

    @Column(name = "reference")
    private String reference;

    /** How it was paid (V887.1): cash, bank, mobile_money or cheque; null on older rows (not recorded). */
    @Column(name = "method")
    private String method;

    /** The account the money left (V887.1): the register's drawer, a bank account or a mobile-money wallet. */
    @Column(name = "accountId")
    private String accountId;

    /** Purchase readiness H7 (V690): the verified supplier bank account a bank transfer went to. */
    @Column(name = "supplierBankAccountId")
    private String supplierBankAccountId;

    /** ADR-S106 section 21 (V887.8): the currency of the cash handed over; null when it was the company's own. */
    @Column(name = "tenderCurrencyId")
    private String tenderCurrencyId;

    /** What was handed over in that currency. */
    @Column(name = "tenderAmount", precision = 20, scale = 6)
    private BigDecimal tenderAmount;

    /** The agreed rate, company currency per 1 unit: what was settled plus what came back, for what was handed over. */
    @Column(name = "tenderRate", precision = 18, scale = 8)
    private BigDecimal tenderRate;

    /** What the supplier gave back, in the company's own cash. */
    @Column(name = "changeAmount", precision = 20, scale = 6)
    private BigDecimal changeAmount;

    @Column(name = "notes")
    private String notes;

    @CreationTimestamp
    @Column(name = "createdAt", nullable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updatedAt", nullable = false)
    private Instant updatedAt;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "purchaseOrderId", insertable = false, updatable = false)
    private PurchaseOrder order;
    @PrePersist
    void assignId() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getOrganizationId() {
        return organizationId;
    }

    public void setOrganizationId(String organizationId) {
        this.organizationId = organizationId;
    }

    public String getPurchaseOrderId() {
        return purchaseOrderId;
    }

    public void setPurchaseOrderId(String purchaseOrderId) {
        this.purchaseOrderId = purchaseOrderId;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public void setAmount(BigDecimal amount) {
        this.amount = amount;
    }

    public Instant getPaidAt() {
        return paidAt;
    }

    public void setPaidAt(Instant paidAt) {
        this.paidAt = paidAt;
    }

    public String getPaidById() {
        return paidById;
    }

    public void setPaidById(String paidById) {
        this.paidById = paidById;
    }

    public String getReference() {
        return reference;
    }

    public void setReference(String reference) {
        this.reference = reference;
    }

    public String getTenderCurrencyId() {
        return tenderCurrencyId;
    }

    public void setTenderCurrencyId(String tenderCurrencyId) {
        this.tenderCurrencyId = tenderCurrencyId;
    }

    public BigDecimal getTenderAmount() {
        return tenderAmount;
    }

    public void setTenderAmount(BigDecimal tenderAmount) {
        this.tenderAmount = tenderAmount;
    }

    public BigDecimal getTenderRate() {
        return tenderRate;
    }

    public void setTenderRate(BigDecimal tenderRate) {
        this.tenderRate = tenderRate;
    }

    public BigDecimal getChangeAmount() {
        return changeAmount;
    }

    public void setChangeAmount(BigDecimal changeAmount) {
        this.changeAmount = changeAmount;
    }

    public String getNotes() {
        return notes;
    }

    public void setNotes(String notes) {
        this.notes = notes;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }

    public PurchaseOrder getOrder() {
        return order;
    }

    public void setOrder(PurchaseOrder order) {
        this.order = order;
    }

    public String getMethod() {
        return method;
    }

    public void setMethod(String method) {
        this.method = method;
    }

    public String getAccountId() {
        return accountId;
    }

    public void setAccountId(String accountId) {
        this.accountId = accountId;
    }

    public String getSupplierBankAccountId() {
        return supplierBankAccountId;
    }

    public void setSupplierBankAccountId(String supplierBankAccountId) {
        this.supplierBankAccountId = supplierBankAccountId;
    }
}
