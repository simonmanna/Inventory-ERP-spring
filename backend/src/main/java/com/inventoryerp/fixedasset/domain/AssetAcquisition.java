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
import org.hibernate.annotations.UpdateTimestamp;

/** Table {@code "AssetAcquisition"} (owned by module {@code fixedasset}). */
@Entity
@Table(name = "AssetAcquisition")
@DynamicInsert
@DynamicUpdate
@Filter(name = TenancyFilters.TENANT, condition = TenancyFilters.TENANT_CONDITION, deduceAliasInjectionPoints = false)
public class AssetAcquisition {

    @Id
    @Column(name = "id", nullable = false)
    private String id;

    @Column(name = "organizationId", nullable = false)
    private String organizationId;

    @Column(name = "assetId", nullable = false)
    private String assetId;

    @Column(name = "vendor")
    private String vendor;

    @Column(name = "vendorId")
    private String vendorId;

    @Column(name = "purchaseOrderId")
    private String purchaseOrderId;

    @Column(name = "invoiceId")
    private String invoiceId;

    @Column(name = "taxes", precision = 18, scale = 6)
    private BigDecimal taxes;

    @Column(name = "freight", precision = 18, scale = 6)
    private BigDecimal freight;

    @Column(name = "installationCost", precision = 18, scale = 6)
    private BigDecimal installationCost;

    @Column(name = "otherCosts", precision = 18, scale = 6)
    private BigDecimal otherCosts;

    @Column(name = "capitalizedCost", precision = 18, scale = 6)
    private BigDecimal capitalizedCost;

    @Column(name = "acquisitionDate")
    private Instant acquisitionDate;

    @Column(name = "notes")
    private String notes;

    /** ADR-S103: currency of the costs (null: base currency). */
    @Column(name = "currencyId")
    private String currencyId;

    /** ADR-S103: base units per unit of {@code currencyId}. */
    @Column(name = "exchangeRate", precision = 20, scale = 10)
    private BigDecimal exchangeRate;

    /** ADR-S103: the supplier bill already debited the fixed asset account; capitalising posts nothing. */
    @Column(name = "costAlreadyPosted", nullable = false)
    private Boolean costAlreadyPosted;

    /** ADR-S103: the capitalisation entry. */
    @Column(name = "journalEntryId")
    private String journalEntryId;

    @CreationTimestamp
    @Column(name = "createdAt", nullable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updatedAt", nullable = false)
    private Instant updatedAt;

    @Column(name = "createdBy")
    private String createdBy;

    @Column(name = "updatedBy")
    private String updatedBy;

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

    public String getVendor() {
        return vendor;
    }

    public void setVendor(String vendor) {
        this.vendor = vendor;
    }

    public String getVendorId() {
        return vendorId;
    }

    public void setVendorId(String vendorId) {
        this.vendorId = vendorId;
    }

    public String getPurchaseOrderId() {
        return purchaseOrderId;
    }

    public void setPurchaseOrderId(String purchaseOrderId) {
        this.purchaseOrderId = purchaseOrderId;
    }

    public String getInvoiceId() {
        return invoiceId;
    }

    public void setInvoiceId(String invoiceId) {
        this.invoiceId = invoiceId;
    }

    public BigDecimal getTaxes() {
        return taxes;
    }

    public void setTaxes(BigDecimal taxes) {
        this.taxes = taxes;
    }

    public BigDecimal getFreight() {
        return freight;
    }

    public void setFreight(BigDecimal freight) {
        this.freight = freight;
    }

    public BigDecimal getInstallationCost() {
        return installationCost;
    }

    public void setInstallationCost(BigDecimal installationCost) {
        this.installationCost = installationCost;
    }

    public BigDecimal getOtherCosts() {
        return otherCosts;
    }

    public void setOtherCosts(BigDecimal otherCosts) {
        this.otherCosts = otherCosts;
    }

    public BigDecimal getCapitalizedCost() {
        return capitalizedCost;
    }

    public void setCapitalizedCost(BigDecimal capitalizedCost) {
        this.capitalizedCost = capitalizedCost;
    }

    public Instant getAcquisitionDate() {
        return acquisitionDate;
    }

    public void setAcquisitionDate(Instant acquisitionDate) {
        this.acquisitionDate = acquisitionDate;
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

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public String getUpdatedBy() {
        return updatedBy;
    }

    public void setUpdatedBy(String updatedBy) {
        this.updatedBy = updatedBy;
    }

    public Asset getAsset() {
        return asset;
    }

    public void setAsset(Asset asset) {
        this.asset = asset;
    }

    public String getCurrencyId() {
        return currencyId;
    }

    public void setCurrencyId(String currencyId) {
        this.currencyId = currencyId;
    }

    public BigDecimal getExchangeRate() {
        return exchangeRate;
    }

    public void setExchangeRate(BigDecimal exchangeRate) {
        this.exchangeRate = exchangeRate;
    }

    public Boolean getCostAlreadyPosted() {
        return costAlreadyPosted;
    }

    public void setCostAlreadyPosted(Boolean costAlreadyPosted) {
        this.costAlreadyPosted = costAlreadyPosted;
    }

    public String getJournalEntryId() {
        return journalEntryId;
    }

    public void setJournalEntryId(String journalEntryId) {
        this.journalEntryId = journalEntryId;
    }
}
