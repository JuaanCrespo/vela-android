package com.vela.android.lab.core.marketdataset.history

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.ingestion.bar
import com.vela.android.lab.core.marketdataset.ingestion.event
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Semantic verification of stored datasets. Invalid states are built only here, through the low-level append or
 * direct SQL on disposable databases. Production ingestion cannot create them.
 */
class SemanticIntegritySweepTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<HistoryRig>()
    private fun rig(name: String = "sweep") = HistoryRig(temp, name).also { rigs += it }
    private fun registration(session: String = "A", source: MarketSourceIdentity = iexConfig.source) =
        IngestSessionRegistration(IngestSessionId(session), source)

    @AfterEach fun close() = rigs.forEach { it.close() }

    private fun sweep(rig: HistoryRig, units: Int = 256, limits: HistoryLimits = HistoryLimits()): SweepState =
        SemanticIntegritySweep(rig.open(), limits, units).run(10_000).value()

    private fun SweepState.reasons() = findings.map { it.reason }

    private fun low(rig: HistoryRig, vararg receipts: RawMarketEventEnvelope) = rig.store.append(MarketAppendBatch(
        receipts.map { IngestSessionRegistration(it.ingestPosition.session, it.source) }.distinct(), receipts.toList()))

    /** Detected identically by the sweep and refused by a covering capture, with every row left as it was. */
    private fun detect(rig: HistoryRig, status: SweepStatus, vararg reasons: IntegrityReason): SweepState {
        val before = rig.dump()
        val state = sweep(rig)
        assertEquals(reasons.toList(), state.reasons())
        assertEquals(status, state.status); assertFalse(state.passed)
        assertEquals(reasons.size.toLong(), state.totalFindings)
        assertEquals(state.findings, sweep(rig, units = 1).findings, "pagination does not change the findings")
        assertEquals(before, rig.dump(), "nothing is repaired, deleted or rewritten")
        return state
    }

    private fun refusedCapture(rig: HistoryRig, vararg reasons: IntegrityReason, cutoff: Long = 1_000) =
        assertEquals(reasons.toList(), rig.repository().capture(request(cutoff = stamp(cutoff))).findings().map { it.reason })

    @Test fun `validated datasets are clean across symbols sources and quotes`() {
        val rig = rig()
        rig.original(0); rig.update(0, "3", at = 70); rig.update(0, "3", at = 80); rig.original(1, session = "B")
        rig.write(bar().replace("SPY", "QQQ"), 60); rig.write(quote(), 90); rig.write(bar(), 60, "T", config = testConfig)
        val state = sweep(rig)
        assertEquals(SweepStatus.CLEAN, state.status); assertTrue(state.passed); assertEquals(0L, state.totalFindings)
        assertEquals(0L, state.unverified); assertEquals(SweepPhase.DONE, state.phase)
        assertEquals(SweepProgress(sessions = 3, receipts = 7, minutes = 4, revisionChains = 4), state.progress)
        assertEquals(state.progress, sweep(rig, units = 1).progress)
    }

    @Test fun `an empty dataset is not a pass`() {
        val rig = rig()
        assertEquals(SweepStatus.EMPTY, sweep(rig).status)
        rig.store.append(MarketAppendBatch(listOf(registration("EMPTY"))))
        val state = sweep(rig)
        assertEquals(SweepStatus.EMPTY, state.status); assertFalse(state.passed)
    }

    @Test fun `legacy future orphan update`() {
        val rig = rig()
        val orphan = event(bar("u", "3"), receipt(0, 120))
        legacyDeferredWrite(rig.store, emptyList(), listOf(orphan), stamp(60))
        assertTrue(rig.store.verifyIntegrity().valid, "structural checks cannot see it")
        val finding = detect(rig, SweepStatus.FINDINGS, IntegrityReason.ORPHAN_UPDATE).findings.single()
        assertEquals("A" to 0L, finding.sessionId to finding.sequence)
        assertEquals(orphan.contentFingerprint.hex, finding.contentFingerprint)
        assertEquals(orphan.instrument.fingerprint.hex, finding.instrumentFingerprint)
        assertFalse(finding.toString().contains("SPY"), "diagnostics carry identifiers, not content")
        refusedCapture(rig, IntegrityReason.ORPHAN_UPDATE)
    }

    @ParameterizedTest @ValueSource(booleans = [false, true])
    fun `legacy contradictory future original alone or in a mixed batch`(mixed: Boolean) {
        val rig = rig()
        val receipts = (if (mixed) listOf(event(quote(), receipt(0, 60))) else emptyList()) +
            event(bar(), receipt(if (mixed) 1 else 0, 60)) + event(bar(close = "3"), receipt(if (mixed) 2 else 1, 120))
        legacyDeferredWrite(rig.store, emptyList(), receipts, stamp(60))
        assertTrue(rig.store.verifyIntegrity().valid)
        val finding = detect(rig, SweepStatus.FINDINGS, IntegrityReason.CONTRADICTORY_ORIGINAL).findings.single()
        assertEquals(receipts.last().ingestPosition.sequence.value, finding.sequence)
        refusedCapture(rig, IntegrityReason.CONTRADICTORY_ORIGINAL)
        // Before the contradiction was available the minute is verifiable: no later knowledge is used.
        val earlier = rig.repository().capture(request(cutoff = stamp(119))).value()
        assertEquals(listOf("2"), earlier.bars.closes())
    }

    @Test fun `legacy correction placed behind a later duplicate`() {
        val rig = rig()
        val original = rig.original(0, "2", at = 60)
        rig.write(bar(), 200)
        legacyDeferredWrite(rig.store, listOf(original), listOf(event(bar("u", "3"), receipt(2, 100))), stamp(100))
        assertTrue(rig.store.verifyIntegrity().valid)
        val finding = detect(rig, SweepStatus.FINDINGS, IntegrityReason.CONTRADICTORY_ORIGINAL).findings.single()
        assertEquals(1L, finding.sequence)
        refusedCapture(rig, IntegrityReason.CONTRADICTORY_ORIGINAL)
        assertEquals(listOf("2", "3"), rig.repository().capture(request(cutoff = stamp(150))).value().bars.closes())
    }

    @Test fun `legacy valid correction without its canonical revision`() {
        val rig = rig()
        val receipts = listOf(event(), event(bar("u", "3"), receipt(1, 120)))
        legacyDeferredWrite(rig.store, emptyList(), receipts, stamp(60))
        val state = detect(rig, SweepStatus.FINDINGS, IntegrityReason.MISSING_REVISION, IntegrityReason.DEFERRED_EVIDENCE)
        assertEquals(listOf(1L, 1L), state.findings.map { it.sequence })
        assertNotNull(state.findings.first().revisionId)
        refusedCapture(rig, IntegrityReason.MISSING_REVISION, IntegrityReason.DEFERRED_EVIDENCE)
        assertEquals(listOf("2"), rig.repository().capture(request(cutoff = stamp(119))).value().bars.closes())
    }

    private fun committed(rig: HistoryRig): CanonicalMarketBar {
        rig.original(0, "2", at = 60)
        return MinuteBarCanonicalizer(iexConfig).canonicalize(rig.written, stamp(60)).bars.single()
    }

    private fun successor(original: CanonicalMarketBar, number: Long = 1, at: Long = 120,
        parent: MarketFingerprint = original.contentFingerprint) =
        original.copy(receivedAt = stamp(at), availableAt = stamp(at), revision = BarRevision(number, parent))

    private fun forge(rig: HistoryRig, bar: CanonicalMarketBar, change: (MutableMap<String, String?>) -> Unit = {},
        lineage: Boolean = true) {
        val row = LinkedHashMap(MarketRowCodec.bar(bar)).also(change)
        rig.sql.insert("canonical_revisions", row)
        val id = row.getValue("revision_id")!!
        if (lineage) bar.evidence.references.forEach { rig.sql.insert("bar_lineage", MarketRowCodec.lineage(id, it)) }
        bar.evidence.qualityFlags.forEach { rig.sql.insert("bar_quality_flags", linkedMapOf("revision_id" to id, "flag" to it.name)) }
    }

    @Test fun `an unsupported revision appended at low level`() {
        val rig = rig()
        val original = committed(rig)
        val unsupported = successor(original, at = 180)
        assertEquals(1, rig.store.append(MarketAppendBatch(revisions = listOf(unsupported))).insertedRevisions)
        assertTrue(rig.store.verifyIntegrity().valid)
        val finding = detect(rig, SweepStatus.FINDINGS, IntegrityReason.UNSUPPORTED_REVISION).findings.single()
        assertEquals(unsupported.revisionIdentity.hex, finding.revisionId)
        refusedCapture(rig, IntegrityReason.UNSUPPORTED_REVISION)
        assertEquals(listOf("2"), rig.repository().capture(request(cutoff = stamp(179))).value().bars.closes())
    }

    @Test fun `canonical values that the cited evidence does not support`() {
        val rig = rig()
        val original = committed(rig)
        rig.store.append(MarketAppendBatch(revisions = listOf(successor(original).copy(close = ExactMarketDecimal.parse("3")))))
        detect(rig, SweepStatus.FINDINGS, IntegrityReason.VALUES_UNSUPPORTED)
        refusedCapture(rig, IntegrityReason.VALUES_UNSUPPORTED)
    }

    @Test fun `lineage taken from another minute`() {
        val rig = rig()
        val original = committed(rig)
        val other = rig.original(1, "2", at = 120)
        rig.store.append(MarketAppendBatch(revisions = listOf(successor(original)
            .copy(evidence = BarEvidence(listOf(other.reference()), listOf(BarQualityFlag.UNKNOWN))))))
        detect(rig, SweepStatus.FINDINGS, IntegrityReason.LINEAGE_MISMATCH)
    }

    @Test fun `lineage taken from another series is a source mismatch`() {
        val rig = rig()
        val original = committed(rig)
        val other = rig.write(bar().replace("SPY", "QQQ"), 60)
        val second = successor(original)
        forge(rig, second, lineage = false)
        rig.sql.insert("bar_lineage", MarketRowCodec.lineage(second.revisionIdentity.hex, other.reference()))
        detect(rig, SweepStatus.FINDINGS, IntegrityReason.SOURCE_MISMATCH)
        refusedCapture(rig, IntegrityReason.SOURCE_MISMATCH)
    }

    @Test fun `a receipt filed under a session of another source`() {
        val rig = rig()
        rig.original(0)
        rig.sql.execute("PRAGMA foreign_keys=OFF")
        rig.sql.insert("raw_receipts", MarketRowCodec.raw(event(quote(), receipt(1, 90), testConfig)))
        rig.sql.execute("PRAGMA foreign_keys=ON")
        assertEquals(listOf(IntegrityReason.FOREIGN_KEY, IntegrityReason.SOURCE_MISMATCH), sweep(rig).reasons())
        refusedCapture(rig, IntegrityReason.SOURCE_MISMATCH)
    }

    @Test fun `stored revisions beyond unreplayable evidence are unverifiable rather than judged wrong`() {
        val rig = rig()
        val original = committed(rig)
        low(rig, event(bar(close = "3"), receipt(1, 120)))
        rig.store.append(MarketAppendBatch(revisions = listOf(successor(original, at = 180))))
        detect(rig, SweepStatus.INCOMPLETE, IntegrityReason.CONTRADICTORY_ORIGINAL, IntegrityReason.UNVERIFIABLE_REVISION)
        refusedCapture(rig, IntegrityReason.CONTRADICTORY_ORIGINAL, IntegrityReason.UNVERIFIABLE_REVISION)
        assertEquals(IntegrityCategory.EVIDENCE, IntegrityReason.CONTRADICTORY_ORIGINAL.category)
        assertEquals(IntegrityCategory.UNVERIFIED, IntegrityReason.UNVERIFIABLE_REVISION.category)
    }

    @Test fun `a revision stored without lineage`() {
        val rig = rig()
        val original = committed(rig)
        forge(rig, successor(original), lineage = false)
        detect(rig, SweepStatus.FINDINGS, IntegrityReason.LINEAGE_MISMATCH)
    }

    @Test fun `wrong parent fingerprint`() {
        val rig = rig()
        val original = committed(rig)
        val second = successor(original)
        forge(rig, second)
        forge(rig, successor(original, number = 2, at = 180, parent = original.contentFingerprint))
        val state = sweep(rig)
        assertEquals(listOf(IntegrityReason.UNSUPPORTED_REVISION, IntegrityReason.PARENT_FINGERPRINT), state.reasons())
    }

    @Test fun `broken revision numbering and retroactive availability`() {
        val gap = rig("gap")
        forge(gap, successor(committed(gap), number = 2))
        detect(gap, SweepStatus.FINDINGS, IntegrityReason.REVISION_CHAIN)
        val backwards = rig("backwards")
        backwards.original(0, "2", at = 60)
        val original = MinuteBarCanonicalizer(iexConfig).canonicalize(backwards.written, stamp(60)).bars.single()
        val early = event(bar(), receipt(1, 30))
        low(backwards, early)
        forge(backwards, original.copy(receivedAt = stamp(30), availableAt = stamp(30),
            revision = BarRevision(1, original.contentFingerprint),
            evidence = BarEvidence(listOf(early.reference()), listOf(BarQualityFlag.UNKNOWN))))
        assertTrue(IntegrityReason.REVISION_CHAIN in sweep(backwards).reasons())
    }

    @Test fun `a revision whose row does not rehydrate`() {
        val rig = rig()
        forge(rig, successor(committed(rig)), change = { it["instrument_fp"] = "0".repeat(64) })
        detect(rig, SweepStatus.FINDINGS, IntegrityReason.CORRUPT_REVISION)
    }

    @Test fun `a revision for a minute without bar evidence`() {
        val rig = rig()
        val original = committed(rig)
        val quoted = rig.write(quote(time = minuteText(5)), 360)
        val identity = original.identity.copy(startTime = stamp(300))
        rig.store.append(MarketAppendBatch(revisions = listOf(original.copy(identity = identity, endTime = stamp(360),
            receivedAt = stamp(360), availableAt = stamp(360),
            evidence = BarEvidence(listOf(quoted.reference()), listOf(BarQualityFlag.UNKNOWN))))))
        detect(rig, SweepStatus.FINDINGS, IntegrityReason.ORPHAN_REVISION)
        refusedCapture(rig, IntegrityReason.ORPHAN_REVISION)
    }

    @Test fun `unsupported versions leave the sweep incomplete`() {
        val canonical = rig("canonical")
        val original = committed(canonical)
        canonical.store.append(MarketAppendBatch(revisions = listOf(original.copy(
            canonicalizationVersion = CanonicalizationVersion(2)))))
        assertEquals(1L, detect(canonical, SweepStatus.INCOMPLETE, IntegrityReason.UNSUPPORTED_VERSION).unverified)
        val parser = rig("parser")
        low(parser, event().copy(parserVersion = ParserVersion(2)))
        assertEquals(2L, detect(parser, SweepStatus.INCOMPLETE, IntegrityReason.UNSUPPORTED_VERSION).unverified)
        refusedCapture(parser, IntegrityReason.UNSUPPORTED_VERSION)
    }

    @Test fun `an unsupported source cannot be verified`() {
        val rig = rig()
        val local = event().let {
            it.copy(source = it.source.copy(provider = MarketProviderId.LOCAL),
                instrument = it.instrument.copy(provider = MarketProviderId.LOCAL))
        }
        low(rig, local)
        detect(rig, SweepStatus.INCOMPLETE, IntegrityReason.UNSUPPORTED_SOURCE)
    }

    @Test fun `ambiguous order and invalid bar times`() {
        val ambiguous = rig("ambiguous")
        low(ambiguous, event(), event(bar("u", "3"), receipt(1, 60)))
        detect(ambiguous, SweepStatus.FINDINGS, IntegrityReason.AMBIGUOUS_ORDER)
        val misaligned = rig("misaligned")
        low(misaligned, event(bar(time = "1970-01-01T00:00:30Z"), receipt(0, 120)))
        detect(misaligned, SweepStatus.FINDINGS, IntegrityReason.INVALID_BAR_TIME)
    }

    @Test fun `unreadable receipts are reported by position and leave the sweep incomplete`() {
        val rig = rig()
        rig.original(0)
        val row = LinkedHashMap(MarketRowCodec.raw(event(bar(time = minuteText(1)), receipt(1, 120))))
        row["content_fp"] = "0".repeat(64)
        rig.sql.insert("raw_receipts", row)
        val state = detect(rig, SweepStatus.INCOMPLETE, IntegrityReason.CORRUPT_RECEIPT)
        assertEquals("A" to 1L, state.findings.single().let { it.sessionId to it.sequence })
        refusedCapture(rig, IntegrityReason.CORRUPT_RECEIPT)
        val repository = rig.repository()
        assertEquals(listOf(IntegrityReason.CORRUPT_RECEIPT), repository.capture(request()).findings().map { it.reason })
    }

    @Test fun `session ledger damage and identity`() {
        val ledger = rig("ledger")
        ledger.sql.insert("ingest_sessions", linkedMapOf("session_id" to "NOWATER", "provider" to "ALPACA", "feed" to "IEX",
            "source_class" to "REAL_PROVIDER"))
        detect(ledger, SweepStatus.INCOMPLETE, IntegrityReason.SESSION_PREFIX)
        refusedCapture(ledger, IntegrityReason.SESSION_PREFIX)
        val identity = rig("identity")
        identity.sql.insert("ingest_sessions", linkedMapOf("session_id" to "BOGUS", "provider" to "ALPACA", "feed" to "IEX",
            "source_class" to "BOGUS"))
        identity.sql.insert("session_high_water", linkedMapOf("session_id" to "BOGUS", "sequence" to null))
        detect(identity, SweepStatus.INCOMPLETE, IntegrityReason.SESSION_IDENTITY)
    }

    @Test fun `provider identity conflicts and broken foreign keys`() {
        val trades = rig("trades")
        fun trade(price: String, sequence: Long) = event(
            """{"T":"t","S":"SPY","p":$price,"s":1,"i":7,"t":"1970-01-01T00:00:00Z"}""", receipt(sequence, 60))
        val first = trade("1.00", 0)
        low(trades, first)
        trades.sql.insert("raw_receipts", MarketRowCodec.raw(trade("2.00", 1)))
        detect(trades, SweepStatus.FINDINGS, IntegrityReason.PROVIDER_ID_CONFLICT, IntegrityReason.PROVIDER_ID_CONFLICT)
        val keys = rig("keys")
        keys.original(0)
        keys.sql.execute("PRAGMA foreign_keys=OFF")
        keys.sql.insert("bar_quality_flags", linkedMapOf("revision_id" to "f".repeat(64), "flag" to "LATE"))
        keys.sql.execute("PRAGMA foreign_keys=ON")
        val state = sweep(keys)
        assertEquals(listOf(IntegrityReason.FOREIGN_KEY), state.reasons()); assertEquals(SweepStatus.INCOMPLETE, state.status)
    }

    @Test fun `a minute beyond the evidence bound is unverified and never clean`() {
        val rig = rig()
        rig.original(0); rig.update(0, "3", at = 70); rig.original(1)
        val state = sweep(rig, limits = HistoryLimits(maxMinuteEvidence = 1))
        assertEquals(SweepStatus.INCOMPLETE, state.status); assertEquals(listOf(IntegrityReason.EVIDENCE_CAPACITY), state.reasons())
        assertEquals(1L, state.unverified); assertEquals(2L, state.progress.minutes)
        assertEquals(SweepStatus.CLEAN, sweep(rig, limits = HistoryLimits(maxMinuteEvidence = 2)).status)
    }

    @Test fun `retention is bounded while the total stays exact`() {
        val rig = rig()
        low(rig, *(0L..4L).map { event(bar("u", "3", time = minuteText(it)), receipt(it, 600)) }.toTypedArray())
        val state = sweep(rig, limits = HistoryLimits(maxRetainedFindings = 2))
        assertEquals(5L, state.totalFindings); assertEquals(2, state.findings.size); assertTrue(state.findingsTruncated)
        assertEquals(SweepStatus.FINDINGS, state.status)
        assertFalse(sweep(rig).findingsTruncated)
    }

    @Test fun `a stopped sweep is not a pass and a changed dataset stops it`() {
        val rig = rig()
        rig.original(0); rig.original(1)
        val sweep = SemanticIntegritySweep(rig.open(), unitsPerStep = 1)
        val started = sweep.start().value()
        val partial = sweep.run(3).value()
        assertEquals(SweepStatus.IN_PROGRESS, partial.status); assertFalse(partial.passed)
        var state = sweep.step(started).value()
        rig.original(2)
        state = sweep.step(state).value()
        assertEquals(SweepStatus.BOUNDARY_CHANGED, state.status); assertFalse(state.passed)
        assertSame(state, sweep.step(state).value())
        assertEquals(SweepStatus.CLEAN, sweep.run(1_000).value().status)
        assertThrows(IllegalArgumentException::class.java) { SemanticIntegritySweep(rig.open(), unitsPerStep = 1_001) }
    }

    @Test fun `findings are deterministic across reopen and mixed with clean minutes`() {
        val first = rig("reopen")
        first.original(0)
        low(first, event(bar("u", "3", time = minuteText(1)), receipt(1, 120)))
        val state = sweep(first)
        first.close(); rigs.clear()
        val second = rig("reopen")
        assertEquals(state.findings, sweep(second).findings)
        assertEquals(2L, state.progress.minutes)
    }

    @Test fun `a reader that becomes unavailable ends the sweep without a verdict`() {
        val rig = rig()
        rig.original(0)
        val reader = rig.open()
        val sweep = SemanticIntegritySweep(reader)
        val state = sweep.start().value()
        reader.close()
        sweep.step(state).assertUnavailable(HistoryUnavailableReason.DATASET_CLOSED)
        assertEquals(SweepStatus.IN_PROGRESS, state.status)
    }
}
