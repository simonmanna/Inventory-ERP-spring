package com.inventoryerp.field.work

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.inventoryerp.field.FieldApp
import com.inventoryerp.field.MainActivity
import com.inventoryerp.field.R
import com.inventoryerp.field.data.News
import com.inventoryerp.field.data.SyncResult
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/** Sends when there is a connection, and again later when the server did not answer. */
class SendWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        if (FieldApp.of(applicationContext).sync() == SyncResult.RETRY) Result.retry() else Result.success()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.retry() // nothing was lost: every step is written down before it goes out
    }
}

/** Without a connection: warns before the phone locks (C4). */
class WatchWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val shop = FieldApp.of(applicationContext).shop() ?: return Result.success()
        shop.phone.tick()
        val left = shop.phone.left()
        if (left != null && (left.warn || left.locked)) Notices.offline(applicationContext, left.days, left.locked, shop.dao.unsent().size)
        else Notices.clear(applicationContext)
        return Result.success()
    }
}

object Work {
    private const val SEND = "send"
    private const val REGULAR = "regular"
    private const val WATCH = "watch"
    private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun start(context: Context) {
        val wm = WorkManager.getInstance(context)
        wm.enqueueUniquePeriodicWork(
            REGULAR, ExistingPeriodicWorkPolicy.KEEP, PeriodicWorkRequestBuilder<SendWorker>(1, TimeUnit.HOURS).setConstraints(online).build(),
        )
        wm.enqueueUniquePeriodicWork(WATCH, ExistingPeriodicWorkPolicy.KEEP, PeriodicWorkRequestBuilder<WatchWorker>(8, TimeUnit.HOURS).build())
        send(context)
    }

    fun send(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            SEND, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<SendWorker>().setConstraints(online).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS).build(),
        )
    }

    fun stop(context: Context) {
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(REGULAR)
        wm.cancelUniqueWork(WATCH)
        // Not SEND: the wipe may be running in it, and with nobody signed in it ends by itself
    }
}

object Notices {
    private const val CHANNEL = "offline"
    private const val JOBS = "jobs"
    private const val ID = 1
    private const val JOB = 2

    fun channel(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL, context.getString(R.string.notice_channel), NotificationManager.IMPORTANCE_DEFAULT),
                NotificationChannel(JOBS, context.getString(R.string.notice_jobs), NotificationManager.IMPORTANCE_DEFAULT),
            ),
        )
    }

    private fun allowed(context: Context) =
        Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun open(context: Context) = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    /** One notice per job, the latest thing. Only the number: customers' names stay inside the encrypted app. */
    fun job(context: Context, news: News) {
        if (!allowed(context)) return
        val text = when (news.what) {
            News.What.NEW -> R.string.news_new
            News.What.QUESTION -> R.string.news_question
            News.What.QUOTED -> R.string.news_quoted
            News.What.CANCELLED -> R.string.news_cancelled
        }
        context.getSystemService(NotificationManager::class.java).notify(
            news.jobId, JOB,
            Notification.Builder(context, JOBS).setSmallIcon(R.drawable.ic_notification).setContentTitle(news.number)
                .setContentText(context.getString(text)).setContentIntent(open(context)).setAutoCancel(true).build(),
        )
    }

    fun offline(context: Context, days: Int, locked: Boolean, unsent: Int) {
        if (!allowed(context)) return
        val text = when {
            locked -> context.getString(R.string.offline_locked)
            days <= 1 -> context.getString(R.string.offline_last_day)
            else -> context.getString(R.string.offline_days, days)
        }
        val full = text + " " + context.getString(R.string.unsent_count, unsent)
        context.getSystemService(NotificationManager::class.java).notify(
            ID,
            Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_notification).setContentTitle(context.getString(R.string.app_name))
                .setContentText(full).setStyle(Notification.BigTextStyle().bigText(full)).setContentIntent(open(context)).setAutoCancel(true).build(),
        )
    }

    fun clearAll(context: Context) = context.getSystemService(NotificationManager::class.java).cancelAll()

    fun clear(context: Context) = context.getSystemService(NotificationManager::class.java).cancel(ID)
}
