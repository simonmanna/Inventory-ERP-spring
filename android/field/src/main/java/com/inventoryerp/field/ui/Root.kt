package com.inventoryerp.field.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.inventoryerp.field.AppState
import com.inventoryerp.field.FieldApp
import com.inventoryerp.field.R
import com.inventoryerp.field.Workshop
import com.inventoryerp.field.data.ApiException
import com.inventoryerp.field.data.JobClosed
import com.inventoryerp.field.data.PhoneBlocked
import com.inventoryerp.field.data.PhoneLocked
import com.inventoryerp.field.data.SignInNeeded
import com.inventoryerp.field.work.Work
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException

/** What the screens may do. Work goes on when a screen closes; what went wrong is said at the bottom. */
class Actions(
    val shop: Workshop, private val scope: CoroutineScope, private val say: (Int) -> Unit, private val sayText: (String) -> Unit,
    val send: () -> Unit, val signOut: () -> Unit,
) {
    fun act(done: () -> Unit = {}, work: suspend Workshop.() -> Unit) {
        scope.launch {
            try {
                shop.work()
                done()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                when (e) {
                    is PhoneLocked -> say(R.string.offline_locked)
                    is SignInNeeded -> say(R.string.session_ended)
                    is PhoneBlocked -> { shop.phone.blocked(); send() }
                    is JobClosed -> say(R.string.job_closed)
                    is IOException -> say(R.string.no_connection)
                    is ApiException -> sayText(e.message.orEmpty())
                    else -> say(R.string.went_wrong)
                }
            }
        }
    }
}

@Composable
fun Root(app: FieldApp) {
    val state by app.state.collectAsStateWithLifecycle()
    when (val s = state) {
        AppState.Opening -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
        AppState.KeyLost -> KeyLost { app.scope.launch { app.startAgain() } }
        is AppState.Open -> {
            val context = LocalContext.current
            val resources = LocalResources.current
            val bar = remember { SnackbarHostState() }
            val texts = remember { Channel<String>(Channel.BUFFERED) }
            LaunchedEffect(Unit) { for (t in texts) bar.showSnackbar(t) }
            val actions = remember(s.shop, resources) {
                Actions(
                    s.shop, app.scope, { texts.trySend(resources.getString(it)) }, { texts.trySend(it) },
                    send = { Work.start(context) }, signOut = { app.scope.launch { app.signOut(s.shop) } },
                )
            }
            Box(Modifier.fillMaxSize()) {
                val emptied by app.emptied.collectAsStateWithLifecycle()
                Screens(actions, emptied) { app.emptied.value = false }
                SnackbarHost(bar, Modifier.align(Alignment.BottomCenter))
            }
        }
    }
}

@Composable
private fun KeyLost(startAgain: () -> Unit) {
    var ask by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(24.dp), Arrangement.spacedBy(16.dp, Alignment.CenterVertically)) {
        Text(stringResource(R.string.key_lost_title), style = MaterialTheme.typography.headlineSmall)
        Text(stringResource(R.string.key_lost))
        BigButton(stringResource(R.string.start_again), danger = true) { ask = true }
    }
    if (ask) Ask(stringResource(R.string.start_again), stringResource(R.string.start_again_ask), stringResource(R.string.start_again), true, startAgain) { ask = false }
}

/** Where the operator is; one string so that it survives the system closing the app. */
@Composable
fun Screens(actions: Actions, emptied: Boolean, seen: () -> Unit) {
    val phone by actions.shop.phone.state.collectAsStateWithLifecycle()
    var at by rememberSaveable { mutableStateOf("jobs") }
    // The days left change while the app is open
    var minute by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(60_000); actions.act { this.phone.tick() }; minute++ } }
    val left = remember(phone, minute) { actions.shop.phone.left() }
    val may = phone.person != null && !phone.blocked && left?.locked == false

    when {
        phone.person == null -> SignInScreen(actions, null, emptied) { seen(); at = "jobs" }
        phone.blocked -> Column(Modifier.fillMaxSize().padding(24.dp), Arrangement.spacedBy(16.dp, Alignment.CenterVertically)) {
            Text(stringResource(R.string.blocked_title), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.blocked))
            BigButton(stringResource(R.string.try_again)) { actions.send() }
        }
        at == "signin" -> {
            BackHandler { at = "jobs" }
            SignInScreen(actions, phone.person, false) { at = "jobs" }
        }
        at == "new" && may -> {
            BackHandler { at = "jobs" }
            HeaderScreen(actions, null, phone.salespeople, { at = "jobs" }) { at = "job/$it" }
        }
        at.startsWith("job/") && may -> {
            BackHandler { at = "jobs" }
            JobScreen(actions, at.removePrefix("job/"), phone.salespeople) { at = if (it == null) "jobs" else "job/$it" }
        }
        else -> JobsScreen(actions, phone, left, may) { at = it }
    }
}
