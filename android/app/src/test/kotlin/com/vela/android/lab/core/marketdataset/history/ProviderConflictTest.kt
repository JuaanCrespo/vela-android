package com.vela.android.lab.core.marketdataset.history

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * 3.a.7, audit finding N2: two receipts that share a provider native identity with different content never enter a
 * verified answer, for quotes and trades as for bars. The store refuses to write such a pair, so it is injected from
 * outside on a disposable database. Only trades carry a provider identity from the parser; the quote cases build one
 * explicitly through the domain, and no identity is invented for evidence that has none.
 */
class ProviderConflictTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<HistoryRig>()
    private fun rig(name: String) = HistoryRig(temp, name).also { rigs += it }

    @AfterEach fun close() = rigs.forEach { it.close() }

    private fun trade(price: String, id: Long = 9) =
        """{"T":"t","S":"SPY","p":$price,"s":1,"i":$id,"t":"1970-01-01T00:00:00Z"}"""

    /** One receipt of the kind with provider identity "9" and the given price, at a position and time. */
    private fun receiptOf(kind: String, price: String, session: String, at: Long, sequence: Long = 0): RawMarketEventEnvelope {
        val context = receipt(sequence, at, at, session)
        return if (kind == "trade") event(trade(price), context)
        else event(quote(bid = price, ask = "$price"), context).copy(providerEventId = ProviderEventId("9"))
    }

    /** The first receipt of a session, stored with the published low level append. */
    private fun HistoryRig.append(event: RawMarketEventEnvelope) {
        store.append(MarketAppendBatch(listOf(IngestSessionRegistration(event.ingestPosition.session, event.source)),
            listOf(event)))
    }

    /** The same rows without the store's provider identity check: an outside writer. */
    private fun HistoryRig.inject(event: RawMarketEventEnvelope) {
        sql.insert("ingest_sessions", linkedMapOf("session_id" to event.ingestPosition.session.value,
            "provider" to event.source.provider.code, "feed" to event.source.feed.code,
            "source_class" to event.source.sourceClass.name))
        sql.insert("session_high_water", linkedMapOf("session_id" to event.ingestPosition.session.value, "sequence" to null))
        sql.insert("raw_receipts", MarketRowCodec.raw(event))
    }

    private fun HistoryResult<*>.refusedForConflict(context: String) {
        assertFalse(answered(), "$context answered $this")
        assertTrue(findings().all { it.reason == IntegrityReason.PROVIDER_ID_CONFLICT }, "$context $this")
    }

    @ParameterizedTest
    @ValueSource(strings = ["trade", "quote"])
    fun `a conflicting provider identity refuses every verified answer that includes it`(kind: String) {
        val rig = rig(kind)
        val first = receiptOf(kind, "1.5", "A", 60)
        rig.append(first)
        val earlier = rig.repository().capture(request()).value()
        val conflicting = receiptOf(kind, "2.5", "B", 120)
        assertEquals(first.eventIdentity, conflicting.eventIdentity)
        assertNotEquals(first.contentFingerprint, conflicting.contentFingerprint)
        storeError(MarketStorageError.PROVIDER_ID_CONFLICT) { rig.append(conflicting) }
        rig.inject(conflicting)
        val repository = rig.repository()
        repository.capture(request()).refusedForConflict("capture")
        // The pair is refused whichever side the selection holds.
        repository.capture(request(from = stamp(0), to = stamp(60))).refusedForConflict("capture of the range")
        val both = earlier.snapshot.spec.copy(scope = DatasetSnapshotScope(earlier.snapshot.spec.scope.sources,
            earlier.snapshot.spec.scope.instruments, listOf(first.ingestPosition, conflicting.ingestPosition)))
        repository.receipts(both).refusedForConflict("receipts of both")
        repository.barHistory(both).refusedForConflict("bar history of both")
        repository.verified { it.receipts(both) }.value().refusedForConflict("verified context")
        val sweep = SemanticIntegritySweep(rig.open()).run(1_000).value()
        assertEquals(SweepStatus.FINDINGS, sweep.status)
        assertTrue(sweep.findings.all { it.reason == IntegrityReason.PROVIDER_ID_CONFLICT } && sweep.totalFindings == 2L)
        assertTrue(rig.store.verifyIntegrity().issues.any { it.reason == "PROVIDER_ID_CONFLICT" })
        // Reads pinned before the conflict speak for their own evidence and are unchanged.
        assertEquals(earlier.evidence, repository.load(earlier.snapshot).value().evidence)
        assertEquals(listOf(first), repository.receipts(earlier.snapshot.spec).value().items)
        // A cutoff before the conflicting receipt was available does not include it.
        assertEquals(listOf(first), repository.capture(request(cutoff = stamp(60))).value().evidence)
    }

    @ParameterizedTest
    @ValueSource(strings = ["trade", "quote"])
    fun `a snapshot that pins both receipts is refused on reload`(kind: String) {
        val rig = rig("reload-$kind")
        val first = receiptOf(kind, "1.5", "A", 60)
        rig.append(first)
        // A legitimate repeat of the same identity and content, at its own position.
        rig.append(receiptOf(kind, "1.5", "B", 90))
        val captured = rig.repository().capture(request()).value()
        assertEquals(2, captured.evidence.size, "repeated evidence is two distinct receipts")
        assertEquals(1, captured.evidence.map { it.eventIdentity }.distinct().size)
        // An outside change turns the repeat into a contradiction, keeping its row consistent.
        val altered = receiptOf(kind, "3.5", "B", 90)
        val row = MarketRowCodec.raw(altered)
        val sets = listOf("content_fp", "trade_price", "bid", "ask").filter { row[it] != null }
            .joinToString { "$it='${row[it]}'" }
        assertEquals(1, rig.damage("raw_receipts", "UPDATE raw_receipts SET $sets WHERE session_id='B'"))
        val repository = rig.repository()
        repository.load(captured.snapshot).refusedForConflictOrMismatch()
        repository.capture(request()).refusedForConflict("capture")
        repository.receipts(captured.snapshot.spec).refusedForConflict("receipts")
    }

    private fun HistoryResult<*>.refusedForConflictOrMismatch() {
        assertFalse(answered(), "$this")
        assertTrue(this is HistoryResult.InvalidSnapshot || this is HistoryResult.IntegrityFailure, "$this")
    }

    @Test fun `evidence without a provider identity is never a conflict, and a conflict outside the answer is not reported to it`() {
        val rig = rig("without")
        rig.write(quote(bid = "1.5", time = "1970-01-01T00:00:00Z"), 60, "A")
        rig.write(quote(bid = "2.5", time = "1970-01-01T00:00:00Z"), 70, "B")
        assertEquals(2, rig.repository().capture(request()).value().evidence.size)
        // A conflicting pair of trades that a bounded range does not select.
        val one = receiptOf("trade", "1", "C", 80)
        rig.append(one)
        rig.inject(receiptOf("trade", "2", "D", 90))
        val later = rig.write(quote(bid = "3", time = "1970-01-01T01:00:00Z"), 3_700, "E")
        val selected = rig.repository().capture(request(from = stamp(3_600), to = stamp(3_660))).value()
        assertEquals(listOf(later), selected.evidence)
        rig.repository().capture(request()).refusedForConflict("capture of all")
    }
}
