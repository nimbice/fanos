package io.github.nimbice.fanos.core.data.work

import android.app.NotificationChannel
import io.github.nimbice.fanos.core.common.MemoryLedger
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import io.github.nimbice.fanos.core.data.R
import io.github.nimbice.fanos.core.data.download.Downloader
import io.github.nimbice.fanos.core.database.dao.DownloadDao
import io.github.nimbice.fanos.core.data.notification.NewChapterNotifier
import io.github.nimbice.fanos.core.data.repository.LibraryRepository
import io.github.nimbice.fanos.core.data.repository.NovelUpdate
import io.github.nimbice.fanos.core.data.widget.Widgets
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Checks the library for new chapters: on a schedule, and right away for pull-to-refresh; or just the novels
 * due a chapter about now ([ReleaseCheckScheduler]). The scheduled checks post what they found.
 */
@HiltWorker
class LibraryUpdateWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val library: LibraryRepository,
    private val notifier: NewChapterNotifier,
    private val widgets: Widgets,
    private val releaseChecks: ReleaseCheckScheduler,
    private val downloadQueue: DownloadDao,
    private val downloader: Downloader,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = MemoryLedger.during("library update") { work() }

    private suspend fun work(): Result {
        val found = mutableListOf<NovelUpdate>()
        try {
            // How it's going is the repository's to tell (LibraryRepository.progress): novel by novel, more than work data holds.
            val novelIds = inputData.getLongArray(KEY_NOVEL_IDS)?.toSet()
            val result = library.update(novelIds, onFound = { found += it })
            holdForDownloads(found.flatMap { it.chapterIds }, if (novelIds == null) LIBRARY_HOLD_MS else RELEASE_HOLD_MS)
            return Result.success(workDataOf(KEY_NEW_CHAPTERS to result.newChapters, KEY_FAILED to result.failures.size))
        } finally {
            // Also when Android stops the check part way (the connection went, say): the chapters found
            // by then are saved, so no later check will find them new again.
            if (inputData.getBoolean(KEY_NOTIFY, false)) withContext(NonCancellable) { notifier.notify(found.toList()) }
            // The continue-reading widget counts what is unread.
            if (found.isNotEmpty()) widgets.refresh()
            // While this still runs: once it ends, a sleeping device stops the app before it can plan the next check.
            withContext(NonCancellable) { releaseChecks.afterCheck() }
        }
    }

    /**
     * Keeps this check running while the chapters it found and queued for download ([chapterIds]) are fetched. The
     * download starts at once in the app's own process; but once the last job of a sleeping device ends, Android
     * freezes the app and cuts its connection, the download with it, which then shows as under way for hours, till
     * the phone wakes. Up to [holdMs], and no longer than the download looks to be running.
     */
    private suspend fun holdForDownloads(chapterIds: List<Long>, holdMs: Long) {
        if (chapterIds.isEmpty()) return
        awaitDownloads(
            chapterIds,
            waiting = { ids -> ids.filter { downloadQueue.isWaiting(it) } },
            running = { downloader.progress.value != null },
            holdMs = holdMs,
        )
    }

    // Expedited work runs as a foreground service before Android 12, which needs a notification.
    override suspend fun getForegroundInfo(): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Library updates", NotificationManager.IMPORTANCE_LOW))
        }
        val notification =
            NotificationCompat.Builder(applicationContext, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification_update)
                .setContentTitle("Checking for new chapters")
                .setOngoing(true)
                .setSilent(true)
                .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        /** Input: post a notification about the new chapters found. */
        const val KEY_NOTIFY = "notify"

        /** Input: check only these novels (a [ReleaseCheckScheduler] check), not the whole library. */
        const val KEY_NOVEL_IDS = "novel_ids"
        const val KEY_NEW_CHAPTERS = "new_chapters"
        const val KEY_FAILED = "failed"
        private const val CHANNEL = "library_updates"
        private const val NOTIFICATION_ID = 1001

        /** Within what Android lets an expedited job run (three minutes at least), and an ordinary one (ten). */
        private const val RELEASE_HOLD_MS = 2 * 60 * 1000L
        private const val LIBRARY_HOLD_MS = 5 * 60 * 1000L
    }
}

/** What came of [awaitDownloads]: how long it waited, and the chapters still waiting then. */
internal data class DownloadWait(val waitedMs: Long, val left: List<Long>)

/**
 * Waits while any of [chapterIds] still [waiting] to download, up to [holdMs]; and not when no download is [running]
 * after [startMs] (none started: no connection of the kind downloads need, say), or for [startMs] once one stops.
 */
internal suspend fun awaitDownloads(
    chapterIds: List<Long>,
    waiting: suspend (List<Long>) -> List<Long>,
    running: () -> Boolean,
    holdMs: Long,
    startMs: Long = HOLD_START_MS,
    stepMs: Long = HOLD_STEP_MS,
): DownloadWait {
    var waited = 0L
    var idle = 0L
    var left = waiting(chapterIds)
    while (left.isNotEmpty() && waited < holdMs) {
        idle = if (running()) 0 else idle + stepMs
        if (idle > startMs) break
        delay(stepMs)
        waited += stepMs
        left = waiting(left)
    }
    return DownloadWait(waited, left)
}

private const val HOLD_START_MS = 15 * 1000L
private const val HOLD_STEP_MS = 1000L
