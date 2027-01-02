package com.poscafe.pos.ui.screens.report

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material.icons.outlined.Assessment
import androidx.compose.material.icons.outlined.Payments
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.poscafe.pos.data.repo.PosReport
import com.poscafe.pos.data.repo.WholeShop
import com.poscafe.pos.ui.components.KVRow
import com.poscafe.pos.ui.components.Money
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The whole shop on the summary: [figures] null while they are read, or when [error] says why there are none. */
internal data class WholeShopUi(val figures: WholeShop.Figures? = null, val error: String? = null)

/** "This till" or "Whole shop". */
@Composable
internal fun ScopeChips(wholeShop: Boolean, onChoose: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = !wholeShop, onClick = { onChoose(false) }, label = { Text("This till") })
        FilterChip(selected = wholeShop, onClick = { onChoose(true) }, label = { Text("Whole shop") })
    }
}

@Composable
internal fun WholeShopPart(ui: WholeShopUi, zone: ZoneId, onRetry: () -> Unit) {
    val f = ui.figures
    if (f == null) {
        Column(
            Modifier.fillMaxWidth().padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (ui.error == null) {
                CircularProgressIndicator()
            } else {
                Text(ui.error, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(onClick = onRetry) { Text("Try again") }
            }
        }
        return
    }
    Column {
        f.asOf?.let {
            Box(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp)) {
                Text(dataAsOf(it, zone), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Section("Sales", subtitle = "All tills, after refunds, tax included", icon = Icons.Outlined.Payments, accent = KpiBlue) {
            SalesStatement(f.sales, f.refunds, f.net)
            HorizontalDivider(Modifier.padding(vertical = 10.dp), color = MaterialTheme.colorScheme.outlineVariant)
            KVRow("Receipts", "%,d".format(Locale.US, f.receipts))
            KVRow("Average sale", Money.format(f.average))
            KVRow("Discounts", Money.format(f.discounts))
            KVRow("Tax included", signedMoney(f.tax))
        }
        if (f.byMethod.isNotEmpty()) {
            Section("Paid by", icon = Icons.Outlined.AccountBalanceWallet) {
                f.byMethod.forEach { KVRow(PosReport.methodLabel(it.method), Money.format(it.total)) }
            }
        }
        f.profit?.let { p ->
            Section("Profit", subtitle = "Without tax", icon = Icons.Outlined.Assessment) {
                KVRow("Cost of goods", Money.format(p.cost))
                KVRow("Gross profit", signedMoney(p.gross))
                p.expenses?.let { KVRow("Expenses", signedMoney(it)) }
                p.net?.let { KVRow("Profit after expenses", signedMoney(it)) }
            }
        }
    }
}

/** "Data as of 14:05", with the day when it is not today. */
internal fun dataAsOf(at: Instant, zone: ZoneId, today: LocalDate = LocalDate.now(zone)): String {
    val t = at.atZone(zone)
    val pattern = if (t.toLocalDate() == today) "HH:mm" else "d MMM, HH:mm"
    return "Data as of " + t.format(DateTimeFormatter.ofPattern(pattern, Locale.ENGLISH))
}
