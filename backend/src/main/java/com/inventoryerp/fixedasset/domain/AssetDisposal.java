package com.inventoryerp.fixedasset.domain;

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
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.UpdateTimestamp;
import org.hibernate.type.SqlTypes;

/** Table {@code "AssetDisposal"} (owned by module {@code fixedasset}). */
@Entity
@Table(name = "AssetDisposal")
@DynamicInsert
@DynamicUpdate
@Filter(name = TenancyFilters.TENANT, condition = TenancyFilters.TENANT_CONDITION, deduceAliasInjectionPoints = false)
public class AssetDisposal {

    @Id
    @Column(name = "id", nullable = false)
    private String id;

    @Column(name = "organizationId", nullable = false)
    private String organizationId;

    @Column(name = "assetId", nullable = false)
    private String assetId;

    @Column(name = "disposalMethod", nullable = false)
    private DisposalMethod disposalMethod;

    @Column(name = "disposalDate", nullable = false)
    private Instant disposalDate;

    @Column(name = "disposalValue", precision = 18, scale = 6)
    private BigDecimal disposalValue;

    @Column(name = "bookValueAtDisposal", precision = 18, scale = 6)
    private BigDecimal bookValueAtDisposal;

    @Column(name = "gainLoss", precision = 18, scale = 6)
    private BigDecimal gainLoss;

    @Column(name = "approvedBy")
    private String approvedBy;

    @Column(name = "reason")
    private String reason;

    @Column(name = "notes")
    private String notes;

    /** ADR-S103 D3: {@code cash} (a bank / cash account) or {@code invoice} (the buyer is invoiced). */
    @Column(name = "proceedsMode")
    private String proceedsMode;

    /** ADR-S103 D3: the bank / cash account of a cash sale. */
    @Column(name = "proceedsAccountId")
    private String proceedsAccountId;

    /** ADR-S103 D3: the customer invoiced for a credit sale. */
    @Column(name = "buyerId")
    private String buyerId;

    /** ADR-S103 D3: tax on the buyer invoice line. */
    @Column(name = "taxId")
    private String taxId;

    /** ADR-S103 D3: the buyer invoice (a draft customer invoice). */
    @Column(name = "invoiceId")
    private String invoiceId;

    /** ADR-S103: the disposal entry. */
    @Column(name = "journalEntryId")
    private String journalEntryId;

    /** ADR-S103: the asset status a reversal restores. */
    @Column(name = "statusBefore")
    private String statusBefore;

    /** ADR-S103: set when the disposal was reversed. */
    @Column(name = "reversedAt")
    private Instant reversedAt;

    @Column(name = "reversedBy")
    private String reversedBy;

    @Column(name = "reversalEntryId")
    private String reversalEntryId;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "documents", nullable = false)
    private String documents;

    @CreationTimestamp
    @Column(name = "createdAt", nullable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updatedAt", nullable = false)
    private Instant updatedAt;

    @Column(name = "createdBy")
    private String createdBy;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "assetId", insertable = false, updatable = false)
    private Asset asset;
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

    public String getAssetId() {
        return assetId;
    }

    public void setAssetId(String assetId) {
        this.assetId = assetId;
    }

    public DisposalMethod getDisposalMethod() {
        return disposalMethod;
    }

    public void setDisposalMethod(DisposalMethod disposalMethod) {
        this.disposalMethod = disposalMethod;
    }

    public Instant getDisposalDate() {
        return disposalDate;
    }

    public void setDisposalDate(Instant disposalDate) {
        this.disposalDate = disposalDate;
    }

    public BigDecimal getDisposalValue() {
        return disposalValue;
    }

    public void setDisposalValue(BigDecimal disposalValue) {
        this.disposalValue = disposalValue;
    }

    public BigDecimal getBookValueAtDisposal() {
        return bookValueAtDisposal;
    }

    public void setBookValueAtDisposal(BigDecimal bookValueAtDisposal) {
        this.bookValueAtDisposal = bookValueAtDisposal;
    }

    public BigDecimal getGainLoss() {
        return gainLoss;
    }

    public void setGainLoss(BigDecimal gainLoss) {
        this.gainLoss = gainLoss;
    }

    public String getApprovedBy() {
        return approvedBy;
    }

    public void setApprovedBy(String approvedBy) {
        this.approvedBy = approvedBy;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public String getNotes() {
        return notes;
    }

    public void setNotes(String notes) {
        this.notes = notes;
    }

    public String getDocuments() {
        return documents;
    }

    public void setDocuments(String documents) {
        this.documents = documents;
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

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public Asset getAsset() {
        return asset;
    }

    public void setAsset(Asset asset) {
        this.asset = asset;
    }

    public String getProceedsMode() {
        return proceedsMode;
    }

    public void setProceedsMode(String proceedsMode) {
        this.proceedsMode = proceedsMode;
    }

    public String getProceedsAccountId() {
        return proceedsAccountId;
    }

    public void setProceedsAccountId(String proceedsAccountId) {
        this.proceedsAccountId = proceedsAccountId;
    }

    public String getBuyerId() {
        return buyerId;
    }

    public void setBuyerId(String buyerId) {
        this.buyerId = buyerId;
    }

    public String getTaxId() {
        return taxId;
    }

    public void setTaxId(String taxId) {
        this.taxId = taxId;
    }

    public String getInvoiceId() {
        return invoiceId;
    }

    public void setInvoiceId(String invoiceId) {
        this.invoiceId = invoiceId;
    }

    public String getJournalEntryId() {
        return journalEntryId;
    }

    public void setJournalEntryId(String journalEntryId) {
        this.journalEntryId = journalEntryId;
    }

    public String getStatusBefore() {
        return statusBefore;
    }

    public void setStatusBefore(String statusBefore) {
        this.statusBefore = statusBefore;
    }

    public Instant getReversedAt() {
        return reversedAt;
    }

    public void setReversedAt(Instant reversedAt) {
        this.reversedAt = reversedAt;
    }

    public String getReversedBy() {
        return reversedBy;
    }

    public void setReversedBy(String reversedBy) {
        this.reversedBy = reversedBy;
    }

    public String getReversalEntryId() {
        return reversalEntryId;
    }

    public void setReversalEntryId(String reversalEntryId) {
        this.reversalEntryId = reversalEntryId;
    }
}
