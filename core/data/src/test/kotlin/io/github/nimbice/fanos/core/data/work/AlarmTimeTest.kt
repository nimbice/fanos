package io.github.nimbice.fanos.core.data.work

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AlarmTimeTest {

    private val minute = 60_000L

    @Test
    fun `a check a few minutes off is rung for when it's due`() {
        assertEquals(105 * minute, alarmTime(100 * minute, 105 * minute))
        assertEquals(99 * minute, alarmTime(100 * minute, 99 * minute))
    }

    @Test
    fun `a check further off is stepped towards, each step unable to ring after it's due`() {
        val due = 6 * 60 * minute
        var now = 0L
        var steps = 0
        while (true) {
            val at = alarmTime(now, due)
            // As late as a sleeping device may ring it.
            val latest = at + (at - now) * 3 / 4
            if (at == due) {
                assertTrue(latest - due <= 4 * minute)
                break
            }
            assertTrue(latest <= due)
            now = at
            steps++
        }
        assertTrue(steps <= 6, "$steps steps")
    }
}
