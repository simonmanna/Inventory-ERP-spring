package com.inventoryerp.core.domain;

import com.inventoryerp.shared.domain.RentalRatePeriod;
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

/** Table {@code "Product"} (owned by module {@code core}). */
@Entity
@Table(name = "Product")
@DynamicInsert
@DynamicUpdate
@Filter(name = TenancyFilters.TENANT, condition = TenancyFilters.TENANT_CONDITION, deduceAliasInjectionPoints = false)
@Filter(name = TenancyFilters.SOFT_DELETE, condition = TenancyFilters.SOFT_DELETE_CONDITION, deduceAliasInjectionPoints = false)
public class Product {

    @Id
    @Column(name = "id", nullable = false)
    private String id;

    @Column(name = "organizationId", nullable = false)
    private String organizationId;

    @Column(name = "code", nullable = false)
    private String code;

    @Column(name = "sku")
    private String sku;

    @Column(name = "barcode")
    private String barcode;

    @Column(name = "name", nullable = false)
    private String name;

    @Column(name = "description")
    private String description;

    @Column(name = "image")
    private String image;

    @Column(name = "productType", nullable = false)
    private ProductType productType;

    @Column(name = "costingMethod", nullable = false)
    private CostingMethod costingMethod;

    @Column(name = "categoryId")
    private String categoryId;

    @Column(name = "brandId")
    private String brandId;

    @Column(name = "supplierId")
    private String supplierId;

    @Column(name = "uomId")
    private String uomId;

    @Column(name = "purchaseUomId")
    private String purchaseUomId;

    @Column(name = "uomConversion", nullable = false, precision = 18, scale = 6)
    private BigDecimal uomConversion;

    @Column(name = "salesUomId")
    private String salesUomId;

    @Column(name = "recipeUomId")
    private String recipeUomId;

    @Column(name = "productionUomId")
    private String productionUomId;

    @Column(name = "manufacturingRole")
    private ManufacturingRole manufacturingRole;

    @Column(name = "allowFractionalSale", nullable = false)
    private Boolean allowFractionalSale;

    @Column(name = "minSaleQty", precision = 20, scale = 6)
    private BigDecimal minSaleQty;

    @Column(name = "maxSaleQty", precision = 20, scale = 6)
    private BigDecimal maxSaleQty;

    @Column(name = "taxId")
    private String taxId;

    @Column(name = "salesPrice", precision = 18, scale = 6)
    private BigDecimal salesPrice;

    @Column(name = "costPrice", precision = 18, scale = 6)
    private BigDecimal costPrice;

    @Column(name = "trackInventory", nullable = false)
    private Boolean trackInventory;

    @Column(name = "batchTracking", nullable = false)
    private Boolean batchTracking;

    @Column(name = "expiryTracking", nullable = false)
    private Boolean expiryTracking;

    @Column(name = "serialTracking", nullable = false)
    private Boolean serialTracking;

    @Column(name = "pickingStrategy", nullable = false)
    private PickingStrategy pickingStrategy;

    @Column(name = "hasVariants", nullable = false)
    private Boolean hasVariants;

    @Column(name = "incomeAccountOverrideId")
    private String incomeAccountOverrideId;

    @Column(name = "expenseAccountOverrideId")
    private String expenseAccountOverrideId;

    @Column(name = "inventoryAccountOverrideId")
    private String inventoryAccountOverrideId;

    @Column(name = "cogsAccountOverrideId")
    private String cogsAccountOverrideId;

    @Column(name = "shrinkageAccountOverrideId")
    private String shrinkageAccountOverrideId;

    @Column(name = "damageAccountOverrideId")
    private String damageAccountOverrideId;

    @Column(name = "expiryAccountOverrideId")
    private String expiryAccountOverrideId;

    @Column(name = "varianceGainAccountOverrideId")
    private String varianceGainAccountOverrideId;

    @Column(name = "reorderQty", nullable = false, precision = 20, scale = 6)
    private BigDecimal reorderQty;

    @Column(name = "station", nullable = false)
    private String station;

    @Column(name = "minQuantity", nullable = false, precision = 20, scale = 6)
    private BigDecimal minQuantity;

    @Column(name = "maxQuantity", nullable = false, precision = 20, scale = 6)
    private BigDecimal maxQuantity;

    @Column(name = "stockPolicy", nullable = false)
    private PosStockPolicy stockPolicy;

    @Column(name = "taxInclusive", nullable = false)
    private Boolean taxInclusive;

    @Column(name = "measurementMethod", nullable = false)
    private MeasurementMethod measurementMethod;

    @Column(name = "containerVolumeMl", precision = 20, scale = 6)
    private BigDecimal containerVolumeMl;

    @Column(name = "weight", precision = 20, scale = 6)
    private BigDecimal weight;

    @Column(name = "volume", precision = 20, scale = 6)
    private BigDecimal volume;

    @Column(name = "emptyBottleWeightG", precision = 20, scale = 6)
    private BigDecimal emptyBottleWeightG;

    @Column(name = "actualEmptyWeightG", precision = 20, scale = 6)
    private BigDecimal actualEmptyWeightG;

    @Column(name = "fullBottleWeightG", precision = 20, scale = 6)
    private BigDecimal fullBottleWeightG;

    @Column(name = "liquidWeightG", precision = 20, scale = 6)
    private BigDecimal liquidWeightG;

    @Column(name = "conversionFactorMlPerG", precision = 20, scale = 10)
    private BigDecimal conversionFactorMlPerG;

    @Column(name = "standardPourMl", precision = 20, scale = 6)
    private BigDecimal standardPourMl;

    /** Double-shot size (ml); null = twice {@link #standardPourMl} (V7, ADR-S004). */
    @Column(name = "doublePourMl", precision = 20, scale = 6)
    private BigDecimal doublePourMl;

    @Column(name = "allowPartialBottle", nullable = false)
    private Boolean allowPartialBottle;

    @Column(name = "varianceToleranceG", precision = 20, scale = 6)
    private BigDecimal varianceToleranceG;

    @Column(name = "isRentable", nullable = false)
    private Boolean isRentable;

    /** ADR-S060: false takes the product off quotations, orders, invoices and deliveries; stock is untouched. */
    @Column(name = "canBeSold", nullable = false)
    private Boolean canBeSold = true;

    /** Place in product lists and pickers, lowest first; null comes after the numbered products, by name. */
    @Column(name = "viewOrder")
    private Integer viewOrder;

    /** The till asks which unit is sold (one piece, a packet, a carton) when the product is tapped. */
    @Column(name = "askUnitAtTill", nullable = false)
    private Boolean askUnitAtTill = false;

    @Column(name = "rentalIsPooled", nullable = false)
    private Boolean rentalIsPooled;

    @Column(name = "rentalDepositAmount", precision = 20, scale = 6)
    private BigDecimal rentalDepositAmount;

    @Column(name = "rentalReplacementCost", precision = 20, scale = 6)
    private BigDecimal rentalReplacementCost;

    @Column(name = "rentalLateFeePerPeriod", precision = 20, scale = 6)
    private BigDecimal rentalLateFeePerPeriod;

    @Column(name = "rentalDefaultPeriod")
    private RentalRatePeriod rentalDefaultPeriod;

    @Column(name = "rentalMinPeriods")
    private Integer rentalMinPeriods;

    @Column(name = "rentalMaxPeriods")
    private Integer rentalMaxPeriods;

    @Column(name = "rentalBufferDays", nullable = false)
    private Integer rentalBufferDays;

    @Column(name = "rentalRequiresCleaning", nullable = false)
    private Boolean rentalRequiresCleaning;

    @Column(name = "isActive", nullable = false)
    private Boolean isActive;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "customFields", nullable = false)
    private String customFields;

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
    @JoinColumn(name = "categoryId", insertable = false, updatable = false)
    private ProductCategory category;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "brandId", insertable = false, updatable = false)
    private Brand brand;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "supplierId", insertable = false, updatable = false)
    private Partner supplier;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "uomId", insertable = false, updatable = false)
    private UnitOfMeasure uom;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "purchaseUomId", insertable = false, updatable = false)
    private UnitOfMeasure purchaseUom;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "salesUomId", insertable = false, updatable = false)
    private UnitOfMeasure salesUom;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "recipeUomId", insertable = false, updatable = false)
    private UnitOfMeasure recipeUom;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "productionUomId", insertable = false, updatable = false)
    private UnitOfMeasure productionUom;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "taxId", insertable = false, updatable = false)
    private Tax tax;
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

    public String getCode() {
        return code;
    }

    public void setCode(String code) {
        this.code = code;
    }

    public String getSku() {
        return sku;
    }

    public void setSku(String sku) {
        this.sku = sku;
    }

    public String getBarcode() {
        return barcode;
    }

    public void setBarcode(String barcode) {
        this.barcode = barcode;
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

    public String getImage() {
        return image;
    }

    public void setImage(String image) {
        this.image = image;
    }

    public ProductType getProductType() {
        return productType;
    }

    public void setProductType(ProductType productType) {
        this.productType = productType;
    }

    public CostingMethod getCostingMethod() {
        return costingMethod;
    }

    public void setCostingMethod(CostingMethod costingMethod) {
        this.costingMethod = costingMethod;
    }

    public String getCategoryId() {
        return categoryId;
    }

    public void setCategoryId(String categoryId) {
        this.categoryId = categoryId;
    }

    public String getBrandId() {
        return brandId;
    }

    public void setBrandId(String brandId) {
        this.brandId = brandId;
    }

    public String getSupplierId() {
        return supplierId;
    }

    public void setSupplierId(String supplierId) {
        this.supplierId = supplierId;
    }

    public String getUomId() {
        return uomId;
    }

    public void setUomId(String uomId) {
        this.uomId = uomId;
    }

    public String getPurchaseUomId() {
        return purchaseUomId;
    }

    public void setPurchaseUomId(String purchaseUomId) {
        this.purchaseUomId = purchaseUomId;
    }

    public BigDecimal getUomConversion() {
        return uomConversion;
    }

    public void setUomConversion(BigDecimal uomConversion) {
        this.uomConversion = uomConversion;
    }

    public String getSalesUomId() {
        return salesUomId;
    }

    public void setSalesUomId(String salesUomId) {
        this.salesUomId = salesUomId;
    }

    public String getRecipeUomId() {
        return recipeUomId;
    }

    public void setRecipeUomId(String recipeUomId) {
        this.recipeUomId = recipeUomId;
    }

    public String getProductionUomId() {
        return productionUomId;
    }

    public void setProductionUomId(String productionUomId) {
        this.productionUomId = productionUomId;
    }

    public ManufacturingRole getManufacturingRole() {
        return manufacturingRole;
    }

    public void setManufacturingRole(ManufacturingRole manufacturingRole) {
        this.manufacturingRole = manufacturingRole;
    }

    public Boolean getAllowFractionalSale() {
        return allowFractionalSale;
    }

    public void setAllowFractionalSale(Boolean allowFractionalSale) {
        this.allowFractionalSale = allowFractionalSale;
    }

    public BigDecimal getMinSaleQty() {
        return minSaleQty;
    }

    public void setMinSaleQty(BigDecimal minSaleQty) {
        this.minSaleQty = minSaleQty;
    }

    public BigDecimal getMaxSaleQty() {
        return maxSaleQty;
    }

    public void setMaxSaleQty(BigDecimal maxSaleQty) {
        this.maxSaleQty = maxSaleQty;
    }

    public String getTaxId() {
        return taxId;
    }

    public void setTaxId(String taxId) {
        this.taxId = taxId;
    }

    public BigDecimal getSalesPrice() {
        return salesPrice;
    }

    public void setSalesPrice(BigDecimal salesPrice) {
        this.salesPrice = salesPrice;
    }

    public BigDecimal getCostPrice() {
        return costPrice;
    }

    public void setCostPrice(BigDecimal costPrice) {
        this.costPrice = costPrice;
    }

    public Boolean getTrackInventory() {
        return trackInventory;
    }

    public void setTrackInventory(Boolean trackInventory) {
        this.trackInventory = trackInventory;
    }

    public Boolean getBatchTracking() {
        return batchTracking;
    }

    public void setBatchTracking(Boolean batchTracking) {
        this.batchTracking = batchTracking;
    }

    public Boolean getExpiryTracking() {
        return expiryTracking;
    }

    public void setExpiryTracking(Boolean expiryTracking) {
        this.expiryTracking = expiryTracking;
    }

    public Boolean getSerialTracking() {
        return serialTracking;
    }

    public void setSerialTracking(Boolean serialTracking) {
        this.serialTracking = serialTracking;
    }

    public PickingStrategy getPickingStrategy() {
        return pickingStrategy;
    }

    public void setPickingStrategy(PickingStrategy pickingStrategy) {
        this.pickingStrategy = pickingStrategy;
    }

    public Boolean getHasVariants() {
        return hasVariants;
    }

    public void setHasVariants(Boolean hasVariants) {
        this.hasVariants = hasVariants;
    }

    public String getIncomeAccountOverrideId() {
        return incomeAccountOverrideId;
    }

    public void setIncomeAccountOverrideId(String incomeAccountOverrideId) {
        this.incomeAccountOverrideId = incomeAccountOverrideId;
    }

    public String getExpenseAccountOverrideId() {
        return expenseAccountOverrideId;
    }

    public void setExpenseAccountOverrideId(String expenseAccountOverrideId) {
        this.expenseAccountOverrideId = expenseAccountOverrideId;
    }

    public String getInventoryAccountOverrideId() {
        return inventoryAccountOverrideId;
    }

    public void setInventoryAccountOverrideId(String inventoryAccountOverrideId) {
        this.inventoryAccountOverrideId = inventoryAccountOverrideId;
    }

    public String getCogsAccountOverrideId() {
        return cogsAccountOverrideId;
    }

    public void setCogsAccountOverrideId(String cogsAccountOverrideId) {
        this.cogsAccountOverrideId = cogsAccountOverrideId;
    }

    public String getShrinkageAccountOverrideId() {
        return shrinkageAccountOverrideId;
    }

    public void setShrinkageAccountOverrideId(String shrinkageAccountOverrideId) {
        this.shrinkageAccountOverrideId = shrinkageAccountOverrideId;
    }

    public String getDamageAccountOverrideId() {
        return damageAccountOverrideId;
    }

    public void setDamageAccountOverrideId(String damageAccountOverrideId) {
        this.damageAccountOverrideId = damageAccountOverrideId;
    }

    public String getExpiryAccountOverrideId() {
        return expiryAccountOverrideId;
    }

    public void setExpiryAccountOverrideId(String expiryAccountOverrideId) {
        this.expiryAccountOverrideId = expiryAccountOverrideId;
    }

    public String getVarianceGainAccountOverrideId() {
        return varianceGainAccountOverrideId;
    }

    public void setVarianceGainAccountOverrideId(String varianceGainAccountOverrideId) {
        this.varianceGainAccountOverrideId = varianceGainAccountOverrideId;
    }

    public BigDecimal getReorderQty() {
        return reorderQty;
    }

    public void setReorderQty(BigDecimal reorderQty) {
        this.reorderQty = reorderQty;
    }

    public String getStation() {
        return station;
    }

    public void setStation(String station) {
        this.station = station;
    }

    public BigDecimal getMinQuantity() {
        return minQuantity;
    }

    public void setMinQuantity(BigDecimal minQuantity) {
        this.minQuantity = minQuantity;
    }

    public BigDecimal getMaxQuantity() {
        return maxQuantity;
    }

    public void setMaxQuantity(BigDecimal maxQuantity) {
        this.maxQuantity = maxQuantity;
    }

    public PosStockPolicy getStockPolicy() {
        return stockPolicy;
    }

    public void setStockPolicy(PosStockPolicy stockPolicy) {
        this.stockPolicy = stockPolicy;
    }

    public Boolean getTaxInclusive() {
        return taxInclusive;
    }

    public void setTaxInclusive(Boolean taxInclusive) {
        this.taxInclusive = taxInclusive;
    }

    public MeasurementMethod getMeasurementMethod() {
        return measurementMethod;
    }

    public void setMeasurementMethod(MeasurementMethod measurementMethod) {
        this.measurementMethod = measurementMethod;
    }

    public BigDecimal getContainerVolumeMl() {
        return containerVolumeMl;
    }

    public void setContainerVolumeMl(BigDecimal containerVolumeMl) {
        this.containerVolumeMl = containerVolumeMl;
    }

    public BigDecimal getEmptyBottleWeightG() {
        return emptyBottleWeightG;
    }

    public void setEmptyBottleWeightG(BigDecimal emptyBottleWeightG) {
        this.emptyBottleWeightG = emptyBottleWeightG;
    }

    public BigDecimal getActualEmptyWeightG() {
        return actualEmptyWeightG;
    }

    public void setActualEmptyWeightG(BigDecimal actualEmptyWeightG) {
        this.actualEmptyWeightG = actualEmptyWeightG;
    }

    public BigDecimal getFullBottleWeightG() {
        return fullBottleWeightG;
    }

    public void setFullBottleWeightG(BigDecimal fullBottleWeightG) {
        this.fullBottleWeightG = fullBottleWeightG;
    }

    public BigDecimal getLiquidWeightG() {
        return liquidWeightG;
    }

    public void setLiquidWeightG(BigDecimal liquidWeightG) {
        this.liquidWeightG = liquidWeightG;
    }

    public BigDecimal getConversionFactorMlPerG() {
        return conversionFactorMlPerG;
    }

    public void setConversionFactorMlPerG(BigDecimal conversionFactorMlPerG) {
        this.conversionFactorMlPerG = conversionFactorMlPerG;
    }

    public BigDecimal getStandardPourMl() {
        return standardPourMl;
    }

    public void setStandardPourMl(BigDecimal standardPourMl) {
        this.standardPourMl = standardPourMl;
    }

    public BigDecimal getDoublePourMl() {
        return doublePourMl;
    }

    public void setDoublePourMl(BigDecimal doublePourMl) {
        this.doublePourMl = doublePourMl;
    }

    public Boolean getAllowPartialBottle() {
        return allowPartialBottle;
    }

    public void setAllowPartialBottle(Boolean allowPartialBottle) {
        this.allowPartialBottle = allowPartialBottle;
    }

    public BigDecimal getVarianceToleranceG() {
        return varianceToleranceG;
    }

    public void setVarianceToleranceG(BigDecimal varianceToleranceG) {
        this.varianceToleranceG = varianceToleranceG;
    }

    public Integer getViewOrder() {
        return viewOrder;
    }

    public void setViewOrder(Integer viewOrder) {
        this.viewOrder = viewOrder;
    }

    public Boolean getAskUnitAtTill() {
        return askUnitAtTill;
    }

    public void setAskUnitAtTill(Boolean askUnitAtTill) {
        this.askUnitAtTill = askUnitAtTill;
    }

    public Boolean getCanBeSold() {
        return canBeSold;
    }

    public void setCanBeSold(Boolean canBeSold) {
        this.canBeSold = canBeSold;
    }

    public Boolean getIsRentable() {
        return isRentable;
    }

    public void setIsRentable(Boolean isRentable) {
        this.isRentable = isRentable;
    }

    public Boolean getRentalIsPooled() {
        return rentalIsPooled;
    }

    public void setRentalIsPooled(Boolean rentalIsPooled) {
        this.rentalIsPooled = rentalIsPooled;
    }

    public BigDecimal getRentalDepositAmount() {
        return rentalDepositAmount;
    }

    public void setRentalDepositAmount(BigDecimal rentalDepositAmount) {
        this.rentalDepositAmount = rentalDepositAmount;
    }

    public BigDecimal getRentalReplacementCost() {
        return rentalReplacementCost;
    }

    public void setRentalReplacementCost(BigDecimal rentalReplacementCost) {
        this.rentalReplacementCost = rentalReplacementCost;
    }

    public BigDecimal getRentalLateFeePerPeriod() {
        return rentalLateFeePerPeriod;
    }

    public void setRentalLateFeePerPeriod(BigDecimal rentalLateFeePerPeriod) {
        this.rentalLateFeePerPeriod = rentalLateFeePerPeriod;
    }

    public RentalRatePeriod getRentalDefaultPeriod() {
        return rentalDefaultPeriod;
    }

    public void setRentalDefaultPeriod(RentalRatePeriod rentalDefaultPeriod) {
        this.rentalDefaultPeriod = rentalDefaultPeriod;
    }

    public Integer getRentalMinPeriods() {
        return rentalMinPeriods;
    }

    public void setRentalMinPeriods(Integer rentalMinPeriods) {
        this.rentalMinPeriods = rentalMinPeriods;
    }

    public Integer getRentalMaxPeriods() {
        return rentalMaxPeriods;
    }

    public void setRentalMaxPeriods(Integer rentalMaxPeriods) {
        this.rentalMaxPeriods = rentalMaxPeriods;
    }

    public Integer getRentalBufferDays() {
        return rentalBufferDays;
    }

    public void setRentalBufferDays(Integer rentalBufferDays) {
        this.rentalBufferDays = rentalBufferDays;
    }

    public Boolean getRentalRequiresCleaning() {
        return rentalRequiresCleaning;
    }

    public void setRentalRequiresCleaning(Boolean rentalRequiresCleaning) {
        this.rentalRequiresCleaning = rentalRequiresCleaning;
    }

    public Boolean getIsActive() {
        return isActive;
    }

    public void setIsActive(Boolean isActive) {
        this.isActive = isActive;
    }

    public String getCustomFields() {
        return customFields;
    }

    public void setCustomFields(String customFields) {
        this.customFields = customFields;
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

    public ProductCategory getCategory() {
        return category;
    }

    public void setCategory(ProductCategory category) {
        this.category = category;
    }

    public Brand getBrand() {
        return brand;
    }

    public void setBrand(Brand brand) {
        this.brand = brand;
    }

    public Partner getSupplier() {
        return supplier;
    }

    public void setSupplier(Partner supplier) {
        this.supplier = supplier;
    }

    public UnitOfMeasure getUom() {
        return uom;
    }

    public void setUom(UnitOfMeasure uom) {
        this.uom = uom;
    }

    public UnitOfMeasure getPurchaseUom() {
        return purchaseUom;
    }

    public void setPurchaseUom(UnitOfMeasure purchaseUom) {
        this.purchaseUom = purchaseUom;
    }

    public UnitOfMeasure getSalesUom() {
        return salesUom;
    }

    public void setSalesUom(UnitOfMeasure salesUom) {
        this.salesUom = salesUom;
    }

    public UnitOfMeasure getRecipeUom() {
        return recipeUom;
    }

    public void setRecipeUom(UnitOfMeasure recipeUom) {
        this.recipeUom = recipeUom;
    }

    public UnitOfMeasure getProductionUom() {
        return productionUom;
    }

    public void setProductionUom(UnitOfMeasure productionUom) {
        this.productionUom = productionUom;
    }

    public Tax getTax() {
        return tax;
    }

    public void setTax(Tax tax) {
        this.tax = tax;
    }

    public BigDecimal getWeight() {
        return weight;
    }

    public void setWeight(BigDecimal weight) {
        this.weight = weight;
    }

    public BigDecimal getVolume() {
        return volume;
    }

    public void setVolume(BigDecimal volume) {
        this.volume = volume;
    }
}
