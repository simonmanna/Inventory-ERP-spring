package com.poscafe.pos.data.repo

import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.local.dao.CustomerCreditDao
import com.poscafe.pos.data.local.dao.OpQueueDao
import com.poscafe.pos.data.local.dao.PriceListDao
import com.poscafe.pos.data.local.dao.ProductDao
import com.poscafe.pos.data.local.dao.ProductUomDao
import com.poscafe.pos.data.local.dao.ProductVariantDao
import com.poscafe.pos.data.local.dao.SettingsDao
import com.poscafe.pos.data.local.entity.CustomerCreditEntity
import com.poscafe.pos.data.local.entity.PriceListEntity
import com.poscafe.pos.data.local.entity.PriceRuleEntity
import com.poscafe.pos.data.local.entity.ProductEntity
import com.poscafe.pos.data.local.entity.ProductUomEntity
import com.poscafe.pos.data.local.entity.ProductVariantEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the till knows about prices, as of the last sync, and the prices of a cart from it ([PriceEngine]). Works without a
 * connection; the server prices every sale again.
 */
@Singleton
class TillPricing @Inject constructor(
    priceListDao: PriceListDao,
    private val creditDao: CustomerCreditDao,
    private val productDao: ProductDao,
    private val variantDao: ProductVariantDao,
    uomDao: ProductUomDao,
    private val opQueue: OpQueueDao,
    settingsDao: SettingsDao,
    private val config: DeviceConfig,
) {
    /** One state of the synced prices. [listsOn]: this company's tills use price lists (`pricelists` capability). */
    class Book(
        val lists: List<PriceList> = emptyList(),
        val units: Map<String, List<ProductUomEntity>> = emptyMap(),
        val listsOn: Boolean = false,
    )

    /** Emits again whenever a sync changed a price, a product, a unit or a list. */
    val book: Flow<Book> = combine(
        priceListDao.listsFlow().map { lists -> toLists(lists, priceListDao.rules(), config.currencyCode) },
        uomDao.allFlow().map { rows -> rows.groupBy { it.productId } },
        settingsDao.byKeyFlow(BlindClose.CAPABILITIES_KEY).map { usesLists(it?.valueJson) },
        productDao.changes(),
    ) { lists, units, on, _ -> Book(lists, units, on) }.conflate().flowOn(Dispatchers.IO)

    suspend fun product(id: String): ProductEntity? = productDao.byId(id)
    suspend fun variant(id: String): ProductVariantEntity? = variantDao.byId(id)
    fun credit(partnerId: String): Flow<CustomerCreditEntity?> = creditDao.byIdFlow(partnerId)

    /** What [partnerId] may still buy on account, as far as this till knows. */
    suspend fun standing(partnerId: String): TillCredit.Standing =
        TillCredit.standing(creditDao.byId(partnerId), TillCredit.unsent(opQueue.undeliveredSales(), partnerId))

    fun lists(book: Book): TillPriceLists = TillPriceLists(if (book.listsOn) book.lists else emptyList(), config.currencyCode, today())

    fun tillLists(book: Book): List<TillList> = lists(book).ofTill(config.deviceBranchId)

    companion object {
        fun today(): String = LocalDate.now().toString()

        internal fun usesLists(capabilities: String?): Boolean = capabilities?.let {
            runCatching { ((Json.parseToJsonElement(it) as? JsonObject)?.get("pricelists") as? JsonPrimitive)?.contentOrNull == "true" }
                .getOrDefault(false)
        } ?: false

        /** Lists in another currency price no till sale: a till bill is in the company's own. */
        internal fun toLists(lists: List<PriceListEntity>, rules: List<PriceRuleEntity>, currency: String): List<PriceList> {
            val byList = rules.groupBy { it.priceListId }
            return lists.filter { it.currencyCode.isNullOrEmpty() || it.currencyCode.equals(currency, ignoreCase = true) }.map { l ->
                PriceList(
                    id = l.id, name = l.name, isDefault = l.isDefault, currencyCode = l.currencyCode, branchId = l.branchId,
                    customerSiteId = l.customerSiteId, basePricelistId = l.basePricelistId, validFrom = l.validFrom,
                    validTo = l.validTo, tillSelectable = l.tillSelectable,
                    items = byList[l.id].orEmpty().map { r ->
                        PriceRule(
                            scope = r.scope, productId = r.productId, productCategoryId = r.productCategoryId, partnerId = r.partnerId,
                            partnerCategoryId = r.partnerCategoryId, variantId = r.variantId, uomId = r.uomId,
                            minQuantity = r.minQuantity, branchId = r.branchId, validFrom = r.validFrom, validTo = r.validTo,
                            compute = r.compute, value = r.value?.toDoubleOrNull() ?: 0.0, priority = r.priority,
                        )
                    },
                )
            }
        }

        internal fun goods(product: ProductEntity, variant: ProductVariantEntity?, units: List<ProductUomEntity>): PriceEngine.Goods =
            PriceEngine.Goods(
                productId = product.id,
                categoryId = product.categoryId,
                listPrice = variant?.price ?: product.salesPrice,
                baseUomId = product.uomId,
                salesUomId = product.salesUomId,
                salesFactor = units.find { it.uomId == product.salesUomId }?.factor?.toDoubleOrNull()?.takeIf { it > 0 } ?: 1.0,
                variantId = variant?.id,
                packs = packs(units, variant?.id),
            )

        /** A variant has only its own pack prices, never the product's. */
        internal fun packs(units: List<ProductUomEntity>, variantId: String?): List<PriceEngine.Pack> =
            units.filter { it.pack }.map { u ->
                val own = if (variantId != null) amounts(u.variantPricesJson)[variantId] else u.salePrice
                PriceEngine.Pack(u.uomId, u.factor.toDoubleOrNull() ?: 0.0, own?.toDoubleOrNull())
            }

        /** `{"<variantId>":"5.4"}`. */
        internal fun amounts(json: String?): Map<String, String> = json?.let {
            runCatching {
                (Json.parseToJsonElement(it) as JsonObject).mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { a -> k to a } }.toMap()
            }.getOrNull()
        } ?: emptyMap()

        /** What one of a product costs on the list of the sale, for the tiles; null: the shelf price as ever. */
        internal fun tilePrice(
            product: ProductEntity,
            variant: ProductVariantEntity?,
            units: List<ProductUomEntity>,
            lists: List<PriceList>,
            inForce: String?,
            customerId: String?,
            today: String,
        ): Double? {
            val list = lists.find { it.id == inForce }?.takeIf { !it.isDefault } ?: return null
            // Sold in a unit the till cannot convert: a price for the base unit would be a wrong one.
            if (product.salesUomId != null && product.salesUomId != product.uomId && units.none { it.uomId == product.salesUomId }) return null
            val e = PriceEngine.estimate(
                goods(product, variant, units).copy(packs = emptyList()), 1.0, lists, today,
                PriceEngine.Customer(customerId ?: ""), chosenListId = list.id, fallBack = false,
            )
            return e.net.takeIf { e.source == PriceEngine.Source.PRICE_LIST && !e.guess }
        }
    }
}
