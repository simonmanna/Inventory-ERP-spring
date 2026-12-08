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

/** Table {@code "AssetCategory"} (owned by module {@code fixedasset}). */
@Entity
@Table(name = "AssetCategory")
@DynamicInsert
@DynamicUpdate
@Filter(name = TenancyFilters.TENANT, condition = TenancyFilters.TENANT_CONDITION, deduceAliasInjectionPoints = false)
@Filter(name = TenancyFilters.SOFT_DELETE, condition = TenancyFilters.SOFT_DELETE_CONDITION, deduceAliasInjectionPoints = false)
public class AssetCategory {

    @Id
    @Column(name = "id", nullable = false)
    private String id;

    @Column(name = "organizationId", nullable = false)
    private String organizationId;

    @Column(name = "name", nullable = false)
    private String name;

    @Column(name = "description")
    private String description;

    @Column(name = "parentId")
    private String parentId;

    @Column(name = "depreciationMethod", nullable = false)
    private DepreciationMethod depreciationMethod;

    @Column(name = "defaultUsefulLife", nullable = false)
    private Integer defaultUsefulLife;

    @Column(name = "defaultResidualValue", nullable = false, precision = 18, scale = 6)
    private BigDecimal defaultResidualValue;

    /** R14 (V517): declining-balance annual rate = factor / useful life in years (default 2; double declining is 2). */
    @Column(name = "decliningFactor", nullable = false, precision = 9, scale = 4)
    private BigDecimal decliningFactor;

    /** ADR-S103: cost account (null: the fixed_asset_valuation mapping). */
    @Column(name = "assetAccountId")
    private String assetAccountId;

    /** ADR-S103: accumulated depreciation account (null: the mapping). */
    @Column(name = "accumulatedDepreciationAccountId")
    private String accumulatedDepreciationAccountId;

    /** ADR-S103: depreciation expense account (null: the mapping). */
    @Column(name = "depreciationExpenseAccountId")
    private String depreciationExpenseAccountId;

    @Column(name = "isActive", nullable = false)
    private Boolean isActive;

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

    @Column(name = "deletedAt")
    private Instant deletedAt;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "parentId", insertable = false, updatable = false)
    private AssetCategory parent;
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

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getParentId() {
        return parentId;
    }

    public void setParentId(String parentId) {
        this.parentId = parentId;
    }

    public DepreciationMethod getDepreciationMethod() {
        return depreciationMethod;
    }

    public void setDepreciationMethod(DepreciationMethod depreciationMethod) {
        this.depreciationMethod = depreciationMethod;
    }

    public Integer getDefaultUsefulLife() {
        return defaultUsefulLife;
    }

    public void setDefaultUsefulLife(Integer defaultUsefulLife) {
        this.defaultUsefulLife = defaultUsefulLife;
    }

    public BigDecimal getDefaultResidualValue() {
        return defaultResidualValue;
    }

    public void setDefaultResidualValue(BigDecimal defaultResidualValue) {
        this.defaultResidualValue = defaultResidualValue;
    }

    public BigDecimal getDecliningFactor() {
        return decliningFactor;
    }

    public void setDecliningFactor(BigDecimal decliningFactor) {
        this.decliningFactor = decliningFactor;
    }

    public Boolean getIsActive() {
        return isActive;
    }

    public void setIsActive(Boolean isActive) {
        this.isActive = isActive;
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

    public Instant getDeletedAt() {
        return deletedAt;
    }

    public void setDeletedAt(Instant deletedAt) {
        this.deletedAt = deletedAt;
    }

    public AssetCategory getParent() {
        return parent;
    }

    public void setParent(AssetCategory parent) {
        this.parent = parent;
    }

    public String getAssetAccountId() {
        return assetAccountId;
    }

    public void setAssetAccountId(String assetAccountId) {
        this.assetAccountId = assetAccountId;
    }

    public String getAccumulatedDepreciationAccountId() {
        return accumulatedDepreciationAccountId;
    }

    public void setAccumulatedDepreciationAccountId(String accumulatedDepreciationAccountId) {
        this.accumulatedDepreciationAccountId = accumulatedDepreciationAccountId;
    }

    public String getDepreciationExpenseAccountId() {
        return depreciationExpenseAccountId;
    }

    public void setDepreciationExpenseAccountId(String depreciationExpenseAccountId) {
        this.depreciationExpenseAccountId = depreciationExpenseAccountId;
    }
}
