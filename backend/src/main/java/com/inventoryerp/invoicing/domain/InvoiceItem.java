package com.inventoryerp.invoicing.domain;

import com.inventoryerp.shared.domain.DiscountSource;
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
import org.hibernate.type.SqlTypes;

/** Table {@code "InvoiceItem"} (owned by module {@code invoicing}). */
@Entity
@Table(name = "InvoiceItem")
@DynamicInsert
@DynamicUpdate
@Filter(name = TenancyFilters.TENANT, condition = TenancyFilters.TENANT_CONDITION, deduceAliasInjectionPoints = false)
public class InvoiceItem {

    @Column(name = "taxAccountId")
    private String taxAccountId;

    @Id
    @Column(name = "id", nullable = false)
    private String id;

    @Column(name = "organizationId", nullable = false)
    private String organizationId;

    @Column(name = "invoiceId", nullable = false)
    private String invoiceId;

    @Column(name = "productId")
    private String productId;

    @Column(name = "menuItemId")
    private String menuItemId;

    @Column(name = "variantId")
    private String variantId;

    @Column(name = "variantName")
    private String variantName;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "accompanimentOptionIds")
    private List<String> accompanimentOptionIds;

    @Column(name = "accountId")
    private String accountId;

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

    @Column(name = "discountSource", nullable = false)
    private DiscountSource discountSource;

    @Column(name = "discountAppliedBy")
    private String discountAppliedBy;

    @Column(name = "discountApprovedBy")
    private String discountApprovedBy;

    @Column(name = "discountApprovedAt")
    private Instant discountApprovedAt;

    @Column(name = "taxId")
    private String taxId;

    @Column(name = "taxInclusive", nullable = false)
    private Boolean taxInclusive;

    @Column(name = "subtotal", nullable = false, precision = 20, scale = 6)
    private BigDecimal subtotal;

    @Column(name = "taxAmount", nullable = false, precision = 20, scale = 6)
    private BigDecimal taxAmount;

    @Column(name = "total", nullable = false, precision = 20, scale = 6)
    private BigDecimal total;

    @Column(name = "refundedQty", nullable = false, precision = 20, scale = 6)
    private BigDecimal refundedQty;

    @Column(name = "lineNumber", nullable = false)
    private Integer lineNumber;

    @Column(name = "punchedById")
    private String punchedById;

    @Column(name = "punchedByName")
    private String punchedByName;

    @CreationTimestamp
    @Column(name = "createdAt", nullable = false)
    private Instant createdAt;

    /** Unit the line was entered in (V5 snapshot, ADR-S003). */
    @Column(name = "uomId")
    private String uomId;

    /** Base units per 1 line unit at the time the line was written (V5 snapshot, ADR-S003). */
    @Column(name = "uomFactor", precision = 20, scale = 10)
    private BigDecimal uomFactor;

    /** {@code null} = a sold item; {@code service_charge} = the POS service-charge line (V744, ADR-S099). */
    @Column(name = "lineKind")
    private String lineKind;

    /** The POS order line this line was billed from (V850); {@code null} on sales invoices and older POS bills. */
    @Column(name = "orderItemId")
    private String orderItemId;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "invoiceId", insertable = false, updatable = false)
    private Invoice invoice;
    @PrePersist
    void assignId() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
    }

    public String getTaxAccountId() {
        return taxAccountId;
    }

    public void setTaxAccountId(String taxAccountId) {
        this.taxAccountId = taxAccountId;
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

    public String getInvoiceId() {
        return invoiceId;
    }

    public void setInvoiceId(String invoiceId) {
        this.invoiceId = invoiceId;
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

    public List<String> getAccompanimentOptionIds() {
        return accompanimentOptionIds;
    }

    public void setAccompanimentOptionIds(List<String> accompanimentOptionIds) {
        this.accompanimentOptionIds = accompanimentOptionIds;
    }

    public String getAccountId() {
        return accountId;
    }

    public void setAccountId(String accountId) {
        this.accountId = accountId;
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

    public DiscountSource getDiscountSource() {
        return discountSource;
    }

    public void setDiscountSource(DiscountSource discountSource) {
        this.discountSource = discountSource;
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

    public BigDecimal getSubtotal() {
        return subtotal;
    }

    public void setSubtotal(BigDecimal subtotal) {
        this.subtotal = subtotal;
    }

    public BigDecimal getTaxAmount() {
        return taxAmount;
    }

    public void setTaxAmount(BigDecimal taxAmount) {
        this.taxAmount = taxAmount;
    }

    public BigDecimal getTotal() {
        return total;
    }

    public void setTotal(BigDecimal total) {
        this.total = total;
    }

    public BigDecimal getRefundedQty() {
        return refundedQty;
    }

    public void setRefundedQty(BigDecimal refundedQty) {
        this.refundedQty = refundedQty;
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

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Invoice getInvoice() {
        return invoice;
    }

    public void setInvoice(Invoice invoice) {
        this.invoice = invoice;
    }

    public String getUomId() {
        return uomId;
    }

    public void setUomId(String uomId) {
        this.uomId = uomId;
    }

    public BigDecimal getUomFactor() {
        return uomFactor;
    }

    public void setUomFactor(BigDecimal uomFactor) {
        this.uomFactor = uomFactor;
    }

    public String getLineKind() {
        return lineKind;
    }

    public void setLineKind(String lineKind) {
        this.lineKind = lineKind;
    }

    public String getOrderItemId() {
        return orderItemId;
    }

    public void setOrderItemId(String orderItemId) {
        this.orderItemId = orderItemId;
    }
}
