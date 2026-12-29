package com.inventoryerp.invoicing.domain;

import com.inventoryerp.shared.domain.DiscountSource;
import com.inventoryerp.shared.domain.DiscountType;
import com.inventoryerp.shared.domain.InvoicePaymentMode;
import com.inventoryerp.shared.domain.InvoiceSettlementStatus;
import com.inventoryerp.shared.domain.PaymentStatus;
import com.inventoryerp.shared.persistence.TenancyFilters;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.DynamicInsert;
import org.hibernate.annotations.DynamicUpdate;
import org.hibernate.annotations.Filter;
import org.hibernate.annotations.UpdateTimestamp;

/** Table {@code "Invoice"} (owned by module {@code invoicing}). */
@Entity
@Table(name = "Invoice")
@DynamicInsert
@DynamicUpdate
@Filter(name = TenancyFilters.TENANT, condition = TenancyFilters.TENANT_CONDITION, deduceAliasInjectionPoints = false)
public class Invoice {

    @Id
    @Column(name = "id", nullable = false)
    private String id;

    @Column(name = "organizationId", nullable = false)
    private String organizationId;

    @Column(name = "invoiceNumber", nullable = false)
    private String invoiceNumber;

    @Column(name = "provisionalNumber")
    private String provisionalNumber;

    @Column(name = "deviceId")
    private String deviceId;

    @Column(name = "orderId")
    private String orderId;

    @Column(name = "partnerId", nullable = false)
    private String partnerId;

    /** ADR-S113 (V887.10): the price list in force when a till sale was billed; null = none, or billed before it. */
    @Column(name = "pricelistId")
    private String pricelistId;

    @Column(name = "branchId")
    private String branchId;

    @Column(name = "cashSessionId")
    private String cashSessionId;

    @Column(name = "waiterId")
    private String waiterId;

    @Column(name = "tableId")
    private String tableId;

    @Column(name = "issueDate", nullable = false)
    private Instant issueDate;

    @Column(name = "businessDate")
    private LocalDate businessDate;

    @Column(name = "dueDate")
    private Instant dueDate;

    @Column(name = "currencyId")
    private String currencyId;

    @Column(name = "exchangeRate", nullable = false, precision = 18, scale = 8)
    private BigDecimal exchangeRate;

    @Column(name = "subtotal", nullable = false, precision = 20, scale = 6)
    private BigDecimal subtotal;

    @Column(name = "discountTotal", nullable = false, precision = 20, scale = 6)
    private BigDecimal discountTotal;

    @Column(name = "discountType", nullable = false)
    private DiscountType discountType;

    @Column(name = "discountValue", nullable = false, precision = 20, scale = 6)
    private BigDecimal discountValue;

    @Column(name = "discountSource", nullable = false)
    private DiscountSource discountSource;

    @Column(name = "discountReason")
    private String discountReason;

    @Column(name = "discountAppliedBy")
    private String discountAppliedBy;

    @Column(name = "discountApprovedBy")
    private String discountApprovedBy;

    @Column(name = "discountApprovedAt")
    private Instant discountApprovedAt;

    @Column(name = "taxAmount", nullable = false, precision = 20, scale = 6)
    private BigDecimal taxAmount;

    @Column(name = "totalAmount", nullable = false, precision = 20, scale = 6)
    private BigDecimal totalAmount;

    @Column(name = "amountPaid", nullable = false, precision = 20, scale = 6)
    private BigDecimal amountPaid;

    @Column(name = "amountResidual", nullable = false, precision = 20, scale = 6)
    private BigDecimal amountResidual;

    @Column(name = "amountTendered", precision = 20, scale = 6)
    private BigDecimal amountTendered;

    @Column(name = "amountRefunded", nullable = false, precision = 20, scale = 6)
    private BigDecimal amountRefunded;

    @Column(name = "refundedBy")
    private String refundedBy;

    @Column(name = "status", nullable = false)
    private InvoiceStatus status;

    @Column(name = "paymentStatus", nullable = false)
    private PaymentStatus paymentStatus;

    @Column(name = "paymentMode")
    private InvoicePaymentMode paymentMode;

    @Column(name = "settlementStatus", nullable = false)
    private InvoiceSettlementStatus settlementStatus;

    @Column(name = "paymentTermId")
    private String paymentTermId;

    @Version
    @Column(name = "version", nullable = false)
    private Integer version;

    @Column(name = "journalEntryId")
    private String journalEntryId;

    @Column(name = "receivableAccountId")
    private String receivableAccountId;

    @Column(name = "fiscalStatus")
    private String fiscalStatus;

    @Column(name = "fiscalCode")
    private String fiscalCode;

    @Column(name = "fiscalQr")
    private String fiscalQr;

    @Column(name = "fiscalizedAt")
    private Instant fiscalizedAt;

    @Column(name = "reference")
    private String reference;

    @Column(name = "notes")
    private String notes;

    @Column(name = "billPrintCount", nullable = false)
    private Integer billPrintCount;

    @Column(name = "billLastPrintedAt")
    private Instant billLastPrintedAt;

    @Column(name = "receiptPrintCount", nullable = false)
    private Integer receiptPrintCount;

    @Column(name = "receiptLastPrintedAt")
    private Instant receiptLastPrintedAt;

    @Column(name = "kotPrintCount", nullable = false)
    private Integer kotPrintCount;

    @Column(name = "lastPrintedById")
    private String lastPrintedById;

    @Column(name = "postedAt")
    private Instant postedAt;

    @Column(name = "postedBy")
    private String postedBy;

    @Column(name = "settledBy")
    private String settledBy;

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

    public String getInvoiceNumber() {
        return invoiceNumber;
    }

    public void setInvoiceNumber(String invoiceNumber) {
        this.invoiceNumber = invoiceNumber;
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

    public String getOrderId() {
        return orderId;
    }

    public void setOrderId(String orderId) {
        this.orderId = orderId;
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

    public String getWaiterId() {
        return waiterId;
    }

    public void setWaiterId(String waiterId) {
        this.waiterId = waiterId;
    }

    public String getTableId() {
        return tableId;
    }

    public void setTableId(String tableId) {
        this.tableId = tableId;
    }

    public Instant getIssueDate() {
        return issueDate;
    }

    public void setIssueDate(Instant issueDate) {
        this.issueDate = issueDate;
    }

    public LocalDate getBusinessDate() {
        return businessDate;
    }

    public void setBusinessDate(LocalDate businessDate) {
        this.businessDate = businessDate;
    }

    public Instant getDueDate() {
        return dueDate;
    }

    public void setDueDate(Instant dueDate) {
        this.dueDate = dueDate;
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

    public DiscountType getDiscountType() {
        return discountType;
    }

    public void setDiscountType(DiscountType discountType) {
        this.discountType = discountType;
    }

    public BigDecimal getDiscountValue() {
        return discountValue;
    }

    public void setDiscountValue(BigDecimal discountValue) {
        this.discountValue = discountValue;
    }

    public DiscountSource getDiscountSource() {
        return discountSource;
    }

    public void setDiscountSource(DiscountSource discountSource) {
        this.discountSource = discountSource;
    }

    public String getDiscountReason() {
        return discountReason;
    }

    public void setDiscountReason(String discountReason) {
        this.discountReason = discountReason;
    }

    public String getDiscountAppliedBy() {
        return discountAppliedBy;
    }

    public void setDiscountAppliedBy(String discountAppliedBy) {
        this.discountAppliedBy = discountAppliedBy;
    }

    public String getDiscountApprovedBy() {
        return discountApprovedBy;
    }

    public void setDiscountApprovedBy(String discountApprovedBy) {
        this.discountApprovedBy = discountApprovedBy;
    }

    public Instant getDiscountApprovedAt() {
        return discountApprovedAt;
    }

    public void setDiscountApprovedAt(Instant discountApprovedAt) {
        this.discountApprovedAt = discountApprovedAt;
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

    public BigDecimal getAmountPaid() {
        return amountPaid;
    }

    public void setAmountPaid(BigDecimal amountPaid) {
        this.amountPaid = amountPaid;
    }

    public BigDecimal getAmountResidual() {
        return amountResidual;
    }

    public void setAmountResidual(BigDecimal amountResidual) {
        this.amountResidual = amountResidual;
    }

    public BigDecimal getAmountTendered() {
        return amountTendered;
    }

    public void setAmountTendered(BigDecimal amountTendered) {
        this.amountTendered = amountTendered;
    }

    public BigDecimal getAmountRefunded() {
        return amountRefunded;
    }

    public void setAmountRefunded(BigDecimal amountRefunded) {
        this.amountRefunded = amountRefunded;
    }

    public String getRefundedBy() {
        return refundedBy;
    }

    public void setRefundedBy(String refundedBy) {
        this.refundedBy = refundedBy;
    }

    public InvoiceStatus getStatus() {
        return status;
    }

    public void setStatus(InvoiceStatus status) {
        this.status = status;
    }

    public PaymentStatus getPaymentStatus() {
        return paymentStatus;
    }

    public void setPaymentStatus(PaymentStatus paymentStatus) {
        this.paymentStatus = paymentStatus;
    }

    public InvoicePaymentMode getPaymentMode() {
        return paymentMode;
    }

    public void setPaymentMode(InvoicePaymentMode paymentMode) {
        this.paymentMode = paymentMode;
    }

    public InvoiceSettlementStatus getSettlementStatus() {
        return settlementStatus;
    }

    public void setSettlementStatus(InvoiceSettlementStatus settlementStatus) {
        this.settlementStatus = settlementStatus;
    }

    public String getPaymentTermId() {
        return paymentTermId;
    }

    public void setPaymentTermId(String paymentTermId) {
        this.paymentTermId = paymentTermId;
    }

    public Integer getVersion() {
        return version;
    }

    public void setVersion(Integer version) {
        this.version = version;
    }

    public String getJournalEntryId() {
        return journalEntryId;
    }

    public void setJournalEntryId(String journalEntryId) {
        this.journalEntryId = journalEntryId;
    }

    public String getReceivableAccountId() {
        return receivableAccountId;
    }

    public void setReceivableAccountId(String receivableAccountId) {
        this.receivableAccountId = receivableAccountId;
    }

    public String getFiscalStatus() {
        return fiscalStatus;
    }

    public void setFiscalStatus(String fiscalStatus) {
        this.fiscalStatus = fiscalStatus;
    }

    public String getFiscalCode() {
        return fiscalCode;
    }

    public void setFiscalCode(String fiscalCode) {
        this.fiscalCode = fiscalCode;
    }

    public String getFiscalQr() {
        return fiscalQr;
    }

    public void setFiscalQr(String fiscalQr) {
        this.fiscalQr = fiscalQr;
    }

    public Instant getFiscalizedAt() {
        return fiscalizedAt;
    }

    public void setFiscalizedAt(Instant fiscalizedAt) {
        this.fiscalizedAt = fiscalizedAt;
    }

    public String getReference() {
        return reference;
    }

    public void setReference(String reference) {
        this.reference = reference;
    }

    public String getNotes() {
        return notes;
    }

    public void setNotes(String notes) {
        this.notes = notes;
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

    public Integer getReceiptPrintCount() {
        return receiptPrintCount;
    }

    public void setReceiptPrintCount(Integer receiptPrintCount) {
        this.receiptPrintCount = receiptPrintCount;
    }

    public Instant getReceiptLastPrintedAt() {
        return receiptLastPrintedAt;
    }

    public void setReceiptLastPrintedAt(Instant receiptLastPrintedAt) {
        this.receiptLastPrintedAt = receiptLastPrintedAt;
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

    public String getSettledBy() {
        return settledBy;
    }

    public void setSettledBy(String settledBy) {
        this.settledBy = settledBy;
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
