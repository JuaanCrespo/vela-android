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

/** Snapshot capture, identity and immutability over disposable databases. */
class MarketSnapshotTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<HistoryRig>()
    private fun rig(name: String = "snapshot", dataset: DatasetId = historyDataset) =
        HistoryRig(temp, name, dataset).also { rigs += it }
    private fun position(session: String, sequence: Long) = IngestPosition(IngestSessionId(session), IngestSequence(sequence))

    @AfterEach fun close() = rigs.forEach { it.close() }

    @Test fun `capture pins identity scope versions sessions and both digests`() {
        val rig = rig()
        rig.original(0, session = "B"); rig.update(0, "3", at = 70); rig.write(quote(), 80)
        rig.store.append(MarketAppendBatch(listOf(IngestSessionRegistration(IngestSessionId("EMPTY"), iexConfig.source))))
        val history = rig.repository().capture(request(cutoff = stamp(500))).value()
        val snapshot = history.snapshot
        assertEquals(historyDataset, snapshot.spec.datasetId)
        assertEquals(MarketDatasetSchema.fingerprint, snapshot.schemaFingerprint)
        assertEquals(listOf(position("A", 1), position("B", 0)), snapshot.spec.scope.highWater)
        assertEquals(listOf(SnapshotSession(IngestSessionId("A"), iexConfig.source, IngestSequence(1)),
            SnapshotSession(IngestSessionId("B"), iexConfig.source, IngestSequence(0))), snapshot.sessions)
        assertEquals(listOf(IngestSessionId("EMPTY")), snapshot.emptySessions)
        assertEquals(listOf(iexConfig.source), snapshot.spec.scope.sources)
        assertEquals(listOf("SPY"), snapshot.spec.scope.instruments.map { it.canonicalSymbol.value })
        assertEquals(stamp(500), snapshot.spec.availabilityCutoff)
        assertEquals(QualityPolicyVersion(2), snapshot.spec.qualityPolicyVersion)
        assertEquals(ParserVersion(1), snapshot.spec.parserVersion)
        assertEquals(CanonicalizationVersion(1), snapshot.spec.canonicalizationVersion)
        assertEquals(3, snapshot.receiptCount); assertEquals(2, snapshot.barCount)
        assertEquals(listOf("2", "3"), history.bars.closes())
        assertNotEquals(snapshot.spec.specFingerprint, snapshot.rawEvidenceDigest)
        assertNotEquals(snapshot.rawEvidenceDigest, snapshot.canonicalDigest)
        assertEquals(SourceEligibility.REAL_PROVIDER_CANDIDATE, history.sourceEligibility)
        assertFalse(history.trainingAuthorized)
        assertEquals(snapshot, rig.repository().capture(request(cutoff = stamp(500))).value().snapshot)
    }

    @Test fun `the digest is fixed for fixed evidence and sensitive to dataset content and order of identity`() {
        fun build(name: String, dataset: DatasetId = historyDataset, close: String = "2.00"): MarketSnapshot {
            val rig = rig(name, dataset)
            rig.original(0, close)
            return MarketHistoryRepository(rig.open(dataset)).capture(request()).value().snapshot
        }
        val first = build("first")
        val same = build("same")
        assertEquals(first.rawEvidenceDigest, same.rawEvidenceDigest); assertEquals(first.canonicalDigest, same.canonicalDigest)
        assertEquals(first.manifestFingerprint, same.manifestFingerprint)
        val other = build("other", DatasetId("another-dataset"))
        assertNotEquals(first.rawEvidenceDigest, other.rawEvidenceDigest); assertNotEquals(first.canonicalDigest, other.canonicalDigest)
        val changed = build("changed", close = "2.000")
        assertNotEquals(first.rawEvidenceDigest, changed.rawEvidenceDigest, "lexical evidence differs")
        assertEquals(1, first.receiptCount)
    }

    /** Equal specifications do not prove equal results: only the digests identify what was selected. */
    @Test fun `equal specifications over different datasets keep different digests`() {
        val a = rig("a"); a.original(0, "2")
        val b = rig("b"); b.original(0, "2.5")
        val first = a.repository().capture(request()).value().snapshot
        val second = b.repository().capture(request()).value().snapshot
        assertEquals(first.spec, second.spec); assertEquals(first.spec.specFingerprint, second.spec.specFingerprint)
        assertNotEquals(first.rawEvidenceDigest, second.rawEvidenceDigest)
        assertNotEquals(first.manifestFingerprint, second.manifestFingerprint)
        assertEquals(HistoryResult.InvalidSnapshot(SnapshotInvalidReason.RAW_EVIDENCE_MISMATCH), b.repository().load(first))
    }

    @ParameterizedTest @ValueSource(longs = [150, 170])
    fun `M1 a later write declaring an earlier availability never enters an older snapshot`(declared: Long) {
        val rig = rig()
        rig.original(0, at = 60); rig.update(0, "3", at = 120); rig.update(0, "3", at = 200)
        val repository = rig.repository()
        val old = repository.capture(request(cutoff = stamp(500))).value()
        val view = old.revisionsAsOf(stamp(170))
        assertEquals(listOf("2", "3"), old.bars.closes()); assertEquals(listOf("2", "3"), view.closes())
        rig.update(0, "2.5", at = declared)
        // The stored dataset changed: the old duplicate now carries a revision of its own.
        val stored = rig.sql.query("SELECT close_value FROM canonical_revisions ORDER BY revision_number").map { it["close_value"] }
        assertEquals(listOf("2", "3", "2.5", "3"), stored)
        val reloaded = repository.load(old.snapshot).value()
        assertEquals(old.snapshot, reloaded.snapshot)
        assertEquals(old.evidence, reloaded.evidence); assertEquals(old.bars, reloaded.bars)
        assertEquals(view, reloaded.revisionsAsOf(stamp(170)))
        assertEquals(old.snapshot.rawEvidenceDigest, rawEvidenceDigest(historyDataset, reloaded.evidence))
        assertEquals(old.snapshot.canonicalDigest, canonicalResultDigest(old.snapshot.spec, reloaded.bars))
        // Paged reads bounded by the old specification exclude it as well.
        assertEquals(old.evidence.size, repository.receipts(old.snapshot.spec).value().items.size)
        assertEquals(listOf("2", "3"), repository.barHistory(old.snapshot.spec).value().items.single().revisions.closes())
        val fresh = repository.capture(request(cutoff = stamp(500))).value()
        assertNotEquals(old.snapshot.rawEvidenceDigest, fresh.snapshot.rawEvidenceDigest)
        assertNotEquals(old.snapshot.canonicalDigest, fresh.snapshot.canonicalDigest)
        assertEquals(listOf("2", "3", "2.5", "3"), fresh.bars.closes())
        assertEquals(listOf("2", "3", "2.5"), fresh.revisionsAsOf(stamp(170)).closes())
    }

    /** The published domain predicate alone would admit the revision created later from older raw evidence. */
    @Test fun `a later revision citing old evidence passes the bounds predicate yet stays outside the snapshot`() {
        val rig = rig()
        rig.original(0, at = 60); rig.update(0, "3", at = 120); rig.update(0, "3", at = 200)
        val repository = rig.repository()
        val old = repository.capture(request(cutoff = stamp(500))).value()
        rig.update(0, "2.5", at = 150)
        val newest = rig.sql.query("SELECT revision_id FROM canonical_revisions WHERE revision_number=3").single()
        val later = rig.store.readRevision(MarketFingerprint(newest.getValue("revision_id")!!))!!
        assertTrue(old.snapshot.spec.includes(later), "bounds membership is necessary, not sufficient")
        val reloaded = repository.load(old.snapshot).value()
        assertFalse(later in reloaded.bars); assertEquals(old.bars, reloaded.bars)
    }

    @Test fun `new sessions advancing high water new instruments and sources stay outside until a new capture`() {
        val rig = rig()
        rig.original(0)
        val repository = rig.repository()
        val old = repository.capture(request()).value()
        rig.original(1, session = "NEW")
        rig.write(bar(time = minuteText(2)), 180, "A")
        rig.write(bar().replace("SPY", "QQQ"), 60, "A")
        rig.write(bar(), 60, "SYNTHETIC", config = testConfig)
        val reloaded = repository.load(old.snapshot).value()
        assertEquals(old.snapshot, reloaded.snapshot); assertEquals(old.evidence, reloaded.evidence)
        assertEquals(listOf(position("A", 0)), reloaded.snapshot.spec.scope.highWater)
        val fresh = repository.capture(request()).value().snapshot
        assertEquals(listOf(position("A", 2), position("NEW", 0)), fresh.spec.scope.highWater)
        assertEquals(listOf("QQQ", "SPY"), fresh.spec.scope.instruments.map { it.canonicalSymbol.value }.sorted())
        assertEquals(listOf(iexConfig.source), fresh.spec.scope.sources)
    }

    @Test fun `an empty session captured as empty stays excluded when it later receives evidence`() {
        val rig = rig()
        rig.original(0)
        rig.store.append(MarketAppendBatch(listOf(IngestSessionRegistration(IngestSessionId("LATE"), iexConfig.source))))
        val repository = rig.repository()
        val old = repository.capture(request()).value()
        rig.original(1, session = "LATE")
        assertEquals(old.evidence, repository.load(old.snapshot).value().evidence)
        assertEquals(listOf(IngestSessionId("LATE")), old.snapshot.emptySessions)
    }

    @Test fun `a snapshot reloads identically after close and reopen`() {
        val first = rig("reopen")
        first.original(0); first.update(0, "3", at = 70); first.original(1)
        val captured = first.repository().capture(request()).value()
        first.close(); rigs.clear()
        val second = rig("reopen")
        val reloaded = second.repository().load(captured.snapshot).value()
        assertEquals(captured.snapshot, reloaded.snapshot); assertEquals(captured.bars, reloaded.bars)
        assertEquals(captured.evidence, reloaded.evidence)
    }

    @Test fun `a manifest that does not match storage is invalid and never silently replaced`() {
        val rig = rig()
        rig.original(0); rig.update(0, "3", at = 70)
        val repository = rig.repository()
        val good = repository.capture(request()).value().snapshot
        fun changed(spec: DatasetSnapshotSpec = good.spec, fingerprint: String = good.schemaFingerprint,
            sessions: List<SnapshotSession> = good.sessions, receipts: Int = good.receiptCount,
            raw: MarketFingerprint = good.rawEvidenceDigest, bars: Int = good.barCount,
            canonical: MarketFingerprint = good.canonicalDigest) =
            MarketSnapshot(spec, fingerprint, sessions, good.emptySessions, receipts, raw, bars, canonical)
        fun invalid(snapshot: MarketSnapshot, reason: SnapshotInvalidReason) =
            assertEquals(HistoryResult.InvalidSnapshot(reason), repository.load(snapshot))
        val other = MarketFingerprint("0".repeat(64))
        assertEquals(good, changed())
        invalid(changed(spec = good.spec.copy(datasetId = DatasetId("x"))), SnapshotInvalidReason.WRONG_DATASET)
        invalid(changed(fingerprint = "f".repeat(64)), SnapshotInvalidReason.SCHEMA_CHANGED)
        invalid(changed(spec = good.spec.copy(parserVersion = ParserVersion(2))), SnapshotInvalidReason.UNSUPPORTED_VERSION)
        invalid(changed(sessions = emptyList()), SnapshotInvalidReason.MANIFEST_INCONSISTENT)
        invalid(changed(sessions = good.sessions.map { it.copy(source = testConfig.source) }),
            SnapshotInvalidReason.MANIFEST_INCONSISTENT)
        invalid(changed(raw = other), SnapshotInvalidReason.RAW_EVIDENCE_MISMATCH)
        invalid(changed(receipts = 1), SnapshotInvalidReason.RAW_EVIDENCE_MISMATCH)
        invalid(changed(canonical = other), SnapshotInvalidReason.CANONICAL_MISMATCH)
        invalid(changed(bars = 9), SnapshotInvalidReason.CANONICAL_MISMATCH)
        invalid(changed(spec = good.spec.copy(availabilityCutoff = stamp(60))), SnapshotInvalidReason.RAW_EVIDENCE_MISMATCH)
        val elsewhere = rig("elsewhere"); elsewhere.original(0)
        assertEquals(HistoryResult.InvalidSnapshot(SnapshotInvalidReason.SESSION_PREFIX_MISSING), elsewhere.repository().load(good))
    }

    @Test fun `empty datasets sessions without receipts and unmatched bounds are typed not fabricated`() {
        val rig = rig()
        val repository = rig.repository()
        repository.capture(request()).assertUnavailable(HistoryUnavailableReason.EMPTY_DATASET)
        repository.storedRange(iexConfig.source).assertUnavailable(HistoryUnavailableReason.EMPTY_DATASET)
        rig.store.append(MarketAppendBatch(listOf(IngestSessionRegistration(IngestSessionId("EMPTY"), iexConfig.source))))
        repository.capture(request()).assertUnavailable(HistoryUnavailableReason.NO_COMMITTED_EVIDENCE)
        rig.original(0)
        repository.capture(request(from = stamp(600))).assertUnavailable(HistoryUnavailableReason.NO_MATCHING_EVIDENCE)
        repository.capture(request(cutoff = stamp(59, 999_999_999))).assertUnavailable(HistoryUnavailableReason.NO_MATCHING_EVIDENCE)
        repository.capture(request(sources = setOf(testConfig.source)))
            .assertUnavailable(HistoryUnavailableReason.NO_COMMITTED_EVIDENCE)
        assertEquals(1, repository.capture(request(cutoff = stamp(60))).value().evidence.size)
    }

    @Test fun `requests are validated and mixed learning eligibility is refused`() {
        val rig = rig()
        rig.original(0); rig.write(bar(), 60, "T", config = testConfig)
        val repository = rig.repository()
        repository.capture(request().copy(sources = emptySet())).assertUnavailable(HistoryUnavailableReason.INVALID_REQUEST)
        repository.capture(request().copy(instruments = emptySet())).assertUnavailable(HistoryUnavailableReason.INVALID_REQUEST)
        val spy = rig.written.first().instrument
        repository.capture(request(instruments = setOf(spy), sources = setOf(testConfig.source)))
            .assertUnavailable(HistoryUnavailableReason.INVALID_REQUEST)
        for (changed in listOf(request().copy(parserVersion = ParserVersion(2)),
            request().copy(schemaVersion = DatasetSchemaVersion(2)),
            request().copy(canonicalizationVersion = CanonicalizationVersion(2)))) {
            repository.capture(changed).assertUnavailable(HistoryUnavailableReason.UNSUPPORTED_VERSION)
        }
        repository.capture(request(sources = setOf(iexConfig.source, testConfig.source)))
            .assertUnavailable(HistoryUnavailableReason.MIXED_SOURCE_ELIGIBILITY)
        val synthetic = repository.capture(request(sources = setOf(testConfig.source))).value()
        assertEquals(SourceEligibility.EXCLUDED_FROM_REAL_LEARNING, synthetic.sourceEligibility)
        assertFalse(synthetic.trainingAuthorized)
    }

    @Test fun `explicit instruments narrow the scope and unknown ones match nothing`() {
        val rig = rig()
        rig.original(0); rig.write(bar().replace("SPY", "QQQ"), 60)
        val repository = rig.repository()
        val qqq = rig.written.last().instrument
        assertEquals(listOf(qqq), repository.capture(request(instruments = setOf(qqq))).value().snapshot.spec.scope.instruments)
        val absent = qqq.copy(canonicalSymbol = CanonicalMarketSymbol("IWM"), providerSymbol = ProviderMarketSymbol("IWM"))
        repository.capture(request(instruments = setOf(absent))).assertUnavailable(HistoryUnavailableReason.NO_MATCHING_EVIDENCE)
    }

    @Test fun `every capacity is explicit and nothing is truncated to fit`() {
        val rig = rig()
        rig.original(0, session = "A"); rig.update(0, "3", at = 70); rig.write(bar().replace("SPY", "QQQ"), 60, "B")
        fun capacity(limits: HistoryLimits, expected: HistoryCapacity) =
            assertEquals(HistoryResult.CapacityExceeded(expected), rig.repository(limits).capture(request()))
        capacity(HistoryLimits(maxSessions = 1), HistoryCapacity.SESSIONS)
        capacity(HistoryLimits(maxInstruments = 1), HistoryCapacity.INSTRUMENTS)
        capacity(HistoryLimits(maxSnapshotReceipts = 2), HistoryCapacity.SNAPSHOT_RECEIPTS)
        capacity(HistoryLimits(maxMinuteEvidence = 1), HistoryCapacity.MINUTE_EVIDENCE)
        val exact = HistoryLimits(maxSessions = 2, maxInstruments = 2, maxSnapshotReceipts = 3, maxMinuteEvidence = 2)
        val snapshot = rig.repository(exact).capture(request()).value().snapshot
        assertEquals(3, snapshot.receiptCount)
        assertEquals(HistoryResult.CapacityExceeded(HistoryCapacity.SNAPSHOT_RECEIPTS),
            rig.repository(HistoryLimits(maxSnapshotReceipts = 2)).load(snapshot))
    }

    @Test fun `a minute beyond the published evidence bound is a capacity result`() {
        val rig = rig()
        val receipts = (0L..512L).map { event(bar(), receipt(it, 60)) }
        val bars = MinuteBarCanonicalizer(iexConfig).canonicalize(receipts.take(1), stamp(60)).bars
        rig.store.append(MarketAppendBatch(listOf(IngestSessionRegistration(IngestSessionId("A"), iexConfig.source)),
            receipts, bars))
        assertEquals(HistoryResult.CapacityExceeded(HistoryCapacity.MINUTE_EVIDENCE), rig.repository().capture(request()))
    }

    @Test fun `a writer cannot commit while a capture holds its read transaction`() {
        val rig = rig()
        rig.original(0)
        val contender = JdbcMarketConnection(rig.file)
        MarketDatasetStore.open(contender, historyDataset).use { other ->
            contender.execute("PRAGMA busy_timeout=0")
            val outcomes = mutableListOf<MarketStorageError?>()
            rig.source.onQuery = { sql ->
                // The paged receipt read of a session, whatever its select list.
                if ("FROM raw_receipts WHERE session_id=? AND sequence>?" in sql && outcomes.isEmpty()) {
                    val late = event(bar(time = minuteText(1)), receipt(0, 120, session = "CONTEND"))
                    outcomes += OfflineDatasetBatchIngestor(iexConfig).ingest(other,
                        listOf(frame(bar(time = minuteText(1)), receipt(0, 120, session = "CONTEND"))), emptyList(),
                        late.availableAt).storageError
                }
            }
            val captured = rig.repository().capture(request()).value()
            rig.source.onQuery = null
            assertEquals(listOf<MarketStorageError?>(MarketStorageError.SQL_BUSY), outcomes)
            assertEquals(listOf(position("A", 0)), captured.snapshot.spec.scope.highWater)
            assertEquals(1L, rig.sql.count("raw_receipts"))
        }
    }

    @Test fun `a writer committing before the capture transaction is included whole`() {
        val rig = rig()
        rig.original(0)
        val repository = rig.repository()
        rig.original(1, session = "BETWEEN")
        val snapshot = repository.capture(request()).value().snapshot
        assertEquals(listOf(position("A", 0), position("BETWEEN", 0)), snapshot.spec.scope.highWater)
        assertEquals(2, snapshot.barCount)
    }

    @Test fun `capture of evidence beyond the cutoff pins no later receipt and replays no later revision`() {
        val rig = rig()
        rig.original(0, at = 60); rig.update(0, "3", at = 120); rig.original(1, at = 130)
        val history = rig.repository().capture(request(cutoff = stamp(119, 999_999_999))).value()
        assertEquals(listOf("2"), history.bars.closes()); assertEquals(1, history.evidence.size)
        assertEquals(listOf(position("A", 2)), history.snapshot.spec.scope.highWater)
    }
}
