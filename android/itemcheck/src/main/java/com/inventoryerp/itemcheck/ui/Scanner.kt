package com.inventoryerp.itemcheck.ui

import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.inventoryerp.itemcheck.Bench
import com.inventoryerp.itemcheck.till.Link
import com.inventoryerp.itemcheck.till.TillKeyboard
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val TEST_CODE = "6001234567890"

/** Finds out whether this phone can hand its scans to the till's computer the way a Bluetooth hand scanner does. */
@Composable
fun Scanner(bench: Bench, home: () -> Unit) {
    val scope = rememberCoroutineScope()
    fun found(works: Boolean, note: String) = scope.launch { bench.shop.note { it.copy(bluetooth = works, bluetoothNote = note) } }
    Sheet("This phone as the till's scanner", home) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            Note(Tone.STOP, "Not possible with this phone", text = "It needs Android 9 or newer; this phone has Android ${Build.VERSION.RELEASE}.")
            SmallButton("Write that down", Modifier.fillMaxWidth()) { found(false, "Android ${Build.VERSION.RELEASE}"); home() }
        } else Keyboard { works, note -> found(works, note) }
    }
}

@androidx.annotation.RequiresApi(Build.VERSION_CODES.P)
@Composable
private fun Keyboard(found: (Boolean, String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyboard = remember { TillKeyboard(context) }
    val link by keyboard.link.collectAsState()
    var typed by remember { mutableStateOf<Boolean?>(null) }
    var answered by remember { mutableStateOf<Boolean?>(null) }
    val rights = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { keyboard.start() }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { keyboard.start() }
    val visible = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { }
    /** Some phones never answer instead of saying no. */
    var silent by remember { mutableStateOf(false) }
    LaunchedEffect(link) { silent = false; if (link == Link.Starting) { delay(8_000); silent = true } }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { keyboard.start() }
    DisposableEffect(Unit) { onDispose { keyboard.stop() } }
    val now = link
    when {
        now == Link.NotPossible || now == Link.Starting && silent -> {
            Note(Tone.STOP, "This phone does not offer it", text = "Its maker has switched this use of Bluetooth off.")
            SmallButton("Write that down", Modifier.fillMaxWidth()) { found(false, if (now == Link.NotPossible) "not offered by the phone" else "the phone gives no answer"); answered = false }
        }
        now == Link.Starting -> Note(Tone.INFO, "One moment")
        now == Link.NotAllowed -> Note(Tone.LOOK, "The app needs the right to use Bluetooth") { SmallButton("Allow it") { rights.launch(TillKeyboard.missing(context).toTypedArray()) } }
        now == Link.BluetoothOff -> Note(Tone.LOOK, "Bluetooth is off") { SmallButton("Switch it on") { settings.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) } }
        now == Link.Ready -> {
            Note(Tone.INFO, "1. Pair the computer once", text = "Tap the button, then add a Bluetooth device on the till's computer and choose this phone.") {
                SmallButton("Let the computer find this phone") {
                    visible.launch(Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE).putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 180))
                }
            }
            Text("2. Then choose the computer here:")
            val paired = keyboard.paired()
            if (paired.isEmpty()) Text("No device is paired with this phone yet.")
            for ((name, address) in paired) SmallButton(name, Modifier.fillMaxWidth()) { keyboard.connect(address) }
        }
        now is Link.Connecting -> Note(Tone.INFO, "Connecting with ${now.name}", text = "The computer must be on and near.")
        now is Link.Connected -> {
            Note(Tone.GOOD, "Connected with ${now.name}", text = "Put the cursor into the search box of the till, or into an empty text file, then send the test code.")
            BigButton("Send $TEST_CODE") { scope.launch { typed = keyboard.type(TEST_CODE) } }
            if (typed == false) Note(Tone.STOP, "The code could not be sent")
            if (typed == true) {
                Text("Did $TEST_CODE appear on the computer?")
                SmallButton("Yes, all 13 digits", Modifier.fillMaxWidth()) { found(true, "computer ${now.name}"); answered = true }
                SmallButton("No, or not all of them", Modifier.fillMaxWidth()) { found(false, "connected, but the code did not arrive in full"); answered = true }
            }
        }
    }
    if (answered != null) Note(Tone.GOOD, "Written down for the result")
}
