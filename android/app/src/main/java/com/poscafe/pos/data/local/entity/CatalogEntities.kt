package com.poscafe.pos.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Local mirror of the server catalog, populated by /sync/pull. The device is
 * read-only over these — the server always wins (conflict rule: catalog =
 * server-authoritative). Aggregate children are flattened into rows keyed by
 * their server uuid, so a re-pulled MenuItem aggregate replaces them wholesale.
 */
@Entity(tableName = "menu_categories")
data class MenuCategoryEntity(
    @PrimaryKey val id: String,
    val name: String,
    val sortOrder: Int,
    val isActive: Boolean,
)

@Entity(tableName = "menu_items")
data class MenuItemEntity(
    @PrimaryKey val id: String,
    val code: String?,
    val name: String,
    val description: String?,
    val categoryId: String?,
    /** Server `MenuItem.basePrice`, MAJOR units (same as variants/modifiers).
     *  Column name kept from when it was wrongly converted from MINOR. */
    val basePriceMajor: Double?,
    val taxId: String?,
    val image: String?,
    val isAvailable: Boolean,
    val displayOrder: Int,
)

@Entity(tableName = "menu_item_variants")
data class MenuItemVariantEntity(
    @PrimaryKey val id: String,
    val menuItemId: String,
    val name: String,
    /** Absolute price replacing the base price when selected (MAJOR units). */
    val price: Double,
    val sortOrder: Int,
    val isActive: Boolean,
)

@Entity(tableName = "modifier_groups")
data class ModifierGroupEntity(
    @PrimaryKey val id: String,
    val name: String,
    /** ADD_ON (paid extras) or MODIFIER (prep instructions). */
    val groupType: String,
    val minSelect: Int,
    val maxSelect: Int,
    val sortOrder: Int,
    val isActive: Boolean,
)

@Entity(tableName = "modifiers")
data class ModifierEntity(
    @PrimaryKey val id: String,
    val groupId: String,
    val name: String,
    val kitchenPrintName: String?,
    /** Signed price delta (MAJOR units). */
    val priceDelta: Double,
    val isDefault: Boolean,
    val sortOrder: Int,
    val isActive: Boolean,
)

/** Join: which modifier groups apply to a menu item. */
@Entity(tableName = "menu_item_modifier_groups", primaryKeys = ["menuItemId", "modifierGroupId"])
data class MenuItemModifierGroupEntity(
    val menuItemId: String,
    val modifierGroupId: String,
    val sortOrder: Int,
)

@Entity(tableName = "accompaniment_groups")
data class AccompanimentGroupEntity(
    @PrimaryKey val id: String,
    val name: String,
    val isRequired: Boolean,
    val minSelect: Int,
    val maxSelect: Int,
    val sortOrder: Int,
    val isActive: Boolean,
)

@Entity(tableName = "accompaniment_options")
data class AccompanimentOptionEntity(
    @PrimaryKey val id: String,
    val groupId: String,
    val name: String,
    /** 0 = included; >0 = upcharge (MAJOR units). */
    val priceImpact: Double,
    val isDefault: Boolean,
    val sortOrder: Int,
    val isActive: Boolean,
)

@Entity(tableName = "menu_item_accompaniment_groups", primaryKeys = ["menuItemId", "accompanimentGroupId"])
data class MenuItemAccompanimentGroupEntity(
    val menuItemId: String,
    val accompanimentGroupId: String,
    val sortOrder: Int,
)

@Entity(tableName = "taxes")
data class TaxEntity(
    @PrimaryKey val id: String,
    val name: String,
    /** Percent, e.g. 18.0 for VAT 18%. */
    val rate: Double,
    val isActive: Boolean,
    /** Server `Tax.isInclusive`: the price already contains this tax (the server decides by the tax row). */
    val isInclusive: Boolean = false,
)

@Entity(tableName = "pos_tables")
data class PosTableEntity(
    @PrimaryKey val id: String,
    val number: String,
    val name: String?,
    val status: String,
    val sortOrder: Int,
)

@Entity(tableName = "cash_registers")
data class CashRegisterEntity(
    @PrimaryKey val id: String,
    val code: String,
    val name: String?,
    /** Deactivated registers stay for history but drop out of the open-session picker. */
    val isActive: Boolean = true,
    val sortOrder: Int = 0,
    /** The register's drawer cash account (server-owned; from the pull). */
    val defaultAccountId: String? = null,
    /** Inventory location this register sells from (server-owned). */
    val locationId: String? = null,
)

/**
 * Staff for OFFLINE PIN login. Only the bcrypt pinHash ever reaches the
 * device (never password hashes); the whole DB is SQLCipher-encrypted with a
 * Keystore-held key, and a revoked device wipes on next server contact.
 */
@Entity(tableName = "staff")
data class StaffEntity(
    @PrimaryKey val id: String,
    val firstName: String,
    val lastName: String?,
    val email: String,
    val pinHash: String?,
    val permissions: String, // comma-joined
    val isActive: Boolean,
)

@Entity(tableName = "settings")
data class SettingEntity(
    @PrimaryKey val key: String,
    val valueJson: String,
)

/**
 * Retail product entity synced from server products scope. Indexed on the scanned codes (v16): a till with tens of
 * thousands of products looks a barcode up on every scan.
 */
@Entity(tableName = "products", indices = [Index("barcode"), Index("sku")])
data class ProductEntity(
    @PrimaryKey val id: String,
    val code: String?,
    val sku: String?,
    val barcode: String?,
    val name: String,
    val description: String?,
    val image: String?,
    val salesPrice: Double,
    val costPrice: Double,
    val categoryId: String?,
    val categoryName: String?,
    val uomName: String?,
    val taxId: String?,
    val taxRate: Double,
    val taxInclusive: Boolean,
    val isActive: Boolean,
    val isService: Boolean,
    val updatedAt: Long,
    /** The unit the server sells this product in at the POS (`salesUomId`); `salesPrice` is per this unit. */
    val salesUomId: String? = null,
    /** Server `hasVariants`: a sale names one of its [ProductVariantEntity] rows. */
    val hasVariants: Boolean = false,
    /** The product's base (stock) unit, `Product.uomId` (v16); pack quantities count it. */
    val uomId: String? = null,
)

/**
 * A unit a product is bought or sold in with its own factor to the product's base unit (server `ProductUom`, v16),
 * from the `uomConversions` pull scope (a full set on every pull). [factor] = base units per 1 of [uomId], kept as
 * the server's decimal text so conversions stay exact.
 */
@Entity(tableName = "product_uoms", indices = [Index(value = ["productId", "uomId"])])
data class ProductUomEntity(
    @PrimaryKey val id: String,
    val productId: String,
    val uomId: String,
    val uomCode: String?,
    val uomName: String?,
    val factor: String,
    val isSales: Boolean,
    val isPurchase: Boolean,
)

/**
 * A sellable variant of a product (server `ProductVariant`, ADR-S058), from the
 * productVariants pull scope. [price] is the server's effective price (the
 * variant's own price, else the product price plus its attribute extras), per
 * the product's sales unit. Stock lives per variant on the server.
 */
@Entity(tableName = "product_variants", indices = [Index("productId"), Index("barcode"), Index("sku")])
data class ProductVariantEntity(
    @PrimaryKey val id: String,
    val productId: String,
    val name: String,
    val sku: String?,
    val barcode: String?,
    val price: Double,
    val isActive: Boolean,
)

/** Retail product category synced from server productCategories scope. */
@Entity(tableName = "product_categories")
data class ProductCategoryEntity(
    @PrimaryKey val id: String,
    val name: String,
    val parentId: String?,
)

/**
 * A named multipack of a product (e.g. Carton = 24). Scanning its barcode adds
 * `quantity` BASE units of the product. Synced from the productPackagings pull
 * scope; the server has no deletedAt here, so isActive=false removes it locally.
 */
@Entity(tableName = "product_packagings", indices = [Index("productId"), Index("barcode")])
data class ProductPackagingEntity(
    @PrimaryKey val id: String,
    val productId: String,
    val name: String,
    /** How many base units one pack contains. */
    val quantity: Double,
    val barcode: String?,
    val isActive: Boolean,
)

/** One row per pull scope: the opaque watermark cursor from the server. */
@Entity(tableName = "sync_state")
data class SyncStateEntity(
    @PrimaryKey val id: Int = 1,
    val cursor: String?,
    val lastPullAt: Long?,
    val lastPushAt: Long?,
)
