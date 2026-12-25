package com.inventoryerp.accounting.domain;

import com.inventoryerp.shared.persistence.TenancyFilters;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.DynamicInsert;
import org.hibernate.annotations.DynamicUpdate;
import org.hibernate.annotations.Filter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.UpdateTimestamp;
import org.hibernate.type.SqlTypes;

/** Table {@code "JournalEntry"} (owned by module {@code accounting}). */
@Entity
@Table(name = "JournalEntry")
@DynamicInsert
@DynamicUpdate
@Filter(name = TenancyFilters.TENANT, condition = TenancyFilters.TENANT_CONDITION, deduceAliasInjectionPoints = false)
public class JournalEntry {

    @Id
    @Column(name = "id", nullable = false)
    private String id;

    @Column(name = "organizationId", nullable = false)
    private String organizationId;

    @Column(name = "journalId", nullable = false)
    private String journalId;

    @Column(name = "entryNumber", nullable = false)
    private String entryNumber;

    @Column(name = "postingDate", nullable = false)
    private Instant postingDate;

    @Column(name = "description")
    private String description;

    @Column(name = "status", nullable = false)
    private JournalEntryStatus status;

    @Column(name = "currencyId")
    private String currencyId;

    @Column(name = "sourceType")
    private String sourceType;

    @Column(name = "sourceId")
    private String sourceId;

    @Column(name = "postingType", nullable = false)
    private String postingType;

    @Column(name = "postingKey")
    private String postingKey;

    @Column(name = "branchId")
    private String branchId;

    @Column(name = "costCenterId")
    private String costCenterId;

    @Column(name = "reversedEntryId")
    private String reversedEntryId;

    @Column(name = "reversalOfId")
    private String reversalOfId;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "dimensions")
    private String dimensions;

    @Column(name = "postedAt")
    private Instant postedAt;

    @Column(name = "postedBy")
    private String postedBy;

    @CreationTimestamp
    @Column(name = "createdAt", nullable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updatedAt", nullable = false)
    private Instant updatedAt;

    @Column(name = "createdBy")
    private String createdBy;

    /** V518: a manual control-account adjustment (the only manual way into a designated AR / AP account). */
    @Column(name = "controlAdjustment", nullable = false)
    private Boolean controlAdjustment = Boolean.FALSE;

    /** V518: the mandatory reason of a control-account adjustment. */
    @Column(name = "controlAdjustmentReason")
    private String controlAdjustmentReason;

    /**
     * ADR-S108: the position an opening entry describes (00:00 of the cut-off date in the company's zone); {@code null}
     * on every other entry. Only {@code PostingService} writes it.
     */
    @Column(name = "balanceDate")
    private Instant balanceDate;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "journalId", insertable = false, updatable = false)
    private Journal journal;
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

    public String getJournalId() {
        return journalId;
    }

    public void setJournalId(String journalId) {
        this.journalId = journalId;
    }

    public String getEntryNumber() {
        return entryNumber;
    }

    public void setEntryNumber(String entryNumber) {
        this.entryNumber = entryNumber;
    }

    public Instant getPostingDate() {
        return postingDate;
    }

    public void setPostingDate(Instant postingDate) {
        this.postingDate = postingDate;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public JournalEntryStatus getStatus() {
        return status;
    }

    public void setStatus(JournalEntryStatus status) {
        this.status = status;
    }

    public String getCurrencyId() {
        return currencyId;
    }

    public void setCurrencyId(String currencyId) {
        this.currencyId = currencyId;
    }

    public String getSourceType() {
        return sourceType;
    }

    public void setSourceType(String sourceType) {
        this.sourceType = sourceType;
    }

    public String getSourceId() {
        return sourceId;
    }

    public void setSourceId(String sourceId) {
        this.sourceId = sourceId;
    }

    public String getPostingType() {
        return postingType;
    }

    public void setPostingType(String postingType) {
        this.postingType = postingType;
    }

    public String getPostingKey() {
        return postingKey;
    }

    public void setPostingKey(String postingKey) {
        this.postingKey = postingKey;
    }

    public String getBranchId() {
        return branchId;
    }

    public void setBranchId(String branchId) {
        this.branchId = branchId;
    }

    public String getCostCenterId() {
        return costCenterId;
    }

    public void setCostCenterId(String costCenterId) {
        this.costCenterId = costCenterId;
    }

    public String getReversedEntryId() {
        return reversedEntryId;
    }

    public void setReversedEntryId(String reversedEntryId) {
        this.reversedEntryId = reversedEntryId;
    }

    public String getReversalOfId() {
        return reversalOfId;
    }

    public void setReversalOfId(String reversalOfId) {
        this.reversalOfId = reversalOfId;
    }

    public String getDimensions() {
        return dimensions;
    }

    public void setDimensions(String dimensions) {
        this.dimensions = dimensions;
    }

    public Instant getPostedAt() {
        return postedAt;
    }

    public void setPostedAt(Instant postedAt) {
        this.postedAt = postedAt;
    }

    public String getPostedBy() {
        return postedBy;
    }

    public void setPostedBy(String postedBy) {
        this.postedBy = postedBy;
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

    public Journal getJournal() {
        return journal;
    }

    public void setJournal(Journal journal) {
        this.journal = journal;
    }

    public Boolean getControlAdjustment() {
        return controlAdjustment;
    }

    public void setControlAdjustment(Boolean controlAdjustment) {
        this.controlAdjustment = controlAdjustment;
    }

    public String getControlAdjustmentReason() {
        return controlAdjustmentReason;
    }

    public void setControlAdjustmentReason(String controlAdjustmentReason) {
        this.controlAdjustmentReason = controlAdjustmentReason;
    }

    public Instant getBalanceDate() {
        return balanceDate;
    }

    public void setBalanceDate(Instant balanceDate) {
        this.balanceDate = balanceDate;
    }
}
