package com.vela.android.lab.core.marketdataset.durable

import com.vela.android.lab.core.marketdataset.collector.*
import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.history.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.quality.QualityReason
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Path
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** 3.a.7: history over V2 datasets, format separation and equivalence of batched durable and offline writing. */
class DurableHistoryTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<DurableRig>()
    private val legacy = mutableListOf<HistoryRig>()
    private var number = 0
    private fun rig(name: String) = DurableRig(temp, "${number++}-$name").also { rigs += it }

    @AfterEach fun close() { rigs.forEach { it.close() }; legacy.forEach { it.close() } }

    @Test fun `V1 and V2 readers each refuse the other format, and the V1 store refuses a V2 file`() {
        val rig = rig("formats")
        rig.collectMixed(rig.create())
        rig.processDeath()
        assertEquals(MarketReaderOpen.Unavailable(MarketReaderFailure.UNSUPPORTED_SCHEMA),
            MarketDatasetReader.open(rig.storage.readSource(), rig.datasetId))
        val bytes = java.nio.file.Files.readAllBytes(rig.storage.file)
        storeError(MarketStorageError.UNSUPPORTED_SCHEMA) {
            MarketDatasetStore.open(JdbcMarketConnection(rig.storage.file), rig.datasetId)
        }
        assertArrayEquals(bytes, java.nio.file.Files.readAllBytes(rig.storage.file))
        val old = HistoryRig(temp, "v1", rig.datasetId).also { legacy += it }
        old.original(0)
        assertEquals(MarketReaderOpen.Unavailable(MarketReaderFailure.UNSUPPORTED_SCHEMA),
            MarketDatasetReader.open(old.source, rig.datasetId, MarketStorageFormat.V2, TrustedReadGate(rig.references, rig.datasetId)))
        // A schema version from the future is refused by both.
        old.sql.execute("PRAGMA user_version=3")
        assertEquals(MarketReaderOpen.Unavailable(MarketReaderFailure.UNSUPPORTED_SCHEMA),
            MarketDatasetReader.open(old.source, rig.datasetId))
    }

    @Test fun `the V2 schema keeps the V1 evidence columns and adds only its own`() {
        assertEquals("a539bc2a", MarketDatasetSchema.fingerprint.take(8), "V1 is unchanged")
        assertNotEquals(MarketDatasetSchema.fingerprint, MarketDatasetSchemaV2.fingerprint)
        assertEquals(9, MarketDatasetSchemaV2.tables.size)
        val rig = rig("columns")
        rig.create()
        val old = HistoryRig(temp, "v1-columns").also { legacy += it }
        fun columns(sql: MarketSqlConnection, table: String) =
            sql.query("SELECT name,type FROM pragma_table_info(?)", listOf(table)).map { it["name"] to it["type"] }
        JdbcMarketConnection(rig.storage.file).use { v2 ->
            for (table in MarketDatasetSchema.tables.keys) {
                val extra = MarketDatasetSchemaV2.extraColumns[table].orEmpty() +
                    (if (table == "market_metadata") setOf("origin") else emptySet())
                assertEquals(columns(old.sql, table), columns(v2, table).filter { it.first !in extra }, table)
                assertEquals(extra, columns(v2, table).map { it.first!! }.filter { name -> name in extra }.toSet(), table)
            }
        }
    }

    /**
     * A cost of reading and writing one rollback journal database. A read that outlasts the busy timeout and is already
     * open when a batch starts makes the batch a confirmed refusal.
     */
    @Test fun `limit - a read open when a batch starts refuses it as busy and stores nothing`() {
        val rig = rig("overlap-open")
        rig.storage.busyTimeout = 0
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("S1")
        collector.store(rig, candle(17), 1_100)
        val repository = rig.repository()
        var frame: CollectorFrameResult? = null
        val seen = repository.verified { context ->
            context.sessions().value()
            collector.deliver(rig, candle(18), 1_200)
            frame = collector.processBatch(stamp(1_200)).frames.single()
            // The context still answers from the one state it verified.
            context.sessions().value().items.single().highWater
        }.value()
        assertEquals(IngestSequence(0), seen)
        assertEquals(CollectorFrameDisposition.REJECTED, frame!!.disposition, "$frame")
        assertEquals(QualityReason.STORAGE_BUSY, frame!!.reason)
        assertEquals(DurableState.READY, dataset.status().state)
        assertEquals(1L, rig.count("raw_receipts"))
        // The refused delivery is gone unless the transport delivers it again.
        assertEquals(CollectorFrameDisposition.COMMITTED, collector.store(rig, candle(18), 1_300).disposition)
        println("V2_READ_OVERLAP when=before-batch disposition=REJECTED reason=STORAGE_BUSY stored=0")
    }

    /**
     * A read that begins between planning and the pending record is admitted, and COMMIT then answers busy after every
     * statement ran, which is not classified as a rollback.
     */
    @Test fun `limit - a read admitted just before a commit leaves it unconfirmed and reconciliation finds nothing`() {
        val rig = rig("overlap-late")
        rig.storage.busyTimeout = 0
        val dataset = rig.create()
        val collector = rig.collector(dataset)
        collector.begin("S1")
        collector.store(rig, candle(17), 1_100)
        val repository = rig.repository()
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        var reader: Thread? = null
        dataset.probe = { point ->
            if (point == CrashPoint.BEFORE_PENDING) {
                reader = thread(isDaemon = true) {
                    repository.verified { context ->
                        context.sessions()
                        inside.countDown()
                        release.await(30, TimeUnit.SECONDS)
                    }
                }
                assertTrue(inside.await(20, TimeUnit.SECONDS))
            }
        }
        collector.deliver(rig, candle(18), 1_200)
        val frame = try { collector.processBatch(stamp(1_200)).frames.single() }
        finally { release.countDown() }
        reader!!.join(20_000); assertFalse(reader!!.isAlive)
        dataset.probe = null
        assertEquals(CollectorFrameDisposition.UNCONFIRMED, frame.disposition, "$frame")
        assertEquals(DurableState.UNRESOLVED_OPERATION, dataset.status().state)
        repository.sessions().assertUnavailable(HistoryUnavailableReason.RECONCILIATION_REQUIRED)
        assertEquals(1L, rig.count("raw_receipts"))
        val report = dataset.reconcile()
        assertEquals(ReconciliationOutcome.CONFIRMED_NOT_COMMITTED, report.outcome)
        assertEquals(ResolveOutcome.RESOLVED, dataset.resolve(report))
        val next = rig.collector(dataset)
        assertTrue(next.recover(stamp(1_300)) is RecoveryOutcome.Recovered)
        assertEquals(DurableState.READY, dataset.status().state)
        next.begin("S2", 1_300)
        assertEquals(CollectorFrameDisposition.COMMITTED, next.store(rig, candle(18), 1_300).disposition)
        println("V2_READ_OVERLAP when=before-commit disposition=UNCONFIRMED stored=0 reconciled=CONFIRMED_NOT_COMMITTED")
    }

    @Test fun `V2 history answers capture, paged reads and replay like the published history`() {
        val rig = rig("reads")
        rig.collectMixed(rig.create())
        val repository = rig.repository()
        assertEquals(listOf("S1"), repository.sessions().value().items.map { it.session.value })
        val captured = repository.capture(durableRequest()).value()
        assertEquals(listOf("3", "2.5"), captured.bars.groupBy { it.identity }.values.map { it.last().close.toString() })
        assertEquals(SourceEligibility.REAL_PROVIDER_CANDIDATE, captured.sourceEligibility)
        assertFalse(captured.trainingAuthorized)
        assertNotNull(captured.snapshot.anchor)
        val spec = captured.snapshot.spec
        val receipts = followPages("receipts", 20) { repository.receipts(spec, it, 2) }.items
        assertEquals(captured.evidence.map { it.ingestPosition }.sortedBy { it.sequence }, receipts.map { it.ingestPosition })
        assertEquals(2, repository.barHistory(spec).value().items.size)
        assertEquals(captured.bars, repository.load(captured.snapshot).value().bars)
        // One verification for many pages, in one transaction.
        val paged = repository.verified { context ->
            followPages("verified receipts", 20) { context.receipts(spec, it, 2) }.items to
                followPages("verified minutes", 20) { context.barHistory(spec, it, 1) }.items
        }.value()
        assertEquals(receipts, paged.first)
        assertEquals(2, paged.second.size)
        assertEquals(SweepStatus.CLEAN, SemanticIntegritySweep(rig.reader()).run(1_000).value().status)
    }

    @Test fun `a snapshot of another history is not accepted by a rolled back or divergent dataset`() {
        val first = rig("lineage-a")
        first.collectMixed(first.create())
        val snapshot = first.repository().capture(durableRequest()).value().snapshot
        // Same dataset identity and the same receipts, built by another sequence of operations.
        val second = rig("lineage-b")
        val dataset = second.create()
        val empty = second.collector(dataset)
        empty.begin("E", 900)
        empty.stop(stamp(900))
        second.collectMixed(dataset)
        assertEquals(HistoryResult.InvalidSnapshot(SnapshotInvalidReason.TRUSTED_LINEAGE_MISMATCH),
            second.repository().load(snapshot))
    }

    /** One random delivery; many are duplicates, corrections, out of order, late or invalid on purpose. */
    private fun frame(random: Random): String {
        val minute = 17L + random.nextInt(5)
        val close = listOf("1.5", "2", "2.50", "3")[random.nextInt(4)]
        return when (random.nextInt(10)) {
            0, 1, 2 -> candle(minute, close)
            3, 4, 5 -> candle(minute, close, "u")
            6 -> quote(bid = "1.${1 + random.nextInt(9)}", time = minuteText(minute))
            7 -> """{"T":"t","S":"SPY","p":${1 + random.nextInt(3)},"s":1,"i":${random.nextInt(4)},"t":"${minuteText(minute)}"}"""
            8 -> "[${candle(minute, close)},${quote(time = minuteText(minute))}]"
            else -> if (random.nextBoolean()) """{"T":"error","code":1,"msg":"x"}""" else "{not json"
        }
    }

    private class Outcome(val frames: List<Pair<CollectorFrameDisposition, Any?>>, val capture: HistoryResult<SnapshotHistory>)

    @Test fun `batched durable writing decides every delivery as the offline writer does`() {
        var compared = 0; var committed = 0; var refused = 0; var batches = 0
        for (seed in 0 until 40) {
            val random = Random(7_000L + seed)
            var at = 1_320L
            val deliveries = (0 until 60).map {
                // Mostly forward, sometimes equal, sometimes behind what was committed.
                at += listOf(0L, 1L, 7L, 60L)[random.nextInt(4)]
                val declared = if (random.nextInt(8) == 0) at - 90 else at
                frame(random) to declared
            }
            // Offline: one delivery at a time through the published writer.
            val offline = HistoryRig(temp, "offline-$seed", durableDataset).also { legacy += it }
            val offlineSession = OfflineMarketCollector(StoreBackedEvidenceWriter(offline.store, iexConfig)).active(request("S1"))
            val expected = deliveries.map { (text, declared) ->
                val result = offlineSession.feed(text, declared)
                result.disposition to (result.reason to result.firstSequence)
            }
            // Durable: random batch sizes.
            val rig = rig("equivalence-$seed")
            val dataset = rig.create()
            val collector = rig.collector(dataset)
            collector.begin("S1")
            rig.clock.now.set(deliveries.maxOf { it.second })
            val actual = mutableListOf<Pair<CollectorFrameDisposition, Any?>>()
            var index = 0
            while (index < deliveries.size) {
                val size = 1 + random.nextInt(9)
                for ((text, declared) in deliveries.subList(index, minOf(index + size, deliveries.size))) {
                    assertEquals(CollectorOfferStatus.QUEUED, collector.offer(input(text, declared))!!.status, "seed=$seed")
                }
                index += size
                // A batch ends early where a frame must wait for the outcomes ahead of it.
                for (call in 0..size) {
                    val frames = collector.processBatch(stamp(at)).frames
                    if (frames.isEmpty()) break
                    batches++
                    actual += frames.map { it.disposition to (it.reason to it.firstSequence) }
                }
            }
            assertEquals(expected, actual, "seed=$seed")
            val request = durableRequest()
            val v1 = MarketHistoryRepository(offline.open(durableDataset)).capture(request)
            val v2 = rig.repository().capture(request)
            if (v1 is HistoryResult.Complete) {
                val other = v2.value()
                assertEquals(v1.value.evidence, other.evidence, "seed=$seed")
                assertEquals(v1.value.bars, other.bars, "seed=$seed")
                assertEquals(v1.value.snapshot.rawEvidenceDigest, other.snapshot.rawEvidenceDigest)
                assertEquals(v1.value.snapshot.canonicalDigest, other.snapshot.canonicalDigest)
                compared++
            } else assertEquals(v1, v2, "seed=$seed")
            committed += actual.count { it.first == CollectorFrameDisposition.COMMITTED }
            refused += actual.count { it.first == CollectorFrameDisposition.REJECTED }
            rig.processDeath()
        }
        println("V2_EQUIVALENCE seeds=40 compared=$compared committed=$committed refused=$refused batches=$batches")
        assertTrue(compared >= 30 && committed > 600 && refused > 200, "$compared $committed $refused")
    }
}
