package io.github.nimbice.fanos.core.data.repository

import io.github.nimbice.fanos.core.common.Clock
import io.github.nimbice.fanos.core.database.dao.ChapterDao
import io.github.nimbice.fanos.core.database.dao.NovelDao
import io.github.nimbice.fanos.core.model.ContinueReading
import io.github.nimbice.fanos.core.model.HistoryEntry
import io.github.nimbice.fanos.core.model.RecentChapter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton
import io.github.nimbice.fanos.core.data.release.releaseTimes
import io.github.nimbice.fanos.core.model.NovelStatus
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import io.github.nimbice.fanos.core.data.release.ReleaseTime
import io.github.nimbice.fanos.core.data.release.releaseTime
import io.github.nimbice.fanos.core.data.release.siteDated
import io.github.nimbice.fanos.core.data.release.siteTimes
import io.github.nimbice.fanos.core.model.heldBack
import io.github.nimbice.fanos.core.data.release.estimatedReleaseTime
import io.github.nimbice.fanos.core.data.release.estimatedReleaseRange
import io.github.nimbice.fanos.core.data.release.ReleaseRange

/** What came in lately (chapters that arrived in library novels) and what was read lately (the novels read, last first). */
@Singleton
class RecentRepository @Inject constructor(
    private val novels: NovelDao,
    private val chapters: ChapterDao,
    private val settings: SettingsRepository,
    private val clock: Clock,
) {

    fun observeUpdates(): Flow<List<RecentChapter>> =
        chapters.observeRecent(LIMIT).map { rows ->
            rows.map { RecentChapter(it.chapterId, it.novelId, it.novelTitle, it.coverUrl, it.chapterTitle, it.addedAt, it.readAt != null, it.saved, it.waiting) }
        }

    fun observeHistory(): Flow<List<HistoryEntry>> =
        novels.observeHistory(LIMIT).map { rows ->
            rows.map { HistoryEntry(it.novelId, it.novelTitle, it.coverUrl, it.inLibrary, it.lastReadAt, it.chapterId, it.chapterTitle) }
        }

    /**
     * Library novels still coming out, with the days their chapters came out of late (when new ones usually do), and the
     * time of day they do: the site's own, or estimated from when this device's checks found them.
     */
    suspend fun releaseDays(zone: ZoneId): List<NovelReleaseDays> {
        val since = clock.now() - RELEASE_HISTORY_MS
        val times = chapters.releaseTimes(since).groupBy { it.novelId }
        return chapters.releaseSummaries()
            .filter { it.status == NovelStatus.Ongoing || it.status == NovelStatus.Unknown }
            .mapNotNull { novel ->
                val rows = times[novel.novelId] ?: return@mapNotNull null
                // A chapter the site dates long before it could be read (one out early for subscribers) came out when it
                // was first seen, and its date says nothing of the time of day.
                val (held, plain) = rows.partition { heldBack(it.publishedAt, it.seenAfter) }
                val told = plain.mapNotNull { it.publishedAt }.filter { it >= since }
                val opened = held.map { it.addedAt }.filter { it >= since }
                val chosen = releaseTimes(novel.chapters, novel.dated, novel.firstAddedAt, told + opened, rows.map { it.addedAt })
                // The site's own time; else, a site that gives none or dates without one, as the checks have it.
                val site = if (siteDated(novel.chapters, novel.dated)) releaseTime(siteTimes(told, opened), zone) else null
                val windows = rows.mapNotNull { row -> row.seenAfter?.let { it to row.addedAt } }
                NovelReleaseDays(
                    novel.novelId,
                    novel.novelTitle,
                    novel.coverUrl,
                    chosen.map { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() },
                    time = site ?: estimatedReleaseTime(windows, zone),
                    checkRange = if (site == null) estimatedReleaseRange(windows, zone) else null,
                    timeKnown = site != null,
                    lastChecked = novel.lastChecked,
                    checkFailed = novel.checkFailed,
                )
            }
    }

    /** The last [limit] novels read, for the continue-reading widget. */
    suspend fun continueReading(limit: Int): List<ContinueReading> =
        novels.continueReading(limit).map { ContinueReading(it.novelId, it.novelTitle, it.coverUrl, it.chapterId, it.chapterTitle, it.unreadCount) }

    /** How many chapters came into library novels, unread, since the Updates tab was last looked at: the number on it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeUnseenCount(): Flow<Int> =
        settings.newChaptersSeenAt.flatMapLatest { seen -> if (seen == null) flowOf(0) else chapters.observeUnreadRecentCount(seen) }

    /**
     * The Updates tab is looked at: what came in so far no longer counts. Chapters stamped later than now, after the
     * phone's clock was turned back, are seen too, or the number would stay up until the clock caught up with them.
     */
    suspend fun markUpdatesSeen() = settings.setNewChaptersSeenAt(maxOf(clock.now(), chapters.lastAddedAt() ?: 0L))

    /** Counts from now on, the first time the app runs with the Updates tab, rather than every chapter there is. */
    suspend fun startCountingUnseen() {
        if (settings.newChaptersSeenAt.first() == null) markUpdatesSeen()
    }

    /** Takes the novel off the history; the reader's place in it stays. Returns when it was last read, to put it back with. */
    suspend fun forget(novelId: Long): Long? {
        val at = novels.get(novelId)?.lastReadAt
        novels.clearLastReadAt(novelId)
        return at
    }

    suspend fun putBack(novelId: Long, lastReadAt: Long) = novels.setLastReadAt(novelId, lastReadAt)

    private companion object {
        const val LIMIT = 300
    }
}

/**
 * A library novel, and the days its chapters came out of late; the time of day they do, when that's known; where the
 * checks put it so far ([checkRange]), when the site's own times don't say ([timeKnown]); and its last check for new
 * chapters, and whether that failed.
 */
data class NovelReleaseDays(
    val novelId: Long,
    val title: String,
    val coverUrl: String?,
    val days: List<LocalDate>,
    val time: ReleaseTime? = null,
    val checkRange: ReleaseRange? = null,
    val timeKnown: Boolean = false,
    val lastChecked: Long? = null,
    val checkFailed: Boolean = false,
)

/** How far back the chapters' dates are looked at for when new ones usually come out: more than the eight weeks used. */
private const val RELEASE_HISTORY_MS = 120L * 24 * 60 * 60 * 1000
