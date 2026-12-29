package com.inventoryerp.pos.domain;

import com.inventoryerp.shared.domain.DiscountSource;
import com.inventoryerp.shared.domain.DiscountType;
import com.inventoryerp.shared.persistence.TenancyFilters;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.DynamicInsert;
import org.hibernate.annotations.DynamicUpdate;
import org.hibernate.annotations.Filter;
import org.hibernate.annotations.UpdateTimestamp;

/** Table {@code "Order"} (owned by module {@code pos}). */
@Entity
@Table(name = "Order")
@DynamicInsert
@DynamicUpdate
@Filter(name = TenancyFilters.TENANT, condition = TenancyFilters.TENANT_CONDITION, deduceAliasInjectionPoints = false)
public class Order {

    @Column(name = "clientOperationKey")
    private String clientOperationKey;

    @Id
    @Column(name = "id", nullable = false)
    private String id;

    @Column(name = "organizationId", nullable = false)
    private String organizationId;

    @Column(name = "orderNumber", nullable = false)
    private String orderNumber;

    @Column(name = "orderType", nullable = false)
    private OrderType orderType;

    @Column(name = "status", nullable = false)
    private OrderStatus status;

    @Column(name = "transactionKind", nullable = false)
    private String transactionKind;

    @Column(name = "sourceDocumentType")
    private String sourceDocumentType;

    @Column(name = "sourceDocumentId")
    private String sourceDocumentId;

    @Column(name = "rentalAgreementId")
    private String rentalAgreementId;

    @Column(name = "repairOrderId")
    private String repairOrderId;

    @Column(name = "tableId")
    private String tableId;

    @Column(name = "partnerId")
    private String partnerId;

    /** ADR-S113 (V887.10): the price list chosen by hand for this sale; null = the automatic one. */
    @Column(name = "pricelistId")
    private String pricelistId;

    @Column(name = "paymentTermId")
    private String paymentTermId;

    @Column(name = "paymentMethod")
    private String paymentMethod;

    @Column(name = "waiterId")
    private String waiterId;

    @Column(name = "branchId")
    private String branchId;

    @Column(name = "cashSessionId")
    private String cashSessionId;

    @Column(name = "guestCount")
    private Integer guestCount;

    @Column(name = "notes")
    private String notes;

    @Column(name = "sortOrder", nullable = false)
    private Integer sortOrder;

    @Column(name = "invoiceId")
    private String invoiceId;

    @Version
    @Column(name = "version", nullable = false)
    private Integer version;

    @Column(name = "provisionalNumber")
    private String provisionalNumber;

    @Column(name = "deviceId")
    private String deviceId;

    @Column(name = "subtotal", nullable = false, precision = 20, scale = 6)
    private BigDecimal subtotal;

    @Column(name = "discountTotal", nullable = false, precision = 20, scale = 6)
    private BigDecimal discountTotal;

    @Column(name = "taxAmount", nullable = false, precision = 20, scale = 6)
    private BigDecimal taxAmount;

    @Column(name = "totalAmount", nullable = false, precision = 20, scale = 6)
    private BigDecimal totalAmount;

    @Column(name = "transactionDiscountPercent", nullable = false, precision = 9, scale = 4)
    private BigDecimal transactionDiscountPercent;

    @Column(name = "transactionDiscountType", nullable = false)
    private DiscountType transactionDiscountType;

    @Column(name = "transactionDiscountAmount", nullable = false, precision = 20, scale = 6)
    private BigDecimal transactionDiscountAmount;

    @Column(name = "discountReason")
    private String discountReason;

    @Column(name = "discountSource", nullable = false)
    private DiscountSource discountSource;

    @Column(name = "openedAt", nullable = false)
    private Instant openedAt;

    @Column(name = "closedAt")
    private Instant closedAt;

    @Column(name = "cancelledAt")
    private Instant cancelledAt;

    @Column(name = "cancelReason")
    private String cancelReason;

    @Column(name = "cancelledBy")
    private String cancelledBy;

    @Column(name = "kitchenStartedAt")
    private Instant kitchenStartedAt;

    @Column(name = "kitchenStartedBy")
    private String kitchenStartedBy;

    @Column(name = "kitchenCompletedAt")
    private Instant kitchenCompletedAt;

    @Column(name = "kitchenCompletedBy")
    private String kitchenCompletedBy;

    @Column(name = "billPrintCount", nullable = false)
    private Integer billPrintCount;

    @Column(name = "billLastPrintedAt")
    private Instant billLastPrintedAt;

    @Column(name = "kotPrintCount", nullable = false)
    private Integer kotPrintCount;

    @Column(name = "lastPrintedById")
    private String lastPrintedById;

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
    @PrePersist
    void assignId() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
    }

    public String getClientOperationKey() {
        return clientOperationKey;
    }

    public void setClientOperationKey(String clientOperationKey) {
        this.clientOperationKey = clientOperationKey;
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

    public String getOrderNumber() {
        return orderNumber;
    }

    public void setOrderNumber(String orderNumber) {
        this.orderNumber = orderNumber;
    }

    public OrderType getOrderType() {
        return orderType;
    }

    public void setOrderType(OrderType orderType) {
        this.orderType = orderType;
    }

    public OrderStatus getStatus() {
        return status;
    }

    public void setStatus(OrderStatus status) {
        this.status = status;
    }

    public String getTransactionKind() {
        return transactionKind;
    }

    public void setTransactionKind(String transactionKind) {
        this.transactionKind = transactionKind;
    }

    public String getSourceDocumentType() {
        return sourceDocumentType;
    }

    public void setSourceDocumentType(String sourceDocumentType) {
        this.sourceDocumentType = sourceDocumentType;
    }

    public String getSourceDocumentId() {
        return sourceDocumentId;
    }

    public void setSourceDocumentId(String sourceDocumentId) {
        this.sourceDocumentId = sourceDocumentId;
    }

    public String getRentalAgreementId() {
        return rentalAgreementId;
    }

    public void setRentalAgreementId(String rentalAgreementId) {
        this.rentalAgreementId = rentalAgreementId;
    }

    public String getRepairOrderId() {
        return repairOrderId;
    }

    public void setRepairOrderId(String repairOrderId) {
        this.repairOrderId = repairOrderId;
    }

    public String getTableId() {
        return tableId;
    }

    public void setTableId(String tableId) {
        this.tableId = tableId;
    }

    public String getPartnerId() {
        return partnerId;
    }

    public void setPartnerId(String partnerId) {
        this.partnerId = partnerId;
    }

    public String getPricelistId() {
        return pricelistId;
    }

    public void setPricelistId(String pricelistId) {
        this.pricelistId = pricelistId;
    }

    public String getPaymentTermId() {
        return paymentTermId;
    }

    public void setPaymentTermId(String paymentTermId) {
        this.paymentTermId = paymentTermId;
    }

    public String getPaymentMethod() {
        return paymentMethod;
    }

    public void setPaymentMethod(String paymentMethod) {
        this.paymentMethod = paymentMethod;
    }

    public String getWaiterId() {
        return waiterId;
    }

    public void setWaiterId(String waiterId) {
        this.waiterId = waiterId;
    }

    public String getBranchId() {
        return branchId;
    }

    public void setBranchId(String branchId) {
        this.branchId = branchId;
    }

    public String getCashSessionId() {
        return cashSessionId;
    }

    public void setCashSessionId(String cashSessionId) {
        this.cashSessionId = cashSessionId;
    }

    public Integer getGuestCount() {
        return guestCount;
    }

    public void setGuestCount(Integer guestCount) {
        this.guestCount = guestCount;
    }

    public String getNotes() {
        return notes;
    }

    public void setNotes(String notes) {
        this.notes = notes;
    }

    public Integer getSortOrder() {
        return sortOrder;
    }

    public void setSortOrder(Integer sortOrder) {
        this.sortOrder = sortOrder;
    }

    public String getInvoiceId() {
        return invoiceId;
    }

    public void setInvoiceId(String invoiceId) {
        this.invoiceId = invoiceId;
    }

    public Integer getVersion() {
        return version;
    }

    public void setVersion(Integer version) {
        this.version = version;
    }

    public String getProvisionalNumber() {
        return provisionalNumber;
    }

    public void setProvisionalNumber(String provisionalNumber) {
        this.provisionalNumber = provisionalNumber;
    }

    public String getDeviceId() {
        return deviceId;
    }

    public void setDeviceId(String deviceId) {
        this.deviceId = deviceId;
    }

    public BigDecimal getSubtotal() {
        return subtotal;
    }

    public void setSubtotal(BigDecimal subtotal) {
        this.subtotal = subtotal;
    }

    public BigDecimal getDiscountTotal() {
        return discountTotal;
    }

    public void setDiscountTotal(BigDecimal discountTotal) {
        this.discountTotal = discountTotal;
    }

    public BigDecimal getTaxAmount() {
        return taxAmount;
    }

    public void setTaxAmount(BigDecimal taxAmount) {
        this.taxAmount = taxAmount;
    }

    public BigDecimal getTotalAmount() {
        return totalAmount;
    }

    public void setTotalAmount(BigDecimal totalAmount) {
        this.totalAmount = totalAmount;
    }

    public BigDecimal getTransactionDiscountPercent() {
        return transactionDiscountPercent;
    }

    public void setTransactionDiscountPercent(BigDecimal transactionDiscountPercent) {
        this.transactionDiscountPercent = transactionDiscountPercent;
    }

    public DiscountType getTransactionDiscountType() {
        return transactionDiscountType;
    }

    public void setTransactionDiscountType(DiscountType transactionDiscountType) {
        this.transactionDiscountType = transactionDiscountType;
    }

    public BigDecimal getTransactionDiscountAmount() {
        return transactionDiscountAmount;
    }

    public void setTransactionDiscountAmount(BigDecimal transactionDiscountAmount) {
        this.transactionDiscountAmount = transactionDiscountAmount;
    }

    public String getDiscountReason() {
        return discountReason;
    }

    public void setDiscountReason(String discountReason) {
        this.discountReason = discountReason;
    }

    public DiscountSource getDiscountSource() {
        return discountSource;
    }

    public void setDiscountSource(DiscountSource discountSource) {
        this.discountSource = discountSource;
    }

    public Instant getOpenedAt() {
        return openedAt;
    }

    public void setOpenedAt(Instant openedAt) {
        this.openedAt = openedAt;
    }

    public Instant getClosedAt() {
        return closedAt;
    }

    public void setClosedAt(Instant closedAt) {
        this.closedAt = closedAt;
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

    public String getCancelledBy() {
        return cancelledBy;
    }

    public void setCancelledBy(String cancelledBy) {
        this.cancelledBy = cancelledBy;
    }

    public Instant getKitchenStartedAt() {
        return kitchenStartedAt;
    }

    public void setKitchenStartedAt(Instant kitchenStartedAt) {
        this.kitchenStartedAt = kitchenStartedAt;
    }

    public String getKitchenStartedBy() {
        return kitchenStartedBy;
    }

    public void setKitchenStartedBy(String kitchenStartedBy) {
        this.kitchenStartedBy = kitchenStartedBy;
    }

    public Instant getKitchenCompletedAt() {
        return kitchenCompletedAt;
    }

    public void setKitchenCompletedAt(Instant kitchenCompletedAt) {
        this.kitchenCompletedAt = kitchenCompletedAt;
    }

    public String getKitchenCompletedBy() {
        return kitchenCompletedBy;
    }

    public void setKitchenCompletedBy(String kitchenCompletedBy) {
        this.kitchenCompletedBy = kitchenCompletedBy;
    }

    public Integer getBillPrintCount() {
        return billPrintCount;
    }

    public void setBillPrintCount(Integer billPrintCount) {
        this.billPrintCount = billPrintCount;
    }

    public Instant getBillLastPrintedAt() {
        return billLastPrintedAt;
    }

    public void setBillLastPrintedAt(Instant billLastPrintedAt) {
        this.billLastPrintedAt = billLastPrintedAt;
    }

    public Integer getKotPrintCount() {
        return kotPrintCount;
    }

    public void setKotPrintCount(Integer kotPrintCount) {
        this.kotPrintCount = kotPrintCount;
    }

    public String getLastPrintedById() {
        return lastPrintedById;
    }

    public void setLastPrintedById(String lastPrintedById) {
        this.lastPrintedById = lastPrintedById;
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
}
