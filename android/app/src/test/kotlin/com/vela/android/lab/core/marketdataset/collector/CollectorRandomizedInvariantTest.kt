package com.vela.android.lab.core.marketdataset.collector

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.quality.*
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Path
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Seeded, deterministic differential check over disposable databases. After every frame the stored revisions
 * must equal a canonical replay of all stored evidence, refused frames must write nothing and durable
 * sequences must stay contiguous.
 */
class CollectorRandomizedInvariantTest {
    @TempDir lateinit var temp: Path

    @Test fun `random offline sessions never store unvalidated evidence or leave sequence holes`() {
        var committed = 0
        val refusals = mutableMapOf<QualityReason, Int>()
        for (seed in 0 until 40) {
            val random = Random(seed)
            val sql = JdbcMarketConnection(temp.resolve("random-$seed.db"))
            MarketDatasetStore.open(sql, DatasetId("3a5-random")).use { store ->
                val collector = OfflineMarketCollector(StoreBackedEvidenceWriter(store, iexConfig))
                var sessions = 0
                var session = collector.active(request("R${sessions++}"))
                var clock = 120L
                repeat(30) { step ->
                    clock += random.nextLong(0, 40)
                    val context = "seed=$seed step=$step"
                    if (random.nextInt(12) == 0) {
                        session.stop(stamp(clock))
                        session = collector.active(request("R${sessions++}"), at = clock)
                    }
                    if (random.nextInt(15) == 0) { session.connectionLost(stamp(clock)); session.recover(stamp(clock)) }
                    val elements = List(1 + random.nextInt(3)) {
                        val minute = random.nextLong(0, 3)
                        val close = listOf("2", "2.0", "2.5", "3")[random.nextInt(4)]
                        if (random.nextInt(8) == 0) quote() else minuteBar(minute, close, if (random.nextInt(5) < 2) "b" else "u")
                    }
                    val frame = when (random.nextInt(14)) {
                        0 -> "{"
                        1 -> """{"T":"subscription"}"""
                        else -> if (elements.size == 1) elements.single() else elements.joinToString(",", "[", "]")
                    }
                    val late = if (random.nextInt(6) == 0) random.nextLong(0, 90) else 0L
                    val before = MarketDatasetSchema.tables.keys.associateWith { sql.query("SELECT * FROM $it") }
                    val result = session.feed(frame, maxOf(60L, clock - late))
                    when (result.disposition) {
                        CollectorFrameDisposition.COMMITTED -> committed++
                        else -> {
                            result.reason?.let { refusals.merge(it, 1, Int::plus) }
                            assertEquals(before, MarketDatasetSchema.tables.keys.associateWith { sql.query("SELECT * FROM $it") }, context)
                        }
                    }
                    assertFalse(session.state.terminal, "$context ended the session: ${result.reason}")
                    val next = session.snapshot().nextSequence
                    assertEquals(if (next == 0L) null else next - 1,
                        store.readHighWater(session.request.sessionId)?.value, context)
                    session.assertBalanced()
                    for (minute in 0L..2L) assertReplayMatches(sql, store, minute, context)
                }
                assertTrue(store.verifyIntegrity().valid, "seed=$seed")
                for (each in collector.sessions) {
                    assertEquals(each.qualityReport(stamp(clock)), each.qualityReport(stamp(clock)), "seed=$seed")
                }
            }
        }
        println("COLLECTOR_RANDOM committed=$committed refusals=${refusals.toSortedMap()}")
        assertTrue(committed > 300, "committed=$committed")
        // The writer evaluates every frame at a cutoff covering it, even when receipt times go backwards.
        assertFalse(QualityReason.EVIDENCE_AFTER_CUTOFF in refusals.keys, refusals.keys.toString())
        assertTrue(refusals.keys.containsAll(listOf(QualityReason.UNREADABLE_FRAME, QualityReason.UNRESOLVED_PARENT,
            QualityReason.AMBIGUOUS_REVISION_ORDER, QualityReason.CONTRADICTORY_PROVIDER_CONTENT,
            QualityReason.ORIGINAL_REDELIVERED_AFTER_CORRECTION, QualityReason.SUPERSEDED_UPDATE_REDELIVERED,
            QualityReason.LATE_EVIDENCE_WOULD_REWRITE_COMMITTED)), refusals.keys.toString())
    }

    private fun assertReplayMatches(sql: JdbcMarketConnection, store: MarketDatasetStore, minute: Long, context: String) {
        val start = (minute * 60).toString()
        val evidence = sql.query("SELECT session_id,sequence FROM raw_receipts WHERE event_sec=? AND event_type IN ('BAR','BAR_UPDATE')",
            listOf(start)).map {
            store.readReceipt(IngestPosition(IngestSessionId(it.getValue("session_id")!!), IngestSequence(it.getValue("sequence")!!.toLong())))!!
        }
        val stored = sql.query("SELECT revision_id FROM canonical_revisions WHERE start_sec=? ORDER BY revision_number", listOf(start))
            .map { store.readRevision(MarketFingerprint(it.getValue("revision_id")!!))!! }
        if (evidence.isEmpty()) { assertTrue(stored.isEmpty(), context); return }
        val replay = MinuteBarCanonicalizer(iexConfig).canonicalize(evidence, evidence.maxOf { it.availableAt })
        assertTrue(replay.quarantine.isEmpty(), "$context stored evidence no longer replays: ${replay.quarantine.map { it.reason }}")
        assertEquals(replay.bars, stored, context)
    }
}
