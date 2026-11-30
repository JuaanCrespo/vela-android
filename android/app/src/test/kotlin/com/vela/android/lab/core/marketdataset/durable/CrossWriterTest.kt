package com.vela.android.lab.core.marketdataset.durable

import com.vela.android.lab.core.marketdataset.collector.*
import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.integrity.*
import com.vela.android.lab.core.marketdataset.quality.QualityReason
import com.vela.android.lab.core.marketdataset.storage.*
import java.io.BufferedReader
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** A second JVM process holding the ownership lock, until its standard input ends. */
object LockHolder {
    @JvmStatic fun main(args: Array<String>) {
        val lease = FileOwnershipLock(java.nio.file.Paths.get(args[0])).tryAcquire()
        println(if (lease != null) "HELD" else "REFUSED")
        System.out.flush()
        System.`in`.read()
        lease?.close()
    }
}

/** 3.a.7: one writing owner, its fencing against writers that bypass it, and concurrent starts. Host only. */
class CrossWriterTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<DurableRig>()
    private var number = 0
    private fun rig(name: String) = DurableRig(temp, "${number++}-$name").also { rigs += it }

    @AfterEach fun close() = rigs.forEach { it.close() }

    private fun request(id: String) = CollectorSessionRequest(IngestSessionId(id), iexConfig.source, iexConfig.assetClass,
        listOf("SPY"))

    /** A lock that excludes nobody: a writer that ignores ownership. */
    private val ignored = object : OwnershipLock { override fun tryAcquire(): AutoCloseable = AutoCloseable { } }

    @Test fun `a second owner is refused until the first closes, and each owner is counted`() {
        val rig = rig("owner")
        val first = rig.create()
        assertEquals(DurableOpen.Refused(DurableRefusal.OWNED_ELSEWHERE), rig.tryOpen())
        assertEquals(DurableOpen.Refused(DurableRefusal.OWNED_ELSEWHERE),
            DurableDataset.create(rig.storage, rig.references, rig.lock(), rig.datasetId))
        val epoch = rig.reference().ownerEpoch
        first.close()
        val second = rig.open()
        assertEquals(epoch + 1, rig.reference().ownerEpoch)
        assertEquals(DurableState.READY, second.status().state)
        assertEquals(DurableState.CLOSED, first.status().state)
        val writer = DurableEvidenceWriter(first, iexConfig, rig.admission)
        assertEquals(SessionAvailability.UNAVAILABLE, writer.sessionAvailability(IngestSessionId("X")))
    }

    @Test fun `of many concurrent owners exactly one is admitted`() {
        val rig = rig("race")
        rig.create().close()
        val pool = Executors.newFixedThreadPool(8)
        try {
            repeat(40) { round ->
                val go = CountDownLatch(1)
                val results = (0 until 8).map { pool.submit<DurableOpen> { go.await(); rig.tryOpen() } }
                go.countDown()
                val outcomes = results.map { it.get(20, TimeUnit.SECONDS) }
                val opened = outcomes.filterIsInstance<DurableOpen.Opened>()
                assertEquals(1, opened.size, "round $round: $outcomes")
                assertTrue(outcomes.filterIsInstance<DurableOpen.Refused>().all { it.reason == DurableRefusal.OWNED_ELSEWHERE })
                opened.single().dataset.close()
            }
        } finally { pool.shutdownNow() }
    }

    @Test fun `another process holding the lock excludes this one until it ends`() {
        val rig = rig("process")
        rig.create().close()
        val lockFile = rig.root.resolve("integrity").toFile().listFiles { file -> file.name.endsWith(".lock") }!!.single()
        val classpath = listOf(LockHolder::class.java, FileOwnershipLock::class.java, Unit::class.java)
            .map { java.io.File(it.protectionDomain!!.codeSource.location.toURI()).absolutePath }.distinct()
            .joinToString(java.io.File.pathSeparator)
        val java = java.io.File(System.getProperty("java.home"), "bin/java").absolutePath
        val child = ProcessBuilder(java, "-cp", classpath, LockHolder::class.java.name, lockFile.absolutePath)
            .redirectErrorStream(true).start()
        try {
            val answer = Executors.newSingleThreadExecutor().let { reader ->
                try { reader.submit<String?> { BufferedReader(child.inputStream.reader()).readLine() }.get(60, TimeUnit.SECONDS) }
                finally { reader.shutdownNow() }
            }
            assertEquals("HELD", answer)
            assertEquals(DurableOpen.Refused(DurableRefusal.OWNED_ELSEWHERE), rig.tryOpen())
        } finally {
            child.outputStream.close()
            if (!child.waitFor(30, TimeUnit.SECONDS)) child.destroyForcibly()
        }
        assertTrue(child.waitFor(30, TimeUnit.SECONDS))
        assertEquals(DurableState.READY, rig.open().status().state)
        println("V2_MULTIPROCESS_LOCK host=true childHeld=true parentRefused=true")
    }

    @Test fun `a writer that ignores ownership cannot be silently overtaken`() {
        val rig = rig("bypass")
        val first = rig.create()
        val firstCollector = rig.collector(first)
        firstCollector.begin("A")
        firstCollector.store(rig, candle(17), 1_100)
        // A second owner opens without respecting the lock: the reference now carries its ownership.
        val second = rig.open(lock = ignored)
        assertEquals(DurableState.OPEN_SESSIONS, second.status().state)
        val before = rig.dump()
        val overtaken = firstCollector.store(rig, candle(18), 1_200)
        assertEquals(CollectorFrameDisposition.REJECTED, overtaken.disposition)
        assertEquals(before, rig.dump(), "the overtaken owner wrote nothing")
        assertEquals(DurableState.INTEGRITY_VIOLATION, first.status().state)
        assertEquals(RecoveryOutcome.Recovered(listOf(IngestSessionId("A"))), second.recoverInterruptedSessions(stamp(1_300)))
    }

    @Test fun `a change committed by another connection stops the owner before it writes on it`() {
        for ((label, point) in listOf("between batches" to null, "inside the commit" to CrashPoint.BEFORE_TRANSACTION)) {
            val rig = rig("foreign-${point}")
            val dataset = rig.create()
            val collector = rig.collector(dataset)
            collector.begin("A")
            collector.store(rig, candle(17), 1_100)
            fun alter() { rig.damage("raw_receipts", "UPDATE raw_receipts SET received_sec=received_sec-1") }
            if (point == null) alter() else dataset.probe = { if (it == point) { dataset.probe = null; alter() } }
            val result = collector.store(rig, candle(18), 1_200)
            assertNotEquals(CollectorFrameDisposition.COMMITTED, result.disposition, label)
            assertEquals(1L, rig.count("raw_receipts"), "$label: nothing was written over unverified rows")
            assertNotEquals(DurableState.READY, dataset.status().state, label)
            val report = dataset.reconcile()
            assertEquals(ReconciliationOutcome.INTEGRITY_FAILURE, report.outcome, label)
            assertEquals(ResolveOutcome.NOT_PERMITTED, dataset.resolve(report))
        }
    }

    @Test fun `a foreign commit that changes nothing still requires a deliberate reconciliation`() {
        val rig = rig("harmless")
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("A")
        JdbcMarketConnection(rig.storage.file).use { it.execute("PRAGMA user_version=2") }
        val result = collector.store(rig, candle(17), 1_100)
        assertEquals(QualityReason.RECONCILIATION_PENDING, result.reason)
        assertEquals(DurableState.UNRESOLVED_OPERATION, dataset.status().state)
        val report = dataset.reconcile()
        assertEquals(ReconciliationOutcome.NOTHING_PENDING, report.outcome)
        assertEquals(ResolveOutcome.RESOLVED, dataset.resolve(report))
        assertEquals(DurableState.OPEN_SESSIONS, dataset.status().state)
    }

    @Test fun `only one collection can be open, whatever starts it`() {
        val rig = rig("overlap")
        val dataset = rig.create()
        val first = rig.collector(dataset)
        first.begin("A")
        assertEquals(DurableStart.Refused(DurableStartRefusal.ALREADY_COLLECTING), first.start(request("B"), stamp(1_000)))
        val second = rig.collector(dataset)
        assertEquals(DurableStart.Refused(DurableStartRefusal.DATASET_NOT_READY), second.start(request("B"), stamp(1_000)))
        // The dataset itself refuses an unrelated session start, whatever a collector believes.
        val outcome = dataset.commit(DurableOperation(OperationKind.SESSION_START, IngestSessionId("C"),
            sessions = listOf(IngestSessionRegistration(IngestSessionId("C"), iexConfig.source)),
            events = listOf(SessionEvent(IngestSessionId("C"), 0, SessionEventKind.STARTED, stamp(1_000), "x"))))
        assertTrue(outcome is CommitOutcome.Refused, "$outcome")
        assertEquals(1L, rig.count("ingest_sessions"))
    }

    @Test fun `concurrent starts through different collectors admit exactly one session`() {
        var admitted = 0
        repeat(30) { round ->
            val rig = rig("starts")
            val dataset = rig.create()
            val collectors = (0 until 4).map { rig.collector(dataset) }
            val go = CountDownLatch(1)
            val results = java.util.Collections.synchronizedList(mutableListOf<DurableStart>())
            val threads = collectors.mapIndexed { index, collector -> thread {
                go.await(); results += collector.start(request("S$index"), stamp(1_000))
            } }
            go.countDown()
            threads.forEach { it.join(20_000); assertFalse(it.isAlive, "round $round did not finish") }
            assertEquals(1, results.count { it is DurableStart.Started }, "round $round $results")
            assertEquals(1L, rig.count("ingest_sessions"))
            assertEquals(DurableState.READY, dataset.status().state)
            admitted++
            rig.processDeath()
        }
        assertEquals(30, admitted)
    }

    @Test fun `unresolved uncertainty blocks every later owner and writer`() {
        val rig = rig("barrier")
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("A")
        dataset.probe = { if (it == CrashPoint.BEFORE_ANCHOR) throw IllegalStateException("injected") }
        assertEquals(CollectorFrameDisposition.UNCONFIRMED, collector.store(rig, candle(17), 1_100).disposition)
        dataset.close()
        repeat(3) { attempt ->
            val owner = rig.open()
            assertEquals(DurableState.UNRESOLVED_OPERATION, owner.status().state, "attempt $attempt")
            assertEquals(DurableStart.Refused(DurableStartRefusal.DATASET_NOT_READY),
                rig.collector(owner).start(request("B"), stamp(1_200)))
            val writer = DurableEvidenceWriter(owner, iexConfig, rig.admission)
            assertEquals(EvidenceWriteResult.Rejected(EvidenceRejection.RECONCILIATION_PENDING),
                writer.write(IngestSessionId("A"), IngestSequence(1), 0, candle(18), stamp(1_200), stamp(1_200)))
            val commit = owner.commit(DurableOperation(OperationKind.SESSION_START, IngestSessionId("C"),
                sessions = listOf(IngestSessionRegistration(IngestSessionId("C"), iexConfig.source)),
                events = listOf(SessionEvent(IngestSessionId("C"), 0, SessionEventKind.STARTED, stamp(1_200), "x"))))
            assertTrue(commit is CommitOutcome.Refused, "$commit")
            assertNotNull(rig.reference().pending)
            owner.close()
        }
        assertEquals(1L, rig.count("raw_receipts"))
    }
}
