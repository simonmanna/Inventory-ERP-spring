package com.poscafe.pos.ui.screens.report

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.poscafe.pos.data.local.dao.ExpenseDao
import com.poscafe.pos.data.local.dao.InventoryDao
import com.poscafe.pos.data.local.dao.MenuDao
import com.poscafe.pos.data.local.dao.ProductDao
import com.poscafe.pos.data.local.dao.ProductVariantDao
import com.poscafe.pos.data.local.dao.SyncStateDao
import com.poscafe.pos.data.repo.AuthRepository
import com.poscafe.pos.data.repo.PosReport
import com.poscafe.pos.data.repo.PosSummary
import com.poscafe.pos.data.repo.StockRepository
import com.poscafe.pos.ui.screens.allowed
import com.poscafe.pos.ui.screens.manage.isLowStock
import com.poscafe.pos.ui.screens.report.PosReportViewModel.Period
import com.poscafe.pos.ui.screens.report.PosReportViewModel.Preset
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject

/** Reads which items are low, by the rule and the quantities of the Stock screen. */
class LowStockSource @Inject constructor(
    private val stock: StockRepository,
    private val menuDao: MenuDao,
    private val productDao: ProductDao,
    private val variantDao: ProductVariantDao,
    private val inventoryDao: InventoryDao,
    private val syncStateDao: SyncStateDao,
) {
    internal suspend fun load(): StockNow {
        val moved = inventoryDao.productStockLevels().first()
        // The office's figure when this device has one, its own movements otherwise.
        val byVariant = moved.associate { (it.productId to it.variantId) to it.onHand } + stock.variantOnHand()
        val byProduct = moved.groupBy({ it.productId }, { it.onHand }).mapValues { (_, qs) -> qs.sum() } + stock.productOnHand()
        val variants = variantDao.allActive().first().groupBy { it.productId }
        val products = productDao.all().first().filter { it.isActive && !it.isService }.flatMap { p ->
            val own = variants[p.id].orEmpty()
            if (p.hasVariants && own.isNotEmpty()) {
                own.map { LowItem("${p.name} · ${it.name}", byVariant[p.id to it.id] ?: 0.0) }
            } else {
                listOf(LowItem(p.name, byProduct[p.id] ?: 0.0))
            }
        }
        // A menu item is made to order: it has a stock to run out of only when someone gave it a reorder point.
        val reorder = menuDao.allLocalMeta().first().mapNotNull { m -> m.reorderPoint?.let { m.menuItemId to it } }.toMap()
        val menuStock = inventoryDao.stockLevels().first().associate { it.menuItemId to it.onHand }
        val menuLow = menuDao.allItemsIncludingUnavailable().first()
            .filter { it.id in reorder && isLowStock(menuStock[it.id] ?: 0.0, reorder[it.id]) }
            .map { LowItem(it.name, menuStock[it.id] ?: 0.0) }
        // Without a stock location every product would read as finished: that is "not known", not "none left".
        val productsKnown = !stock.syncsStock || stock.location() != null
        return StockNow(
            known = productsKnown || reorder.isNotEmpty(),
            low = (if (productsKnown) products.filter { isLowStock(it.onHand, null) } else emptyList()) + menuLow,
            updatedAt = if (stock.syncsStock) syncStateDao.get()?.lastPullAt else null,
        )
    }
}

/**
 * The Easy Report (dashboard tile and POS sidebar): tap a button, read the answer in plain English. The figures come
 * through [PosReportSource] and [PosSummary], so they match the Summary and work offline; [EasyReport] words them.
 */
@HiltViewModel
class EasyReportViewModel @Inject constructor(
    private val source: PosReportSource,
    private val expenseDao: ExpenseDao,
    private val lowStock: LowStockSource,
    auth: AuthRepository,
) : ViewModel() {

    private val zone: ZoneId = ZoneId.systemDefault()

    /** Low stock only for those who may open the Stock screen. */
    internal val questions: List<EasyQuestion> = EasyQuestion.entries.filter {
        it != EasyQuestion.LowStock || allowed(auth.current?.permissions.orEmpty(), setOf("inventory:read"))
    }

    internal var question by mutableStateOf(EasyQuestion.Today); private set

    /** The answer to [question]; null while it is being worked out or when it failed. */
    internal var answer by mutableStateOf<EasyAnswer?>(null); private set
    var failed by mutableStateOf(false); private set

    private var job: Job? = null

    // Last, after every property above: ask() runs at once and touches them all.
    init { ask(EasyQuestion.Today) }

    internal fun ask(q: EasyQuestion) {
        job?.cancel()
        question = q
        // The last answer must not stand under the new question.
        answer = null
        failed = false
        job = viewModelScope.launch {
            try {
                answer = if (q == EasyQuestion.LowStock) EasyReport.lowStock(lowStock.load(), zone) else figures(q)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("EasyReport", "the answer could not be worked out", e)
                failed = true
            }
        }
    }

    private suspend fun figures(q: EasyQuestion): EasyAnswer {
        val today = LocalDate.now(zone)
        val w = when (q) {
            EasyQuestion.Today -> ReportWindow.of(Period.Today, today)!!
            EasyQuestion.Yesterday -> ReportWindow.of(Preset.Yesterday, today)
            EasyQuestion.Week -> ReportWindow.of(Period.Week, today)!!
            EasyQuestion.TopProducts -> ReportWindow.of(Preset.Last7, today)
            else -> ReportWindow.of(Period.Month, today)!!
        }
        fun startOf(d: LocalDate) = d.atStartOfDay(zone).toInstant().toEpochMilli()
        val (prevFrom, prevTo) = w.previous
        val start = startOf(w.from)
        val end = startOf(w.to.plusDays(1))
        val prevStart = startOf(prevFrom)
        val data = source.load(start, end, prevStart)
        val spent = expenseDao.between(minOf(prevStart, start), end)
        return withContext(Dispatchers.Default) {
            val r = data.build(PosReport.Filter(w.from, w.to), zone)
            val before = data.build(PosReport.Filter(prevFrom, prevTo), zone)
            val f = PosSummary.figures(r, PosSummary.expenses(spent, start, end))
            val b = PosSummary.figures(before, PosSummary.expenses(spent, prevStart, startOf(prevTo.plusDays(1))))
            when (q) {
                EasyQuestion.TopProducts -> EasyReport.topProducts(r)
                EasyQuestion.Expenses -> EasyReport.expenses(f, b)
                EasyQuestion.Profit -> EasyReport.profit(r, f)
                else -> EasyReport.sales(q, r, f, b)
            }
        }
    }
}
