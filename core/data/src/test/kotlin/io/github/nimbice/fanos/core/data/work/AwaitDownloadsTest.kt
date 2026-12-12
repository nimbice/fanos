package io.github.nimbice.fanos.core.data.work

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class AwaitDownloadsTest {

    @Test
    fun `nothing waiting is no wait`() = runTest {
        val outcome = awaitDownloads(listOf(1, 2), waiting = { emptyList() }, running = { false }, holdMs = 60_000)
        assertEquals(DownloadWait(0, emptyList()), outcome)
    }

    @Test
    fun `waits while the download runs, till it's done`() = runTest {
        var checks = 0
        val outcome = awaitDownloads(listOf(7), waiting = { ids -> if (++checks > 5) emptyList() else ids }, running = { true }, holdMs = 60_000)
        assertEquals(DownloadWait(5_000, emptyList()), outcome)
    }

    @Test
    fun `no longer than the hold`() = runTest {
        val outcome = awaitDownloads(listOf(7), waiting = { it }, running = { true }, holdMs = 120_000)
        assertEquals(DownloadWait(120_000, listOf(7)), outcome)
    }

    @Test
    fun `a download that never starts is waited for a little`() = runTest {
        val outcome = awaitDownloads(listOf(7), waiting = { it }, running = { false }, holdMs = 120_000, startMs = 15_000)
        assertEquals(DownloadWait(15_000, listOf(7)), outcome)
    }

    @Test
    fun `the ones done drop out`() = runTest {
        var checks = 0
        val outcome = awaitDownloads(listOf(1, 2), waiting = { ids -> if (++checks > 2) ids - 1 else ids }, running = { checks < 4 }, holdMs = 120_000, startMs = 3_000)
        assertEquals(listOf(2L), outcome.left)
    }
}
