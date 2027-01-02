package com.poscafe.pos.data.repo

import androidx.room.withTransaction
import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.local.PosDatabase
import com.poscafe.pos.data.local.entity.OpQueueEntity
import com.poscafe.pos.data.local.entity.PriceRuleEntity
import com.poscafe.pos.data.local.entity.ProductEntity
import com.poscafe.pos.data.local.entity.ProductUomEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.math.BigDecimal
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Changing selling prices from the phone (ADR-S119, operation `price.change`), with or without a connection. A change
 * names the price the person saw; the main server makes it only when that is still the price, else it refuses it and a
 * person decides. So the tills of this phone keep the old price until the server sends the new one.
 */
@Singleton
class PriceChanges @Inject constructor(
    private val db: PosDatabase,
    private val auth: AuthRepository,
    private val config: DeviceConfig,
) {
    /** One selling price: of a product or one of its variants, for one or for a pack, normal or on a price list. */
    data class Target(val productId: String, val pricelistId: String? = null, val variantId: String? = null, val uomId: String? = null)

    /**
     * @property price what the server has, as it wrote it; null for none.
     * @property waiting the newest change on its way, which has [next] as its price.
     * @property refused why the server did not make the last change, when nobody has dealt with it yet.
     */
    data class Row(
        val target: Target,
        val group: String,
        val label: String,
        val price: String?,
        val waiting: Boolean = false,
        val next: String? = null,
        val refused: String? = null,
        val mayChange: Boolean = true,
    )

    private class Open(val op: OpQueueEntity, val target: Target, val price: String?)

    /** The prices of [productId], with the changes that are on their way. Empty until a sync sent what they are checked against. */
    fun rows(productId: String): Flow<List<Row>> = combine(
        db.opQueueDao().openPriceChanges(), db.opQueueDao().failed(), db.priceListDao().listsFlow(), db.productDao().changes(),
    ) { open, failed, _, _ -> rowsNow(productId, open, failed) }.flowOn(Dispatchers.IO)

    /** The normal price of [productId] is being changed: another edit of the product now could put the old one back. */
    suspend fun onItsWay(productId: String): Boolean =
        db.opQueueDao().openPriceChangesNow().mapNotNull(::read).any { it.target == Target(productId) }

    private suspend fun rowsNow(productId: String, open: List<OpQueueEntity>, failed: List<OpQueueEntity>): List<Row> {
        val product = db.productDao().byId(productId) ?: return emptyList()
        if (product.storedPrice == null && product.salesPrice != 0.0) return emptyList() // from before the last sync
        val waiting = open.mapNotNull(::read).associateBy { it.target } // oldest first: the newest stays
        val refused = failed.filter { it.type == TYPE && !it.retryable }.mapNotNull(::read).associateBy { it.target }
        return stored(product).map { row ->
            val next = waiting[row.target]
            row.copy(waiting = next != null, next = next?.price, refused = refused[row.target]?.op?.lastError)
        }
    }

    /** Every price of the product as the server has it. */
    private suspend fun stored(product: ProductEntity): List<Row> {
        val normal = auth.currentHas(NORMAL_RIGHT)
        val onLists = auth.currentHas(LIST_RIGHT)
        val packs = db.productUomDao().forProduct(product.id).filter { it.storedKnown && (it.pack || it.storedSalePrice != null) }
            .sortedBy { it.factor.toDoubleOrNull() ?: 0.0 }
        val variants = db.productVariantDao().forProduct(product.id).filter { it.ownPriceKnown }
        val one = product.uomName ?: "Single"
        val out = mutableListOf<Row>()
        out += Row(Target(product.id), NORMAL_PRICE, "Price", product.storedPrice, mayChange = normal)
        packs.mapTo(out) { Row(Target(product.id, uomId = it.uomId), NORMAL_PRICE, it.label(), it.storedSalePrice, mayChange = normal) }
        for (v in variants) {
            out += Row(Target(product.id, variantId = v.id), NORMAL_PRICE, v.name, v.ownPrice, mayChange = normal)
            packs.mapTo(out) {
                Row(
                    Target(product.id, variantId = v.id, uomId = it.uomId), NORMAL_PRICE, "${v.name} · ${it.label()}",
                    TillPricing.amounts(it.storedVariantPricesJson)[v.id], mayChange = normal,
                )
            }
        }
        val rules = db.priceListDao().rulesOf(product.id)
        for (list in db.priceListDao().lists()) {
            fun row(variantId: String?, uomId: String?, label: String) = Row(
                Target(product.id, list.id, variantId, uomId), list.name, label,
                rules.find { it.priceListId == list.id && it.isPlain(variantId, uomId, product.uomId) }?.value, mayChange = onLists,
            )
            out += row(null, null, one)
            packs.mapTo(out) { row(null, it.uomId, it.label()) }
            for (v in variants) {
                out += row(v.id, null, v.name)
                packs.mapTo(out) { row(v.id, it.uomId, "${v.name} · ${it.label()}") }
            }
        }
        return out
    }

    /**
     * Queue the change of [target] to [price] (null: take the price away). A change the server had refused for the same
     * price is closed by it.
     */
    suspend fun change(target: Target, price: String?) {
        check(!config.standalone) { "Price changes are sent to a server; this device has none" }
        val actor = auth.current ?: throw IllegalStateException("Sign in first")
        val wanted = price?.let(::amount)
        require(price == null || wanted != null) { "Enter a price: at most 12 digits before the point and 6 after it" }
        db.withTransaction {
            val dao = db.opQueueDao()
            val failed = dao.failedOfType(TYPE).filter { !it.retryable && read(it)?.target == target }
            val row = rowsNow(target.productId, dao.openPriceChangesNow(), failed).find { it.target == target }
            requireNotNull(row) { "Sync this phone first: the price it has may be an old one" }
            check(row.mayChange) { "You do not have permission to change this price" }
            val was = if (row.waiting) row.next else row.price
            if (same(was, wanted)) return@withTransaction
            require(wanted != null || target != Target(target.productId)) { "Enter a price" }
            val opId = UUID.randomUUID().toString()
            failed.forEach { dao.supersede(it.opId, "Changed again by ${actor.displayName} as $opId — ${it.lastError ?: "rejected"}") }
            dao.enqueueNext { seq ->
                OpQueueEntity(
                    opId = opId,
                    deviceSeq = seq,
                    type = TYPE,
                    actorUserId = actor.userId,
                    occurredAt = System.currentTimeMillis(),
                    payloadJson = payload(target, wanted, was).toString(),
                    status = "queued",
                    attempts = 0,
                    lastError = null,
                    supersedesOpId = failed.lastOrNull()?.let { it.wireOpId ?: it.opId },
                )
            }
        }
    }

    private fun read(op: OpQueueEntity): Open? = runCatching {
        val o = Json.parseToJsonElement(op.payloadJson) as JsonObject
        fun text(key: String) = (o[key] as? JsonPrimitive)?.contentOrNull
        Open(op, Target(text("productId")!!, text("pricelistId"), text("variantId"), text("uomId")), text("price"))
    }.getOrNull()

    companion object {
        const val TYPE = "price.change"
        const val NORMAL_RIGHT = "product:update"
        const val LIST_RIGHT = "sales:pricing:manage"
        private const val NORMAL_PRICE = "Normal prices"

        internal fun payload(target: Target, price: String?, was: String?): JsonObject = buildJsonObject {
            put("productId", target.productId)
            put("price", price?.let(::JsonPrimitive) ?: JsonNull)
            put("was", was?.let(::JsonPrimitive) ?: JsonNull)
            target.pricelistId?.let { put("pricelistId", it) }
            target.variantId?.let { put("variantId", it) }
            target.uomId?.let { put("uomId", it) }
        }

        /** What was typed as the server takes it; null when it is no such amount. */
        internal fun amount(text: String): String? {
            val n = text.trim().toBigDecimalOrNull()?.takeIf { it.signum() >= 0 } ?: return null
            val plain = if (n.signum() == 0) BigDecimal.ZERO else n.stripTrailingZeros()
            if (plain.scale() > 6 || plain.precision() - plain.scale() > 12) return null
            return plain.toPlainString()
        }

        private fun same(a: String?, b: String?): Boolean {
            val x = a?.toBigDecimalOrNull()
            val y = b?.toBigDecimalOrNull()
            return if (x == null || y == null) x == y else x.compareTo(y) == 0
        }

        /** The product's own price on a list, as opposed to a special one (from a quantity, for one customer, for some days). */
        internal fun PriceRuleEntity.isPlain(variant: String?, unit: String?, stockUnit: String?): Boolean =
            scope == "product" && compute == "fixed" && minQuantity == 0.0 && variantId == variant &&
                uomId.takeIf { it != stockUnit } == unit.takeIf { it != stockUnit } && partnerId == null &&
                partnerCategoryId == null && branchId == null && validFrom == null && validTo == null

        private fun ProductUomEntity.label(): String = uomName ?: uomCode ?: "Pack"
    }
}
