package io.github.nimbice.fanos.core.model

data class Chapter(
    val id: Long,
    val novelId: Long,
    val url: String,
    val title: String,
    /** Position in the source's list, 0 for the first chapter. */
    val index: Int,
    val publishedAt: Long? = null,
    /** When it was marked read, epoch milliseconds; null while unread. */
    val readAt: Long? = null,
    /** When the source stopped listing it. Such chapters are kept if they were read or saved. */
    val removedAt: Long? = null,
    /** The site says the reader can't read it now (a Patreon post above their tier, say). */
    val locked: Boolean = false,
    /** The translation group that put it out, when the site says. */
    val group: String? = null,
    /** When this device first saw it listed, epoch milliseconds. */
    val addedAt: Long? = null,
    /** When this device last checked before it saw it: the chapter came out between then and [addedAt]. */
    val seenAfter: Long? = null,
) {
    val isRead: Boolean get() = readAt != null

    /**
     * When it came out to read, epoch milliseconds: the site's date, or, for a chapter [heldBack], when this device
     * first saw it. Null for a chapter the site doesn't date.
     */
    val outAt: Long? get() = if (heldBack(publishedAt, seenAfter)) addedAt ?: publishedAt else publishedAt
}

/**
 * Whether a chapter its site dates [publishedAt] could only be read later than that: a check for new chapters well
 * after the date ([seenAfter], the last one before the chapter was first seen) still didn't list it. A chapter out early
 * for subscribers keeps the date it had for them when it opens to everyone, weeks on; a site that copies another's
 * chapters may copy their dates too. A date with no time (midnight UTC) may be any time that day. An hour is left for
 * a site slow to show a chapter it has just dated.
 */
fun heldBack(publishedAt: Long?, seenAfter: Long?): Boolean {
    if (publishedAt == null || seenAfter == null) return false
    val byThen = if (publishedAt % DAY_MS == 0L) publishedAt + DAY_MS else publishedAt
    return seenAfter - byThen > HELD_BACK_MS
}

private const val DAY_MS = 86_400_000L
private const val HELD_BACK_MS = 60 * 60 * 1000L

/** A chapter that arrived in a library novel, as the Updates list shows it. */
data class RecentChapter(
    val chapterId: Long,
    val novelId: Long,
    val novelTitle: String,
    val coverUrl: String?,
    val chapterTitle: String,
    /** When the app first saw it, epoch milliseconds. */
    val arrivedAt: Long,
    val read: Boolean,
    /** Saved for reading offline. */
    val saved: Boolean,
    /** Waiting to be downloaded. */
    val waiting: Boolean,
)

/** A novel read lately, for the continue-reading widget: the chapter the reader was on, if any, and how many are unread. */
data class ContinueReading(
    val novelId: Long,
    val title: String,
    val coverUrl: String?,
    val chapterId: Long?,
    val chapterTitle: String?,
    val unread: Int,
)

/** A novel the reader read: when last, and the chapter they were on then, if it's still there. */
data class HistoryEntry(
    val novelId: Long,
    val novelTitle: String,
    val coverUrl: String?,
    val inLibrary: Boolean,
    val lastReadAt: Long,
    val chapterId: Long?,
    val chapterTitle: String?,
)

/** One of a novel's translation groups, and how many of the chapters listed are its. */
data class ChapterGroup(val name: String, val chapters: Int)

/**
 * Where the reader is in a chapter: the index of a block of its content (see ChapterContent) and a
 * character offset in that block. Unlike a scroll offset or page number, it survives a change of
 * font, size, screen or reading mode.
 */
data class ReadingPosition(val block: Int, val offset: Int = 0) {
    companion object {
        val Start = ReadingPosition(0, 0)
    }
}

data class ReadingProgress(
    val novelId: Long,
    val chapterId: Long,
    val position: ReadingPosition,
    val updatedAt: Long,
)
