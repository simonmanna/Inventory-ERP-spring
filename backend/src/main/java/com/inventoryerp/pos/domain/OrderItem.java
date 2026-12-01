package com.inventoryerp.pos.domain;

import com.inventoryerp.shared.domain.DiscountType;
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
import java.util.List;
import java.util.UUID;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.DynamicInsert;
import org.hibernate.annotations.DynamicUpdate;
import org.hibernate.annotations.Filter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.UpdateTimestamp;
import org.hibernate.type.SqlTypes;

/** Table {@code "OrderItem"} (owned by module {@code pos}). */
@Entity
@Table(name = "OrderItem")
@DynamicInsert
@DynamicUpdate
@Filter(name = TenancyFilters.TENANT, condition = TenancyFilters.TENANT_CONDITION, deduceAliasInjectionPoints = false)
public class OrderItem {

    @Id
    @Column(name = "id", nullable = false)
    private String id;

    @Column(name = "organizationId", nullable = false)
    private String organizationId;

    @Column(name = "orderId", nullable = false)
    private String orderId;

    @Column(name = "productId")
    private String productId;

    @Column(name = "menuItemId")
    private String menuItemId;

    @Column(name = "comboId")
    private String comboId;

    @Column(name = "variantId")
    private String variantId;

    @Column(name = "variantName")
    private String variantName;

    @Column(name = "description", nullable = false)
    private String description;

    @Column(name = "quantity", nullable = false, precision = 20, scale = 6)
    private BigDecimal quantity;

    @Column(name = "unitPrice", nullable = false, precision = 20, scale = 6)
    private BigDecimal unitPrice;

    @Column(name = "discountPercent", nullable = false, precision = 9, scale = 4)
    private BigDecimal discountPercent;

    @Column(name = "discountType", nullable = false)
    private DiscountType discountType;

    @Column(name = "discountAmount", nullable = false, precision = 20, scale = 6)
    private BigDecimal discountAmount;

    @Column(name = "discountReason")
    private String discountReason;

    @Column(name = "taxId")
    private String taxId;

    @Column(name = "taxInclusive", nullable = false)
    private Boolean taxInclusive;

    @Column(name = "note")
    private String note;

    @Column(name = "kitchenStatus", nullable = false)
    private OrderItemKitchenStatus kitchenStatus;

    @Column(name = "course")
    private Integer course;

    @Column(name = "cancelled", nullable = false)
    private Boolean cancelled;

    @Column(name = "cancelledAt")
    private Instant cancelledAt;

    @Column(name = "cancelReason")
    private String cancelReason;

    @Column(name = "voidedBy")
    private String voidedBy;

    @Column(name = "voidApprovedBy")
    private String voidApprovedBy;

    @Column(name = "voidedQty", precision = 20, scale = 6)
    private BigDecimal voidedQty;

    /** R-series (V766): serial numbers scanned at the till, one per unit. */
    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "serialNumbers")
    private List<String> serialNumbers;

    /** R-series (V766): the lot picked at the till ({@code InventoryBatch.id}). */
    @Column(name = "lotId")
    private String lotId;

    /** R-series (V766): the price before a manual override. */
    @Column(name = "originalUnitPrice", precision = 20, scale = 6)
    private BigDecimal originalUnitPrice;

    @Column(name = "priceOverrideReason")
    private String priceOverrideReason;

    @Column(name = "priceOverrideBy")
    private String priceOverrideBy;

    @Column(name = "lineNumber", nullable = false)
    private Integer lineNumber;

    @Column(name = "punchedById")
    private String punchedById;

    @Column(name = "punchedByName")
    private String punchedByName;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "accompanimentNames")
    private List<String> accompanimentNames;

    @Column(name = "rentalAgreementLineId")
    private String rentalAgreementLineId;

    @Column(name = "rentalFeeType")
    private String rentalFeeType;

    @Column(name = "repairOrderLineId")
    private String repairOrderLineId;

    @Column(name = "repairFeeType")
    private String repairFeeType;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "accompanimentOptionIds")
    private List<String> accompanimentOptionIds;

    @Column(name = "kitchenPrintCount", nullable = false)
    private Integer kitchenPrintCount;

    @Column(name = "kitchenLastPrintedAt")
    private Instant kitchenLastPrintedAt;

    @Column(name = "kitchenPrintedQty", precision = 20, scale = 6)
    private BigDecimal kitchenPrintedQty;

    @Column(name = "kotPrintedQty", nullable = false, precision = 20, scale = 6)
    private BigDecimal kotPrintedQty;

    @Column(name = "billPrintedQty", nullable = false, precision = 20, scale = 6)
    private BigDecimal billPrintedQty;

    @Column(name = "billLastPrintedAt")
    private Instant billLastPrintedAt;

    @Column(name = "lastBillPrintedById")
    private String lastBillPrintedById;

    @Column(name = "cancelPrintCount", nullable = false)
    private Integer cancelPrintCount;

    @Column(name = "cancelLastPrintedAt")
    private Instant cancelLastPrintedAt;

    @Column(name = "lastKitchenPrintedById")
    private String lastKitchenPrintedById;

    @CreationTimestamp
    @Column(name = "createdAt", nullable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updatedAt", nullable = false)
    private Instant updatedAt;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "orderId", insertable = false, updatable = false)
    private Order order;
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

    public String getOrderId() {
        return orderId;
    }

    public void setOrderId(String orderId) {
        this.orderId = orderId;
    }

    public String getProductId() {
        return productId;
    }

    public void setProductId(String productId) {
        this.productId = productId;
    }

    public String getMenuItemId() {
        return menuItemId;
    }

    public void setMenuItemId(String menuItemId) {
        this.menuItemId = menuItemId;
    }

    public String getComboId() {
        return comboId;
    }

    public void setComboId(String comboId) {
        this.comboId = comboId;
    }

    public String getVariantId() {
        return variantId;
    }

    public void setVariantId(String variantId) {
        this.variantId = variantId;
    }

    public String getVariantName() {
        return variantName;
    }

    public void setVariantName(String variantName) {
        this.variantName = variantName;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public BigDecimal getQuantity() {
        return quantity;
    }

    public void setQuantity(BigDecimal quantity) {
        this.quantity = quantity;
    }

    public BigDecimal getUnitPrice() {
        return unitPrice;
    }

    public void setUnitPrice(BigDecimal unitPrice) {
        this.unitPrice = unitPrice;
    }

    public BigDecimal getDiscountPercent() {
        return discountPercent;
    }

    public void setDiscountPercent(BigDecimal discountPercent) {
        this.discountPercent = discountPercent;
    }

    public DiscountType getDiscountType() {
        return discountType;
    }

    public void setDiscountType(DiscountType discountType) {
        this.discountType = discountType;
    }

    public BigDecimal getDiscountAmount() {
        return discountAmount;
    }

    public void setDiscountAmount(BigDecimal discountAmount) {
        this.discountAmount = discountAmount;
    }

    public String getDiscountReason() {
        return discountReason;
    }

    public void setDiscountReason(String discountReason) {
        this.discountReason = discountReason;
    }

    public String getTaxId() {
        return taxId;
    }

    public void setTaxId(String taxId) {
        this.taxId = taxId;
    }

    public Boolean getTaxInclusive() {
        return taxInclusive;
    }

    public void setTaxInclusive(Boolean taxInclusive) {
        this.taxInclusive = taxInclusive;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public OrderItemKitchenStatus getKitchenStatus() {
        return kitchenStatus;
    }

    public void setKitchenStatus(OrderItemKitchenStatus kitchenStatus) {
        this.kitchenStatus = kitchenStatus;
    }

    public Integer getCourse() {
        return course;
    }

    public void setCourse(Integer course) {
        this.course = course;
    }

    public Boolean getCancelled() {
        return cancelled;
    }

    public void setCancelled(Boolean cancelled) {
        this.cancelled = cancelled;
    }

    public Instant getCancelledAt() {
        return cancelledAt;
    }

    public void setCancelledAt(Instant cancelledAt) {
        this.cancelledAt = cancelledAt;
    }

    public String getCancelReason() {
        return cancelReason;
    }

    public void setCancelReason(String cancelReason) {
        this.cancelReason = cancelReason;
    }

    public String getVoidedBy() {
        return voidedBy;
    }

    public void setVoidedBy(String voidedBy) {
        this.voidedBy = voidedBy;
    }

    public String getVoidApprovedBy() {
        return voidApprovedBy;
    }

    public void setVoidApprovedBy(String voidApprovedBy) {
        this.voidApprovedBy = voidApprovedBy;
    }

    public BigDecimal getVoidedQty() {
        return voidedQty;
    }

    public void setVoidedQty(BigDecimal voidedQty) {
        this.voidedQty = voidedQty;
    }

    public List<String> getSerialNumbers() {
        return serialNumbers;
    }

    public void setSerialNumbers(List<String> serialNumbers) {
        this.serialNumbers = serialNumbers;
    }

    public String getLotId() {
        return lotId;
    }

    public void setLotId(String lotId) {
        this.lotId = lotId;
    }

    public BigDecimal getOriginalUnitPrice() {
        return originalUnitPrice;
    }

    public void setOriginalUnitPrice(BigDecimal originalUnitPrice) {
        this.originalUnitPrice = originalUnitPrice;
    }

    public String getPriceOverrideReason() {
        return priceOverrideReason;
    }

    public void setPriceOverrideReason(String priceOverrideReason) {
        this.priceOverrideReason = priceOverrideReason;
    }

    public String getPriceOverrideBy() {
        return priceOverrideBy;
    }

    public void setPriceOverrideBy(String priceOverrideBy) {
        this.priceOverrideBy = priceOverrideBy;
    }

    public Integer getLineNumber() {
        return lineNumber;
    }

    public void setLineNumber(Integer lineNumber) {
        this.lineNumber = lineNumber;
    }

    public String getPunchedById() {
        return punchedById;
    }

    public void setPunchedById(String punchedById) {
        this.punchedById = punchedById;
    }

    public String getPunchedByName() {
        return punchedByName;
    }

    public void setPunchedByName(String punchedByName) {
        this.punchedByName = punchedByName;
    }

    public List<String> getAccompanimentNames() {
        return accompanimentNames;
    }

    public void setAccompanimentNames(List<String> accompanimentNames) {
        this.accompanimentNames = accompanimentNames;
    }

    public String getRentalAgreementLineId() {
        return rentalAgreementLineId;
    }

    public void setRentalAgreementLineId(String rentalAgreementLineId) {
        this.rentalAgreementLineId = rentalAgreementLineId;
    }

    public String getRentalFeeType() {
        return rentalFeeType;
    }

    public void setRentalFeeType(String rentalFeeType) {
        this.rentalFeeType = rentalFeeType;
    }

    public String getRepairOrderLineId() {
        return repairOrderLineId;
    }

    public void setRepairOrderLineId(String repairOrderLineId) {
        this.repairOrderLineId = repairOrderLineId;
    }

    public String getRepairFeeType() {
        return repairFeeType;
    }

    public void setRepairFeeType(String repairFeeType) {
        this.repairFeeType = repairFeeType;
    }

    public List<String> getAccompanimentOptionIds() {
        return accompanimentOptionIds;
    }

    public void setAccompanimentOptionIds(List<String> accompanimentOptionIds) {
        this.accompanimentOptionIds = accompanimentOptionIds;
    }

    public Integer getKitchenPrintCount() {
        return kitchenPrintCount;
    }

    public void setKitchenPrintCount(Integer kitchenPrintCount) {
        this.kitchenPrintCount = kitchenPrintCount;
    }

    public Instant getKitchenLastPrintedAt() {
        return kitchenLastPrintedAt;
    }

    public void setKitchenLastPrintedAt(Instant kitchenLastPrintedAt) {
        this.kitchenLastPrintedAt = kitchenLastPrintedAt;
    }

    public BigDecimal getKitchenPrintedQty() {
        return kitchenPrintedQty;
    }

    public void setKitchenPrintedQty(BigDecimal kitchenPrintedQty) {
        this.kitchenPrintedQty = kitchenPrintedQty;
    }

    public BigDecimal getKotPrintedQty() {
        return kotPrintedQty;
    }

    public void setKotPrintedQty(BigDecimal kotPrintedQty) {
        this.kotPrintedQty = kotPrintedQty;
    }

    public BigDecimal getBillPrintedQty() {
        return billPrintedQty;
    }

    public void setBillPrintedQty(BigDecimal billPrintedQty) {
        this.billPrintedQty = billPrintedQty;
    }

    public Instant getBillLastPrintedAt() {
        return billLastPrintedAt;
    }

    public void setBillLastPrintedAt(Instant billLastPrintedAt) {
        this.billLastPrintedAt = billLastPrintedAt;
    }

    public String getLastBillPrintedById() {
        return lastBillPrintedById;
    }

    public void setLastBillPrintedById(String lastBillPrintedById) {
        this.lastBillPrintedById = lastBillPrintedById;
    }

    public Integer getCancelPrintCount() {
        return cancelPrintCount;
    }

    public void setCancelPrintCount(Integer cancelPrintCount) {
        this.cancelPrintCount = cancelPrintCount;
    }

    public Instant getCancelLastPrintedAt() {
        return cancelLastPrintedAt;
    }

    public void setCancelLastPrintedAt(Instant cancelLastPrintedAt) {
        this.cancelLastPrintedAt = cancelLastPrintedAt;
    }

    public String getLastKitchenPrintedById() {
        return lastKitchenPrintedById;
    }

    public void setLastKitchenPrintedById(String lastKitchenPrintedById) {
        this.lastKitchenPrintedById = lastKitchenPrintedById;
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

    public Order getOrder() {
        return order;
    }

    public void setOrder(Order order) {
        this.order = order;
    }
}
