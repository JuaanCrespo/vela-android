package com.vela.android.lab.core.marketdataset.history

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Path
import java.util.Random
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * 3.a.7: a verified context shares one verification among many reads of one transaction, without changing any answer or
 * weakening what is verified, and reads bound to a snapshot are distinct from reads bound only to a specification.
 */
class VerifiedContextTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<HistoryRig>()
    private fun rig(name: String) = HistoryRig(temp, name).also { rigs += it }

    @AfterEach fun close() = rigs.forEach { it.close() }

    private fun HistoryRig.mixed(random: Random, minutes: Int) {
        var at = 120L
        repeat(minutes) { minute ->
            val session = "S${minute % 3}"
            at = maxOf(at + 1, (minute + 1) * 60L)
            original(minute.toLong(), "2", at = at, session = session)
            if (random.nextInt(3) == 0) update(minute.toLong(), "3", at = ++at, session = session)
            if (random.nextInt(3) == 0) write(quote(time = minuteText(minute.toLong())), ++at, "Q")
        }
    }

    private fun <T> pages(read: (HistoryCursor?) -> HistoryResult<HistoryPage<T>>) = followPages("pages", 400, read)

    private fun statements(rig: HistoryRig, block: () -> Unit): Int {
        var count = 0
        rig.source.onQuery = { count++ }
        try { block() } finally { rig.source.onQuery = null }
        return count
    }

    @Test fun `every paged read answers the same inside a context, with one verification`() {
        for (seed in 0 until 8) {
            val random = Random(3_000L + seed)
            val rig = rig("same-$seed")
            rig.mixed(random, 30)
            val repository = rig.repository()
            val snapshot = repository.capture(request()).value()
            val spec = snapshot.snapshot.spec
            val limit = 1 + random.nextInt(6)
            val outside = listOf(
                pages { repository.sessions(it, 1) }.items,
                pages { repository.instruments(it, 1) }.items,
                pages { repository.receipts(spec, it, limit) }.items,
                pages { repository.barHistory(spec, it, limit) }.items,
                repository.storedRange(iexConfig.source).value(),
                repository.capture(request()).value().snapshot,
                repository.load(snapshot.snapshot).value().bars,
                pages { repository.verifiedReceipts(snapshot.snapshot, it, limit) }.items)
            val inside = repository.verified { context ->
                listOf(
                    pages { context.sessions(it, 1) }.items,
                    pages { context.instruments(it, 1) }.items,
                    pages { context.receipts(spec, it, limit) }.items,
                    pages { context.barHistory(spec, it, limit) }.items,
                    context.storedRange(iexConfig.source).value(),
                    context.capture(request()).value().snapshot,
                    context.load(snapshot.snapshot).value().bars,
                    pages { context.verifiedReceipts(snapshot.snapshot, it, limit) }.items)
            }.value()
            assertEquals(outside, inside, "seed=$seed limit=$limit")
        }
    }

    @Test fun `pages inside a context repeat no verification`() {
        val rig = rig("cost")
        rig.mixed(Random(1), 60)
        val repository = rig.repository()
        val spec = repository.capture(request()).value().snapshot.spec
        val separate = statements(rig) {
            pages { repository.receipts(spec, it, 5) }; pages { repository.barHistory(spec, it, 5) }
        }
        val shared = statements(rig) {
            repository.verified { context -> pages { context.receipts(spec, it, 5) }; pages { context.barHistory(spec, it, 5) } }
                .value()
        }
        println("CONTEXT_STATEMENTS separate=$separate shared=$shared")
        assertTrue(shared * 4 < separate, "$shared $separate")
    }

    @Test fun `cursors and the context belong to their own transaction`() {
        val rig = rig("cursors")
        rig.mixed(Random(2), 10)
        val repository = rig.repository()
        val spec = repository.capture(request()).value().snapshot.spec
        val outside = (repository.receipts(spec, limit = 2) as HistoryResult.Partial).next
        var kept: MarketHistoryRepository.VerifiedHistory? = null
        var inside: HistoryCursor? = null
        repository.verified { context ->
            kept = context
            context.receipts(spec, outside, 2).assertUnavailable(HistoryUnavailableReason.INVALID_REQUEST)
            inside = (context.receipts(spec, limit = 2) as HistoryResult.Partial).next
        }.value()
        repository.receipts(spec, inside, 2).assertUnavailable(HistoryUnavailableReason.INVALID_REQUEST)
        repository.verified { it.receipts(spec, inside, 2).assertUnavailable(HistoryUnavailableReason.INVALID_REQUEST) }.value()
        kept!!.receipts(spec).assertUnavailable(HistoryUnavailableReason.DATASET_CLOSED)
        kept!!.sessions().assertUnavailable(HistoryUnavailableReason.DATASET_CLOSED)
        kept!!.capture(request()).assertUnavailable(HistoryUnavailableReason.DATASET_CLOSED)
    }

    @Test fun `damage present when a context starts refuses its first and every later page`() {
        val rig = rig("damage")
        rig.mixed(Random(3), 12)
        val spec = rig.repository().capture(request()).value().snapshot.spec
        assertEquals(1, rig.damage("raw_receipts",
            "UPDATE raw_receipts SET event_sec=987654321 WHERE session_id='S2' AND sequence=1"))
        rig.repository().verified { context ->
            for (result in listOf(context.receipts(spec, limit = 1), context.receipts(spec, limit = 1),
                context.barHistory(spec, limit = 1), context.barHistory(spec, limit = 1), context.sessions(),
                context.capture(request()))) {
                assertFalse(result.answered(), "$result")
            }
        }.value()
    }

    @Test fun `a verification is never carried from one context to the next`() {
        val rig = rig("reuse")
        rig.mixed(Random(3), 12)
        val repository = rig.repository()
        val spec = repository.capture(request()).value().snapshot.spec
        repository.verified { context -> context.receipts(spec).value(); context.barHistory(spec).value() }.value()
        // The same repository, after a revision of the last minute changed between two contexts. The first page of the
        // history does not show that minute, so only a new verification of the whole scope can notice.
        assertTrue(rig.damage("canonical_revisions",
            "UPDATE canonical_revisions SET close_value='2.75' WHERE start_sec=${11 * 60}") >= 1)
        repository.verified { context ->
            for (result in listOf(context.receipts(spec, limit = 1), context.barHistory(spec, limit = 1),
                context.sessions(), context.capture(request()))) {
                assertFalse(result.answered(), "$result")
            }
        }.value()
        assertFalse(repository.sessions().answered())
    }

    @Test fun `a writer cannot commit while a context is open, so nothing verified can change under it`() {
        val rig = rig("isolation")
        rig.mixed(Random(4), 6)
        rig.sql.execute("PRAGMA busy_timeout=0")
        val repository = rig.repository()
        val spec = repository.capture(request()).value().snapshot.spec
        var refused: MarketStorageException? = null
        repository.verified { context ->
            val before = context.receipts(spec).value()
            val attempt = rig.attempt(com.vela.android.lab.core.marketdataset.ingestion.bar(time = minuteText(40)), 5_000)
            refused = MarketStorageException(attempt.storageError!!)
            assertEquals(before, context.receipts(spec).value())
            assertEquals(6, context.barHistory(spec).value().items.size)
        }.value()
        assertEquals(MarketStorageError.SQL_BUSY, refused!!.code, "a rollback journal writer waits for readers")
        assertTrue(rig.attempt(com.vela.android.lab.core.marketdataset.ingestion.bar(time = minuteText(40)), 5_000).committed)
    }

    @Test fun `an exception from the caller is a failed read and ends the context`() {
        val rig = rig("exception")
        rig.mixed(Random(5), 3)
        val repository = rig.repository()
        repository.verified<Unit> { throw IllegalStateException("caller") }
            .assertUnavailable(HistoryUnavailableReason.DATASET_FAILURE)
        assertTrue(repository.sessions() is HistoryResult.Complete)
    }

    /** The audit's N16 observation: pinned queries by specification check no captured content. */
    @Test fun `a read bound to a snapshot refuses a rewrite that a bounds read cannot see on V1`() {
        val rig = rig("guarantee")
        rig.original(0, session = "A")
        val quoted = rig.write(quote(time = minuteText(0)), 125, "Q")
        val captured = rig.repository().capture(request()).value()
        val other = quoted.copy(payload = RawMarketPayload.Quote(RawMarketDecimal("7"), RawMarketDecimal("8")))
        val row = MarketRowCodec.raw(other)
        val sets = row.entries.joinToString(",") { (key, value) ->
            val integer = key.endsWith("_sec") || key.endsWith("_nano") ||
                key in setOf("sequence", "parser_version", "dataset_schema_version", "trade_count")
            "$key=" + (value?.let { if (integer) it else "'$it'" } ?: "NULL")
        }
        assertEquals(1, rig.damage("raw_receipts", "UPDATE raw_receipts SET $sets WHERE session_id='Q'"))
        val repository = rig.repository()
        // V1 bounds read: stored rows are consistent with themselves, so it answers with the rewritten quote.
        assertTrue(repository.receipts(captured.snapshot.spec).value().items.contains(other))
        assertEquals(HistoryResult.InvalidSnapshot(SnapshotInvalidReason.RAW_EVIDENCE_MISMATCH),
            repository.verifiedReceipts(captured.snapshot))
        assertEquals(HistoryResult.InvalidSnapshot(SnapshotInvalidReason.RAW_EVIDENCE_MISMATCH),
            repository.verified { it.verifiedReceipts(captured.snapshot) }.value())
        assertEquals(ReadGuarantee.VERIFIED_SNAPSHOT, captured.guarantee)
    }
}
