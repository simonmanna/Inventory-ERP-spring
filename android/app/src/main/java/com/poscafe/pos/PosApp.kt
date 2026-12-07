package com.poscafe.pos

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.poscafe.pos.sync.ConnectivityMonitor
import com.poscafe.pos.sync.QueueWatcher
import com.poscafe.pos.sync.SyncWorker
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class PosApp : Application(), Configuration.Provider {

    @Inject lateinit var workerFactory: HiltWorkerFactory
    // Lazy (review M12): each of these opens the encrypted device config, which must not happen on the main thread.
    @Inject lateinit var connectivity: dagger.Lazy<ConnectivityMonitor>
    @Inject lateinit var queueWatcher: dagger.Lazy<QueueWatcher>
    @Inject lateinit var config: dagger.Lazy<com.poscafe.pos.data.DeviceConfig>
    @Inject lateinit var printRelay: dagger.Lazy<com.poscafe.pos.printing.PrintRelay>

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(workerFactory).build()

    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        SyncWorker.schedule(this)
        AppStartup.begin {
            val c = config.get()
            com.poscafe.pos.ui.components.Money.configure(c.currencyCode, c.currencyDecimals)
            com.poscafe.pos.data.backup.BackupWorker.apply(this, c.autoBackup)
            connectivity.get().start()
            queueWatcher.get().start()
            printRelay.get().start()
        }
    }
}
