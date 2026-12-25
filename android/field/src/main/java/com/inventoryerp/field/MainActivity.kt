package com.inventoryerp.field

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.Box
import com.inventoryerp.field.ui.FieldTheme
import com.inventoryerp.field.ui.Root
import com.inventoryerp.field.work.Work

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = FieldApp.of(this)
        setContent {
            FieldTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.safeDrawingPadding()) { Root(app) }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val s = FieldApp.of(this).state.value
        if (s is AppState.Open && s.shop.phone.state.value.person != null) Work.send(this)
    }
}
