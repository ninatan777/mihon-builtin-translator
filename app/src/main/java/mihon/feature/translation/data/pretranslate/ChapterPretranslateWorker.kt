package mihon.feature.translation.data.pretranslate

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.notificationBuilder
import eu.kanade.tachiyomi.util.system.notify
import eu.kanade.tachiyomi.util.system.setForegroundSafely
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.app.di.AppGraph
import mihon.core.metro.metroGraph
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import mihon.icons.materialsymbols.R as MaterialSymbolsR

class ChapterPretranslateWorker(
    private val context: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(context, workerParams) {

    private val graph: AppGraph = context.metroGraph()

    @Inject
    private lateinit var pretranslateManager: ChapterPretranslateManager

    override suspend fun doWork(): Result {
        ensureInjected()
        setForegroundSafely()

        val notificationObserverScope = CoroutineScope(Dispatchers.Default + Job())
        notificationObserverScope.launch {
            pretranslateManager.progress.collectLatest { snapshot ->
                if (snapshot != null && snapshot.isRunning) {
                    context.notify(
                        Notifications.ID_TRANSLATION_PROGRESS,
                        buildProgressNotification(snapshot),
                    )
                }
            }
        }

        return try {
            pretranslateManager.executePendingQueue { snapshot ->
                context.notify(
                    Notifications.ID_TRANSLATION_PROGRESS,
                    buildProgressNotification(snapshot),
                )
            }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Background chapter pre-translation worker failed" }
            Result.failure()
        } finally {
            notificationObserverScope.coroutineContext[Job]?.cancel()
            pretranslateManager.onWorkerStopped()
            context.cancelNotification(Notifications.ID_TRANSLATION_PROGRESS)
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        ensureInjected()
        return ForegroundInfo(
            Notifications.ID_TRANSLATION_PROGRESS,
            buildProgressNotification(pretranslateManager.progress.value),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            },
        )
    }

    private fun ensureInjected() {
        if (!::pretranslateManager.isInitialized) {
            graph.inject(this)
        }
    }

    private fun buildProgressNotification(progress: PretranslateProgress?): android.app.Notification {
        val cancelPendingIntent = WorkManager.getInstance(context).createCancelPendingIntent(id)
        val title = if (progress != null && progress.mangaTitle.isNotBlank()) {
            context.stringResource(
                MR.strings.translation_pretranslate_notification_title_manga,
                progress.mangaTitle,
            )
        } else {
            context.stringResource(MR.strings.translation_pretranslate_notification_title)
        }

        val subtitle = if (progress != null && progress.currentChapterName.isNotBlank()) {
            context.stringResource(
                MR.strings.translation_pretranslate_notification_progress,
                progress.currentChapterName,
                progress.currentPage,
                progress.totalPagesInChapter,
                progress.completedChapters + 1,
                progress.totalChapters,
            )
        } else {
            context.stringResource(MR.strings.translation_pretranslate_preparing)
        }

        val maxPages = progress?.totalPagesInChapter ?: 0
        val currentPage = progress?.currentPage ?: 0
        val indeterminate = maxPages <= 0

        return context.notificationBuilder(Notifications.CHANNEL_TRANSLATION_PROGRESS) {
            setSmallIcon(R.drawable.ic_mihon)
            setContentTitle(title)
            setContentText(subtitle)
            setOngoing(true)
            setOnlyAlertOnce(true)
            setAutoCancel(false)
            setProgress(maxPages.coerceAtLeast(0), currentPage.coerceIn(0, maxPages.coerceAtLeast(0)), indeterminate)
            addAction(
                MaterialSymbolsR.drawable.rounded_close,
                context.stringResource(MR.strings.action_cancel),
                cancelPendingIntent,
            )
        }.build()
    }

    companion object {
        const val WORK_NAME = "ChapterPretranslateWorker"

        fun start(context: Context) {
            val request = OneTimeWorkRequestBuilder<ChapterPretranslateWorker>()
                .addTag(WORK_NAME)
                .build()
            context.workManager.enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }

        fun stop(context: Context) {
            context.workManager.cancelUniqueWork(WORK_NAME)
        }
    }
}
