package com.inventoryerp.field

import android.app.Application
import android.content.Context
import android.os.Build
import com.inventoryerp.field.data.Api
import com.inventoryerp.field.data.Clocks
import com.inventoryerp.field.data.FieldDatabase
import com.inventoryerp.field.data.Jobs
import com.inventoryerp.field.data.KeyLostException
import com.inventoryerp.field.data.KeystoreWrap
import com.inventoryerp.field.data.News
import com.inventoryerp.field.data.Phone
import com.inventoryerp.field.data.PhoneClocks
import com.inventoryerp.field.data.Sync
import com.inventoryerp.field.data.SyncResult
import com.inventoryerp.field.data.Vault
import com.inventoryerp.field.work.Notices
import com.inventoryerp.field.work.Work
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/** Everything that works on the phone's data while it is open. */
class Workshop(val db: FieldDatabase, val vault: Vault, api: Api, clocks: Clocks, label: String, tell: (News) -> Unit = {}) {
    val dao = db.dao()
    val phone = Phone(dao, api, clocks, label)
    val jobs = Jobs(dao, vault, phone)
    val sync = Sync(dao, vault, phone, jobs, tell)
}

sealed interface AppState {
    data object Opening : AppState
    /** The Keystore key is gone; the saved work cannot be read. Said plainly, nothing deleted without the operator. */
    data object KeyLost : AppState
    data class Open(val shop: Workshop) : AppState
}

class FieldApp : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow<AppState>(AppState.Opening)
    val state: StateFlow<AppState> = _state

    /** The office emptied this phone: shown once on the sign-in form. */
    val emptied = MutableStateFlow(false)
    private val closing = Mutex()
    private val keyFile get() = File(filesDir, "key")
    private val photoDir get() = File(filesDir, "photos")

    override fun onCreate() {
        super.onCreate()
        Notices.channel(this)
        scope.launch(Dispatchers.IO) { open() }
    }

    private suspend fun open() {
        val vault = Vault(keyFile, photoDir, KeystoreWrap())
        try {
            val key = vault.open(saved = getDatabasePath(FieldDatabase.FILE).exists())
            val shop = Workshop(FieldDatabase.open(this, key), vault, Api(), PhoneClocks(this), "${Build.MANUFACTURER} ${Build.MODEL}".take(80)) { Notices.job(this, it) }
            shop.phone.load()
            _state.value = AppState.Open(shop)
            if (shop.phone.state.value.person != null) Work.start(this)
        } catch (e: KeyLostException) {
            _state.value = AppState.KeyLost
        }
    }

    suspend fun shop(): Workshop? = when (val s = state.first { it !is AppState.Opening }) {
        is AppState.Open -> s.shop
        else -> null
    }

    /** Runs to its end even when the system stops the job that asked for it: emptying a phone must not stop halfway. */
    suspend fun sync(): SyncResult = scope.async { syncNow() }.await()

    private suspend fun syncNow(): SyncResult {
        val shop = shop() ?: return SyncResult.DONE
        val result = shop.sync.run()
        if (result == SyncResult.WIPE) {
            val report = shop.phone.farewell()
            empty(shop)
            emptied.value = true
            Sync.report(report)
        }
        return result
    }

    /** The caller has shown which unsent jobs are lost and the operator agreed. */
    suspend fun signOut(shop: Workshop) {
        val lost = shop.dao.unsent().size
        val report = shop.phone.farewell("/signed-out", buildJsonObject { put("lostJobs", lost) })
        empty(shop)
        scope.launch { Sync.report(report) }
    }

    /** After [AppState.KeyLost], when the operator chose to start again. */
    suspend fun startAgain() = closing.withLock { erase(Vault(keyFile, photoDir, KeystoreWrap())) }

    private suspend fun empty(shop: Workshop) = closing.withLock {
        _state.value = AppState.Opening
        Work.stop(this)
        shop.sync.close()
        shop.db.close()
        erase(shop.vault)
    }

    private suspend fun erase(vault: Vault) {
        deleteDatabase(FieldDatabase.FILE)
        vault.wipe()
        Notices.clearAll(this)
        open()
    }

    companion object {
        fun of(context: Context) = context.applicationContext as FieldApp
    }
}
