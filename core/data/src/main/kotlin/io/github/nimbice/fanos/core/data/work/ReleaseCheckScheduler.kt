package io.github.nimbice.fanos.core.data.work

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import androidx.work.workDataOf
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.nimbice.fanos.core.common.ApplicationScope
import io.github.nimbice.fanos.core.common.Clock
import io.github.nimbice.fanos.core.data.release.nearRegularCheck
import io.github.nimbice.fanos.core.data.release.nextProbe
import io.github.nimbice.fanos.core.data.release.nextReleaseCheck
import io.github.nimbice.fanos.core.data.release.regularCheckSoon
import io.github.nimbice.fanos.core.data.release.releasePattern
import io.github.nimbice.fanos.core.data.repository.RecentRepository
import io.github.nimbice.fanos.core.data.repository.SettingsRepository
import io.github.nimbice.fanos.core.model.UpdateInterval
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Checks a novel on its own just after its next chapter is expected out ([nextReleaseCheck]): for the novels whose
 * chapters come out on known days at a known time of day, rather than waiting for the next library update; a minute
 * after, then again 5, 10, 30, 30 and 30 minutes on while it isn't there, but not within an hour of the scheduled
 * library update, which looks anyway. While a novel's days are known but its time isn't (to half an hour), as the
 * library updates, every few hours at about the same times, can never tell it, it's probed to find it ([nextProbe]). One check waits at a time, the soonest, worked out afresh whenever no library check is running: at app
 * start, and after each one (this one too) finishes, when what it found may have moved the novel's next chapter on.
 * Off with the library updates.
 *
 * Android holds waiting work back while the device sleeps (Doze), for hours overnight, so an alarm that goes off
 * all the same is set for each check too: if the check hasn't started by then, [wake] runs it at once as expedited
 * work, which a sleeping device lets through. The alarm isn't an exact one, which needs a permission, and a sleeping
 * device may ring it late by up to three quarters of how far off it was set: so it's set in steps ([alarmTime]).
 */
@Singleton
class ReleaseCheckScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val recent: RecentRepository,
    private val settings: SettingsRepository,
    private val clock: Clock,
    @ApplicationScope private val scope: CoroutineScope,
) {

    private val workManager get() = WorkManager.getInstance(context)

    /** One at a time: planning the next check, and running one that's overdue. */
    private val planning = Mutex()

    fun start() {
        scope.launch {
            val on = settings.appSettings.map { it.libraryUpdateInterval != UpdateInterval.Off }.distinctUntilChanged()
            // Not while one runs: what it finds changes when the next is due, and replacing this check while it runs would stop it.
            val checking =
                workManager.getWorkInfosFlow(WorkQuery.fromUniqueWorkNames(LibraryUpdateScheduler.WORK_NAMES + NAME))
                    .map { infos -> infos.any { it.state == WorkInfo.State.RUNNING } }
                    .distinctUntilChanged()
            combine(on, checking, ::Pair).collectLatest { (on, running) ->
                when {
                    !on -> planning.withLock {
                        workManager.cancelUniqueWork(NAME)
                        cancelAlarm()
                    }
                    !running -> planning.withLock { schedule() }
                }
            }
        }
    }

    /**
     * Runs the check of [novelIds] now, its alarm having gone off: unless a check is running, which is it or does
     * as well, or library updates are off. As expedited work, so that it runs on a sleeping device.
     */
    suspend fun wake(novelIds: Set<Long>, due: Long) = planning.withLock {
        if (clock.now() < due) {
            // A step on the way: the next.
            setAlarm(novelIds, due)
            return@withLock
        }
        if (novelIds.isEmpty() || settings.appSettings.first().libraryUpdateInterval == UpdateInterval.Off) return@withLock
        val checks = workManager.getWorkInfosFlow(WorkQuery.fromUniqueWorkNames(LibraryUpdateScheduler.WORK_NAMES + NAME)).first()
        if (checks.any { it.state == WorkInfo.State.RUNNING } || wokenWaits()) return@withLock
        val request =
            OneTimeWorkRequestBuilder<LibraryUpdateWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(workDataOf(LibraryUpdateWorker.KEY_NOTIFY to true, LibraryUpdateWorker.KEY_NOVEL_IDS to novelIds.toLongArray()))
                .addTag(WOKEN)
                .build()
        workManager.enqueueUniqueWork(NAME, ExistingWorkPolicy.REPLACE, request)
    }

    /** A check [wake] started that hasn't run yet: planning leaves it be, as replacing it would put the check off again. */
    private suspend fun wokenWaits(): Boolean =
        workManager.getWorkInfosForUniqueWorkFlow(NAME).first().any { !it.state.isFinished && WOKEN in it.tags }

    private fun setAlarm(novelIds: Set<Long>, due: Long) {
        context.getSystemService(AlarmManager::class.java)
            .setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, alarmTime(clock.now(), due), alarmIntent(novelIds, due))
    }

    private fun alarmIntent(novelIds: Set<Long>, due: Long = 0): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, ReleaseCheckAlarmReceiver::class.java).putExtra(EXTRA_NOVEL_IDS, novelIds.toLongArray()).putExtra(EXTRA_DUE, due),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun cancelAlarm() {
        context.getSystemService(AlarmManager::class.java).cancel(alarmIntent(emptySet()))
    }

    /**
     * Sets the alarm for the next check, a check having just finished: by its worker, before it ends, as on a sleeping
     * device the app is stopped the moment its work is done, before [start] hears of it to plan the next, and the
     * checks after this one would wait for the device to wake.
     */
    suspend fun afterCheck() = planning.withLock {
        if (settings.appSettings.first().libraryUpdateInterval == UpdateInterval.Off) return@withLock
        val soonest = soonest()
        if (soonest == null) cancelAlarm() else setAlarm(soonest.second, soonest.first.coerceAtLeast(clock.now()) + WAKE_AFTER_MS)
    }

    private suspend fun schedule() {
        if (wokenWaits()) return
        val soonest = soonest()
        if (soonest == null) {
            workManager.cancelUniqueWork(NAME)
            cancelAlarm()
            return
        }
        val (at, novelIds) = soonest
        val request =
            OneTimeWorkRequestBuilder<LibraryUpdateWorker>()
                .setInitialDelay((at - clock.now()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(workDataOf(LibraryUpdateWorker.KEY_NOTIFY to true, LibraryUpdateWorker.KEY_NOVEL_IDS to novelIds.toLongArray()))
                .build()
        workManager.enqueueUniqueWork(NAME, ExistingWorkPolicy.REPLACE, request)
        // A little after, so that on a device that's awake the work has started by then, and the alarm does nothing.
        setAlarm(novelIds, at.coerceAtLeast(clock.now()) + WAKE_AFTER_MS)
    }

    /** The next check, worked out now: when, and of which novels. Null with none to make. */
    private suspend fun soonest(): Pair<Long, Set<Long>>? {
        val zone = ZoneId.systemDefault()
        val now = Instant.ofEpochMilli(clock.now()).atZone(zone)
        // When the scheduled library update runs next, and how often: none known, nothing is left to it.
        val regular =
            workManager.getWorkInfosForUniqueWorkFlow(LibraryUpdateScheduler.PERIODIC).first()
                .firstOrNull { it.state == WorkInfo.State.ENQUEUED && it.nextScheduleTimeMillis != Long.MAX_VALUE }
        val every = regular?.periodicityInfo?.repeatIntervalMillis ?: 0
        val nearRegular: (ZonedDateTime) -> Boolean =
            if (regular == null) { { false } } else { { at -> nearRegularCheck(at, regular.nextScheduleTimeMillis, every) } }
        val regularSoon: (ZonedDateTime, ZonedDateTime) -> Boolean =
            if (regular == null) { { _, _ -> false } } else { { at, until -> regularCheckSoon(at, until, regular.nextScheduleTimeMillis, every) } }
        val checks =
            recent.releaseDays(zone).mapNotNull { novel ->
                val pattern = releasePattern(novel.days, now.toLocalDate()) ?: return@mapNotNull null
                val release = nextReleaseCheck(pattern, novel.time, novel.days, now, nearRegular)
                // Pinning the time down, while the site's own times don't say it; not while the checks are failing,
                // and not just before a library update, which does as well.
                val probe =
                    if (novel.timeKnown || novel.checkFailed) null
                    else nextProbe(pattern, novel.checkRange, novel.days, novel.lastChecked, now, regularSoon)
                listOfNotNull(release, probe).minByOrNull { it.toInstant() }?.let { novel.novelId to it.toInstant().toEpochMilli() }
            }.toMap()
        return soonestChecks(checks)
    }

    internal companion object {
        private const val NAME = "release-check"
        private const val WOKEN = "release-check-woken"
        private const val WAKE_AFTER_MS = 15 * 1000L
        const val EXTRA_NOVEL_IDS = "novel_ids"
        const val EXTRA_DUE = "due"
    }
}

/** The alarm set for a release check has gone off: runs the check if Android has held it back ([ReleaseCheckScheduler.wake]). */
@AndroidEntryPoint
class ReleaseCheckAlarmReceiver : BroadcastReceiver() {
    @Inject lateinit var releaseChecks: ReleaseCheckScheduler

    @Inject @ApplicationScope
    lateinit var scope: CoroutineScope

    override fun onReceive(context: Context, intent: Intent) {
        val novelIds = intent.getLongArrayExtra(ReleaseCheckScheduler.EXTRA_NOVEL_IDS)?.toSet().orEmpty()
        val pending = goAsync()
        scope.launch {
            try {
                releaseChecks.wake(novelIds, intent.getLongExtra(ReleaseCheckScheduler.EXTRA_DUE, 0))
            } finally {
                pending.finish()
            }
        }
    }
}

/**
 * The soonest of [checks] (each novel's next check, epoch milliseconds) and the novels due then: the ones within
 * [together] of it are checked with it, rather than each a few seconds apart; no more, as a check much early would
 * come before a chapter due a minute before it. Null with none.
 */
internal fun soonestChecks(checks: Map<Long, Long>, together: Long = TOGETHER_MS): Pair<Long, Set<Long>>? {
    val soonest = checks.values.minOrNull() ?: return null
    return soonest to checks.filterValues { it <= soonest + together }.keys
}

private const val TOGETHER_MS = 60 * 1000L

/**
 * When to set the alarm for a check [due] (both epoch milliseconds): a sleeping device may ring an alarm late by up
 * to three quarters of how far off it was set, hours for a check hours off. So within [direct] of it, for then, a
 * few minutes late at worst; further off, for a step on the way, as far as can't ring after it's due, when the next
 * is set: three or four alarms in a check's last hour, within what a sleeping device allows an app.
 */
internal fun alarmTime(now: Long, due: Long, direct: Long = ALARM_DIRECT_MS): Long {
    val ahead = due - now
    return if (ahead <= direct) due else now + ahead * 4 / 7
}

private const val ALARM_DIRECT_MS = 5 * 60 * 1000L
