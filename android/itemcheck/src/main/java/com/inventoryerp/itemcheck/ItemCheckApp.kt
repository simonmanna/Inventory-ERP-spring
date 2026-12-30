package com.inventoryerp.itemcheck

import android.app.Application
import android.content.Context
import com.inventoryerp.itemcheck.data.Shop
import com.inventoryerp.itemcheck.eyes.Eyes
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

class ItemCheckApp : Application() {
    private val _bench = MutableStateFlow<Bench?>(null)
    private val _trouble = MutableStateFlow<String?>(null)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> _trouble.value = "${e.javaClass.simpleName}: ${e.message}" })

    /** Null while the app opens. */
    val bench: StateFlow<Bench?> = _bench
    val trouble: StateFlow<String?> = _trouble

    override fun onCreate() {
        super.onCreate()
        scope.launch {
            val bench = Bench(Shop(File(filesDir, "shop").apply(File::mkdirs)), Eyes(this@ItemCheckApp), scope)
            bench.open()
            _bench.value = bench
        }
    }

    companion object {
        fun of(context: Context) = context.applicationContext as ItemCheckApp
    }
}
