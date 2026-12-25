package com.poscafe.pos.ui.screens.report

import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.local.dao.CashSessionDao
import com.poscafe.pos.data.local.dao.CustomerDao
import com.poscafe.pos.data.local.dao.MenuDao
import com.poscafe.pos.data.local.dao.OpQueueDao
import com.poscafe.pos.data.local.dao.ProductDao
import com.poscafe.pos.data.local.dao.RefundDao
import com.poscafe.pos.data.local.dao.SaleDao
import com.poscafe.pos.data.local.dao.StaffDao
import com.poscafe.pos.data.local.entity.LocalCashMovementEntity
import com.poscafe.pos.data.local.entity.LocalRefundEntity
import com.poscafe.pos.data.local.entity.LocalSaleEntity
import com.poscafe.pos.data.repo.PosReport
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.ZoneId
import javax.inject.Inject

/**
 * Reads what [PosReport.build] needs from the till's database: sales, refunds, cash movements, and the lookups that
 * name cashiers, groups and customers and price the goods at cost. The POS report and the summary both read through
 * it, so a sale always counts the same on both.
 */
class PosReportSource @Inject constructor(
    private val saleDao: SaleDao,
    private val refundDao: RefundDao,
    private val cashDao: CashSessionDao,
    private val menuDao: MenuDao,
    private val productDao: ProductDao,
    private val staffDao: StaffDao,
    private val customerDao: CustomerDao,
    private val opQueueDao: OpQueueDao,
    private val config: DeviceConfig,
) {

    /** The rows of one window and the window it is compared with. */
    class Data(
        val sales: List<LocalSaleEntity>,
        val refunds: List<LocalRefundEntity>,
        val moves: List<LocalCashMovementEntity>,
        val lookups: PosReport.Lookups,
    ) {
        fun build(filter: PosReport.Filter, zone: ZoneId): PosReport.Result =
            PosReport.build(sales, refunds, moves, filter, zone, lookups)
    }

    /** Rows for the window [start, end) (epoch ms) and its comparison window, which starts at [prevStart]. */
    suspend fun load(start: Long, end: Long, prevStart: Long): Data {
        // Sales back to 60 days before the window too: refunds in the window may hit them.
        val salesFrom = minOf(prevStart, start - 60L * 86_400_000)
        val lookups = lookups(salesFrom, end)
        val sales = saleDao.between(salesFrom, end)
        // Refunds up to now: a refund given after the period still marks its receipt as refunded.
        val refunds = refundDao.between(prevStart, maxOf(end, System.currentTimeMillis() + 1))
        // A refund in the windows can be for a sale older than that: load it too, so the refund's tax, cost and cash
        // share are known. It falls outside every window, so it never counts as a sale.
        val loaded = sales.mapTo(HashSet()) { it.id }
        val older = refunds.filter { it.occurredAt < end }.map { it.saleLocalId }.distinct().filter { it !in loaded }
            .mapNotNull { saleDao.byId(it) }
        val moves = cashDao.movementsSince(prevStart).filter { it.occurredAt < end }
        return Data(sales + older, refunds, moves, lookups)
    }

    suspend fun lookups(from: Long, until: Long): PosReport.Lookups {
        val staff = staffDao.all().associate { it.id to listOfNotNull(it.firstName, it.lastName).joinToString(" ").ifBlank { it.email } }
        val menuCategories = menuDao.allCategoriesIncludingInactive().first().associate { it.id to it.name }
        val menuItems = menuDao.allItemsIncludingUnavailable().first().associateBy { it.id }
        val menuCost = menuDao.allLocalMeta().first().associate { it.menuItemId to (it.costMajor ?: 0.0) }
        val products = productDao.all().first().associateBy { it.id }
        // The customer is not a column of the sale: its checkout op (kept for good) carries the partner id.
        val customers = customerDao.all().first().associate { it.id to it.name }
        val partnerBySale = opQueueDao.saleCheckouts(from, until).mapNotNull { op ->
            runCatching { json.parseToJsonElement(op.payloadJson).jsonObject["partnerId"]?.jsonPrimitive?.content }
                .getOrNull()?.takeIf { it.isNotBlank() && it != "null" }?.let { op.opId to it }
        }.toMap()
        // Menu and product categories often share a name in different case ("PASTRIES" / "Pastries"):
        // one group, shown in its mixed-case spelling when there is one.
        val spelling = (menuCategories.values + products.values.mapNotNull { it.categoryName })
            .groupBy { it.trim().lowercase() }
            .mapValues { (_, names) -> names.firstOrNull { n -> n != n.uppercase() } ?: names.first() }
        fun group(name: String?) = name?.takeIf { it.isNotBlank() }?.let { spelling[it.trim().lowercase()] ?: it.trim() }
        return PosReport.Lookups(
            cashierName = { id -> staff[id] ?: "Unknown" },
            groupOf = { menuId, productId ->
                group(productId?.let { products[it]?.categoryName })
                    ?: group(menuId?.let { id -> menuItems[id]?.categoryId?.let(menuCategories::get) })
                    ?: "Other"
            },
            unitCostOf = { menuId, productId ->
                productId?.let { products[it]?.costPrice } ?: menuId?.let(menuCost::get) ?: 0.0
            },
            // A customer not (yet) on this till still is a customer, not a walk-in.
            customerOf = { saleId -> partnerBySale[saleId]?.let { customers[it]?.takeIf(String::isNotBlank) ?: "Account customer" } },
            baseCurrency = config.currencyCode,
        )
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}
