package com.inventoryerp.itemcheck

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.inventoryerp.itemcheck.ui.ItemCheckTheme
import com.inventoryerp.itemcheck.ui.Note
import com.inventoryerp.itemcheck.ui.PhoneLens
import com.inventoryerp.itemcheck.ui.Screens
import com.inventoryerp.itemcheck.ui.Tone

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The app is always light, so the clock and the buttons of the phone are always dark
        val bar = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        enableEdgeToEdge(bar, bar)
        val app = ItemCheckApp.of(this)
        setContent {
            ItemCheckTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.safeDrawingPadding()) {
                        val bench by app.bench.collectAsState()
                        val trouble by app.trouble.collectAsState()
                        val lens = remember { PhoneLens() }
                        val b = bench
                        when {
                            trouble != null -> Note(Tone.STOP, "Something went wrong", Modifier.padding(16.dp), "Close the app and open it again. If it comes back, send this text: $trouble")
                            b != null -> Screens(b, lens)
                            else -> Note(Tone.INFO, "One moment", Modifier.padding(16.dp))
                        }
                    }
                }
            }
        }
    }
}
