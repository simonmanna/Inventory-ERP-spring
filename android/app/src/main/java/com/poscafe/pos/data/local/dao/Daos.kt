package com.poscafe.pos.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import com.poscafe.pos.data.local.entity.*
import kotlinx.coroutines.flow.Flow

@Dao
interface MenuDao {
    @Query("SELECT * FROM menu_categories WHERE isActive = 1 ORDER BY sortOrder")
    fun categories(): Flow<List<MenuCategoryEntity>>

    @Query("SELECT * FROM menu_items WHERE isAvailable = 1 AND (:categoryId IS NULL OR categoryId = :categoryId) ORDER BY displayOrder, name")
    fun items(categoryId: String?): Flow<List<MenuItemEntity>>

    @Query("SELECT * FROM menu_item_variants WHERE menuItemId = :menuItemId AND isActive = 1 ORDER BY sortOrder")
    suspend fun variants(menuItemId: String): List<MenuItemVariantEntity>

    @Query(
        "SELECT mg.* FROM modifier_groups mg JOIN menu_item_modifier_groups j ON j.modifierGroupId = mg.id " +
            "WHERE j.menuItemId = :menuItemId AND mg.isActive = 1 ORDER BY j.sortOrder",
    )
    suspend fun modifierGroupsFor(menuItemId: String): List<ModifierGroupEntity>

    @Query("SELECT * FROM modifiers WHERE groupId = :groupId AND isActive = 1 ORDER BY sortOrder")
    suspend fun modifiers(groupId: String): List<ModifierEntity>

    @Query(
        "SELECT ag.* FROM accompaniment_groups ag JOIN menu_item_accompaniment_groups j ON j.accompanimentGroupId = ag.id " +
            "WHERE j.menuItemId = :menuItemId AND ag.isActive = 1 ORDER BY j.sortOrder",
    )
    suspend fun accompanimentGroupsFor(menuItemId: String): List<AccompanimentGroupEntity>

    @Query("SELECT * FROM accompaniment_options WHERE groupId = :groupId AND isActive = 1 ORDER BY sortOrder")
    suspend fun accompanimentOptions(groupId: String): List<AccompanimentOptionEntity>

    @Query("SELECT * FROM accompaniment_options WHERE id IN (:ids)")
    suspend fun accompanimentOptionsByIds(ids: List<String>): List<AccompanimentOptionEntity>

    @Query("SELECT * FROM menu_items WHERE id = :id")
    suspend fun itemById(id: String): MenuItemEntity?

    @Query("SELECT * FROM menu_items ORDER BY displayOrder, name")
    fun allItemsIncludingUnavailable(): Flow<List<MenuItemEntity>>

    @Query("SELECT * FROM menu_categories ORDER BY sortOrder")
    fun allCategoriesIncludingInactive(): Flow<List<MenuCategoryEntity>>

    @Query("SELECT name FROM menu_categories WHERE id = :id")
    suspend fun categoryName(id: String): String?

    @Query("SELECT * FROM taxes WHERE id = :id")
    suspend fun tax(id: String): TaxEntity?

    // ---- authoring: lists for editors/pickers ----
    @Query("SELECT * FROM taxes WHERE isActive = 1 ORDER BY name")
    fun taxes(): Flow<List<TaxEntity>>

    @Query("SELECT * FROM taxes ORDER BY name")
    fun allTaxesIncludingInactive(): Flow<List<TaxEntity>>

    @Query("SELECT * FROM modifier_groups WHERE isActive = 1 ORDER BY sortOrder, name")
    fun allModifierGroups(): Flow<List<ModifierGroupEntity>>

    @Query("SELECT * FROM modifiers WHERE groupId = :groupId AND isActive = 1 ORDER BY sortOrder")
    fun modifiersFlow(groupId: String): Flow<List<ModifierEntity>>

    @Query("SELECT * FROM accompaniment_groups WHERE isActive = 1 ORDER BY sortOrder, name")
    fun allAccompanimentGroups(): Flow<List<AccompanimentGroupEntity>>

    @Query("SELECT * FROM accompaniment_options WHERE groupId = :groupId AND isActive = 1 ORDER BY sortOrder")
    fun optionsFlow(groupId: String): Flow<List<AccompanimentOptionEntity>>

    @Query("SELECT * FROM menu_item_variants WHERE menuItemId = :menuItemId AND isActive = 1 ORDER BY sortOrder")
    suspend fun variantsAll(menuItemId: String): List<MenuItemVariantEntity>

    @Query("SELECT modifierGroupId FROM menu_item_modifier_groups WHERE menuItemId = :menuItemId")
    suspend fun assignedModifierGroupIds(menuItemId: String): List<String>

    @Query("SELECT accompanimentGroupId FROM menu_item_accompaniment_groups WHERE menuItemId = :menuItemId")
    suspend fun assignedAccompanimentGroupIds(menuItemId: String): List<String>

    // ---- device-local menu-item cost/reorder (pull never touches these) ----
    @Query("SELECT * FROM menu_item_local WHERE menuItemId = :id")
    suspend fun localMeta(id: String): MenuItemLocalEntity?

    @Query("SELECT * FROM menu_item_local")
    fun allLocalMeta(): Flow<List<MenuItemLocalEntity>>

    @Upsert suspend fun upsertLocalMeta(row: MenuItemLocalEntity)

    // -- pull-apply (wholesale upserts; aggregate children replaced per item) --
    @Upsert suspend fun upsertCategories(rows: List<MenuCategoryEntity>)
    @Upsert suspend fun upsertItems(rows: List<MenuItemEntity>)
    @Upsert suspend fun upsertVariants(rows: List<MenuItemVariantEntity>)
    @Upsert suspend fun upsertModifierGroups(rows: List<ModifierGroupEntity>)
    @Upsert suspend fun upsertModifiers(rows: List<ModifierEntity>)
    @Upsert suspend fun upsertItemModifierJoins(rows: List<MenuItemModifierGroupEntity>)
    @Upsert suspend fun upsertAccompanimentGroups(rows: List<AccompanimentGroupEntity>)
    @Upsert suspend fun upsertAccompanimentOptions(rows: List<AccompanimentOptionEntity>)
    @Upsert suspend fun upsertItemAccompanimentJoins(rows: List<MenuItemAccompanimentGroupEntity>)
    @Upsert suspend fun upsertTaxes(rows: List<TaxEntity>)

    @Query("DELETE FROM menu_item_variants WHERE menuItemId = :menuItemId") suspend fun clearVariants(menuItemId: String)
    @Query("DELETE FROM menu_item_modifier_groups WHERE menuItemId = :menuItemId") suspend fun clearItemModifierJoins(menuItemId: String)
    @Query("DELETE FROM menu_item_accompaniment_groups WHERE menuItemId = :menuItemId") suspend fun clearItemAccompanimentJoins(menuItemId: String)
    @Query("DELETE FROM menu_items WHERE id = :id") suspend fun deleteItem(id: String)
    @Query("DELETE FROM menu_categories WHERE id = :id") suspend fun deleteCategory(id: String)
    @Query("DELETE FROM modifier_groups WHERE id = :id") suspend fun deleteModifierGroup(id: String)
    @Query("DELETE FROM modifiers WHERE id = :id") suspend fun deleteModifier(id: String)
    @Query("DELETE FROM modifiers WHERE groupId = :groupId") suspend fun clearModifiers(groupId: String)
    @Query("DELETE FROM accompaniment_groups WHERE id = :id") suspend fun deleteAccompanimentGroup(id: String)
    @Query("DELETE FROM accompaniment_options WHERE id = :id") suspend fun deleteAccompanimentOption(id: String)
    @Query("DELETE FROM accompaniment_options WHERE groupId = :groupId") suspend fun clearAccompanimentOptions(groupId: String)
    @Query("DELETE FROM menu_item_variants WHERE id = :id") suspend fun deleteVariant(id: String)
    @Query("DELETE FROM taxes WHERE id = :id") suspend fun deleteTax(id: String)
}

@Dao
interface StaffDao {
    @Query("SELECT * FROM staff WHERE isActive = 1")
    suspend fun all(): List<StaffEntity>

    @Query("SELECT * FROM staff WHERE id = :id LIMIT 1")
    suspend fun byId(id: String): StaffEntity?

    @Upsert suspend fun upsertAll(rows: List<StaffEntity>)
    @Query("DELETE FROM staff WHERE id = :id") suspend fun delete(id: String)
    @Query("DELETE FROM staff") suspend fun deleteAll()
}

@Dao
interface TableDao {
    @Query("SELECT * FROM pos_tables ORDER BY sortOrder, number")
    fun tables(): Flow<List<PosTableEntity>>

    @Upsert suspend fun upsertAll(rows: List<PosTableEntity>)
    @Query("DELETE FROM pos_tables WHERE id = :id") suspend fun delete(id: String)
}

@Dao
interface RegisterDao {
    @Query("SELECT * FROM cash_registers")
    suspend fun all(): List<CashRegisterEntity>

    @Query("SELECT * FROM cash_registers WHERE isActive = 1 ORDER BY sortOrder, code")
    suspend fun active(): List<CashRegisterEntity>

    @Query("SELECT * FROM cash_registers ORDER BY sortOrder, code")
    fun allFlow(): Flow<List<CashRegisterEntity>>

    @Upsert suspend fun upsertAll(rows: List<CashRegisterEntity>)
    @Upsert suspend fun upsert(row: CashRegisterEntity)
    @Query("DELETE FROM cash_registers WHERE id = :id") suspend fun delete(id: String)
}

@Dao
interface SettingsDao {
    @Query("SELECT * FROM settings WHERE `key` = :key")
    suspend fun byKey(key: String): SettingEntity?

    @Query("SELECT * FROM settings WHERE `key` = :key")
    fun byKeyFlow(key: String): Flow<SettingEntity?>

    @Upsert suspend fun upsertAll(rows: List<SettingEntity>)
    @Upsert suspend fun upsert(row: SettingEntity)
}

@Dao
interface SyncStateDao {
    @Query("SELECT * FROM sync_state WHERE id = 1")
    suspend fun get(): SyncStateEntity?

    @Query("SELECT * FROM sync_state WHERE id = 1")
    fun observe(): Flow<SyncStateEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(state: SyncStateEntity)
}

@Dao
interface SaleDao {
    @Insert suspend fun insert(sale: LocalSaleEntity)

    @Query("SELECT * FROM local_sales ORDER BY occurredAt DESC LIMIT :limit")
    fun recent(limit: Int = 50): Flow<List<LocalSaleEntity>>

    @Query("SELECT * FROM local_sales WHERE id = :id")
    suspend fun byId(id: String): LocalSaleEntity?

    @Query("SELECT * FROM local_sales WHERE occurredAt >= :since ORDER BY occurredAt DESC")
    suspend fun since(since: Long): List<LocalSaleEntity>

    /** Dashboard: takings rung up on this device since [since] (discarded sales excluded). */
    @Query("SELECT COALESCE(SUM(total), 0) FROM local_sales WHERE occurredAt >= :since AND syncStatus != 'discarded'")
    fun totalSinceFlow(since: Long): Flow<Double>

    @Query("SELECT COUNT(*) FROM local_sales WHERE occurredAt >= :since AND syncStatus != 'discarded'")
    fun countSinceFlow(since: Long): Flow<Int>

    /** Report window [from, until): every sale, discarded ones included (the report drops them). */
    @Query("SELECT * FROM local_sales WHERE occurredAt >= :from AND occurredAt < :until ORDER BY occurredAt DESC")
    suspend fun between(from: Long, until: Long): List<LocalSaleEntity>

    @Query("UPDATE local_sales SET syncStatus = :status, serverInvoiceId = :serverInvoiceId, finalInvoiceNumber = :finalNumber, lastError = :error WHERE id = :id")
    suspend fun markSync(id: String, status: String, serverInvoiceId: String?, finalNumber: String?, error: String?)

    /** Local X-report style totals for the open session, straight from Room. */
    @Query("SELECT COALESCE(SUM(total), 0) FROM local_sales WHERE cashSessionLocalId = :sessionLocalId AND syncStatus != 'discarded'")
    suspend fun sessionTotal(sessionLocalId: String): Double

    @Query("SELECT COUNT(*) FROM local_sales WHERE cashSessionLocalId = :sessionLocalId AND syncStatus != 'discarded'")
    suspend fun sessionCount(sessionLocalId: String): Int

    @Query("SELECT * FROM local_sales WHERE cashSessionLocalId = :sessionLocalId AND syncStatus != 'discarded'")
    suspend fun forSession(sessionLocalId: String): List<LocalSaleEntity>
}

@Dao
interface RefundDao {
    @Insert suspend fun insert(refund: LocalRefundEntity)

    @Query("SELECT * FROM local_refunds ORDER BY occurredAt DESC LIMIT :limit")
    fun recent(limit: Int = 50): Flow<List<LocalRefundEntity>>

    @Query("SELECT * FROM local_refunds WHERE saleLocalId = :saleLocalId")
    suspend fun forSale(saleLocalId: String): List<LocalRefundEntity>

    /** Sum of refunds/voids on a session, however they were paid out (discarded ones excluded). */
    @Query("SELECT COALESCE(SUM(amount), 0) FROM local_refunds WHERE cashSessionLocalId = :sessionLocalId AND syncStatus != 'discarded'")
    suspend fun sessionRefundTotal(sessionLocalId: String): Double

    @Query("SELECT * FROM local_refunds WHERE cashSessionLocalId = :sessionLocalId AND syncStatus != 'discarded'")
    suspend fun forSession(sessionLocalId: String): List<LocalRefundEntity>

    @Query("SELECT * FROM local_refunds WHERE occurredAt >= :from AND occurredAt < :until AND syncStatus != 'discarded'")
    suspend fun between(from: Long, until: Long): List<LocalRefundEntity>

    @Query("UPDATE local_refunds SET syncStatus = :status, serverInvoiceId = COALESCE(:serverInvoiceId, serverInvoiceId), lastError = :error WHERE id = :id")
    suspend fun markSync(id: String, status: String, serverInvoiceId: String?, error: String?)
}

@Dao
interface CashSessionDao {
    @Insert suspend fun insert(session: LocalCashSessionEntity)

    @Query("SELECT * FROM local_cash_sessions WHERE status = 'open' LIMIT 1")
    suspend fun open(): LocalCashSessionEntity?

    @Query("SELECT * FROM local_cash_sessions WHERE status = 'open' LIMIT 1")
    fun openFlow(): Flow<LocalCashSessionEntity?>

    @Query("SELECT * FROM local_cash_sessions ORDER BY openedAt DESC LIMIT :limit")
    fun recent(limit: Int = 60): Flow<List<LocalCashSessionEntity>>

    @Query("SELECT * FROM local_cash_sessions WHERE id = :id")
    suspend fun byId(id: String): LocalCashSessionEntity?

    /** The shift closed last on a register. */
    @Query("SELECT * FROM local_cash_sessions WHERE cashRegisterId = :cashRegisterId AND status = 'closed' ORDER BY closedAt DESC LIMIT 1")
    suspend fun lastClosed(cashRegisterId: String): LocalCashSessionEntity?

    @Query("UPDATE local_cash_sessions SET status = 'closed', closedAt = :closedAt, closingCounted = :counted, varianceReason = :reason, closingAccountsJson = :closingAccountsJson, closingCurrenciesJson = :closingCurrenciesJson WHERE id = :id")
    suspend fun close(
        id: String,
        closedAt: Long,
        counted: Double,
        reason: String?,
        closingAccountsJson: String? = null,
        closingCurrenciesJson: String? = null,
    )

    @Query("UPDATE local_cash_sessions SET syncStatus = :status, serverId = :serverId WHERE id = :id")
    suspend fun markSync(id: String, status: String, serverId: String?)

    @Query("SELECT * FROM local_cash_sessions WHERE serverId IS NOT NULL")
    suspend fun withServerIds(): List<LocalCashSessionEntity>

    @Insert suspend fun insertMovement(movement: LocalCashMovementEntity)

    /** The shift's drawer movements (discarded ones excluded). */
    @Query("SELECT * FROM local_cash_movements WHERE sessionLocalId = :sessionLocalId AND syncStatus != 'discarded' ORDER BY occurredAt")
    suspend fun movements(sessionLocalId: String): List<LocalCashMovementEntity>

    @Query("SELECT * FROM local_cash_movements WHERE occurredAt >= :since AND syncStatus != 'discarded' ORDER BY occurredAt DESC")
    suspend fun movementsSince(since: Long): List<LocalCashMovementEntity>

    /**
     * The server never took the op of [rowId]: the movement it recorded, or the tip that came (or went back) with that
     * sale or refund, is not in the books. [tipReason] finds the tip of a sale from before it was tied to it by its id.
     */
    @Query("UPDATE local_cash_movements SET syncStatus = 'discarded' WHERE id = :rowId OR id = :rowId || '${LocalCashMovementEntity.TIP}' OR (syncStatus = 'with_sale' AND movementType = 'pay_in' AND reason = :tipReason)")
    suspend fun discardMovements(rowId: String, tipReason: String?)

    /** Shifts that were open at any point in [from, until). */
    @Query("SELECT * FROM local_cash_sessions WHERE openedAt < :until AND (closedAt IS NULL OR closedAt >= :from) ORDER BY openedAt DESC")
    suspend fun overlapping(from: Long, until: Long): List<LocalCashSessionEntity>
}

@Dao
interface CustomerDao {
    @Query("SELECT * FROM customers ORDER BY name")
    fun all(): Flow<List<CustomerEntity>>

    @Query("SELECT * FROM customers WHERE id = :id")
    suspend fun byId(id: String): CustomerEntity?

    @Query("UPDATE customers SET syncStatus = 'synced' WHERE id = :id")
    suspend fun markSynced(id: String)

    @Upsert suspend fun upsert(row: CustomerEntity)
    @Query("DELETE FROM customers WHERE id = :id") suspend fun delete(id: String)
}

@Dao
interface SupplierDao {
    @Query("SELECT * FROM suppliers ORDER BY name")
    fun all(): Flow<List<SupplierEntity>>

    @Upsert suspend fun upsert(row: SupplierEntity)
    @Query("DELETE FROM suppliers WHERE id = :id") suspend fun delete(id: String)
    @Query("SELECT * FROM suppliers WHERE id = :id") suspend fun byId(id: String): SupplierEntity?
}

@Dao
interface InventoryDao {
    data class StockLevel(val menuItemId: String, val onHand: Double)
    data class ProductStockLevel(val productId: String, val variantId: String?, val onHand: Double)

    @Query("SELECT menuItemId, SUM(qtyDelta) AS onHand FROM inventory_movements WHERE productId IS NULL GROUP BY menuItemId")
    fun stockLevels(): Flow<List<StockLevel>>

    @Query("SELECT productId, variantId, SUM(qtyDelta) AS onHand FROM inventory_movements WHERE productId IS NOT NULL GROUP BY productId, variantId")
    fun productStockLevels(): Flow<List<ProductStockLevel>>

    @Query("SELECT * FROM inventory_movements ORDER BY occurredAt DESC LIMIT :limit")
    fun recent(limit: Int = 200): Flow<List<InventoryMovementEntity>>

    @Query("SELECT * FROM inventory_movements WHERE occurredAt >= :since")
    suspend fun since(since: Long): List<InventoryMovementEntity>

    @Query("SELECT * FROM inventory_movements WHERE menuItemId = :menuItemId AND productId IS NULL ORDER BY occurredAt DESC LIMIT :limit")
    suspend fun forMenuItem(menuItemId: String, limit: Int = 100): List<InventoryMovementEntity>

    @Query("SELECT * FROM inventory_movements WHERE productId = :productId ORDER BY occurredAt DESC LIMIT :limit")
    suspend fun forProduct(productId: String, limit: Int = 100): List<InventoryMovementEntity>

    @Insert suspend fun insert(row: InventoryMovementEntity)
    @Insert suspend fun insertAll(rows: List<InventoryMovementEntity>)

    /** Undo the device mirror of a server op the server finally rejected (or a manager discarded). */
    @Query("DELETE FROM inventory_movements WHERE opId = :opId")
    suspend fun deleteForOp(opId: String): Int
}

@Dao
interface PurchaseDao {
    @Query("SELECT * FROM purchases ORDER BY occurredAt DESC LIMIT :limit")
    fun recent(limit: Int = 200): Flow<List<PurchaseEntity>>

    @Query("SELECT * FROM purchases WHERE occurredAt >= :since")
    suspend fun since(since: Long): List<PurchaseEntity>

    @Query("SELECT * FROM purchase_items WHERE purchaseId = :purchaseId")
    suspend fun items(purchaseId: String): List<PurchaseItemEntity>

    @Insert suspend fun insert(row: PurchaseEntity)
    @Insert suspend fun insertItems(rows: List<PurchaseItemEntity>)

    @Query("UPDATE purchases SET syncStatus = :status WHERE id = :id")
    suspend fun markSync(id: String, status: String)
}

@Dao
interface ExpenseDao {
    @Query("SELECT * FROM expenses ORDER BY occurredAt DESC LIMIT :limit")
    fun recent(limit: Int = 200): Flow<List<ExpenseEntity>>

    @Query("SELECT * FROM expenses WHERE occurredAt >= :since")
    suspend fun since(since: Long): List<ExpenseEntity>

    /** Expenses dated in [from, until), less the ones the server refused and a manager discarded. */
    @Query("SELECT * FROM expenses WHERE occurredAt >= :from AND occurredAt < :until AND syncStatus != 'discarded'")
    suspend fun between(from: Long, until: Long): List<ExpenseEntity>

    @Insert suspend fun insert(row: ExpenseEntity)
    @Query("DELETE FROM expenses WHERE id = :id") suspend fun delete(id: String)

    @Query("UPDATE expenses SET syncStatus = :status, lastError = :error WHERE id = :id")
    suspend fun markSync(id: String, status: String, error: String?)
}

@Dao
interface ProductDao {
    @Query("SELECT * FROM products WHERE isActive = 1 ORDER BY name")
    fun all(): Flow<List<ProductEntity>>

    @Query("SELECT * FROM products WHERE isActive = 1 AND (:categoryId IS NULL OR categoryId = :categoryId) ORDER BY name")
    fun byCategory(categoryId: String?): Flow<List<ProductEntity>>

    @Query("SELECT * FROM products WHERE isActive = 1 AND (sku = :code OR barcode = :code) LIMIT 1")
    suspend fun byCode(code: String): ProductEntity?

    @Query("SELECT * FROM products WHERE id = :id")
    suspend fun byId(id: String): ProductEntity?

    /** Emits at once, and again whenever a product changed. */
    @Query("SELECT COUNT(*) FROM products")
    fun changes(): Flow<Int>

    /** Any product (active or not) already carrying this barcode or SKU — a new product must not reuse it. */
    @Query("SELECT * FROM products WHERE barcode = :code OR sku = :code LIMIT 1")
    suspend fun anyByCode(code: String): ProductEntity?

    @Query("SELECT * FROM products WHERE isActive = 1 AND (name LIKE '%' || :query || '%' OR sku LIKE '%' || :query || '%' OR barcode LIKE '%' || :query || '%') ORDER BY name")
    fun search(query: String): Flow<List<ProductEntity>>

    @Upsert suspend fun upsertAll(rows: List<ProductEntity>)
    @Query("DELETE FROM products WHERE id = :id") suspend fun delete(id: String)
    @Query("DELETE FROM products") suspend fun deleteAll()
}

@Dao
interface ProductPackagingDao {
    @Query("SELECT * FROM product_packagings WHERE isActive = 1 AND productId = :productId")
    suspend fun forProduct(productId: String): List<ProductPackagingEntity>

    @Query("SELECT * FROM product_packagings WHERE isActive = 1 AND barcode = :barcode LIMIT 1")
    suspend fun byBarcode(barcode: String): ProductPackagingEntity?

    @Upsert suspend fun upsertAll(rows: List<ProductPackagingEntity>)
    @Query("DELETE FROM product_packagings WHERE id = :id") suspend fun delete(id: String)
    @Query("DELETE FROM product_packagings") suspend fun deleteAll()
}

@Dao
interface ProductUomDao {
    /** The product's own factor for [uomId] (base units per 1 of it), when it declares one. */
    @Query("SELECT * FROM product_uoms WHERE productId = :productId AND uomId = :uomId LIMIT 1")
    suspend fun forUnit(productId: String, uomId: String): ProductUomEntity?

    @Query("SELECT * FROM product_uoms WHERE productId = :productId")
    suspend fun forProduct(productId: String): List<ProductUomEntity>

    @Query("SELECT * FROM product_uoms")
    fun allFlow(): Flow<List<ProductUomEntity>>

    @Query("SELECT COUNT(*) FROM product_uoms") suspend fun count(): Int
    @Upsert suspend fun upsertAll(rows: List<ProductUomEntity>)
    @Query("DELETE FROM product_uoms") suspend fun deleteAll()

    /** `uomConversions` is a full set: what the server no longer sends is gone. */
    @Transaction
    suspend fun replaceAll(rows: List<ProductUomEntity>) {
        deleteAll()
        if (rows.isNotEmpty()) upsertAll(rows)
    }
}

/** The price lists with their rules (ADR-S113), replaced as one set. */
@Dao
interface PriceListDao {
    @Query("SELECT * FROM price_lists ORDER BY position")
    fun listsFlow(): Flow<List<PriceListEntity>>

    @Query("SELECT * FROM price_lists ORDER BY position")
    suspend fun lists(): List<PriceListEntity>

    @Query("SELECT * FROM price_rules ORDER BY position")
    suspend fun rules(): List<PriceRuleEntity>

    @Query("SELECT * FROM price_rules WHERE scope = 'product' AND productId = :productId ORDER BY position")
    suspend fun rulesOf(productId: String): List<PriceRuleEntity>

    @Upsert suspend fun upsertLists(rows: List<PriceListEntity>)
    @Upsert suspend fun upsertRules(rows: List<PriceRuleEntity>)
    @Query("DELETE FROM price_lists") suspend fun deleteLists()
    @Query("DELETE FROM price_rules") suspend fun deleteRules()

    @Transaction
    suspend fun replaceAll(lists: List<PriceListEntity>, rules: List<PriceRuleEntity>) {
        deleteRules()
        deleteLists()
        if (rules.isNotEmpty()) upsertRules(rules)
        if (lists.isNotEmpty()) upsertLists(lists)
    }
}

@Dao
interface CustomerCreditDao {
    @Query("SELECT * FROM customer_credit WHERE id = :id")
    suspend fun byId(id: String): CustomerCreditEntity?

    @Query("SELECT * FROM customer_credit WHERE id = :id")
    fun byIdFlow(id: String): Flow<CustomerCreditEntity?>

    @Upsert suspend fun upsertAll(rows: List<CustomerCreditEntity>)
    @Query("DELETE FROM customer_credit") suspend fun deleteAll()

    @Transaction
    suspend fun replaceAll(rows: List<CustomerCreditEntity>) {
        deleteAll()
        if (rows.isNotEmpty()) upsertAll(rows)
    }
}

@Dao
interface ProductVariantDao {
    @Query("SELECT * FROM product_variants WHERE isActive = 1 AND productId = :productId ORDER BY name")
    suspend fun forProduct(productId: String): List<ProductVariantEntity>

    @Query("SELECT * FROM product_variants WHERE isActive = 1 ORDER BY name")
    fun allActive(): Flow<List<ProductVariantEntity>>

    /** A variant's own barcode or SKU (scanned at the till). */
    @Query("SELECT * FROM product_variants WHERE isActive = 1 AND (barcode = :code OR sku = :code) LIMIT 1")
    suspend fun byCode(code: String): ProductVariantEntity?

    @Query("SELECT * FROM product_variants WHERE id = :id")
    suspend fun byId(id: String): ProductVariantEntity?

    @Upsert suspend fun upsertAll(rows: List<ProductVariantEntity>)
    @Query("DELETE FROM product_variants WHERE id = :id") suspend fun delete(id: String)
}

@Dao
interface ProductCategoryDao {
    @Query("SELECT * FROM product_categories ORDER BY name")
    fun all(): Flow<List<ProductCategoryEntity>>

    @Upsert suspend fun upsertAll(rows: List<ProductCategoryEntity>)
    @Query("DELETE FROM product_categories WHERE id = :id") suspend fun delete(id: String)
    @Query("DELETE FROM product_categories") suspend fun deleteAll()
}

@Dao
interface HoldDao {
    @Query("SELECT * FROM local_holds WHERE syncStatus != 'deleted' ORDER BY createdAt DESC")
    fun all(): Flow<List<LocalHoldEntity>>

    @Query("SELECT * FROM local_holds WHERE id = :id")
    suspend fun byId(id: String): LocalHoldEntity?

    @Insert suspend fun insert(hold: LocalHoldEntity)
    @Query("UPDATE local_holds SET syncStatus = 'deleted' WHERE id = :id")
    suspend fun softDelete(id: String)
}

@Dao
interface ReservationDao {
    @Query("SELECT * FROM reservations WHERE status IN ('pending', 'seated') ORDER BY startAt")
    fun active(): Flow<List<ReservationEntity>>

    @Query("SELECT * FROM reservations WHERE id = :id")
    suspend fun byId(id: String): ReservationEntity?

    @Upsert suspend fun upsert(row: ReservationEntity)

    @Query("UPDATE reservations SET status = :status, seatedOrderId = COALESCE(:seatedOrderId, seatedOrderId), syncStatus = :syncStatus, updatedAt = :updatedAt WHERE id = :id")
    suspend fun setStatus(id: String, status: String, seatedOrderId: String?, syncStatus: String, updatedAt: Long)

    @Query("UPDATE reservations SET syncStatus = :syncStatus WHERE id = :id")
    suspend fun markSync(id: String, syncStatus: String)

    @Query("DELETE FROM reservations WHERE id = :id") suspend fun delete(id: String)
}

@Dao
interface TabDao {
    @Query("SELECT * FROM local_tabs ORDER BY updatedAt DESC")
    fun all(): Flow<List<LocalTabEntity>>

    @Query("SELECT * FROM local_tabs WHERE tableId = :tableId")
    suspend fun byTable(tableId: String): LocalTabEntity?

    @Query("SELECT tableId FROM local_tabs")
    fun openTableIds(): Flow<List<String>>

    @Query("SELECT COUNT(*) FROM local_tabs")
    suspend fun openCount(): Int

    @Upsert suspend fun upsert(tab: LocalTabEntity)
    @Query("DELETE FROM local_tabs WHERE tableId = :tableId") suspend fun delete(tableId: String)
}

/** A sale's checkout op: its id is the sale's local id; the payload names the customer (`partnerId`). */
data class SaleCheckoutPayload(val opId: String, val payloadJson: String)

@Dao
interface OpQueueDao {
    @Insert suspend fun enqueue(op: OpQueueEntity)

    /** POS report: checkout payloads in [from, until), to put customer names on receipts (ops are never pruned). */
    @Query("SELECT opId, payloadJson FROM op_queue WHERE type = 'sale.checkout' AND occurredAt >= :from AND occurredAt < :until")
    suspend fun saleCheckouts(from: Long, until: Long): List<SaleCheckoutPayload>

    @Query("SELECT * FROM op_queue WHERE status = 'queued' ORDER BY deviceSeq LIMIT :limit")
    suspend fun nextBatch(limit: Int = 100): List<OpQueueEntity>

    @Query("SELECT COUNT(*) FROM op_queue WHERE status = 'queued'")
    fun queuedCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM op_queue WHERE status = 'failed'")
    fun failedCount(): Flow<Int>

    @Query("SELECT * FROM op_queue WHERE status = 'failed' ORDER BY deviceSeq")
    fun failed(): Flow<List<OpQueueEntity>>

    @Query("SELECT * FROM op_queue WHERE status = 'queued' AND type = :type")
    suspend fun queuedOfType(type: String): List<OpQueueEntity>

    /** When the oldest operation that still waits for the server was made; null when none does. */
    @Query("SELECT MIN(occurredAt) FROM op_queue WHERE status = 'queued'")
    fun waitingSince(): Flow<Long?>

    /** Sales that have not reached the main server and still may: on this device, or held by a shop server. */
    @Query(
        "SELECT payloadJson FROM op_queue WHERE type = 'sale.checkout' AND " +
            "(status = 'queued' OR (status = 'failed' AND retryable = 1) OR relayState IS NOT NULL)",
    )
    suspend fun undeliveredSales(): List<String>

    /** What a shop server took and has not delivered to the main server, as far as this device knows. */
    @Query("SELECT COUNT(*) FROM op_queue WHERE relayState IS NOT NULL")
    suspend fun heldByRelay(): Int

    @Query("UPDATE op_queue SET relayState = :state WHERE opId = :opId")
    suspend fun setRelayState(opId: String, state: String?)

    /** The shop server has delivered everything. A price change stays held until its own answer came. */
    @Query("UPDATE op_queue SET relayState = NULL WHERE relayState IS NOT NULL AND type <> 'price.change'")
    suspend fun clearRelayStates()

    /** Price changes that are not in force yet, oldest first: still to be sent, or held on the way. */
    @Query(
        "SELECT * FROM op_queue WHERE type = 'price.change' AND (status = 'queued' OR relayState IS NOT NULL OR " +
            "(status = 'failed' AND retryable = 1)) ORDER BY deviceSeq",
    )
    fun openPriceChanges(): Flow<List<OpQueueEntity>>

    @Query(
        "SELECT * FROM op_queue WHERE type = 'price.change' AND (status = 'queued' OR relayState IS NOT NULL OR " +
            "(status = 'failed' AND retryable = 1)) ORDER BY deviceSeq",
    )
    suspend fun openPriceChangesNow(): List<OpQueueEntity>

    /** Price changes a shop server or inbox took: sent again under their own id to learn the final answer. */
    @Query("SELECT * FROM op_queue WHERE type = 'price.change' AND status = 'pushed' AND relayState IS NOT NULL ORDER BY deviceSeq LIMIT :limit")
    suspend fun heldPriceChanges(limit: Int): List<OpQueueEntity>

    /** Android review A2 (B3): ops of [type] the server rejected and nobody has resolved yet. */
    @Query("SELECT * FROM op_queue WHERE type = :type AND status = 'failed' ORDER BY deviceSeq")
    suspend fun failedOfType(type: String): List<OpQueueEntity>

    @Query("SELECT COUNT(*) FROM op_queue WHERE status = 'queued'")
    suspend fun queuedNow(): Int

    /** Queued ops the server was still working on when it last answered. */
    @Query("SELECT COUNT(*) FROM op_queue WHERE status = 'queued' AND failureCode = 'OPERATION_PENDING'")
    suspend fun busyAtServer(): Int

    @Query("SELECT * FROM op_queue WHERE status IN ('queued', 'failed')")
    suspend fun unpushed(): List<OpQueueEntity>

    @Query("SELECT COUNT(*) FROM op_queue WHERE status = 'failed'")
    suspend fun failedNow(): Int

    @Query("UPDATE op_queue SET status = :status, attempts = attempts + 1, lastError = :error WHERE opId = :opId")
    suspend fun mark(opId: String, status: String, error: String?)

    /** Requeue an op under the SAME opId (a person resends their own message). */
    @Query("UPDATE op_queue SET status = 'queued', lastError = NULL, nextAttemptAt = 0 WHERE opId = :opId")
    suspend fun retry(opId: String)

    /**
     * A definitive rejection (ADR-S083 S1): the server dead-lettered it and the same opId will never succeed. Kept
     * as 'failed' until a person discards it or resubmits a correction. Keeps the first definitive status.
     */
    @Query("UPDATE op_queue SET status = 'failed', attempts = attempts + 1, lastError = :error, failureCode = :code, retryable = 0, rejectedStatus = COALESCE(rejectedStatus, :definitiveStatus) WHERE opId = :opId")
    suspend fun markFailed(opId: String, error: String?, definitiveStatus: Int?, code: String? = null)

    /** A retryable answer: stays queued under the same opId and goes again after [nextAttemptAt]. */
    @Query("UPDATE op_queue SET status = 'queued', attempts = attempts + 1, lastError = :error, failureCode = :code, retryable = 1, nextAttemptAt = :nextAttemptAt WHERE opId = :opId")
    suspend fun markRetry(opId: String, error: String?, code: String?, nextAttemptAt: Long)

    /** Retryable but past its automatic attempts: parked as failed; a person may retry it (same opId). */
    @Query("UPDATE op_queue SET status = 'failed', attempts = attempts + 1, lastError = :error, failureCode = :code, retryable = 1 WHERE opId = :opId")
    suspend fun markParked(opId: String, error: String?, code: String?)

    /** Manual retry of a retryable op, under the same opId (never a new key). */
    @Query("UPDATE op_queue SET status = 'queued', lastError = NULL, nextAttemptAt = 0 WHERE opId = :opId AND status = 'failed' AND retryable = 1")
    suspend fun retryRetryable(opId: String): Int

    /** The rejected op a person corrected: it stays as the audit trail, linked from the new op. */
    @Query("UPDATE op_queue SET status = 'superseded', lastError = :note WHERE opId = :opId AND status = 'failed'")
    suspend fun supersede(opId: String, note: String): Int

    /** Queued ops in device order (backoff is applied by the caller, which keeps that order). */
    @Query("SELECT * FROM op_queue WHERE status = 'queued' ORDER BY deviceSeq LIMIT :limit")
    suspend fun queuedInOrder(limit: Int = 500): List<OpQueueEntity>

    /** Highest sequence of an op that may have reached the server. */
    @Query("SELECT COALESCE(MAX(deviceSeq), 0) FROM op_queue WHERE attempts > 0 OR status <> 'queued'")
    suspend fun maxSentSeq(): Long

    @Query("SELECT * FROM op_queue WHERE status = 'queued' AND attempts = 0 ORDER BY deviceSeq")
    suspend fun unsentQueued(): List<OpQueueEntity>

    @Query("UPDATE op_queue SET deviceSeq = :seq WHERE opId = :opId")
    suspend fun setSeq(opId: String, seq: Long)

    @Query("SELECT * FROM op_queue WHERE opId = :opId")
    suspend fun byId(opId: String): OpQueueEntity?

    @Query("SELECT * FROM op_queue WHERE status = 'failed'")
    suspend fun failedNowList(): List<OpQueueEntity>


    @Query("SELECT * FROM op_queue WHERE type = :type AND status IN ('queued', 'failed') AND occurredAt < :before")
    suspend fun unpushedOfTypeBefore(type: String, before: Long): List<OpQueueEntity>

    /** A rejected op a manager chose not to resend; kept (status 'discarded') as a local audit trail. */
    @Query("UPDATE op_queue SET status = 'discarded', lastError = :note WHERE opId = :opId AND status = 'failed'")
    suspend fun discard(opId: String, note: String): Int

    @Query("UPDATE op_queue SET payloadJson = :payloadJson WHERE opId = :opId")
    suspend fun updatePayload(opId: String, payloadJson: String)

    @Query("SELECT COALESCE(MAX(deviceSeq), 0) FROM op_queue")
    suspend fun maxSeq(): Long

    @Transaction
    suspend fun enqueueNext(build: (nextSeq: Long) -> OpQueueEntity) {
        enqueue(build(maxSeq() + 1))
    }
}
