package com.inventoryerp.field.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.inventoryerp.field.R
import com.inventoryerp.field.data.Contact
import com.inventoryerp.field.data.JobRow
import com.inventoryerp.field.data.Measure
import com.inventoryerp.field.data.untilClosed
import com.inventoryerp.field.data.PhoneState

@Composable
fun stateText(j: JobRow): String = stringResource(
    when {
        j.conflict -> R.string.state_decide
        j.problem != null -> R.string.state_problem
        j.send || j.pending != null -> R.string.state_waiting
        j.quoted -> R.string.state_quoted
        j.status == "submitted" -> R.string.state_sent
        j.status == "cancelled" -> R.string.state_cancelled
        j.job.question != null && j.status == "draft" -> R.string.state_question
        j.job.groups.isEmpty() && j.revision != null -> R.string.state_to_measure
        else -> R.string.state_draft
    },
)

@Composable
fun JobsScreen(actions: Actions, phone: PhoneState, left: Contact.Left?, may: Boolean, go: (String) -> Unit) {
    val jobs by remember { actions.shop.dao.jobs().untilClosed() }.collectAsStateWithLifecycle(emptyList())
    var losing by remember { mutableStateOf<List<JobRow>?>(null) }
    if (Build.VERSION.SDK_INT >= 33) {
        val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
        LaunchedEffect(Unit) { ask.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }
    Column(Modifier.fillMaxSize()) {
        TopBar(stringResource(R.string.my_jobs)) {
            TextButton(actions.send) { Text(stringResource(R.string.refresh)) }
            TextButton({ actions.act { losing = dao.unsent() } }) { Text(stringResource(R.string.sign_out)) }
        }
        Column(Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
            when {
                left == null -> Note(stringResource(R.string.first_contact), Tone.INFO)
                left.clockWrong -> Note(stringResource(R.string.clock_wrong), Tone.STOP)
                left.locked -> Note(stringResource(R.string.offline_locked), Tone.STOP)
                left.warn -> Note(if (left.days <= 1) stringResource(R.string.offline_last_day) else stringResource(R.string.offline_days, left.days))
            }
            if (phone.person?.signedIn == false) {
                Note(stringResource(R.string.session_ended)) { TextButton({ go("signin") }) { Text(stringResource(R.string.sign_in)) } }
            }
        }
        LazyColumn(Modifier.weight(1f).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item { Text(phone.person?.name.orEmpty(), Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (jobs.isEmpty()) item { Text(stringResource(R.string.no_jobs), Modifier.padding(vertical = 32.dp)) }
            items(jobs, { it.id }) { j -> JobCard(j, may) { go("job/${j.id}") } }
        }
        Column(Modifier.padding(16.dp)) { BigButton(stringResource(R.string.new_job), may) { go("new") } }
    }
    losing?.let { unsent ->
        Ask(
            stringResource(R.string.sign_out),
            if (unsent.isEmpty()) stringResource(R.string.sign_out_ask)
            else stringResource(R.string.sign_out_lost, unsent.joinToString("\n") { "• " + (it.job.title.ifBlank { it.number ?: "?" }) }),
            stringResource(if (unsent.isEmpty()) R.string.sign_out else R.string.sign_out_anyway), unsent.isNotEmpty(), actions.signOut,
        ) { losing = null }
    }
}

@Composable
private fun JobCard(j: JobRow, may: Boolean, open: () -> Unit) {
    val job = j.job
    Card(open, Modifier.fillMaxWidth(), enabled = may, shape = MaterialTheme.shapes.large, colors = CardDefaults.cardColors(MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
                Text(job.title.ifBlank { stringResource(R.string.no_name) }, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Text(
                    stateText(j), style = MaterialTheme.typography.labelLarge,
                    color = if (j.conflict || j.problem != null || j.open && j.job.question != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
            }
            listOfNotNull(j.number, job.place.ifBlank { null }, job.plannedDate).takeIf { it.isNotEmpty() }
                ?.let { Text(it.joinToString(" · "), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (job.groups.isNotEmpty()) {
                val t = Measure.totals(job.unit, job.groups)
                Text(stringResource(R.string.totals, t.rows, t.pieces, two(t.area)), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
