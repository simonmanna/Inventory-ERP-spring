package com.poscafe.pos.ui.screens.report

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.poscafe.pos.data.repo.BlindClose
import com.poscafe.pos.ui.components.EmptyState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
class BlindReportsViewModel @Inject constructor(blindClose: BlindClose) : ViewModel() {
    /** Null until known: nothing is drawn, so no figure flashes by. */
    val hidden = blindClose.hidden.stateIn(viewModelScope, SharingStarted.Eagerly, null)
}

/**
 * Blind session closing: the reports break the sales down by payment method, which tells the cash in the drawer. A
 * cashier who closes blind reads them once the shift is closed.
 */
@Composable
fun BlindReports(onBack: () -> Unit, vm: BlindReportsViewModel = hiltViewModel(), report: @Composable () -> Unit) {
    val hidden by vm.hidden.collectAsStateWithLifecycle()
    when (hidden?.cash) {
        null -> Unit
        false -> report()
        true -> BlindReportsNotice(onBack)
    }
}

@Composable
internal fun BlindReportsNotice(onBack: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(8.dp)) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back") }
        EmptyState(
            icon = Icons.Outlined.VisibilityOff,
            title = "Hidden until the shift is closed",
            subtitle = "This company closes its shifts blind. Close the shift, or ask a supervisor, to see the sales reports.",
            modifier = Modifier.fillMaxSize(),
        )
    }
}
