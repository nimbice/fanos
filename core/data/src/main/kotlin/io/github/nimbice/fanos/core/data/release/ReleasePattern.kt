package io.github.nimbice.fanos.core.data.release

import io.github.nimbice.fanos.core.model.Chapter
import io.github.nimbice.fanos.core.model.heldBack
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import java.time.LocalTime
import kotlin.math.ceil

/** When a novel's chapters come out, going by when the last few weeks' did. */
sealed interface ReleasePattern {
    /** On these days of the week, the [next] of them due then. */
    data class Weekdays(val days: List<DayOfWeek>, val next: LocalDate) : ReleasePattern

    /** Most days of the week; [everyDay] when it's nearly every one. */
    data class MostDays(val everyDay: Boolean = false) : ReleasePattern

    /** Every so many [days], the [next] due then. */
    data class Every(val days: Int, val next: LocalDate) : ReleasePattern

    /**
     * Every [shortest] to [longest] days, on no set day: the next could come any day from [from] to [to]. The calendar
     * shows it on [from], an early guess that may well be too early.
     */
    data class Between(val shortest: Int, val longest: Int, val from: LocalDate, val to: LocalDate) : ReleasePattern
}

/** The time of day a novel's chapters come out, in this device's time zone: about one time, or within a window. */
sealed interface ReleaseTime {
    data class At(val time: LocalTime) : ReleaseTime

    /** Within a window; [estimated] when worked out from this device's checks for new chapters, not the site's times. */
    data class Window(val from: LocalTime, val to: LocalTime, val estimated: Boolean = false) : ReleaseTime
}

/** Whether the site dates enough of a novel's [chapters] ([dated] of them) for its dates to go by. */
fun siteDated(chapters: Int, dated: Int): Boolean = dated > 0 && dated >= chapters * DATED_SHARE

/**
 * The days [chapters] came out: as the site dates them, or, most of them undated, the days this device first saw them
 * (leaving out the ones that came with the novel when it was added).
 */
fun releaseDays(chapters: List<Chapter>, zone: ZoneId): List<LocalDate> {
    // A chapter the site dates long before it could be read came out when it was first seen.
    val dated = chapters.mapNotNull { it.outAt }
    val seen = chapters.mapNotNull { it.addedAt }
    return releaseTimes(chapters.size, dated.size, seen.minOrNull(), dated, seen).map { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
}

/**
 * The site's own times that tell when a novel's chapters come out, of [told], the ones that weren't held back
 * ([heldBack]): none of them once a chapter newer than them all was ([held], when each was first seen), as its
 * chapters now come out under dates long past, and those times are when its subscribers got them.
 */
fun siteTimes(told: List<Long>, held: List<Long>): List<Long> {
    val lastHeld = held.maxOrNull() ?: return told
    return if (told.any { it > lastHeld }) told else emptyList()
}

/**
 * When a novel's chapters came out, of the [published] dates and the [added] times (when this device first saw them)
 * at hand: the site's dates when it dates most of the novel's [chapters] ([dated] of them), else the added times, less
 * the ones that came with the novel when it was added, first of all at [firstAdded].
 */
fun releaseTimes(chapters: Int, dated: Int, firstAdded: Long?, published: List<Long>, added: List<Long>): List<Long> {
    if (siteDated(chapters, dated)) return published
    val first = firstAdded ?: return emptyList()
    return added.filter { it > first + FIRST_BATCH_MS }
}

/**
 * The time of day [chapters] come out: from the site's own times, or, when it gives none, estimated from when this
 * device's checks found them.
 */
fun releaseTime(chapters: List<Chapter>, zone: ZoneId): ReleaseTime? {
    val dated = chapters.count { it.publishedAt != null }
    val (held, told) = chapters.filter { it.publishedAt != null }.partition { heldBack(it.publishedAt, it.seenAfter) }
    // A site that dates its chapters without a time of day says nothing of when: the checks may.
    val site =
        if (siteDated(chapters.size, dated)) releaseTime(siteTimes(told.mapNotNull { it.publishedAt }, held.mapNotNull { it.addedAt }), zone)
        else null
    return site ?: estimatedReleaseTime(checkWindows(chapters), zone)
}

/** For each chapter found after the novel's first fetch: the check before, that didn't list it, and the one that did. */
fun checkWindows(chapters: List<Chapter>): List<Pair<Long, Long>> =
    chapters.mapNotNull { chapter -> chapter.seenAfter?.let { after -> chapter.addedAt?.let { after to it } } }

/**
 * Where a novel's check windows put the time of day its chapters come out: from [start] minutes into the day, [minutes]
 * long, past midnight perhaps. [wanders] when they don't share it, the time moving about within it from day to day.
 */
data class ReleaseRange(val start: Int, val minutes: Int, val wanders: Boolean = false)

/**
 * The time of day chapters come out, estimated from [windows]: for each, the check that didn't find a chapter and the one
 * that did, so it came out in between. Where the last eight weeks' windows put it ([estimatedReleaseRange]) is when they
 * usually come out, given as a window, to the half hour, once that's within four hours. Null when there are too few
 * windows narrow enough to go by, or they don't agree. Chapters found together count once.
 */
fun estimatedReleaseTime(windows: Collection<Pair<Long, Long>>, zone: ZoneId): ReleaseTime? {
    val range = estimatedReleaseRange(windows, zone)?.takeIf { it.minutes <= WINDOW_MINUTES } ?: return null
    val start = range.start / 30 * 30
    val end = maxOf((range.start + range.minutes + 29) / 30 * 30, start + 30)
    return ReleaseTime.Window(clockTime(start), clockTime(end), estimated = true)
}

/**
 * Where the last eight weeks' check [windows] put the time of day chapters come out, however wide: what
 * [estimatedReleaseTime] goes by, and where [nextProbe] narrows it down. Where the most of them overlap, three in four
 * of them at least, when they do: a chapter out at much the same time each day. Else, as a chapter out at a time that
 * wanders (a site that copies another's, a few hours after), the shortest stretch of the day that holds three in four
 * of its likely times ([likelyRange]). Null with too few windows, or ones that agree on nothing.
 */
fun estimatedReleaseRange(windows: Collection<Pair<Long, Long>>, zone: ZoneId): ReleaseRange? {
    val last = windows.maxOfOrNull { it.second } ?: return null
    val usable = windows.distinct().filter { (after, at) -> at > after && at - after <= MAX_CHECK_GAP_MS && at > last - WINDOW_DAYS * DAY_MS }
    if (usable.size < MIN_ESTIMATES) return null
    return sharedRange(usable, zone) ?: likelyRange(usable, zone)
}

/** Where the most of [windows] overlap, three in four of them at least, as one run round the clock; else null. */
private fun sharedRange(windows: List<Pair<Long, Long>>, zone: ZoneId): ReleaseRange? {
    val counts = IntArray(MINUTES_A_DAY)
    for ((after, at) in windows) {
        val start = minuteOfDay(after, zone)
        for (m in 0 until windowMinutes(after, at)) counts[(start + m) % MINUTES_A_DAY]++
    }
    // The minutes the most windows share, three in four of them at least, as one run round the clock; two apart, or
    // none, and it can't be told.
    val most = counts.max()
    if (most < ceil(windows.size * TIME_SHARE).toInt()) return null
    val agreed = (0 until MINUTES_A_DAY).map { counts[it] == most }
    if (agreed.none { it } || agreed.all { it }) return null
    val starts = (0 until MINUTES_A_DAY).filter { agreed[it] && !agreed[(it + MINUTES_A_DAY - 1) % MINUTES_A_DAY] }
    if (starts.size != 1) return null
    val from = starts.single()
    var width = 0
    while (agreed[(from + width) % MINUTES_A_DAY]) width++
    return ReleaseRange(from, width)
}

/**
 * The shortest stretch of the day, round the clock, holding three in four of the chapters' likely times, each chapter
 * as likely out at any minute of its window: windows that don't all share a minute, but crowd one part of the day, still
 * say when to look. Windows spread wide say little: the stretch comes out as wide as they are. Null when it's the
 * whole day.
 */
private fun likelyRange(windows: List<Pair<Long, Long>>, zone: ZoneId): ReleaseRange? {
    val likely = DoubleArray(MINUTES_A_DAY)
    for ((after, at) in windows) {
        val start = minuteOfDay(after, zone)
        val length = windowMinutes(after, at)
        for (m in 0 until length) likely[(start + m) % MINUTES_A_DAY] += 1.0 / length
    }
    val need = windows.size * TIME_SHARE - 1e-6
    var best: ReleaseRange? = null
    // Each start, and the least run from it that holds enough: that run's end only moves on as the start does.
    var end = 0
    var held = 0.0
    for (start in 0 until MINUTES_A_DAY) {
        while (held < need && end < start + MINUTES_A_DAY) held += likely[end++ % MINUTES_A_DAY]
        if (held >= need && (best == null || end - start < best.minutes)) best = ReleaseRange(start, end - start, wanders = true)
        held -= likely[start]
    }
    return best?.takeIf { it.minutes < MINUTES_A_DAY }
}

private fun minuteOfDay(millis: Long, zone: ZoneId): Int = Instant.ofEpochMilli(millis).atZone(zone).toLocalTime().let { it.hour * 60 + it.minute }

private fun windowMinutes(after: Long, at: Long): Int = ((at - after) / 60_000).toInt().coerceAtLeast(1)

/**
 * The time of day [times] (the site's own) fall at, going by the last eight weeks': about one time when three in four
 * of them are within half an hour of one another, a window when they're within four hours, else null. The last
 * [LATEST_AGREE] days' within half an hour of one another go first, though: the time is theirs now, whatever came
 * before (an author abroad whose clocks changed on another day than the phone's, a new schedule). Null too when
 * the site gives dates without a time (most of them at midnight UTC), or there are too few to go by. When this device
 * first saw a chapter says nothing of its time: it saw it at its next check for new chapters.
 */
fun releaseTime(times: Collection<Long>, zone: ZoneId): ReleaseTime? {
    val last = times.maxOrNull() ?: return null
    val recent = times.filter { it > last - WINDOW_DAYS * DAY_MS }
    if (recent.size < MIN_RELEASES) return null
    if (recent.count { it % DAY_MS == 0L } * 2 >= recent.size) return null
    fun minuteOf(time: Long) = Instant.ofEpochMilli(time).atZone(zone).toLocalTime().let { it.hour * 60 + it.minute }
    latestTime(recent.sorted().groupBy { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }.values.map { minuteOf(it.first()) })?.let { return it }
    val minutes = recent.map(::minuteOf).sorted()
    val need = ceil(minutes.size * TIME_SHARE).toInt()
    // Round the clock, as a window may run past midnight: the shortest that holds three in four of them.
    val around = minutes + minutes.map { it + MINUTES_A_DAY }
    val start = minutes.indices.minBy { around[it + need - 1] - around[it] }
    val width = around[start + need - 1] - around[start]
    return when {
        width <= STEADY_MINUTES -> ReleaseTime.At(clockTime(roundTo(around[start + (need - 1) / 2], 5)))
        width <= WINDOW_MINUTES -> ReleaseTime.Window(clockTime(around[start] / 30 * 30), clockTime((around[start + need - 1] + 29) / 30 * 30))
        else -> null
    }
}

/**
 * The time the last [LATEST_AGREE] of [days] (each day's first chapter, minutes into the day, oldest first) agree on,
 * when they're within [STEADY_MINUTES] of one another, round the clock.
 */
private fun latestTime(days: List<Int>): ReleaseTime.At? {
    val latest = days.takeLast(LATEST_AGREE).sorted()
    if (latest.size < LATEST_AGREE) return null
    // The biggest gap between them, round the clock: they're all in what's left.
    val gaps = latest.indices.map { i -> if (i == 0) latest[0] + MINUTES_A_DAY - latest.last() else latest[i] - latest[i - 1] }
    val widest = gaps.indices.maxBy { gaps[it] }
    val spread = MINUTES_A_DAY - gaps[widest]
    if (spread > STEADY_MINUTES) return null
    return ReleaseTime.At(clockTime(roundTo(latest[widest] + spread / 2, 5)))
}

/**
 * The pattern in the [days] chapters came out, as of [today]: the days of the week most weeks have one on, most days,
 * every so many days, or every so many to so many days. Null without a pattern clear enough to go by, or when the last
 * chapter is long past due.
 */
fun releasePattern(days: Collection<LocalDate>, today: LocalDate): ReleasePattern? {
    val all = days.toSortedSet()
    val last = all.lastOrNull() ?: return null
    val recent = all.filter { it > last.minusDays(WINDOW_DAYS) }
    if (recent.size < MIN_RELEASES) return null
    val first = recent.first()
    val span = ChronoUnit.DAYS.between(first, last) + 1
    // A week of chapters most days is enough to call it daily: a novel only just added, its chapters undated, has no more.
    if (span < MIN_SPAN_DAILY) return null
    val gaps = recent.zipWithNext { a, b -> ChronoUnit.DAYS.between(a, b).toInt() }
    val typical = gaps.sorted()[gaps.size / 2]
    // Long past when the next was due: a pause, not a pattern to go by.
    if (ChronoUnit.DAYS.between(last, today) > maxOf(STALE_DAYS, typical * 3L)) return null
    if (recent.size >= span * MOST_DAYS) return ReleasePattern.MostDays(everyDay = recent.size >= span * EVERY_DAY)
    // Days of the week and steps of so many days take a few weeks to tell.
    if (span < MIN_SPAN) return null
    // The days of the week most weeks had a chapter on, when they had most of the chapters.
    val counts = recent.groupingBy { it.dayOfWeek }.eachCount()
    val regular = DayOfWeek.entries.filter { day -> (counts[day] ?: 0).let { it >= 2 && it >= occurrences(day, first, last) * REGULAR_SHARE } }
    if (regular.size in 1..MAX_WEEKDAYS && regular.sumOf { counts[it] ?: 0 } >= recent.size * COVERED_SHARE) {
        return ReleasePattern.Weekdays(regular, nextOn(regular, last, today))
    }
    // Every so many days, give or take a little.
    if (typical >= 2) {
        val slack = maxOf(1, typical / 4)
        if (gaps.count { abs(it - typical) <= slack } >= gaps.size * STEADY_SHARE) {
            return ReleasePattern.Every(typical, maxOf(last.plusDays(typical.toLong()), today))
        }
    }
    // On no set day, but three in four of the gaps within a week's window: the next any day in it.
    val need = ceil(gaps.size * BETWEEN_SHARE).toInt()
    val sorted = gaps.sorted()
    val start = (0..sorted.size - need).minBy { sorted[it + need - 1] - sorted[it] }
    val shortest = sorted[start]
    val longest = sorted[start + need - 1]
    if (longest > shortest && longest - shortest <= MAX_WINDOW_DAYS) {
        val from = maxOf(last.plusDays(shortest.toLong()), today)
        return ReleasePattern.Between(shortest, longest, from, maxOf(last.plusDays(longest.toLong()), from))
    }
    return null
}

/**
 * The pattern in words, for under the novel's status: "New chapters usually Mon and Thu, around 6 PM", then on a line of
 * its own "Next about Thursday". With no set day, the window: "Next between Monday and Friday, Monday at the earliest".
 * [away], how far off the next is when it's soon ([hoursAway]), says when instead: "Next about 5 hours from now", for a
 * novel out most days too.
 */
fun releaseText(
    pattern: ReleasePattern,
    today: LocalDate,
    locale: Locale = Locale.getDefault(),
    time: ReleaseTime? = null,
    is24Hour: Boolean = false,
    perDay: Int = 1,
    away: String? = null,
): String {
    val at = (perDayText(pattern, perDay, short = true)?.let { ", $it" }.orEmpty()) + time?.let { ", " + timeText(it, is24Hour) }.orEmpty()
    // Soon, the hours say it all: "about tomorrow, about 21 hours from now" says it twice.
    fun next(day: LocalDate) = "\nNext ${away ?: whenDue(day, today, locale)}"
    return when (pattern) {
        is ReleasePattern.MostDays -> "New chapters ${if (pattern.everyDay) "every day" else "most days"}$at${away?.let { "\nNext $it" }.orEmpty()}"
        is ReleasePattern.Weekdays -> "New chapters usually ${weekdays(pattern.days, locale)}$at${next(pattern.next)}"
        is ReleasePattern.Every -> "New chapters about ${every(pattern.days)}$at${next(pattern.next)}"
        is ReleasePattern.Between ->
            "New chapters every ${pattern.shortest} to ${pattern.longest} days, no set day$at\nNext ${nextBetween(pattern, today, locale)}"
    }
}

/**
 * How many chapters come out at once, when it's more than one: "2 chapters a day" for a novel out every day, else
 * "2 chapters at a time"; [short], "2 a day" and "2 at a time". Null for one.
 */
fun perDayText(pattern: ReleasePattern, perDay: Int, short: Boolean = false): String? {
    if (perDay < 2) return null
    val what = if (short) "$perDay" else "$perDay chapters"
    return if (pattern is ReleasePattern.MostDays && pattern.everyDay) "$what a day" else "$what at a time"
}

/** How many chapters usually come out on a day one does, going by the last eight weeks' [days] (one for each chapter). */
fun chaptersPerDay(days: Collection<LocalDate>): Int {
    val last = days.maxOrNull() ?: return 0
    val counts = days.filter { it > last.minusDays(WINDOW_DAYS) }.groupingBy { it }.eachCount().values.sorted()
    return counts[(counts.size - 1) / 2]
}

/** The time of day in words: "around 6 PM", "between 2 and 5 PM", "between 11 PM and 1 AM"; on a 24-hour clock "around 18:00". */
fun timeText(time: ReleaseTime, is24Hour: Boolean = false): String =
    when (time) {
        is ReleaseTime.At -> "around ${clockText(time.time, is24Hour, meridiem = true)}"
        is ReleaseTime.Window -> {
            // "2 and 5 PM" on the same side of noon; else each with its own.
            val sameHalf = !is24Hour && (time.from.hour < 12) == (time.to.hour < 12)
            val between = "between ${clockText(time.from, is24Hour, meridiem = !sameHalf)} and ${clockText(time.to, is24Hour, meridiem = true)}"
            if (time.estimated) "likely $between" else between
        }
    }

/**
 * The day a novel's next chapter is expected: the pattern's next; for one out most days, today until today's is out (a
 * day in [released]) or its [time] has gone by, then tomorrow. Null with no set day.
 */
fun expectedDay(pattern: ReleasePattern, time: ReleaseTime, released: Collection<LocalDate>, now: ZonedDateTime): LocalDate? =
    when (pattern) {
        is ReleasePattern.Weekdays -> pattern.next
        is ReleasePattern.Every -> pattern.next
        is ReleasePattern.Between -> null
        is ReleasePattern.MostDays -> {
            val today = now.toLocalDate()
            if (today in released || !expectedAt(today, time, now.zone).second.isAfter(now)) today.plusDays(1) else today
        }
    }

/**
 * How far off [day]'s chapter, out at [time], is when that's within a day: "about 5 hours from now", "less than an hour
 * from now"; for a window, "4 to 5 hours from now", or "within 2 hours" once it's open. Null further off, and once the
 * time (the window) has gone by.
 */
fun hoursAway(day: LocalDate, time: ReleaseTime, now: ZonedDateTime): String? {
    val (start, end) = expectedAt(day, time, now.zone)
    if (!end.isAfter(now) || start.isAfter(now.plusHours(24))) return null
    // To the nearest hour.
    fun hours(until: ZonedDateTime) = (Duration.between(now, until).toMinutes().coerceAtLeast(0) + 30) / 60
    val from = hours(start)
    val to = hours(end)
    fun inWords(hours: Long) = if (hours == 1L) "an hour" else "$hours hours"
    return when {
        to == 0L -> "less than an hour from now"
        from == to -> "about ${inWords(to)} from now"
        from == 0L -> "within ${inWords(to)}"
        else -> "$from to $to hours from now"
    }
}

/** When [day]'s chapter comes out at [time]: from and to, the same moment for one time; a window past midnight ends the next day. */
/**
 * Whether [day]'s chapter, out at [time], looks missed: a check at [lastChecked] (that didn't find it, as it isn't out)
 * came more than [MISSED_AFTER] after it was due by, its time or its window's end.
 */
fun missed(day: LocalDate, time: ReleaseTime, lastChecked: Long?, zone: ZoneId, after: Duration = MISSED_AFTER): Boolean {
    val checked = lastChecked ?: return false
    return checked > expectedAt(day, time, zone).second.plus(after).toInstant().toEpochMilli()
}

private fun expectedAt(day: LocalDate, time: ReleaseTime, zone: ZoneId): Pair<ZonedDateTime, ZonedDateTime> =
    when (time) {
        is ReleaseTime.At -> day.atTime(time.time).atZone(zone).let { it to it }
        is ReleaseTime.Window ->
            day.atTime(time.from).atZone(zone) to (if (time.to < time.from) day.plusDays(1) else day).atTime(time.to).atZone(zone)
    }

/**
 * For a list, the days a novel with no set day could have its next chapter: "could be Mon to Fri", "could be today, or
 * as late as Fri"; with the dates when the window is a week or more long.
 */
fun windowText(pattern: ReleasePattern.Between, today: LocalDate, locale: Locale = Locale.getDefault()): String {
    val dated = ChronoUnit.DAYS.between(pattern.from, pattern.to) >= 6
    fun day(date: LocalDate) = date.dayOfWeek.getDisplayName(TextStyle.SHORT, locale) + if (dated) " ${date.dayOfMonth}" else ""
    return when {
        pattern.from == pattern.to -> "could be ${if (pattern.from == today) "today" else day(pattern.from)}"
        pattern.from == today -> "could be today, or as late as ${day(pattern.to)}"
        else -> "could be ${day(pattern.from)} to ${day(pattern.to)}"
    }
}

/** The pattern alone, for a list of novels: "Mon, Wed and Fri", "Fridays", "Every 3 days", "Every day", "Most days". */
fun patternText(pattern: ReleasePattern, locale: Locale = Locale.getDefault()): String =
    when (pattern) {
        is ReleasePattern.MostDays -> if (pattern.everyDay) "Every day" else "Most days"
        is ReleasePattern.Weekdays ->
            if (pattern.days.size == 1) "${pattern.days.single().getDisplayName(TextStyle.FULL, locale)}s" else weekdays(pattern.days, locale)
        is ReleasePattern.Every -> every(pattern.days).replaceFirstChar { it.uppercase() }
        is ReleasePattern.Between -> "Every ${pattern.shortest} to ${pattern.longest} days"
    }

/** Whether a novel with this pattern has a chapter due on [day]; one with no set day only on its earliest. */
fun ReleasePattern.dueOn(day: LocalDate): Boolean =
    when (this) {
        is ReleasePattern.MostDays -> true
        is ReleasePattern.Weekdays -> day.dayOfWeek in days
        is ReleasePattern.Every -> !day.isBefore(next) && ChronoUnit.DAYS.between(next, day) % days == 0L
        is ReleasePattern.Between -> day == from
    }

/**
 * When to look for a novel's next chapter, going by the time of day its chapters come out on the next day one is due: a
 * minute after it, then while it isn't there [RELEASE_CHECKS] apart, then it's left to the regular checks. For a window,
 * the checks run from its start and again from its end: one that's two times an hour apart (an author abroad, their
 * clocks changing on another day than this phone's) has its chapter found as soon at the one as at the other. Null when
 * the day or the time can't be told: a novel with no set day, or no [time]. A day already [released] on is passed over
 * (a check that found its chapter ends the day's), and so is a check whose moment has gone by, or one [nearRegular]
 * says a regular check is close enough to stand in for.
 */
fun nextReleaseCheck(
    pattern: ReleasePattern,
    time: ReleaseTime?,
    released: Collection<LocalDate>,
    now: ZonedDateTime,
    nearRegular: (ZonedDateTime) -> Boolean = { false },
): ZonedDateTime? {
    if (pattern is ReleasePattern.Between || time == null) return null
    // When the chapter could be out on a day: its one time, or its window's start and end; a window past midnight ends
    // the day after it opens.
    fun expected(day: LocalDate): List<ZonedDateTime> =
        when (time) {
            is ReleaseTime.At -> listOf(day.atTime(time.time).atZone(now.zone))
            is ReleaseTime.Window ->
                listOf(day.atTime(time.from).atZone(now.zone), (if (time.to < time.from) day.plusDays(1) else day).atTime(time.to).atZone(now.zone))
        }
    val today = now.toLocalDate()
    // The checks, as times after the chapter's: each the one before and its gap.
    val offsets = RELEASE_CHECKS.runningReduce(Duration::plus)
    // From yesterday: a chapter due late in the evening has its checks run on past midnight.
    for (ahead in -1..CHECK_DAYS_AHEAD) {
        val day = today.plusDays(ahead)
        if (!pattern.dueOn(day) || day in released) continue
        val checks = expected(day).flatMap { out -> offsets.map { out.plus(it) } }.distinctBy { it.toInstant() }.sortedBy { it.toInstant() }
        checks.firstOrNull { it.isAfter(now) && !nearRegular(it) }?.let { return it }
    }
    return null
}

/**
 * When to check a novel, to pin down the time of day its chapters come out, while that isn't known to within
 * [PROBE_UNTIL]: on the next day one is due and isn't out yet, halfway through what's left of [range] (where the checks
 * so far put it; any time of day, with none) after [lastChecked], the last check, which didn't find it. Each check
 * halves what's left: found, the day's window ends there; not, the rest starts there. A time that [wanders] from day to
 * day can't be halved down across days, each day's own window has to be narrow: [PROBE_STEP] apart at most through the
 * range, so the day's window is no wider. Past halfway already (the phone was asleep), as soon as may be. Null once
 * what's left is narrow enough, for the release checks and the library updates to take on, and for a novel with no set
 * day; null too when [regularSoon] says a library update is about to look anyway, given the probe's time and the end
 * of what's left (of the step, for a time that wanders).
 */
fun nextProbe(
    pattern: ReleasePattern,
    range: ReleaseRange?,
    released: Collection<LocalDate>,
    lastChecked: Long?,
    now: ZonedDateTime,
    regularSoon: (at: ZonedDateTime, until: ZonedDateTime) -> Boolean = { _, _ -> false },
): ZonedDateTime? {
    if (pattern is ReleasePattern.Between) return null
    if (range != null && range.minutes <= PROBE_UNTIL.toMinutes()) return null
    val checked = lastChecked?.let { Instant.ofEpochMilli(it).atZone(now.zone) }
    val today = now.toLocalDate()
    // From yesterday: a range that runs past midnight.
    for (ahead in -1..CHECK_DAYS_AHEAD) {
        val day = today.plusDays(ahead)
        if (!pattern.dueOn(day) || day in released) continue
        val opens = day.atStartOfDay(now.zone).plusMinutes((range?.start ?: 0).toLong())
        val closes = opens.plusMinutes((range?.minutes ?: MINUTES_A_DAY).toLong())
        val from = if (checked != null && checked.isAfter(opens)) checked else opens
        val left = Duration.between(from, closes)
        if (!closes.isAfter(now) || left <= PROBE_UNTIL) continue
        val wanders = range?.wanders == true
        val step = left.dividedBy(2).let { if (wanders) minOf(it, PROBE_STEP) else it }
        val at = from.plus(step).let { if (it.isAfter(now)) it else now.plus(PROBE_LATE) }
        return at.takeUnless { regularSoon(it, if (wanders) minOf(closes, it.plus(PROBE_STEP)) else closes) }
    }
    return null
}

/**
 * Whether a regular library check comes within [window] after [at], before [until], the next at [next] and then every
 * [every]: a check that halves what's left as well, so a probe ([nextProbe]) just before it can wait for it. One at the
 * very end of what's left, or after it, tells nothing new: the probe goes ahead.
 */
fun regularCheckSoon(at: ZonedDateTime, until: ZonedDateTime, next: Long, every: Long, window: Duration = REGULAR_CHECK_WINDOW): Boolean {
    val millis = at.toInstant().toEpochMilli()
    val regular =
        when {
            millis <= next -> next
            every <= 0 -> return false
            else -> next + Math.floorDiv(millis - next + every - 1, every) * every
        }
    return regular - millis <= window.toMillis() && regular < until.toInstant().toEpochMilli()
}

/**
 * Whether [at] is within [window] of a regular library check, the next at [next] and then every [every]: that check
 * looks at the novel anyway.
 */
fun nearRegularCheck(at: ZonedDateTime, next: Long, every: Long, window: Duration = REGULAR_CHECK_WINDOW): Boolean {
    val millis = at.toInstant().toEpochMilli()
    val reach = window.toMillis()
    if (millis < next - reach) return false
    if (every <= 0) return millis <= next + reach
    // The regular check nearest it, the next or a later one.
    val nearest = next + Math.floorDiv(millis - next + every / 2, every) * every
    return abs(millis - nearest) <= reach
}

/** The next chapter's window in words: "between Monday and Friday, Monday at the earliest". */
private fun nextBetween(pattern: ReleasePattern.Between, today: LocalDate, locale: Locale): String {
    fun day(date: LocalDate): String {
        val away = ChronoUnit.DAYS.between(today, date)
        return when {
            away <= 0 -> "today"
            away == 1L -> "tomorrow"
            away < 7 -> date.dayOfWeek.getDisplayName(TextStyle.FULL, locale)
            else -> date.format(DateTimeFormatter.ofPattern("d MMM", locale))
        }
    }
    return when {
        pattern.from == pattern.to -> whenDue(pattern.from, today, locale)
        pattern.from == today -> "could be today, or as late as ${day(pattern.to)}"
        else -> "between ${day(pattern.from)} and ${day(pattern.to)}, ${day(pattern.from)} at the earliest"
    }
}

/** A time of day: "6 PM", "6:30 PM", or without the AM/PM; "18:00" on a 24-hour clock. */
private fun clockText(time: LocalTime, is24Hour: Boolean, meridiem: Boolean): String {
    if (is24Hour) return "%02d:%02d".format(time.hour, time.minute)
    val hour = (time.hour + 11) % 12 + 1
    val clock = if (time.minute == 0) "$hour" else "$hour:%02d".format(time.minute)
    // A no-break space: "5:30 AM" never splits across lines.
    return if (meridiem) "$clock\u00A0${if (time.hour < 12) "AM" else "PM"}" else clock
}

/** [minutes] into a day (or past it) as a time of day. */
private fun clockTime(minutes: Int): LocalTime = LocalTime.of(Math.floorMod(minutes, MINUTES_A_DAY) / 60, Math.floorMod(minutes, MINUTES_A_DAY) % 60)

private fun roundTo(minutes: Int, step: Int): Int = (minutes + step / 2) / step * step

private fun weekdays(days: List<DayOfWeek>, locale: Locale): String =
    if (days.size == 1) {
        "on ${days.single().getDisplayName(TextStyle.FULL, locale)}s"
    } else {
        val names = days.map { it.getDisplayName(TextStyle.SHORT, locale) }
        names.dropLast(1).joinToString(", ") + " and " + names.last()
    }

private fun every(days: Int): String =
    when {
        days == 7 -> "every week"
        days % 7 == 0 -> "every ${days / 7} weeks"
        else -> "every $days days"
    }

private fun whenDue(next: LocalDate, today: LocalDate, locale: Locale): String {
    val away = ChronoUnit.DAYS.between(today, next)
    return when {
        away <= 0 -> "probably today"
        away == 1L -> "about tomorrow"
        away < 7 -> "about ${next.dayOfWeek.getDisplayName(TextStyle.FULL, locale)}"
        else -> "about ${next.format(DateTimeFormatter.ofPattern("d MMM", locale))}"
    }
}

/** How many of [day] there are from [from] to [to], both included. */
private fun occurrences(day: DayOfWeek, from: LocalDate, to: LocalDate): Int {
    val firstOne = from.plusDays(((day.value - from.dayOfWeek.value + 7) % 7).toLong())
    return if (firstOne > to) 0 else (ChronoUnit.DAYS.between(firstOne, to) / 7 + 1).toInt()
}

/** The first of [days] after [last], or from [today] on when that's gone by. */
private fun nextOn(days: List<DayOfWeek>, last: LocalDate, today: LocalDate): LocalDate {
    var next = maxOf(last.plusDays(1), today)
    while (next.dayOfWeek !in days) next = next.plusDays(1)
    return next
}

/**
 * A novel's checks for a chapter due out: the first this long after it's expected, each after that this long after the
 * one before, while it isn't there: 1, 6, 16, 46, 76 and 106 minutes after. Close at first, as most come on the dot.
 */
val RELEASE_CHECKS: List<Duration> = listOf(1L, 5, 10, 30, 30, 30).map(Duration::ofMinutes)

/** Probing ([nextProbe]) stops once the time a novel's chapters come out is known to within this. */
val PROBE_UNTIL: Duration = Duration.ofMinutes(30)

/** A chapter not found by a check this long after it was due by is missed ([missed]). */
val MISSED_AFTER: Duration = Duration.ofHours(1)

/** Probes for a time that wanders ([ReleaseRange.wanders]) are this far apart at most. */
val PROBE_STEP: Duration = Duration.ofMinutes(30)

/** A probe whose time went by unchecked (the phone asleep, the site down) is tried this long after. */
private val PROBE_LATE: Duration = Duration.ofMinutes(15)

/** A release check this close to a regular library check, before or after it, is left to that check. */
val REGULAR_CHECK_WINDOW: Duration = Duration.ofHours(1)

/** How far ahead a release check is looked for: past any step [ReleasePattern.Every] takes. */
private const val CHECK_DAYS_AHEAD = 70L

/** How many chapters must have the site's date for those dates to go by. */
private const val DATED_SHARE = 0.8

/** Chapters this device saw this soon after the first it saw came with the novel, not after it. */
private const val FIRST_BATCH_MS = 10 * 60 * 1000L

/** The weeks looked at, back from the last chapter. */
private const val WINDOW_DAYS = 56L
private const val MIN_RELEASES = 6
private const val MIN_SPAN = 21L

/** A week is enough to tell a novel out most days; the other patterns need [MIN_SPAN]. */
private const val MIN_SPAN_DAILY = 7L

/** No chapter for this long, or three of its usual gaps if longer, and there's no pattern to go by. */
private const val STALE_DAYS = 14L

/** Chapters on this share of the days, or more, is most days; on this share, every day. */
private const val MOST_DAYS = 0.6
private const val EVERY_DAY = 0.9

/** A day of the week is a release day when this share of its weeks had a chapter on it. */
private const val REGULAR_SHARE = 0.6

/** The release days must have this share of the chapters. */
private const val COVERED_SHARE = 0.75
private const val MAX_WEEKDAYS = 4

/** This share of the gaps must be about the usual one for "every so many days". */
private const val STEADY_SHARE = 0.7

/** For "every so many to so many days": this share of the gaps within a window of at most so many days. */
private const val BETWEEN_SHARE = 0.75
private const val MAX_WINDOW_DAYS = 6

/** A time of day when this share of the chapters came out within [STEADY_MINUTES] of one another, a window within [WINDOW_MINUTES]. */
private const val TIME_SHARE = 0.75
private const val STEADY_MINUTES = 30

/** How many of the latest days' chapters, all at about one time, make that the time now. */
private const val LATEST_AGREE = 4
private const val WINDOW_MINUTES = 240

/** Checks for an estimate: at least this many, each pair of checks at most so far apart. */
private const val MIN_ESTIMATES = 4
private const val MAX_CHECK_GAP_MS = 12 * 60 * 60 * 1000L

private const val MINUTES_A_DAY = 24 * 60
private const val DAY_MS = 24 * 60 * 60 * 1000L
