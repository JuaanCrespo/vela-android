package com.vela.android.lab.core.marketdataset.ingestion

import com.vela.android.lab.core.marketdataset.domain.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class MinuteBarCanonicalizerTest {
    private val canonicalizer = MinuteBarCanonicalizer(iexConfig)
    private val original = event()
    private val correction = event(bar("u", "3.00"), receipt(1, 300))
    @Test fun `provider bars retain exact OHLCV count and VWAP in half open minute`() {
        val b = canonicalizer.canonicalize(listOf(original), stamp(60)).bars.single()
        assertEquals(stamp(0), b.identity.startTime); assertEquals(stamp(60), b.endTime)
        assertEquals(BarInterval.ONE_MINUTE, b.identity.interval)
        assertEquals(listOf("1", "3", "1", "2", "10", "1.5"), listOf(b.open, b.high, b.low, b.close, b.volume, b.vwap).map { it.toString() })
        assertEquals(2L, b.tradeCount); assertEquals(BarFinality.PROVISIONAL, b.finality)
        assertEquals(listOf(original.reference()), b.evidence.references)
    }
    @Test fun `missing volume count VWAP never fabricated`() {
        val b = canonicalizer.canonicalize(listOf(event(bar(extras = ""))), stamp(60)).bars.single()
        assertNull(b.volume); assertNull(b.tradeCount); assertNull(b.vwap)
    }
    @Test fun `corrected bar coexists with immutable original and exact parent`() {
        val bars = canonicalizer.canonicalize(listOf(correction, original), stamp(300)).bars
        assertEquals(2, bars.size); assertEquals(listOf(0L, 1L), bars.map { it.revision.number })
        assertEquals(bars[0].contentFingerprint, bars[1].revision.previousRevisionFingerprint)
        assertEquals(stamp(60), bars[0].availableAt); assertEquals(stamp(300), bars[1].availableAt)
        assertEquals(BarFinality.REVISED, bars[1].finality)
        assertEquals(listOf(correction.reference()), bars[1].evidence.references)
        assertEquals(canonicalizer.canonicalize(listOf(original), stamp(60)).bars.single(), bars[0])
    }
    @Test fun `future correction cannot change historical result or introduce future contradiction`() {
        val result = canonicalizer.canonicalize(listOf(correction, original), stamp(180))
        assertEquals(1, result.deferred); assertEquals(1, result.bars.size)
        assertEquals(canonicalizer.canonicalize(listOf(original), stamp(180)).bars, result.bars)
        assertFalse(MarketAvailability.isVisible(stamp(300), stamp(180)))
    }
    @Test fun `all transport permutations and identical replays are stable`() {
        val duplicate = original.copy(ingestPosition = receipt(2, 120).position, receivedAt = stamp(120), availableAt = stamp(120))
        val expected = canonicalizer.canonicalize(listOf(original, correction, duplicate), stamp(300)).bars
        listOf(listOf(original, correction, duplicate), listOf(duplicate, correction, original), listOf(correction, original, duplicate),
            listOf(original, duplicate, correction)).forEach {
            val result = canonicalizer.canonicalize(it, stamp(300))
            assertTrue(result.quarantine.isEmpty()); assertEquals(expected, result.bars)
        }
    }
    @Test fun `different positions of equivalent event are not counted as additional volume`() {
        val duplicate = event(bar(close = "2.0"), receipt(1, 120))
        val result = canonicalizer.canonicalize(listOf(duplicate, original, original), stamp(120))
        assertTrue(result.quarantine.isEmpty()); assertEquals(1, result.bars.size)
        assertEquals("10", result.bars.single().volume.toString())
        assertNotEquals(original.contentFingerprint, duplicate.contentFingerprint)
    }
    @Test fun `equivalent update repeated later does not create spurious revision`() {
        val duplicate = event(bar("u", "3.0"), receipt(2, 360))
        assertEquals(2, canonicalizer.canonicalize(listOf(original, correction, duplicate), stamp(360)).bars.size)
    }
    @Test fun `orphan update is quarantined without imaginary baseline`() {
        val result = canonicalizer.canonicalize(listOf(correction), stamp(300))
        assertTrue(result.bars.isEmpty()); assertEquals(DatasetIngestionReason.REVISION_PARENT_UNRESOLVED, result.quarantine.single().reason)
    }
    @Test fun `correction available before its baseline is unresolvable`() {
        val lateOriginal = original.copy(receivedAt = stamp(360), availableAt = stamp(360))
        assertEquals(DatasetIngestionReason.REVISION_PARENT_UNRESOLVED,
            canonicalizer.canonicalize(listOf(lateOriginal, correction), stamp(360)).quarantine.single().reason)
    }
    @Test fun `same availability contradictory provider contents are not arbitrarily tie broken`() {
        val other = event(bar("u", "3"), receipt(1, 60))
        val first = canonicalizer.canonicalize(listOf(original, other), stamp(60))
        val reverse = canonicalizer.canonicalize(listOf(other, original), stamp(60))
        assertTrue(first.bars.isEmpty()); assertEquals(first.quarantine, reverse.quarantine)
        assertEquals(DatasetIngestionReason.AMBIGUOUS_REVISION_ORDER, first.quarantine.single().reason)
    }
    @Test fun `second distinct b is not silently interpreted as latest truth`() {
        val other = event(bar(close = "3"), receipt(1, 120))
        assertEquals(DatasetIngestionReason.PROVIDER_CONTENT_CONTRADICTION,
            canonicalizer.canonicalize(listOf(other, original), stamp(120)).quarantine.single().reason)
    }
    @Test fun `contradictory same receipt is rejected even without native id`() {
        val conflict = event(bar(close = "3"))
        assertEquals(DatasetIngestionReason.RECEIPT_CONTRADICTION,
            canonicalizer.canonicalize(listOf(original, conflict), stamp(60)).quarantine.single().reason)
    }
    @Test fun `native trade identity contradiction is detected before storage`() {
        fun trade(p: String, sequence: Long) = event("""{"T":"t","S":"SPY","p":$p,"s":1,"i":7,"t":"1970-01-01T00:00:00Z"}""", receipt(sequence))
        assertEquals(DatasetIngestionReason.PROVIDER_CONTENT_CONTRADICTION,
            canonicalizer.canonicalize(listOf(trade("1", 0), trade("2", 1)), stamp(60)).quarantine.single().reason)
    }
    @Test fun `quotes and trades are evidence not fabricated minute bars`() {
        val trade = event("""{"T":"t","S":"SPY","p":1,"s":1,"t":"1970-01-01T00:00:00Z"}""", receipt(1))
        val result = canonicalizer.canonicalize(listOf(event(quote()), trade), stamp(60))
        assertTrue(result.bars.isEmpty()); assertTrue(result.quarantine.isEmpty())
    }
    @Test fun `misaligned bar is not silently rebucketed`() {
        val e = event(bar(time = "1970-01-01T00:00:00.000000001Z"))
        assertEquals(DatasetIngestionReason.INVALID_TIMESTAMP, canonicalizer.canonicalize(listOf(e), stamp(60)).quarantine.single().reason)
    }
    @Test fun `same symbol same time different feed produces different identity not mixed lineage`() {
        val synthetic = event(config = testConfig)
        val a = canonicalizer.canonicalize(listOf(original), stamp(60)).bars.single()
        val b = MinuteBarCanonicalizer(testConfig).canonicalize(listOf(synthetic), stamp(60)).bars.single()
        assertNotEquals(a.identity, b.identity); assertNotEquals(a.contentFingerprint, b.contentFingerprint)
        assertEquals(DatasetIngestionReason.WRONG_SOURCE, canonicalizer.canonicalize(listOf(synthetic), stamp(60)).quarantine.single().reason)
    }
    @Test fun `versions cannot silently reuse unsupported semantics`() {
        assertEquals(DatasetIngestionReason.UNSUPPORTED_VERSION,
            MinuteBarCanonicalizer(iexConfig.copy(canonicalizationVersion = CanonicalizationVersion(2)))
                .canonicalize(listOf(original), stamp(60)).quarantine.single().reason)
        assertEquals(DatasetIngestionReason.UNSUPPORTED_VERSION,
            canonicalizer.canonicalize(listOf(original.copy(parserVersion = ParserVersion(2))), stamp(60)).quarantine.single().reason)
    }
    @Test fun `bounded prefix rejects overflow explicitly`() {
        assertEquals(DatasetIngestionReason.LIMIT_EXCEEDED,
            canonicalizer.canonicalize(List(513) { original }, stamp(60)).quarantine.single().reason)
        assertEquals(1, canonicalizer.canonicalize(List(512) { original }, stamp(60)).bars.size)
    }
    @Test fun `immutable output cannot be rewritten by caller`() {
        val result = canonicalizer.canonicalize(listOf(original), stamp(60))
        assertThrows(UnsupportedOperationException::class.java) { (result.bars as MutableList<*>).clear() }
    }
    @Test fun `out of order distinct minute events preserve their own interval and raw sequence`() {
        val laterMinute = event(bar(time = "1970-01-01T00:01:00Z"), receipt(1, 120))
        val forward = canonicalizer.canonicalize(listOf(original, laterMinute), stamp(120))
        val reversed = canonicalizer.canonicalize(listOf(laterMinute, original), stamp(120))
        assertEquals(forward.bars, reversed.bars)
        assertEquals(setOf(stamp(0), stamp(60)), forward.bars.map { it.identity.startTime }.toSet())
        assertEquals(setOf(stamp(60), stamp(120)), forward.bars.map { it.endTime }.toSet())
        assertEquals(setOf(0L, 1L), forward.bars.flatMap { it.evidence.references }.map { it.ingestPosition.sequence.value }.toSet())
    }
    @Test fun `receipt regression in later correction is rejected without rewriting parent`() {
        val badClock = correction.copy(receivedAt = stamp(59))
        assertEquals(DatasetIngestionReason.AMBIGUOUS_REVISION_ORDER,
            canonicalizer.canonicalize(listOf(original, badClock), stamp(300)).quarantine.single().reason)
    }
}
