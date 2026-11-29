package com.vela.android.lab.core.marketdataset.history

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import com.vela.android.lab.core.marketdataset.ingestion.bar
import com.vela.android.lab.core.marketdataset.storage.*
import java.nio.file.Path
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** 3.a.6-R1: every public paged read accepts only a continuation of the same read over the same data. */
class CursorIsolationTest {
    @TempDir lateinit var temp: Path
    private val rigs = mutableListOf<HistoryRig>()
    private fun rig(name: String, dataset: DatasetId = historyDataset) = HistoryRig(temp, name, dataset).also { rigs += it }

    @AfterEach fun close() = rigs.forEach { it.close() }

    /** Three sessions, two symbols, equal availability across sessions. */
    private fun HistoryRig.fill() = apply {
        original(0, session = "A", at = 60); original(1, session = "B", at = 120); original(2, session = "C", at = 180)
        write(bar().replace("SPY", "QQQ"), 180, "B")
    }

    private fun invalid(result: HistoryResult<*>, what: String) =
        assertEquals(HistoryResult.Unavailable(HistoryUnavailableReason.INVALID_REQUEST), result, what)

    private fun HistoryResult<*>.next(): HistoryCursor = (this as HistoryResult.Partial<*>).next

    /** The four repository reads, each asked for one item. */
    private fun reads(repository: MarketHistoryRepository, spec: DatasetSnapshotSpec) =
        mapOf<String, (HistoryCursor?) -> HistoryResult<*>>(
            "sessions" to { repository.sessions(it, 1) },
            "instruments" to { repository.instruments(it, 1) },
            "receipts" to { repository.receipts(spec, it, 1) },
            "barHistory" to { repository.barHistory(spec, it, 1) },
        )

    private fun spec(repository: MarketHistoryRepository, request: SnapshotRequest = request()) =
        repository.capture(request).value().snapshot.spec

    @Test fun `repository cursors are refused by another dataset another file and another reader`() {
        val rig = rig("mine").fill()
        val repository = rig.repository()
        val spec = spec(repository)
        val mine = reads(repository, spec)
        val copy = rig("copy").fill().repository()
        val foreignDataset = DatasetId("another-dataset")
        val foreign = MarketHistoryRepository(rig("foreign", foreignDataset).fill().open(foreignDataset))
        val reopened = rig.repository()
        assertEquals(spec, spec(copy), "the copy holds the same identity, bounds and evidence positions")
        for ((name, read) in mine) {
            val cursor = read(null).next()
            invalid(reads(copy, spec).getValue(name)(cursor), "$name on a copy with the same identity")
            invalid(reads(foreign, spec(foreign)).getValue(name)(cursor), "$name on another dataset")
            invalid(reads(reopened, spec).getValue(name)(cursor), "$name on a new reader of the same file")
        }
    }

    @Test fun `a second repository over the same reader continues the same listing`() {
        val rig = rig("shared").fill()
        val reader = rig.open()
        val first = MarketHistoryRepository(reader)
        val second = MarketHistoryRepository(reader, HistoryLimits(maxScannedPerPage = 1))
        val spec = spec(first)
        for ((name, read) in reads(first, spec)) {
            val result = reads(second, spec).getValue(name)(read(null).next())
            assertFalse(result is HistoryResult.Unavailable, "$name $result")
        }
    }

    @Test fun `a cursor serves only its own read and bounds`() {
        val rig = rig("queries").fill()
        val repository = rig.repository()
        val spec = spec(repository)
        val reads = reads(repository, spec)
        val cursors = reads.mapValues { it.value(null).next() }
        for ((name, read) in reads) {
            for ((other, cursor) in cursors) if (other != name) invalid(read(cursor), "$other cursor on $name")
        }
        val narrower = spec(repository, request(to = stamp(120)))
        val earlier = spec(repository, request(cutoff = stamp(180)))
        val oneSymbol = spec(repository, request(instruments = setOf(rig.written.first().instrument)))
        val lower = spec.copy(scope = DatasetSnapshotScope(spec.scope.sources, spec.scope.instruments,
            listOf(IngestPosition(IngestSessionId("A"), IngestSequence(0)))))
        val moreSources = spec.copy(scope = DatasetSnapshotScope(spec.scope.sources + testConfig.source, spec.scope.instruments,
            spec.scope.highWater))
        for ((what, other) in listOf("range" to narrower, "cutoff" to earlier, "instruments" to oneSymbol,
            "high water" to lower, "sources" to moreSources)) {
            invalid(repository.receipts(other, cursors.getValue("receipts"), 1), "receipts, changed $what")
            invalid(repository.barHistory(other, cursors.getValue("barHistory"), 1), "barHistory, changed $what")
        }
    }

    @Test fun `listing cursors expire when the dataset changes and bounded query cursors do not`() {
        val rig = rig("changes").fill()
        val repository = rig.repository()
        val spec = spec(repository)
        val reads = reads(repository, spec)
        val cursors = reads.mapValues { it.value(null).next() }
        rig.original(5, session = "NEW")
        invalid(reads.getValue("sessions")(cursors.getValue("sessions")), "sessions after a write")
        invalid(reads.getValue("instruments")(cursors.getValue("instruments")), "instruments after a write")
        // The specification pins its own session prefixes, so its pages continue and stay the same.
        val receipts = repository.receipts(spec, cursors.getValue("receipts"), 500).value().items
        assertEquals(3, receipts.size); assertTrue(receipts.none { it.ingestPosition.session.value == "NEW" })
        assertEquals(3, repository.barHistory(spec, cursors.getValue("barHistory"), 500).value().items.size)
        assertEquals(4, repository.sessions().value().items.size, "a restarted listing sees the new state")
    }

    @Test fun `valid continuations give every item once with equal times and end with an explicit last page`() {
        val rig = rig("complete").fill()
        val repository = rig.repository(HistoryLimits(maxScannedPerPage = 1))
        val spec = spec(repository)
        for ((name, read) in reads(repository, spec)) {
            val items = mutableListOf<Any?>()
            val seen = HashSet<HistoryCursor>()
            var cursor: HistoryCursor? = null
            var pages = 0
            while (true) {
                check(++pages < 20) { "$name: the pages did not end" }
                val result = read(cursor)
                if (result is HistoryResult.Partial<*>) {
                    assertTrue(seen.add(result.next), "$name: the cursor did not advance at page $pages")
                    items.addAll((result.value as HistoryPage<*>).items); cursor = result.next
                } else {
                    items.addAll((result.value() as HistoryPage<*>).items); break
                }
            }
            val expected = mapOf("sessions" to 3, "instruments" to 2, "receipts" to 4, "barHistory" to 4).getValue(name)
            assertEquals(expected, items.size, name); assertEquals(expected, items.distinct().size, name)
        }
        // Receipts end at their limit and then answer an empty complete page.
        val full = repository.receipts(spec(rig.repository()), null, 1)
        assertTrue(full is HistoryResult.Partial)
        val paged = rig.repository()
        val exact = paged.receipts(spec, null, 4) as HistoryResult.Partial
        assertTrue(paged.receipts(spec, exact.next, 4).value().items.isEmpty())
    }

    @Test fun `snapshot read cursors are bound to snapshot content position and query`() {
        val rig = rig("snapshot").fill()
        val repository = rig.repository()
        val history = repository.capture(request()).value()
        val other = repository.capture(request(cutoff = stamp(180))).value()
        val spy = rig.written.first().instrument
        val qqq = rig.written.last().instrument
        val whole = MarketTimeRange(stamp(0), stamp(600))
        val evidence = history.evidenceAsOf(stamp(600), limit = 1).next()
        val series = history.seriesAsOf(spy, iexConfig.source, whole, stamp(600), limit = 1).next()
        invalid(other.evidenceAsOf(stamp(600), evidence, 1), "evidence on another snapshot")
        invalid(other.seriesAsOf(spy, iexConfig.source, whole, stamp(600), series, 1), "series on another snapshot")
        invalid(history.evidenceAsOf(stamp(599), evidence, 1), "evidence at another position")
        invalid(history.evidenceAsOf(stamp(600), series, 1), "series cursor on evidence")
        invalid(history.seriesAsOf(spy, iexConfig.source, whole, stamp(600), evidence, 1), "evidence cursor on series")
        invalid(history.seriesAsOf(qqq, iexConfig.source, whole, stamp(600), series, 1), "another instrument")
        invalid(history.seriesAsOf(spy, iexConfig.source, MarketTimeRange(stamp(0), stamp(599)), stamp(600), series, 1), "range")
        invalid(history.seriesAsOf(spy, iexConfig.source, whole, stamp(599), series, 1), "another position")
        for (repositoryCursor in listOf(repository.sessions(limit = 1).next(), repository.receipts(history.snapshot.spec, null, 1).next())) {
            invalid(history.evidenceAsOf(stamp(600), repositoryCursor, 1), "repository cursor on a snapshot")
        }
        invalid(repository.receipts(history.snapshot.spec, evidence, 1), "snapshot cursor on the repository")
        // The same snapshot content, reloaded, is the same read: its cursors continue.
        val reloaded = repository.load(history.snapshot).value()
        assertEquals(history.evidence.drop(1).take(1),
            (reloaded.evidenceAsOf(stamp(600), evidence, 1) as HistoryResult.Partial).value.items)
    }
}
