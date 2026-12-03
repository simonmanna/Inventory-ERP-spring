package com.poscafe.pos.ui.screens.lp

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.poscafe.pos.data.lp.LpCaseItem
import com.poscafe.pos.data.lp.LpInboxRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.launch

/** AI-2 manager inbox: open cases nobody has acknowledged, critical and overdue first. */
@HiltViewModel
class LpInboxViewModel @Inject constructor(private val repo: LpInboxRepository) : ViewModel() {
    var cases by mutableStateOf<List<LpCaseItem>>(emptyList())
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var busy by mutableStateOf(false)
        private set

    val canAssign: Boolean get() = repo.canAssign()
    val me: String? get() = repo.userId()

    fun load() {
        viewModelScope.launch {
            busy = true
            repo.inbox().onSuccess { cases = it; error = null }.onFailure { error = it.message }
            busy = false
        }
    }

    fun acknowledge(id: String) = act { repo.acknowledge(id) }
    fun assignToMe(id: String) = act { repo.assignToMe(id) }

    private fun act(block: suspend () -> Result<Unit>) {
        viewModelScope.launch {
            busy = true
            block().onFailure { error = it.message }
            busy = false
            load()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LpInboxScreen(onBack: () -> Unit, vm: LpInboxViewModel = hiltViewModel()) {
    LaunchedEffect(Unit) { vm.load() }
    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Loss-prevention cases") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") } },
        )
    }) { pad ->
        Column(Modifier.padding(pad).padding(16.dp).fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "A case is a difference between what was recorded and what was counted or seen. It states no cause until a reviewer does.",
                style = MaterialTheme.typography.bodySmall,
            )
            vm.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (!vm.busy && vm.error == null && vm.cases.isEmpty()) Text("Nothing waits for acknowledgement.")
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(vm.cases, key = { it.id }) { c ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("${c.number} · ${c.severity}${if (c.overdue()) " · overdue" else ""}", style = MaterialTheme.typography.labelMedium)
                            Text(c.title, style = MaterialTheme.typography.titleSmall)
                            Text(
                                listOfNotNull(c.businessDate, c.subjectName, c.assigneeName?.let { "assigned to $it" }).joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(enabled = !vm.busy, onClick = { vm.acknowledge(c.id) }) { Text("Acknowledge") }
                                if (vm.canAssign && c.assigneeId != vm.me) {
                                    OutlinedButton(enabled = !vm.busy, onClick = { vm.assignToMe(c.id) }) { Text("Assign to me") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
