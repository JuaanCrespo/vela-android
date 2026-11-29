package com.vela.android.lab.core.marketdataset.ingestion

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Path
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Seeded direct-API differential check with arbitrary cutoffs and receipt times. After every operation a refusal
 * has written nothing, and a commit leaves every stored bar receipt replayable to exactly the stored revisions.
 */
class IngestionCutoffRandomizedTest {
    @TempDir lateinit var temp: Path
    private val ingest = OfflineDatasetBatchIngestor(iexConfig)

    @Test fun `arbitrary cutoffs never leave stored evidence that does not replay`() {
        var commits = 0; var later = 0; var stale = 0; var invalid = 0; var conflicting = 0
        for (seed in 0 until 80) {
            val random = Random(seed)
            val sql = JdbcMarketConnection(temp.resolve("cutoff-$seed.db"))
            MarketDatasetStore.open(sql, DatasetId("3a5-r1-random")).use { store ->
                val sequences = mutableMapOf<String, Long>()
                repeat(14) { step ->
                    val context = "seed=$seed step=$step"
                    val pending = mutableMapOf<String, Long>()
                    val stored = evidence(sql, store)
                    val newest = stored.maxOfOrNull { it.availableAt.epochSecond } ?: 60L
                    val head = sql.query("SELECT close_value FROM canonical_revisions ORDER BY revision_number DESC LIMIT 1")
                        .singleOrNull()?.get("close_value")
                    // "Behind" writes sit just before the newest stored receipt and are evaluated at their own time.
                    // Half repeat the head; half carry a different value, which only a correct guard keeps out when
                    // that newest receipt is a duplicate without a revision of its own (3.a.5 audit finding L5).
                    val behind = head != null && newest > 60 && random.nextInt(3) == 0
                    val conflict = behind && random.nextBoolean()
                    // Late duplicates of the head create exactly such receipts.
                    val duplicate = !behind && head != null && random.nextInt(4) == 0
                    val frames = (0..if (behind || duplicate) 0 else random.nextInt(3)).map {
                        val session = listOf("A", "B", "C")[random.nextInt(3)]
                        val sequence = pending.getOrDefault(session, sequences.getOrDefault(session, 0L))
                        pending[session] = sequence + 1
                        val type = if (!behind && !duplicate && random.nextInt(3) == 0) "b" else "u"
                        // Repeating the head creates duplicates without revisions, which later evidence can sit behind.
                        val close = when {
                            conflict -> listOf("2", "2.5", "3").first { value -> value.toBigDecimal().compareTo(head!!.toBigDecimal()) != 0 }
                            head != null && (behind || duplicate || random.nextBoolean()) -> head
                            else -> listOf("2", "2.5", "3")[random.nextInt(3)]
                        }
                        val available = when {
                            behind -> newest - 10
                            duplicate -> newest + 40
                            else -> maxOf(60L, newest + random.nextLong(-3, 4) * 20)
                        }
                        frame(bar(type, close), receipt(sequence, available, session = session))
                    }
                    if (conflict) conflicting++
                    val incoming = frames.map { (AlpacaDatasetParser(iexConfig).parse(it).single() as DatasetParseOutcome.Market).envelope }
                    val own = incoming.maxOf { it.availableAt.epochSecond }
                    val cutoff = if (behind || duplicate) own else when (random.nextInt(4)) {
                        0 -> maxOf(60L, own - random.nextLong(1, 4) * 20)
                        1 -> own
                        else -> maxOf(own, newest)
                    }
                    // A diligent caller supplies all visible history and sometimes more. Behind writes supply exactly the
                    // visible history, so nothing but the storage guards can notice what lies after their cutoff.
                    val history = stored.filter { it.availableAt <= stamp(cutoff) || (!behind && random.nextBoolean()) }
                    val before = MarketDatasetSchema.tables.keys.associateWith { sql.query("SELECT * FROM $it") }
                    val result = ingest.ingest(store, frames, history, stamp(cutoff))
                    if (result.committed) {
                        commits++; sequences.putAll(pending)
                        assertTrue(incoming.all { it.availableAt <= stamp(cutoff) }, context)
                        val all = evidence(sql, store)
                        val replay = MinuteBarCanonicalizer(iexConfig).canonicalize(all, all.maxOf { it.availableAt })
                        assertTrue(replay.quarantine.isEmpty(), "$context ${replay.quarantine.map { it.reason }}")
                        val revisions = sql.query("SELECT revision_id FROM canonical_revisions ORDER BY revision_number")
                            .map { store.readRevision(MarketFingerprint(it.getValue("revision_id")!!))!! }
                        assertEquals(replay.bars, revisions, context)
                    } else {
                        if (result.quarantine.first().reason == DatasetIngestionReason.EVIDENCE_AFTER_CUTOFF) later++
                        else if (result.storageError == MarketStorageError.HISTORY_INCOMPLETE) stale++ else invalid++
                        assertEquals(before, MarketDatasetSchema.tables.keys.associateWith { sql.query("SELECT * FROM $it") }, context)
                    }
                }
                assertTrue(store.verifyIntegrity().valid, "seed=$seed")
            }
        }
        println("CUTOFF_RANDOM commits=$commits refusedLater=$later refusedStale=$stale refusedByReplay=$invalid " +
            "conflictingBehind=$conflicting")
        assertTrue(commits > 150 && later > 100 && stale > 10 && invalid > 100 && conflicting > 50,
            "commits=$commits later=$later stale=$stale invalid=$invalid conflicting=$conflicting")
    }

    private fun evidence(sql: JdbcMarketConnection, store: MarketDatasetStore) =
        sql.query("SELECT session_id,sequence FROM raw_receipts ORDER BY session_id,sequence").map {
            store.readReceipt(IngestPosition(IngestSessionId(it.getValue("session_id")!!), IngestSequence(it.getValue("sequence")!!.toLong())))!!
        }
}
