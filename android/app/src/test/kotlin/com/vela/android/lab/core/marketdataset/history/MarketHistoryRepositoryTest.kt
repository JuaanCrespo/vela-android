package com.vela.android.lab.core.marketdataset.history

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.ingestion.bar
import com.vela.android.lab.core.marketdataset.ingestion.event
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** Read-only repository over disposable file-backed SQLite JDBC databases. No Android database. */
class MarketHistoryRepositoryTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<HistoryRig>()
    private fun rig(name: String = "history") = HistoryRig(temp, name).also { rigs += it }
    private fun position(session: String, sequence: Long) = IngestPosition(IngestSessionId(session), IngestSequence(sequence))

    @AfterEach fun close() = rigs.forEach { it.close() }

    private fun bounds(repository: MarketHistoryRepository, request: SnapshotRequest = request()) =
        repository.capture(request).value().snapshot.spec

    @Test fun `a missing database is explicitly unavailable and is never created`() {
        val file = temp.resolve("absent.db")
        val source = JdbcReadSource(file)
        assertEquals(MarketReaderOpen.Unavailable(MarketReaderFailure.MISSING), MarketDatasetReader.open(source, historyDataset))
        assertEquals(0, source.connections); assertFalse(Files.exists(file))
    }

    @Test fun `an empty or foreign file is refused and left untouched`() {
        val empty = temp.resolve("empty.db").also { Files.write(it, ByteArray(0)) }
        assertEquals(MarketReaderOpen.Unavailable(MarketReaderFailure.UNSUPPORTED_SCHEMA),
            MarketDatasetReader.open(JdbcReadSource(empty), historyDataset))
        assertEquals(0L, Files.size(empty))
        val junk = temp.resolve("junk.db").also { Files.write(it, ByteArray(4096) { 7 }) }
        assertTrue(MarketDatasetReader.open(JdbcReadSource(junk), historyDataset) is MarketReaderOpen.Unavailable)
        assertArrayEquals(ByteArray(4096) { 7 }, Files.readAllBytes(junk))
    }

    @Test fun `another dataset is refused and identity reports the pinned schema`() {
        val rig = rig()
        assertEquals(MarketReaderOpen.Unavailable(MarketReaderFailure.WRONG_DATASET),
            MarketDatasetReader.open(rig.source, DatasetId("another")))
        assertEquals(DatasetIdentity(historyDataset, MarketDatasetSchema.fingerprint, 1), rig.repository().identity().value())
        assertEquals("a539bc2a020922419c27ae782d8c4bd43f02af4c642b1930dd8c59bc0bea6e47", MarketDatasetSchema.fingerprint)
    }

    @Test fun `the host connection refuses writes by itself and reads change nothing`() {
        val rig = rig()
        rig.original()
        val repository = rig.repository()
        val connection = rig.source.last!!.connection
        assertThrows(java.sql.SQLException::class.java) {
            connection.createStatement().use { it.execute("INSERT INTO ingest_sessions VALUES('X','ALPACA','IEX','REAL_PROVIDER')") }
        }
        val before = rig.dump()
        val spec = bounds(repository)
        repository.sessions(); repository.instruments(); repository.storedRange(iexConfig.source)
        repository.receipts(spec); repository.barHistory(spec)
        assertEquals(before, rig.dump())
        assertTrue(rig.source.statements.all { it.startsWith("SELECT") || it.startsWith("PRAGMA") }, rig.source.statements.toString())
        assertTrue(rig.source.statements.filter { it.startsWith("SELECT") && " FROM raw_receipts" in it && "COUNT(" !in it }
            .all { " LIMIT " in it }, "every row returning receipt query is bounded")
    }

    @Test fun `sessions and instruments are paged stably with explicit completion`() {
        val rig = rig()
        listOf("C", "A", "B").forEachIndexed { index, session -> rig.original(at = 60L + index, session = session) }
        rig.write(bar().replace("SPY", "QQQ"), 60, "A"); rig.write(bar(time = minuteText(3)), 240, "A")
        rig.store.append(MarketAppendBatch(listOf(IngestSessionRegistration(IngestSessionId("EMPTY"), iexConfig.source))))
        val repository = rig.repository()
        val first = repository.sessions(limit = 3) as HistoryResult.Partial
        val second = repository.sessions(first.next, 3).value()
        assertEquals(listOf("A", "B", "C", "EMPTY"), (first.value.items + second.items).map { it.session.value })
        assertEquals(IngestSequence(2), first.value.items.first().highWater)
        assertNull(second.items.single().highWater, "a registered session without receipts has no fabricated high-water")
        val page = repository.instruments(limit = 1) as HistoryResult.Partial
        val rest = repository.instruments(page.next, 5).value()
        val series = page.value.items + rest.items
        assertEquals(listOf("QQQ", "SPY"), series.map { it.instrument.canonicalSymbol.value })
        assertEquals(stamp(0) to stamp(180), series.last().let { it.firstEventTime to it.lastEventTime })
        assertEquals(HistorySpan(stamp(0), stamp(180)), repository.storedRange(iexConfig.source).value())
        repository.storedRange(testConfig.source).assertUnavailable(HistoryUnavailableReason.NO_COMMITTED_EVIDENCE)
        repository.sessions(page.next).assertUnavailable(HistoryUnavailableReason.INVALID_REQUEST)
        for (limit in listOf(0, 501)) repository.sessions(limit = limit).assertUnavailable(HistoryUnavailableReason.INVALID_REQUEST)
    }

    @Test fun `receipts honor session high water event range and availability to the nanosecond`() {
        val rig = rig()
        val a = rig.write(bar(), 60)
        val atEdge = rig.write(bar(), 120, nanos = 5)
        rig.write(bar(), 120, nanos = 6)
        val repository = rig.repository()
        val spec = bounds(repository, request(cutoff = stamp(120, 5), to = stamp(60)))
        assertEquals(listOf(a, atEdge), repository.receipts(spec).value().items)
        assertEquals(listOf(position("A", 2)), spec.scope.highWater, "high-water is the committed boundary; the cutoff filters")
        // A narrower high-water excludes a visible receipt.
        val narrower = spec.copy(scope = DatasetSnapshotScope(spec.scope.sources, spec.scope.instruments, listOf(position("A", 0))))
        assertEquals(listOf(a), repository.receipts(narrower).value().items)
        // Half open event range: an event at the exclusive end is outside.
        val later = rig.original(minute = 1, at = 200)
        val whole = bounds(repository, request(from = stamp(0), to = stamp(120)))
        assertTrue(later in repository.receipts(whole).value().items)
        assertFalse(later in repository.receipts(whole.copy(eventTimeRange = MarketTimeRange(stamp(0), stamp(60)))).value().items)
        assertTrue(later in repository.receipts(whole.copy(eventTimeRange = MarketTimeRange(stamp(60), stamp(60, 1)))).value().items)
    }

    @Test fun `receipt pages resume exactly and never truncate silently`() {
        val rig = rig()
        repeat(7) { rig.write(bar(), 60L + it, session = if (it % 2 == 0) "A" else "B") }
        val repository = rig.repository(HistoryLimits(maxScannedPerPage = 3))
        val spec = bounds(repository)
        val followed = followPages("receipts", 20) { repository.receipts(spec, it, 2) }
        assertNull(followed.failure, "${followed.failure}")
        assertEquals(rig.written.sortedWith(compareBy({ it.ingestPosition.session.value }, { it.ingestPosition.sequence.value })),
            followed.items)
        assertTrue(followed.pages >= 4)
        val other = bounds(repository, request(to = stamp(120)))
        repository.receipts(other, followed.lastCursor).assertUnavailable(HistoryUnavailableReason.INVALID_REQUEST)
    }

    @Test fun `bounds that do not match stored history are invalid rather than empty`() {
        val rig = rig()
        rig.original()
        val repository = rig.repository()
        val spec = bounds(repository)
        fun scope(positions: List<IngestPosition>, sources: Set<MarketSourceIdentity> = setOf(iexConfig.source)) =
            DatasetSnapshotScope(sources, spec.scope.instruments, positions)
        fun invalid(bounds: DatasetSnapshotSpec, reason: SnapshotInvalidReason) {
            assertEquals(HistoryResult.InvalidSnapshot(reason), repository.receipts(bounds))
            assertEquals(HistoryResult.InvalidSnapshot(reason), repository.barHistory(bounds))
        }
        invalid(spec.copy(datasetId = DatasetId("other")), SnapshotInvalidReason.WRONG_DATASET)
        invalid(spec.copy(canonicalizationVersion = CanonicalizationVersion(2)), SnapshotInvalidReason.UNSUPPORTED_VERSION)
        invalid(spec.copy(parserVersion = ParserVersion(2)), SnapshotInvalidReason.UNSUPPORTED_VERSION)
        invalid(spec.copy(scope = scope(listOf(position("A", 1)))), SnapshotInvalidReason.SESSION_PREFIX_MISSING)
        invalid(spec.copy(scope = scope(listOf(position("GONE", 0)))), SnapshotInvalidReason.SESSION_PREFIX_MISSING)
        rig.write(bar(), 60, "T", config = testConfig)
        invalid(spec.copy(scope = scope(listOf(position("T", 0)))), SnapshotInvalidReason.MANIFEST_INCONSISTENT)
    }

    @Test fun `bar history replays pinned evidence by minute and instrument`() {
        val rig = rig()
        rig.original(0); rig.update(0, "3", at = 70); rig.original(1); rig.write(bar().replace("SPY", "QQQ"), 60)
        rig.write(quote(), 130)
        val repository = rig.repository()
        val spec = bounds(repository)
        val first = repository.barHistory(spec, limit = 1) as HistoryResult.Partial
        val second = repository.barHistory(spec, first.next, 1) as HistoryResult.Partial
        val third = repository.barHistory(spec, second.next, 10).value()
        val minutes = first.value.items + second.value.items + third.items
        assertEquals(listOf("QQQ" to 0L, "SPY" to 0L, "SPY" to 60L),
            minutes.map { it.instrument.canonicalSymbol.value to it.startTime.epochSecond })
        assertEquals(listOf("2", "3"), minutes[1].revisions.closes())
        assertEquals(minutes[1].revisions[0].contentFingerprint, minutes[1].revisions[1].revision.previousRevisionFingerprint)
        // A bar must lie wholly inside the range.
        val cut = repository.barHistory(spec.copy(eventTimeRange = MarketTimeRange(stamp(0), stamp(90)))).value()
        assertEquals(listOf(0L, 0L), cut.items.map { it.startTime.epochSecond })
        val one = spec.copy(scope = DatasetSnapshotScope(spec.scope.sources,
            spec.scope.instruments.filter { it.canonicalSymbol.value == "QQQ" }, spec.scope.highWater))
        assertEquals(listOf("QQQ"), repository.barHistory(one).value().items.map { it.instrument.canonicalSymbol.value })
    }

    @Test fun `bar history reports unreplayable evidence and capacity instead of omitting it`() {
        val rig = rig()
        rig.original(0); rig.update(0, "3", at = 70)
        val repository = rig.repository()
        val spec = bounds(repository)
        assertEquals(HistoryResult.CapacityExceeded(HistoryCapacity.MINUTE_EVIDENCE),
            rig.repository(HistoryLimits(maxMinuteEvidence = 1)).barHistory(spec))
        val broken = rig("broken")
        broken.store.append(MarketAppendBatch(listOf(IngestSessionRegistration(IngestSessionId("A"), iexConfig.source)),
            listOf(event(bar("u", "3"), receipt(0, 60)))))
        val reader = broken.repository()
        val bounds = spec.copy(scope = DatasetSnapshotScope(spec.scope.sources, spec.scope.instruments, listOf(position("A", 0))))
        assertEquals(listOf(IntegrityReason.ORPHAN_UPDATE), reader.barHistory(bounds).findings().map { it.reason })
        assertEquals(1, reader.receipts(bounds).value().items.size, "raw evidence stays readable for diagnosis")
    }

    @Test fun `closed readers and busy databases are explicit`() {
        val rig = rig()
        rig.original()
        rig.source.busyTimeout = 0
        val reader = rig.open()
        val repository = MarketHistoryRepository(reader)
        rig.sql.execute("BEGIN EXCLUSIVE")
        repository.sessions().assertUnavailable(HistoryUnavailableReason.DATASET_BUSY)
        rig.sql.execute("ROLLBACK")
        assertEquals(1, repository.sessions().value().items.size)
        reader.close()
        repository.sessions().assertUnavailable(HistoryUnavailableReason.DATASET_CLOSED)
    }

    @Test fun `a view cannot be used after its read transaction`() {
        val rig = rig()
        var leaked: MarketReadView? = null
        rig.open().read { leaked = it }
        assertThrows(MarketStorageException::class.java) { leaked!!.tableCounts() }
    }

    @Test fun `limits can be lowered but never raised`() {
        for (build in listOf<() -> HistoryLimits>({ HistoryLimits(maxSessions = 1_025) }, { HistoryLimits(maxInstruments = 65) },
            { HistoryLimits(maxSnapshotReceipts = 20_001) }, { HistoryLimits(maxMinuteEvidence = 513) },
            { HistoryLimits(maxPageSize = 501) }, { HistoryLimits(maxScannedPerPage = 2_049) },
            { HistoryLimits(maxRetainedFindings = 201) }, { HistoryLimits(maxPageSize = 0) })) {
            assertThrows(IllegalArgumentException::class.java) { build() }
        }
    }

    @Test fun `exact decimals and nanoseconds survive the read boundary`() {
        val rig = rig()
        val precise = rig.write(bar(close = "2.000000000000000001"), 60, nanos = 123_456_789,
            received = stamp(60, 123_456_788))
        val repository = rig.repository()
        val spec = bounds(repository)
        val read = repository.receipts(spec).value().items.single()
        assertEquals(precise, read)
        assertEquals("2.000000000000000001", repository.barHistory(spec).value().items.single().revisions.single().close.toString())
        assertEquals(stamp(60, 123_456_789), read.availableAt)
    }
}
