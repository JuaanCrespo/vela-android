package com.vela.android.lab.core.marketdataset.runtime.phase3a7

import android.os.Build
import android.os.Debug
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.vela.android.lab.core.marketdataset.collector.CollectorLimits
import com.vela.android.lab.core.marketdataset.collector.CollectorOfferStatus
import com.vela.android.lab.core.marketdataset.durable.CrashPoint
import com.vela.android.lab.core.marketdataset.durable.DurableCollectorLimits
import com.vela.android.lab.core.marketdataset.history.HistoryResult
import com.vela.android.lab.core.marketdataset.history.MarketHistoryRepository
import com.vela.android.lab.core.marketdataset.storage.MarketReaderOpen
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters

/**
 * PREPARED, not run: measurements of the proposed targets of architecture section 40 on the authorized runtime. They
 * print their numbers. The only assertion of a target is the proposed p95 commit latency, and it states which device
 * produced it; an emulator result is not a physical device result.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class Phase3a7PerformanceRuntimeTest {
    private lateinit var sandbox: Phase3a7Sandbox

    @Before fun prepare() { sandbox = Phase3a7Sandbox() }
    @After fun clean() = sandbox.close()

    private fun percentile(sorted: List<Long>, percent: Int) = sorted[((sorted.size - 1) * percent) / 100]
    private fun milliseconds(nanos: Long) = nanos / 1_000 / 1_000.0

    // One session holds every batch of a measurement, so no rotation is timed as part of a batch.
    private val limits = DurableCollectorLimits(CollectorLimits(maxQueuedFrames = 512, maxQueuedChars = 1_048_576,
        maxRecordedEvents = 16_384, maxAcceptedReceipts = 32_768, batched = true), maxBatchFrames = 500,
        rotateAtRecordedEvents = 15_872, rotateAtReceipts = 32_000)

    @Test fun a_fiveHundredRowCommitLatencyAndBytesPerRow() {
        Phase3a7Dataset(sandbox, "latency").use { rig ->
            val dataset = rig.create()
            val calls = mutableListOf<Long>()
            val commits = mutableListOf<Long>()
            var started = 0L
            var index = 0
            var batch = 0
            val sessions = 2
            val warmUp = 2
            val measured = 25
            repeat(sessions) { session ->
                dataset.probe = null
                val collector = rig.collector(dataset, limits)
                rig.begin(collector, "P$session", 120L + batch)
                repeat(warmUp + measured) { number ->
                    val second = 120L + batch++
                    repeat(500) {
                        val status = collector.offer(rig.input(Phase3a7Fixtures.quote(index++, 1), second))!!.status
                        assertEquals(CollectorOfferStatus.QUEUED, status)
                    }
                    var commit = -1L
                    dataset.probe = {
                        if (it == CrashPoint.BEFORE_PENDING) started = SystemClock.elapsedRealtimeNanos()
                        if (it == CrashPoint.AFTER_ANCHOR) commit = SystemClock.elapsedRealtimeNanos() - started
                    }
                    val before = SystemClock.elapsedRealtimeNanos()
                    val result = collector.processBatch(Phase3a7Fixtures.time(second))
                    val elapsed = SystemClock.elapsedRealtimeNanos() - before
                    assertEquals("one call stores one whole batch", 500, result.frames.size)
                    assertNull("no rotation inside a measurement", result.rotatedFrom)
                    if (number >= warmUp) { calls += elapsed; commits += commit }
                }
                dataset.probe = null
                assertTrue(collector.stop(Phase3a7Fixtures.time(120L + batch)).recorded)
            }
            val whole = calls.sorted()
            val commit = commits.sorted()
            val rows = batch * 500L
            val bytes = rig.database.length()
            fun summary(name: String, values: List<Long>) = "$name p50ms=${milliseconds(percentile(values, 50))} " +
                "p95ms=${milliseconds(percentile(values, 95))} maxms=${milliseconds(values.last())}"
            println("PHASE_3A7_PERF device=${Build.MODEL} sdk=${Build.VERSION.SDK_INT} batchRows=500 batches=${whole.size} " +
                "${summary("call", whole)} ${summary("commit", commit)} rows=$rows databaseBytes=$bytes " +
                "bytesPerRow=${bytes / rows} pssKb=${Debug.getPss()}")
            // The target is judged on the whole call: validation, loading, the transaction and both reference writes.
            assertTrue("p95 above the proposed 100 ms target on ${Build.MODEL}", percentile(whole, 95) <= 100_000_000L)
        }
    }

    @Test fun b_offeringNeverBlocksOnStorage() {
        Phase3a7Dataset(sandbox, "handoff").use { rig ->
            val dataset = rig.create()
            val collector = rig.collector(dataset, limits)
            rig.begin(collector, "H", 60)
            dataset.probe = { if (it == CrashPoint.DURING_TRANSACTION) SystemClock.sleep(200) }
            collector.offer(rig.input(Phase3a7Fixtures.quote(0, 1), 120))
            val consumer = Thread { collector.processBatch(Phase3a7Fixtures.time(120)) }.apply { start() }
            SystemClock.sleep(50)
            val latencies = (1..300).map {
                val input = rig.input(Phase3a7Fixtures.quote(it, 1), 121)
                val start = SystemClock.elapsedRealtimeNanos()
                collector.offer(input)
                SystemClock.elapsedRealtimeNanos() - start
            }.sorted()
            consumer.join(30_000)
            println("PHASE_3A7_PERF handoff p50ms=${milliseconds(percentile(latencies, 50))} " +
                "p99ms=${milliseconds(percentile(latencies, 99))} maxms=${milliseconds(latencies.last())}")
            assertTrue(percentile(latencies, 99) < 50_000_000L)
        }
    }

    @Test fun c_verifiedReadCost() {
        Phase3a7Dataset(sandbox, "reads").use { rig ->
            val dataset = rig.create()
            val collector = rig.collector(dataset, limits)
            rig.begin(collector, "R", 60)
            var minute = 1L
            repeat(8) {
                repeat(250) { collector.offer(rig.input(Phase3a7Fixtures.bar(minute), (minute + 1) * 60)); minute++ }
                repeat(2) { collector.processBatch(Phase3a7Fixtures.time(minute * 60 + 60)) }
            }
            collector.stop(Phase3a7Fixtures.time(minute * 60 + 120))
            rig.closeOwners()
            val reader = (rig.reader() as MarketReaderOpen.Opened).reader
            reader.use {
                val repository = MarketHistoryRepository(it)
                repeat(3) { attempt ->
                    val start = SystemClock.elapsedRealtimeNanos()
                    val result = repository.sessions()
                    val elapsed = SystemClock.elapsedRealtimeNanos() - start
                    assertTrue("$result", result is HistoryResult.Complete)
                    println("PHASE_3A7_PERF authenticatedRead attempt=$attempt receipts=2000 ms=${milliseconds(elapsed)} " +
                        "pssKb=${Debug.getPss()}")
                }
            }
        }
    }
}
