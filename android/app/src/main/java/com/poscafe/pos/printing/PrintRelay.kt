package com.poscafe.pos.printing

import android.content.Context
import android.util.Base64
import android.util.Log
import com.poscafe.pos.data.DeviceConfig
import com.poscafe.pos.data.remote.PrintRelayApi
import com.poscafe.pos.data.remote.RelayFail
import com.poscafe.pos.data.remote.RelayJob
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import retrofit2.HttpException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * ADR-S096 relay: while enabled (More → Kitchen print relay, off by default), every 5 s pull this branch's kitchen
 * tickets, print each to its printer's host:port, then ack. A job already in the [RelayJournal] is acked without
 * printing (its earlier ack was lost). A print error is reported with `fail`; the server retries within its budget.
 */
@Singleton
class PrintRelay @Inject constructor(
    @ApplicationContext context: Context,
    private val config: DeviceConfig,
    private val api: PrintRelayApi,
    private val printer: ReceiptPrinter,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val journal = RelayJournal(context.getSharedPreferences("print-relay", Context.MODE_PRIVATE))
    private var started = false

    @Synchronized
    fun start() {
        if (started) return
        started = true
        scope.launch {
            while (isActive) {
                if (config.printRelayEnabled && config.deviceToken != null && !config.revoked.value) {
                    runCatching { pass() }.onFailure { e ->
                        if (e is HttpException && e.code() == 404) {
                            delay(60_000) // older server without relay routes
                        } else {
                            Log.w(TAG, "relay pass failed: ${e.message}")
                        }
                    }
                }
                delay(5_000)
            }
        }
    }

    private suspend fun pass() {
        for (job in api.pull()) {
            handle(job)
        }
    }

    private suspend fun handle(job: RelayJob) {
        if (journal.printed(job.id)) {
            runCatching { api.ack(job.id) }
            return
        }
        val target = parse(job.printer.connection)
        if (target == null) {
            runCatching { api.fail(job.id, RelayFail("Printer ${job.printer.name ?: job.printer.id} has no host:port")) }
            return
        }
        val printed = runCatching {
            printer.sendRaw(target.first, target.second, Base64.decode(job.escposBase64, Base64.DEFAULT))
        }
        if (printed.isSuccess) {
            journal.record(job.id)
            // A lost ack is safe: the lease runs out, the job turns "uncertain" and is never re-sent on its own.
            runCatching { api.ack(job.id) }
        } else {
            runCatching { api.fail(job.id, RelayFail(printed.exceptionOrNull()?.message ?: "print error")) }
        }
    }

    private fun parse(connection: String?): Pair<String, Int>? {
        val c = connection?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val colon = c.lastIndexOf(':')
        if (colon <= 0) return c to 9100
        val port = c.substring(colon + 1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        return c.substring(0, colon) to port
    }

    private companion object {
        const val TAG = "PrintRelay"
    }
}
